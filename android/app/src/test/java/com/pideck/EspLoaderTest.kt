package com.pideck

import com.pideck.esp.EspChip
import com.pideck.esp.EspException
import com.pideck.esp.EspLoader
import com.pideck.esp.FirmwareCheck
import com.pideck.esp.FlashImage
import com.pideck.esp.SerialLink
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.random.Random

/** SerialLink over TCP to tools/fake_esp_rom.py (modem lines are no-ops). */
class TcpLink(port: Int) : SerialLink {
    private val s = Socket("127.0.0.1", port)
    override val isUsbJtagSerial = false
    val baudChanges = mutableListOf<Int>()
    override fun write(data: ByteArray) { s.getOutputStream().write(data); s.getOutputStream().flush() }
    override fun read(buf: ByteArray, timeoutMs: Int): Int {
        s.soTimeout = maxOf(1, timeoutMs)
        return try { maxOf(0, s.getInputStream().read(buf)) } catch (e: SocketTimeoutException) { 0 }
    }
    override fun setDtr(on: Boolean) {}
    override fun setRts(on: Boolean) {}
    override fun setBaud(baud: Int) { baudChanges += baud }
    override fun close() = s.close()
}

class EspLoaderTest {
    private val script = File("../../tools/fake_esp_rom.py").absoluteFile

    private fun runAgainstFake(chip: String, port: Int, block: (TcpLink) -> Unit): ByteArray {
        assumeTrue("python3 + fake ROM needed", script.exists())
        val dump = File.createTempFile("flash", ".bin")
        val proc = ProcessBuilder("python3", script.path, "--chip", chip, "--port", "$port", "--dump", dump.path)
            .redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader()
        out.readLine()   // "listening" line
        TcpLink(port).use(block)
        proc.waitFor()
        println(out.readText())
        return dump.readBytes()
    }

    private fun appImage(chipId: Int, size: Int): ByteArray {
        val b = Random(chipId).nextBytes(size)
        for (i in size / 2 until size) b[i] = 0          // make part of it compressible
        b[0] = 0xE9.toByte(); b[12] = chipId.toByte(); b[13] = 0
        return b
    }

    private fun flashAndCheck(chipName: String, expected: EspChip, port: Int) {
        val boot = appImage(expected.imageChipId, 18_001)                 // odd size: tests padding
        val parts = Random(7).nextBytes(3072)
        val app = appImage(expected.imageChipId, 260_123)
        val images = listOf(
            FlashImage("bootloader.bin", expected.bootloaderOffset, boot),
            FlashImage("partitions.bin", 0x8000, parts),
            FlashImage("app.bin", 0x10000, app),
        )
        val logs = mutableListOf<String>()
        var link: TcpLink? = null
        val flash = runAgainstFake(chipName, port) { l ->
            link = l
            val loader = EspLoader(l) { logs += it }
            assertEquals(expected, loader.connect(reset = false))
            assertTrue(FirmwareCheck.problems(images, expected, 4 shl 20).isEmpty())
            loader.changeBaud(460800)
            loader.flash(images, 4 shl 20)
        }
        logs.forEach(::println)
        assertEquals(listOf(460800), link!!.baudChanges)
        images.forEach { img ->
            assertArrayEquals(img.name, img.data, flash.copyOfRange(img.offset, img.offset + img.data.size))
        }
        assertTrue(logs.count { it.startsWith("Verified") } == 3)
    }

    @Test fun flashesClassicEsp32() = flashAndCheck("esp32", EspChip.ESP32, 5561)

    @Test fun flashesEsp32C3() = flashAndCheck("esp32c3", EspChip.ESP32C3, 5562)

    @Test fun firmwareCheckCatchesWrongChipAndOverlap() {
        val s3app = appImage(EspChip.ESP32S3.imageChipId, 5000)
        val p = FirmwareCheck.problems(
            listOf(FlashImage("app.bin", 0x10000, s3app), FlashImage("x.bin", 0x10800, ByteArray(10))),
            EspChip.ESP32, 4 shl 20,
        )
        assertTrue(p.toString(), p.any { "built for ESP32-S3" in it })
        assertTrue(p.toString(), p.any { "overlaps" in it })
        assertTrue(FirmwareCheck.problems(listOf(FlashImage("a", 0x10001, ByteArray(4))), null, 4 shl 20)
            .any { "multiple of 0x1000" in it })
        assertTrue(FirmwareCheck.problems(listOf(FlashImage("big", 0x10000, ByteArray(4 shl 20))), null, 4 shl 20)
            .any { "doesn't fit" in it })
    }

    @Test fun mergedImageIsCheckedAtBootloaderOffset() {
        // ESP32 merged bin: 0xFF padding, then the bootloader header at 0x1000
        val merged = ByteArray(0x20000) { 0xFF.toByte() }
        merged[0x1000] = 0xE9.toByte(); merged[0x1000 + 12] = EspChip.ESP32C3.imageChipId.toByte(); merged[0x1000 + 13] = 0
        val p = FirmwareCheck.problems(listOf(FlashImage("sketch.merged.bin", 0, merged)), EspChip.ESP32, 4 shl 20)
        assertTrue(p.toString(), p.any { "built for ESP32-C3" in it })
    }

    @Test fun suggestsArduinoOffsets() {
        assertEquals(0x0, FirmwareCheck.suggestOffset("Blink.ino.merged.bin", EspChip.ESP32))
        assertEquals(0x1000, FirmwareCheck.suggestOffset("Blink.ino.bootloader.bin", EspChip.ESP32))
        assertEquals(0x0, FirmwareCheck.suggestOffset("Blink.ino.bootloader.bin", EspChip.ESP32S3))
        assertEquals(0x8000, FirmwareCheck.suggestOffset("Blink.ino.partitions.bin", null))
        assertEquals(0xE000, FirmwareCheck.suggestOffset("boot_app0.bin", null))
        assertEquals(0x10000, FirmwareCheck.suggestOffset("Blink.ino.bin", null))
    }

    @Test fun reportsUnreachableBootloader() {
        // A port that never answers: connect must fail with the friendly BOOT-button hint.
        val silent = object : SerialLink {
            override val isUsbJtagSerial = false
            override fun write(data: ByteArray) {}
            override fun read(buf: ByteArray, timeoutMs: Int): Int { Thread.sleep(minOf(timeoutMs, 5).toLong()); return 0 }
            override fun setDtr(on: Boolean) {}
            override fun setRts(on: Boolean) {}
            override fun setBaud(baud: Int) {}
            override fun close() {}
        }
        val e = runCatching { EspLoader(silent).connect(attempts = 1) }.exceptionOrNull()
        assertTrue(e is EspException && "Hold BOOT" in e.message!!)
    }
}
