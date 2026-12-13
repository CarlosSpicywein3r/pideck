package com.pideck.esp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.Deflater

class EspException(message: String) : Exception(message)

/** One binary to write at a flash offset. */
class FlashImage(val name: String, val offset: Int, val data: ByteArray)

/**
 * Talks to the ESP32-family ROM serial bootloader (no flasher stub needed), following the
 * protocol as implemented by Espressif's esptool in --no-stub mode:
 * SLIP-framed commands, compressed (deflate) flash writes, and an MD5 check of what was written.
 */
class EspLoader(private val link: SerialLink, private val log: (String) -> Unit = {}) {
    private val reader = SlipReader(link)
    var chip: EspChip? = null
        private set

    companion object {
        const val SYNC = 0x08
        const val WRITE_REG = 0x09
        const val READ_REG = 0x0A
        const val SPI_SET_PARAMS = 0x0B
        const val SPI_ATTACH = 0x0D
        const val CHANGE_BAUDRATE = 0x0F
        const val FLASH_DEFL_BEGIN = 0x10
        const val FLASH_DEFL_DATA = 0x11
        const val FLASH_DEFL_END = 0x12
        const val SPI_FLASH_MD5 = 0x13
        const val GET_SECURITY_INFO = 0x14

        const val ROM_STATUS_LEN = 4          // all ESP32-family ROMs send 4 status bytes
        const val FLASH_WRITE_SIZE = 0x400    // ROM block size
        const val CHIP_DETECT_MAGIC_REG = 0x40001000
        const val DEFAULT_TIMEOUT = 3000L

        fun checksum(data: ByteArray, from: Int = 0): Int {
            var c = 0xEF
            for (i in from until data.size) c = c xor (data[i].toInt() and 0xFF)
            return c
        }

        private fun le(vararg words: Int): ByteArray {
            val b = ByteBuffer.allocate(words.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            words.forEach { b.putInt(it) }
            return b.array()
        }

        /** esptool's timeout_per_mb, with its 3 s floor. */
        private fun timeoutPerMb(secondsPerMb: Double, size: Int) =
            maxOf(DEFAULT_TIMEOUT, (secondsPerMb * size / 1_000_000 * 1000).toLong())
    }

    // ------------------------------------------------------------------ transport

    private class Response(val value: Long, val data: ByteArray)

    private fun command(op: Int, data: ByteArray = ByteArray(0), chk: Int = 0,
                        timeoutMs: Long = DEFAULT_TIMEOUT, waitResponse: Boolean = true): Response? {
        val pkt = ByteBuffer.allocate(8 + data.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(0).put(op.toByte()).putShort(data.size.toShort()).putInt(chk).put(data).array()
        link.write(Slip.encode(pkt))
        if (!waitResponse) return null
        // Skip stray replies (e.g. extra SYNC responses) until we see the one for this op.
        repeat(100) {
            val f = reader.readFrame(timeoutMs) ?: throw EspException("Timed out waiting for reply to 0x%02X".format(op))
            if (f.size < 8 || f[0].toInt() != 1) return@repeat
            if ((f[1].toInt() and 0xFF) != op) return@repeat
            val bb = ByteBuffer.wrap(f).order(ByteOrder.LITTLE_ENDIAN)
            val size = bb.getShort(2).toInt() and 0xFFFF
            val value = bb.getInt(4).toLong() and 0xFFFFFFFFL
            return Response(value, f.copyOfRange(8, minOf(f.size, 8 + size)))
        }
        throw EspException("No matching reply for 0x%02X".format(op))
    }

    /** Sends a command and checks the ROM's status bytes; returns any payload before them. */
    private fun checkCommand(what: String, op: Int, data: ByteArray = ByteArray(0), chk: Int = 0,
                             timeoutMs: Long = DEFAULT_TIMEOUT): Pair<Long, ByteArray> {
        val r = command(op, data, chk, timeoutMs)!!
        if (r.data.size < ROM_STATUS_LEN) throw EspException("Failed to $what: short status")
        val st = r.data.copyOfRange(r.data.size - ROM_STATUS_LEN, r.data.size)
        if (st[0].toInt() != 0) throw EspException("Failed to $what: ${romError(st[1].toInt() and 0xFF)}")
        return r.value to r.data.copyOfRange(0, r.data.size - ROM_STATUS_LEN)
    }

    private fun romError(code: Int) = when (code) {
        0x05 -> "received message is invalid (0x05)"
        0x06 -> "failed to act on received message (0x06)"
        0x07 -> "invalid CRC in message (0x07)"
        0x08 -> "flash write error (0x08)"
        0x09 -> "flash read error (0x09)"
        0x0A -> "flash read length error (0x0A)"
        0x0B -> "deflate error (0x0B)"
        else -> "error 0x%02X".format(code)
    }

    // ------------------------------------------------------------------ connect

    private fun sleep(ms: Long) = Thread.sleep(ms)

    /** Pulls IO0 low while pulsing EN, so the chip boots into the serial bootloader. */
    fun resetIntoBootloader() {
        if (link.isUsbJtagSerial) {            // esptool USBJTAGSerialReset
            link.setRts(false); link.setDtr(false); sleep(100)
            link.setDtr(true); link.setRts(false); sleep(100)
            link.setRts(true); link.setDtr(false); link.setRts(true); sleep(100)
            link.setDtr(false); link.setRts(false)
        } else {                               // esptool ClassicReset
            link.setDtr(false); link.setRts(true); sleep(100)
            link.setDtr(true); link.setRts(false); sleep(50)
            link.setDtr(false)
        }
    }

    /** Restarts the chip into the freshly flashed firmware (esptool HardReset). */
    fun hardReset() {
        link.setDtr(false)
        link.setRts(true)
        if (link.isUsbJtagSerial) { sleep(200); link.setRts(false); sleep(200) }
        else { sleep(100); link.setRts(false) }
    }

    private fun trySync(): Boolean {
        link.purgeInput(); reader.clear()
        return try {
            command(SYNC, byteArrayOf(0x07, 0x07, 0x12, 0x20) + ByteArray(32) { 0x55 }, timeoutMs = 100)
            // The ROM answers a SYNC several times; swallow the extras.
            repeat(7) { runCatching { reader.readFrame(100) } }
            true
        } catch (e: EspException) { false }
    }

    /** Resets into the bootloader (unless [reset] is false), syncs and identifies the chip. */
    fun connect(reset: Boolean = true, attempts: Int = 7): EspChip {
        for (i in 1..attempts) {
            if (reset) resetIntoBootloader()
            repeat(5) { if (trySync()) { log("Synced with bootloader"); return detectChip() } }
            log("Sync attempt $i/$attempts failed")
        }
        throw EspException(
            "Couldn't reach the bootloader. Hold BOOT, tap RESET (EN), release BOOT, then try again."
        )
    }

    fun readReg(addr: Int): Long = checkCommand("read register", READ_REG, le(addr)).first

    private fun detectChip(): EspChip {
        // Newer chips (S3, C3, C6, H2, ...) report their id directly.
        runCatching {
            val (_, info) = checkCommand("get security info", GET_SECURITY_INFO)
            if (info.size >= 16) {
                val id = ByteBuffer.wrap(info, 12, 4).order(ByteOrder.LITTLE_ENDIAN).int
                EspChip.byChipId(id)?.let { chip = it; log("Detected ${it.label}"); return it }
            }
        }
        // Older chips (ESP32, ESP32-S2): identify by a magic register value.
        val magic = readReg(CHIP_DETECT_MAGIC_REG)
        if (magic == EspChip.ESP8266_MAGIC) throw EspException("This is an ESP8266 - not supported yet.")
        val c = EspChip.byMagic(magic) ?: throw EspException("Unknown chip (magic 0x%08X)".format(magic))
        chip = c
        log("Detected ${c.label}")
        return c
    }

    // ------------------------------------------------------------------ flashing

    /** Switches both ends to a faster baud rate. Skipped for USB-JTAG (it ignores baud). */
    fun changeBaud(baud: Int) {
        if (link.isUsbJtagSerial || baud == 115200) return
        command(CHANGE_BAUDRATE, le(baud, 0))
        link.setBaud(baud)
        sleep(50)
        link.purgeInput(); reader.clear()
        log("Baud rate now $baud")
    }

    private fun spiAttach() = checkCommand("attach SPI flash", SPI_ATTACH, le(0, 0))

    private fun setFlashParams(flashSize: Int) = checkCommand(
        "set SPI params", SPI_SET_PARAMS,
        le(0, flashSize, 64 * 1024, 4 * 1024, 256, 0xFFFF),
    )

    fun flashMd5(offset: Int, size: Int): String {
        val (_, res) = checkCommand("calculate MD5", SPI_FLASH_MD5, le(offset, size, 0, 0),
            timeoutMs = timeoutPerMb(8.0, size))
        return when (res.size) {
            32 -> String(res, Charsets.US_ASCII).lowercase()
            16 -> res.joinToString("") { "%02x".format(it) }
            else -> throw EspException("Unexpected MD5 reply length ${res.size}")
        }
    }

    /**
     * Writes all [images], verifying each by MD5. [progress] gets (imageIndex, bytesDone, bytesTotal).
     * Caller must have called [connect] first.
     */
    fun flash(images: List<FlashImage>, flashSize: Int, progress: (Int, Int, Int) -> Unit = { _, _, _ -> }) {
        val c = chip ?: throw EspException("Not connected")
        spiAttach()
        setFlashParams(flashSize)
        images.forEachIndexed { idx, img ->
            // Pad to a 4-byte boundary like esptool.
            val raw = if (img.data.size % 4 == 0) img.data
                      else img.data + ByteArray(4 - img.data.size % 4) { 0xFF.toByte() }
            val comp = deflate(raw)
            val numBlocks = (comp.size + FLASH_WRITE_SIZE - 1) / FLASH_WRITE_SIZE
            val eraseBlocks = (raw.size + FLASH_WRITE_SIZE - 1) / FLASH_WRITE_SIZE
            val writeSize = eraseBlocks * FLASH_WRITE_SIZE   // ROM wants size rounded to block
            log("Writing ${img.name}: ${raw.size} bytes (${comp.size} compressed) at 0x%X".format(img.offset))

            var params = le(writeSize, numBlocks, FLASH_WRITE_SIZE, img.offset)
            if (c.extraEncryptedParam) params += le(0)
            // The ROM erases the whole region during BEGIN, so allow ~30 s per MB.
            checkCommand("start flashing", FLASH_DEFL_BEGIN, params, timeoutMs = timeoutPerMb(30.0, writeSize))

            for (seq in 0 until numBlocks) {
                val from = seq * FLASH_WRITE_SIZE
                val block = comp.copyOfRange(from, minOf(comp.size, from + FLASH_WRITE_SIZE))
                val payload = le(block.size, seq, 0, 0) + block
                var attempt = 0
                while (true) {
                    try {
                        checkCommand("write block $seq", FLASH_DEFL_DATA, payload, checksum(block),
                            timeoutMs = 10_000)
                        break
                    } catch (e: EspException) {
                        if (++attempt >= 3) throw e
                        log("Block $seq failed (${e.message}), retrying")
                    }
                }
                progress(idx, minOf(raw.size, ((seq + 1).toLong() * raw.size / numBlocks).toInt()), raw.size)
            }

            val expected = MessageDigest.getInstance("MD5").digest(raw).joinToString("") { "%02x".format(it) }
            val actual = flashMd5(img.offset, raw.size)
            if (actual != expected) throw EspException("Verify failed for ${img.name}: flash MD5 $actual, expected $expected")
            log("Verified ${img.name} (MD5 $actual)")
        }
        // Like esptool in ROM mode we don't send FLASH_DEFL_END (it would jump to code); we hard reset instead.
    }

    private fun deflate(data: ByteArray): ByteArray {
        val d = Deflater(9)       // zlib format, as esptool's zlib.compress(data, 9)
        d.setInput(data); d.finish()
        val out = java.io.ByteArrayOutputStream(data.size / 2 + 64)
        val buf = ByteArray(16384)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        d.end()
        return out.toByteArray()
    }
}
