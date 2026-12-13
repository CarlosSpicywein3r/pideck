package com.pideck

import com.pideck.esp.EspChip
import com.pideck.esp.EspLoader
import com.pideck.esp.FlashImage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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

    private fun run(binary: String, machine: String, gpioDriver: String, strap: String, chip: EspChip, port: Int,
                    changeBaud: Boolean = true) {
        val dir = qemuDir
        assumeTrue("set QEMU_BUILD_DIR to run", dir != null && File(dir, binary).exists())
        val flashFile = File.createTempFile("qemu-flash-$machine", ".bin")
        flashFile.writeBytes(ByteArray(4 shl 20) { 0xFF.toByte() })

        val qemu = ProcessBuilder(
            File(dir, binary).path, "-nographic", "-machine", machine,
            "-drive", "file=${flashFile.path},if=mtd,format=raw",
            "-global", "driver=$gpioDriver,property=strap_mode,value=$strap",
            "-serial", "tcp:127.0.0.1:$port,server=on,wait=on",
            "-monitor", "none",
        ).redirectErrorStream(true).redirectOutput(File(flashFile.path + ".log")).start()

        val images = listOf(
            FlashImage("bootloader.bin", chip.bootloaderOffset, image(1, 22_001, chip.imageChipId)),
            FlashImage("partitions.bin", 0x8000, Random(2).nextBytes(3072)),
            FlashImage("app.bin", 0x10000, image(3, 300_013, chip.imageChipId)),
        )
        val logs = mutableListOf<String>()
        try {
            // QEMU holds the VM until the first client connects, so we see the ROM boot from the start.
            var link: TcpLink? = null
            val deadline = System.currentTimeMillis() + 15_000
            while (link == null && System.currentTimeMillis() < deadline) {
                link = runCatching { TcpLink(port) }.getOrNull() ?: run { Thread.sleep(100); null }
            }
            (link ?: error("QEMU didn't open its serial port: " + File(flashFile.path + ".log").readText())).use { link ->
                val loader = EspLoader(link) { logs += it; println("[$machine] $it") }
                val detected = loader.connect(reset = false)
                assertEquals(chip, detected)
                if (changeBaud) loader.changeBaud(460800)
                loader.flash(images, 4 shl 20)   // throws unless the real ROM's MD5 matches
            }
        } finally {
            qemu.destroy()
            qemu.waitFor(10, TimeUnit.SECONDS)
            println(File(flashFile.path + ".log").readText().take(2000))
        }
        assertEquals(3, logs.count { it.startsWith("Verified") })
        val flash = flashFile.readBytes()
        images.forEach { img ->
            assertArrayEquals("${img.name} in QEMU flash file", img.data, flash.copyOfRange(img.offset, img.offset + img.data.size))
        }
    }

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
