package com.pideck

import com.pideck.esp.EspChip
import com.pideck.esp.EspLoader
import com.pideck.esp.FirmwareCheck
import com.pideck.esp.FlashImage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Ignore
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Flashes Espressif's QEMU (which runs the chips' real mask-ROM code) with PiDeck's flasher.
 * Skipped unless -PqemuBuildDir (or env QEMU_BUILD_DIR) points at a build of https://github.com/espressif/qemu
 * containing qemu-system-xtensa (ESP32) and qemu-system-riscv32 (ESP32-C3).
 *
 * QEMU's emulated UART has no DTR/RTS, so the chip is strapped into download mode instead of
 * being reset into it; auto-reset is only testable on real hardware.
 */
class QemuFlashTest {
    private val qemuDir = System.getProperty("qemu.build.dir")?.takeIf { it.isNotBlank() }?.let(::File)

    private fun image(seed: Int, size: Int, chipId: Int): ByteArray {
        val b = Random(seed).nextBytes(size)
        for (i in size / 3 until size) b[i] = (i % 7).toByte()   // partly compressible
        b[0] = 0xE9.toByte(); b[12] = chipId.toByte(); b[13] = 0
        return b
    }

    private fun qemu(binary: String) = File(qemuDir, binary)

    private fun blankFlash(tag: String) = File.createTempFile("qemu-flash-$tag", ".bin")
        .apply { writeBytes(ByteArray(4 shl 20) { 0xFF.toByte() }) }

    /** Boots [machine] in ROM download mode on [flashFile] and flashes [images] with PiDeck's flasher. */
    private fun flashInQemu(binary: String, machine: String, gpioDriver: String, strap: String, chip: EspChip,
                            port: Int, flashFile: File, images: List<FlashImage>, changeBaud: Boolean): List<String> {
        val log = File(flashFile.path + ".log")
        val proc = ProcessBuilder(
            qemu(binary).path, "-nographic", "-machine", machine,
            "-drive", "file=${flashFile.path},if=mtd,format=raw",
            "-global", "driver=$gpioDriver,property=strap_mode,value=$strap",
            "-serial", "tcp:127.0.0.1:$port,server=on,wait=on",
            "-monitor", "none",
        ).redirectErrorStream(true).redirectOutput(log).start()
        val logs = mutableListOf<String>()
        try {
            // QEMU holds the VM until the first client connects, so we see the ROM boot from the start.
            var link: TcpLink? = null
            val deadline = System.currentTimeMillis() + 15_000
            while (link == null && System.currentTimeMillis() < deadline) {
                link = runCatching { TcpLink(port) }.getOrNull() ?: run { Thread.sleep(100); null }
            }
            (link ?: error("QEMU didn't open its serial port: " + log.readText())).use { l ->
                val loader = EspLoader(l) { logs += it; println("[$machine] $it") }
                assertEquals(chip, loader.connect(reset = false))
                if (changeBaud) loader.changeBaud(460800)
                loader.flash(images, 4 shl 20)   // throws unless the real ROM's MD5 matches
            }
        } finally {
            proc.destroy()
            proc.waitFor(10, TimeUnit.SECONDS)
        }
        assertEquals(images.size, logs.count { it.startsWith("Verified") })
        return logs
    }

    /** Boots the firmware in [flashFile] normally and returns what it prints on the UART. */
    private fun bootAndRead(binary: String, machine: String, flashFile: File, seconds: Long = 12): String {
        val serial = File(flashFile.path + ".serial").apply { delete() }
        val proc = ProcessBuilder(
            qemu(binary).path, "-nographic", "-machine", machine,
            "-drive", "file=${flashFile.path},if=mtd,format=raw",
            "-serial", "file:${serial.path}", "-monitor", "none",
        ).redirectErrorStream(true).redirectOutput(File(flashFile.path + ".bootlog")).start()
        proc.waitFor(seconds, TimeUnit.SECONDS)
        proc.destroy(); proc.waitFor(10, TimeUnit.SECONDS)
        return serial.readText(Charsets.ISO_8859_1)
    }

    private fun run(binary: String, machine: String, gpioDriver: String, strap: String, chip: EspChip, port: Int,
                    changeBaud: Boolean = true) {
        assumeTrue("set -PqemuBuildDir to run", qemuDir != null && qemu(binary).exists())
        val flashFile = blankFlash(machine)
        val images = listOf(
            FlashImage("bootloader.bin", chip.bootloaderOffset, image(1, 22_001, chip.imageChipId)),
            FlashImage("partitions.bin", 0x8000, Random(2).nextBytes(3072)),
            FlashImage("app.bin", 0x10000, image(3, 300_013, chip.imageChipId)),
        )
        flashInQemu(binary, machine, gpioDriver, strap, chip, port, flashFile, images, changeBaud)
        val flash = flashFile.readBytes()
        images.forEach { img ->
            assertArrayEquals("${img.name} in QEMU flash file", img.data, flash.copyOfRange(img.offset, img.offset + img.data.size))
        }
    }

    /**
     * The whole chain with real Arduino builds from the PiDeck agent (-Pe2eFirmwareDir): full install
     * of v1 (trimmed merged image) onto a blank chip, boot it, then an app-only update to v2, boot again.
     * Files: <chip>.v1.merged.bin and <chip>.v2.app.bin (see tools/smoke_arduino_api.py).
     */
    private fun endToEnd(binary: String, machine: String, gpioDriver: String, strap: String, chip: EspChip,
                         port: Int, changeBaud: Boolean) {
        val fw = System.getProperty("e2e.firmware.dir")?.takeIf { it.isNotBlank() }?.let(::File)
        val v1 = fw?.let { File(it, "$machine.v1.merged.bin") }
        val v2 = fw?.let { File(it, "$machine.v2.app.bin") }
        assumeTrue("set -PqemuBuildDir and -Pe2eFirmwareDir to run",
            qemuDir != null && qemu(binary).exists() && v1?.exists() == true && v2?.exists() == true)
        val flashFile = blankFlash("e2e-$machine")

        val merged = v1!!.readBytes()
        val trimmed = FirmwareCheck.trimTrailingFF(merged)
        println("[$machine] merged image ${merged.size} bytes, trimmed to ${trimmed.size}")
        val full = listOf(FlashImage(v1.name, 0, trimmed))
        assertEquals(emptyList<String>(), FirmwareCheck.problems(full, chip, 4 shl 20))
        flashInQemu(binary, machine, gpioDriver, strap, chip, port, flashFile, full, changeBaud)
        val out1 = bootAndRead(binary, machine, flashFile)
        println("[$machine] boot 1: " + out1.lines().filter { "PiDeck" in it || "Uptime" in it }.take(3))
        assertTrue("v1 should print its greeting:\n$out1", "Hello from PiDeck!" in out1)
        // Two rising uptimes: it keeps running. Exact seconds depend on how busy this computer is.
        val uptimes = Regex("Uptime: (\\d+) s").findAll(out1).map { it.groupValues[1].toInt() }.toList()
        assertTrue("$uptimes", uptimes.size >= 2 && uptimes[1] > uptimes[0])

        val app = listOf(FlashImage(v2!!.name, 0x10000, v2.readBytes()))
        assertEquals(emptyList<String>(), FirmwareCheck.problems(app, chip, 4 shl 20))
        flashInQemu(binary, machine, gpioDriver, strap, chip, port, flashFile, app, changeBaud)
        val out2 = bootAndRead(binary, machine, flashFile)
        println("[$machine] boot 2: " + out2.lines().filter { "PiDeck" in it }.take(2))
        assertTrue("v2 should print its new greeting:\n$out2", "Hello from PiDeck v2 - app-only update!" in out2)
    }

    @Test fun arduinoBuildFlashesAndBootsOnEsp32() =
        endToEnd("qemu-system-xtensa", "esp32", "esp32.gpio", "0x0f", EspChip.ESP32, 5576, changeBaud = false)

    @Test fun arduinoBuildFlashesAndBootsOnEsp32C3() =
        endToEnd("qemu-system-riscv32", "esp32c3", "esp32c3.gpio", "0x02", EspChip.ESP32C3, 5577, changeBaud = true)

    // No baud change on the classic ESP32: QEMU's ESP32 UART stops passing data after the ROM
    // switches baud. Espressif's esptool fails the same way there ("Serial data stream stopped"),
    // so it's an emulator limit; the same command works on the emulated ESP32-C3.
    @Test fun flashesRealEsp32Rom() =
        run("qemu-system-xtensa", "esp32", "esp32.gpio", "0x0f", EspChip.ESP32, 5571, changeBaud = false)

    @Test fun flashesRealEsp32C3Rom() =
        run("qemu-system-riscv32", "esp32c3", "esp32c3.gpio", "0x02", EspChip.ESP32C3, 5572)

    // Download-mode strap values below were found from each ROM's boot banner, e.g.
    // "boot:0x14 (DOWNLOAD(USB/UART0))" - QEMU only names the flash-boot values.
    @Ignore("QEMU's ESP32-S3 ROM (rev0) never answers in download mode; Espressif's esptool also " +
        "gets 'No serial data received' there. Re-enable if a newer QEMU fixes it.")
    @Test fun flashesRealEsp32S3Rom() =
        run("qemu-system-xtensa", "esp32s3", "esp32s3.gpio", "0x0", EspChip.ESP32S3, 5573)

    @Test fun flashesRealEsp32C6Rom() =
        run("qemu-system-riscv32", "esp32c6", "esp32c6.gpio", "0x14", EspChip.ESP32C6, 5574)

    @Test fun flashesRealEsp32H2Rom() =
        run("qemu-system-riscv32", "esp32h2", "esp32h2.gpio", "0x14", EspChip.ESP32H2, 5575)
}
