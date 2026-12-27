package com.pideck

import com.pideck.air.ArduinoMdns
import com.pideck.air.EspOta
import com.pideck.air.OtaBoard
import com.pideck.air.OtaException
import com.pideck.esp.FirmwareCheck
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Wi-Fi updates against Espressif's real ArduinoOTA library, running on an emulated ESP32 in QEMU
 * with network access. Needs -PqemuBuildDir and -PotaFirmwareDir (built by tools/ota_qemu/build.sh).
 * With -PotaTap=pdtap0 the board joins a TAP link, where discovery is tested with real multicast.
 */
class OtaQemuTest {
    private val qemu = File(System.getProperty("qemu.build.dir").orEmpty(), "qemu-system-xtensa")
    private val fw = File(System.getProperty("ota.firmware.dir").orEmpty().ifBlank { "/nonexistent" })
    private val tap = System.getProperty("ota.tap").orEmpty()
    private fun bin(name: String, merged: Boolean = false) = File(fw, "$name/OtaTest.ino${if (merged) ".merged" else ""}.bin").readBytes()

    private class Board(val serial: File, val flash: File) {
        fun waitFor(text: String, seconds: Int = 25) {
            val end = System.currentTimeMillis() + seconds * 1000
            while (text !in read()) { check(System.currentTimeMillis() < end) { "no \"$text\" from the board:\n${read()}" }; Thread.sleep(100) }
        }
        fun read() = if (serial.exists()) serial.readText(Charsets.ISO_8859_1) else ""
    }

    private fun withBoard(firmware: String, nic: String, block: (Board) -> Unit) {
        assumeTrue("set -PqemuBuildDir and -PotaFirmwareDir to run", qemu.exists() && fw.isDirectory)
        val b = Board(File.createTempFile("ota", ".serial"), File.createTempFile("ota", ".flash").apply { writeBytes(bin(firmware, merged = true)) })
        val p = ProcessBuilder(qemu.path, "-nographic", "-machine", "esp32", "-drive", "file=${b.flash.path},if=mtd,format=raw",
            "-nic", "$nic,model=open_eth", "-serial", "file:${b.serial.path}", "-monitor", "none")
            .redirectErrorStream(true).redirectOutput(File(b.serial.path + ".log")).start()
        try { b.waitFor("READY"); block(b) } finally { p.destroy(); p.waitFor(5, TimeUnit.SECONDS); b.flash.delete() }
    }

    private fun userNet(port: Int) = "user,hostfwd=udp:127.0.0.1:$port-:3232"

    /** Push v2 onto a board running [from]: it must land intact in the second app slot and boot. */
    private fun update(from: String, port: Int, password: String) = withBoard(from, userNet(port)) { b ->
        val v2 = bin("v2")
        EspOta("127.0.0.1", port, password) { println("[$from] $it") }.upload(v2)
        b.waitFor("READY v2")
        assertArrayEquals(v2, b.flash.readBytes().copyOfRange(0x150000, 0x150000 + v2.size))
    }

    @Test fun passwordThenRealUpdate() = withBoard("v1", userNet(13301)) { b ->
        val e = assertThrows(OtaException::class.java) { EspOta("127.0.0.1", 13301, "wrong").upload(bin("v2")) }
        assertEquals("Wrong OTA password", e.message)
        assertThrows(OtaException::class.java) { EspOta("127.0.0.1", 13301).upload(bin("v2")) }
        // A damaged file must be refused and leave v1 running...
        val bad = bin("v2").also { it[300_000] = (it[300_000] + 1).toByte() }
        println("damaged image -> " + assertThrows(OtaException::class.java) { EspOta("127.0.0.1", 13301, "s3cret pass").upload(bad) }.message)
        assertFalse("v2" in b.read())
        // ...and the board still takes a good one afterwards.
        EspOta("127.0.0.1", 13301, "s3cret pass").upload(bin("v2"))
        b.waitFor("READY v2")
    }

    @Test fun noPassword() = update("nopw", 13302, "")
    @Test fun passwordStoredAsMd5Hash() = update("md5pw", 13303, "s3cret pass")

    @Test fun findsAndUpdatesABoardOnTheNetwork() {
        assumeTrue("set -PotaTap to run", tap.isNotBlank())
        withBoard("v1", "tap,ifname=$tap,script=no,downscript=no") { b ->
            val found = linkedSetOf<OtaBoard>()
            ArduinoMdns.browse(3000) { found += it }
            println("found $found")
            val board = found.single()
            assertEquals(OtaBoard("bench-esp32", "10.77.0.2", 3232, "esp32", true), board)
            assertEquals(emptyList<String>(), FirmwareCheck.otaProblems("v2", bin("v2"), board.variant))
            EspOta(board.host, board.port, "s3cret pass").upload(bin("v2"))
            b.waitFor("READY v2")
        }
    }

    @Test fun firmwareChecks() {
        assumeTrue(fw.isDirectory)
        assertTrue(FirmwareCheck.hasArduinoOta(bin("v1")))
        assertTrue("isn't a sketch" in FirmwareCheck.otaProblems("m", bin("v1", merged = true), "esp32").single())
        assertTrue("ESP32-C3" in FirmwareCheck.otaProblems("v1", bin("v1"), "esp32c3").single())
        assertEquals(emptyList<String>(), FirmwareCheck.otaProblems("v1", bin("v1"), "some_custom_board"))
    }
}
