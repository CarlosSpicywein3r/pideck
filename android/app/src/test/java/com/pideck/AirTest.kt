package com.pideck

import com.pideck.air.ArduinoMdns
import com.pideck.air.BleSerial
import com.pideck.air.EspOta
import com.pideck.air.GattChar
import com.pideck.air.GattService
import com.pideck.air.OtaBoard
import com.pideck.air.OtaException
import com.pideck.air.Utf8Stream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.random.Random

/** Wi-Fi update and Bluetooth console logic. The real board-side test is [OtaQemuTest]. */
class AirTest {
    private val image = Random(7).nextBytes(200_001)

    private fun <T> withFake(port: Int, vararg args: String, block: () -> T): T {
        val script = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "tools/fake_ota_board.py") }.firstOrNull { it.exists() }
        val p = runCatching { ProcessBuilder("python3", script!!.path, "--port", "$port", *args).start() }.getOrNull()
        assumeTrue("needs python3", p != null)
        try { assertEquals("ready", p!!.inputStream.bufferedReader().readLine()); return block() } finally { p!!.destroy() }
    }

    private fun failure(port: Int, password: String = "") =
        assertThrows(OtaException::class.java) { EspOta("127.0.0.1", port, password).upload(image) }.message!!

    @Test fun uploadsWithoutPassword() {
        val out = File.createTempFile("ota", ".bin")
        withFake(3401, "--out", out.path) {
            val seen = mutableListOf<Int>()
            EspOta("127.0.0.1", 3401).upload(image) { done, _ -> seen += done }
            assertEquals(seen.sorted(), seen); assertEquals(image.size, seen.last())
        }
        assertArrayEquals(image, out.readBytes())
    }

    @Test fun oldMd5PasswordAndLostPackets() {
        val out = File.createTempFile("ota", ".bin")
        withFake(3402, "--mode", "lossy", "--password", "pw", "--out", out.path) { EspOta("127.0.0.1", 3402, "pw").upload(image) }
        assertArrayEquals(image, out.readBytes())
        withFake(3403, "--mode", "md5", "--password", "pw") {
            assertEquals("Wrong OTA password", failure(3403, "nope"))
            assertTrue("wants its OTA password" in failure(3403))
            EspOta("127.0.0.1", 3403, "pw").upload(image)          // failed logins must not wedge the board
        }
    }

    @Test fun failuresSaySomethingUseful() {
        withFake(3404, "--mode", "reject") { assertTrue("different ESP32 type" in failure(3404)) }
        withFake(3405, "--mode", "drop") { assertTrue("keeps its current firmware" in failure(3405)) }
        assertTrue("isn't listening" in failure(3406))
    }

    @Test fun silentBoardAndCancel() {
        withFake(3407, "--mode", "silent") {
            assertTrue("never connected back" in failure(3407))
            val ota = EspOta("127.0.0.1", 3407)
            thread { Thread.sleep(500); ota.cancel() }
            val t0 = System.currentTimeMillis()
            assertTrue("Cancelled" in assertThrows(OtaException::class.java) { ota.upload(image) }.message!!)
            assertTrue(System.currentTimeMillis() - t0 < 3000)
        }
    }

    @Test fun pbkdf2MatchesTheJdk() {
        val spec = javax.crypto.spec.PBEKeySpec("secret".toCharArray(), "salt:1".toByteArray(), 10_000, 256)
        assertArrayEquals(javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded,
            EspOta.pbkdf2("secret".toByteArray(), "salt:1".toByteArray(), 10_000))
    }

    // ------------------------------------------------------------------ discovery

    /** Bytes sent by Espressif's real mDNS responder (ESP32 core 4.0.0) to a one-shot query. */
    private val espReply = ("123484000000000100000003085f61726475696e6f045f746370056c6f63616c00000c0001000011" +
        "94000e0b62656e63682d6573703332c00cc02b0021000100000078001400000000" + "0ca00b62656e63682d6573703332c01ac02b" +
        "001000010000119400370f617574685f75706c6f61643d7965730d7373685f75706c6f61643d6e6f0c7463705f636865636b3d6e6f0b" +
        "626f6172643d6573703332c04b00010001000000780004" + "0a4d0002").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun parsesRealEspMdnsReply() {
        assertEquals(listOf(OtaBoard("bench-esp32", "10.77.0.2", 3232, "esp32", true)), ArduinoMdns.parse(espReply, espReply.size, "1.2.3.4"))
    }

    @Test fun badMdnsPacketsAreIgnoredNotFatal() {
        for (n in 0 until espReply.size) ArduinoMdns.parse(espReply, n, "1.2.3.4")
        val r = Random(3)
        repeat(20_000) {
            val b = espReply.copyOf(); repeat(1 + r.nextInt(6)) { b[r.nextInt(b.size)] = r.nextInt().toByte() }
            ArduinoMdns.parse(b, b.size, "1.2.3.4")
        }
        assertEquals(emptyList<OtaBoard>(), ArduinoMdns.parse(ByteArray(12) + byteArrayOf(0xC0.toByte(), 12), 14, "x"))
    }

    // ------------------------------------------------------------------ Bluetooth console

    private fun ch(id: String, notify: Boolean = false, write: Boolean = false) = GattChar(UUID.fromString(id), notify, false, write, false)

    @Test fun picksTheSerialCharacteristics() {
        val battery = GattService(UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb"), listOf(ch("00002a19-0000-1000-8000-00805f9b34fb", notify = true, write = true)))
        val rx = ch("6e400002-b5a3-f393-e0a9-e50e24dcca9e", write = true); val tx = ch("6e400003-b5a3-f393-e0a9-e50e24dcca9e", notify = true)
        val custom = GattService(UUID.fromString("4fafc201-1fb5-459e-8fcc-c5c9c331914b"), listOf(ch("beb5483e-36e1-4688-b7f5-ea07361b26a8", notify = true, write = true)))
        val hm10 = GattService(UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"), listOf(ch("0000ffe1-0000-1000-8000-00805f9b34fb", notify = true, write = true)))
        val p = BleSerial.pick(listOf(battery, custom, GattService(BleSerial.NUS_SERVICE, listOf(rx, tx))))!!
        assertEquals(tx, p.fromBoard); assertEquals(rx, p.toBoard)
        assertEquals(custom.uuid, BleSerial.pick(listOf(battery, custom))!!.service)     // one characteristic both ways
        assertEquals(hm10.uuid, BleSerial.pick(listOf(battery, hm10))!!.service)
        assertNull(BleSerial.pick(listOf(battery)))
    }

    @Test fun chunksAndSplitUtf8() {
        val data = ByteArray(45) { it.toByte() }
        assertEquals(listOf(20, 20, 5), BleSerial.chunks(data, 23).map { it.size })
        assertArrayEquals(data, BleSerial.chunks(data, 23).reduce { a, b -> a + b })
        assertEquals(emptyList<ByteArray>(), BleSerial.chunks(ByteArray(0), 247))
        val text = "21.5 °C ✓ 😀 ok"
        for (size in 1..5) { val u = Utf8Stream(); assertEquals(text, text.toByteArray().toList().chunked(size).joinToString("") { u.feed(it.toByteArray()) }) }
        assertEquals("a\uFFFDb", Utf8Stream().feed(byteArrayOf('a'.code.toByte(), 0xFF.toByte(), 'b'.code.toByte())))
    }
}
