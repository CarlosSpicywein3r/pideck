package com.pideck

import com.pideck.vnc.JpegDecoder
import com.pideck.vnc.Keysyms
import com.pideck.vnc.RfbClient
import com.pideck.vnc.VncException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.net.Socket
import kotlin.math.abs

/**
 * Against real VNC servers (skipped if not running):
 *  - wayvnc on a headless labwc desktop (what Raspberry Pi OS uses): 127.0.0.1:5900, TLS + PAM login
 *    with -PvncUser/-PvncPassword, cert fingerprint in -PvncCertSha256, compositor screenshot
 *    (grim, PPM) in -PvncScreenshot
 *  - TigerVNC with a classic VNC password: 127.0.0.1:5905, -PvncTigerPassword
 */
// Name order: the screenshot comparison must run before the keyboard test types into the terminal.
@org.junit.FixMethodOrder(org.junit.runners.MethodSorters.NAME_ASCENDING)
class VncClientTest {
    private fun prop(k: String) = System.getProperty(k).orEmpty()
    private val user = prop("vnc.user"); private val pass = prop("vnc.password")
    private val tigerPass = prop("vnc.tiger.password")

    private fun up(port: Int) = runCatching { Socket("127.0.0.1", port).close() }.isSuccess

    // The JVM's ImageIO (via reflection: Android's test compile classpath hides javax.imageio/java.awt).
    private val jpeg = JpegDecoder { data, w, h ->
        val img = Class.forName("javax.imageio.ImageIO").getMethod("read", java.io.InputStream::class.java)
            .invoke(null, ByteArrayInputStream(data)) ?: return@JpegDecoder null
        val cls = img.javaClass
        if (cls.getMethod("getWidth").invoke(img) != w || cls.getMethod("getHeight").invoke(img) != h) return@JpegDecoder null
        cls.getMethod("getRGB", Int::class.java, Int::class.java, Int::class.java, Int::class.java,
            IntArray::class.java, Int::class.java, Int::class.java).invoke(img, 0, 0, w, h, null, 0, w) as IntArray
    }

    private fun connect(port: Int, encodings: List<Int>, password: String, username: String = "",
                        certCheck: (String) -> Boolean = { true }) =
        RfbClient(jpeg).apply {
            this.encodings = encodings
            connect("127.0.0.1", port, username, password, certCheck)
        }

    /** Reads updates until the whole screen has been painted once; returns the pixels. */
    private fun fullFrame(c: RfbClient): IntArray {
        val covered = BooleanArray(c.fb.width * c.fb.height)
        var remaining = covered.size
        val deadline = System.currentTimeMillis() + 20_000
        while (remaining > 0) {
            check(System.currentTimeMillis() < deadline) { "no full frame ($remaining px never painted)" }
            c.readOneUpdate()
            // An update may carry only pseudo-rects (cursor, screen size): always ask again if not done.
            val d = c.fb.takeDirty()
            d?.let { d ->
                for (y in d[1] until d[1] + d[3]) for (x in d[0] until d[0] + d[2]) {
                    val i = y * c.fb.width + x
                    if (!covered[i]) { covered[i] = true; remaining-- }
                }
            }
            // Servers (neatvnc) answer a full request with just the screen layout first; asking for a
            // full frame again would loop forever, so follow pseudo-only updates with an incremental one.
            if (remaining > 0) c.requestUpdate(incremental = d == null)
        }
        return c.fb.snapshot()
    }

    private fun distinctColours(px: IntArray) = px.toHashSet().size

    // ------------------------------------------------------------------ wayvnc (Pi OS style)

    @Test fun wayvncTlsLoginAndCertificatePinning() {
        assumeTrue(up(5900) && user.isNotBlank())
        var seen = ""
        val c = connect(5900, listOf(RfbClient.ENC_RAW), pass, user) { fp -> seen = fp; true }
        println("wayvnc: '${c.desktopName}' ${c.fb.width}x${c.fb.height} via ${c.securityUsed}, cert $seen")
        assertEquals("TLS + username/password", c.securityUsed)
        val expected = prop("vnc.cert.sha256")
        if (expected.isNotBlank()) assertEquals(expected.uppercase(), seen)
        c.close()

        // A changed certificate must be refused, with a clear message
        val e = runCatching { connect(5900, listOf(RfbClient.ENC_RAW), pass, user) { false } }.exceptionOrNull()
        assertTrue("$e", e is VncException && "CERTIFICATE CHANGED" in e.message!!)

        // Wrong password
        val e2 = runCatching { connect(5900, listOf(RfbClient.ENC_RAW), "wrong-password", user) }.exceptionOrNull()
        println("wrong password -> ${e2?.message}")
        assertTrue("$e2", e2 is VncException && "Login failed" in e2.message!!)
    }

    @Test fun wayvncEncodingsAgreeAndMatchCompositorScreenshot() {
        assumeTrue(up(5900) && user.isNotBlank())
        val frames = mapOf(
            "Raw" to listOf(RfbClient.ENC_RAW),
            "ZRLE" to listOf(RfbClient.ENC_ZRLE, RfbClient.ENC_RAW),
            "Tight" to listOf(RfbClient.ENC_TIGHT, RfbClient.ENC_RAW),
        ).mapValues { (_, enc) -> connect(5900, enc, pass, user).let { c -> fullFrame(c).also { c.close() } } }
        val raw = frames.getValue("Raw")
        println("wayvnc raw frame: ${distinctColours(raw)} distinct colours")
        assertTrue("screen should have content", distinctColours(raw) > 4)
        frames.forEach { (name, px) -> assertTrue("$name differs from Raw", px.contentEquals(raw)) }

        // Compare with the compositor's own screenshot (grim -t ppm): catches colour-channel mix-ups.
        val shot = prop("vnc.screenshot").takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() } ?: return
        val ppm = readPpm(shot)
        assertEquals(raw.size, ppm.size)
        val mismatches = raw.indices.count { raw[it] != ppm[it] }
        println("pixels differing from compositor screenshot: $mismatches of ${raw.size}")
        assertTrue("VNC image doesn't match the screenshot ($mismatches px differ)", mismatches < raw.size / 1000)
    }

    @Test fun wayvncJpegIsCloseToLossless() {
        assumeTrue(up(5900) && user.isNotBlank())
        val lossless = connect(5900, listOf(RfbClient.ENC_RAW), pass, user).let { fullFrame(it).also { _ -> it.close() } }
        val c = connect(5900, listOf(RfbClient.ENC_TIGHT, RfbClient.jpegQuality(6), RfbClient.ENC_RAW), pass, user)
        val lossy = fullFrame(c); c.close()
        var sum = 0L
        for (i in lossy.indices) for (s in intArrayOf(16, 8, 0)) sum += abs(((lossy[i] shr s) and 0xFF) - ((lossless[i] shr s) and 0xFF))
        val mean = sum.toDouble() / (lossy.size * 3)
        println("Tight+JPEG mean abs error per channel: %.2f".format(mean))
        assertTrue(mean < 6.0)
    }

    @Test fun wayvncKeyboardAndMouseReachTheDesktop() {
        assumeTrue(up(5900) && user.isNotBlank())
        val marker = File("/tmp/pideck_vnc_keys_wayvnc"); marker.delete()
        val c = connect(5900, RfbClient.DEFAULT_ENCODINGS, pass, user)
        fullFrame(c)
        typeCommand(c, c.fb.width / 3, c.fb.height / 3, "echo PIDECK > ${marker.path}")
        c.close()
        waitFor { marker.exists() }
        assertEquals("PIDECK", marker.readText().trim())
    }

    // ------------------------------------------------------------------ TigerVNC (classic VNC password)

    @Test fun tigerVncPasswordAndEncodingsAgree() {
        assumeTrue(up(5905) && tigerPass.isNotBlank())
        val frames = mapOf(
            "Raw" to listOf(RfbClient.ENC_RAW),
            "ZRLE" to listOf(RfbClient.ENC_ZRLE, RfbClient.ENC_RAW),
            "Tight" to listOf(RfbClient.ENC_TIGHT, RfbClient.ENC_RAW),
            "CopyRect+Tight" to listOf(RfbClient.ENC_COPYRECT, RfbClient.ENC_TIGHT, RfbClient.ENC_RAW),
        ).mapValues { (_, enc) -> connect(5905, enc, tigerPass).let { c ->
            assertEquals("VNC password", c.securityUsed); fullFrame(c).also { c.close() } } }
        val raw = frames.getValue("Raw")
        println("TigerVNC raw frame: ${distinctColours(raw)} distinct colours")
        // A bare xterm without a window manager is black-on-white over a black root: 2 colours is right,
        // but both must be substantial (i.e. the window and its text really arrived).
        val counts = raw.groupBy { it }.mapValues { it.value.size }
        assertTrue("$counts", counts.size >= 2 && counts.values.sorted().dropLast(1).sum() > 10_000)
        frames.forEach { (name, px) -> assertTrue("$name differs from Raw", px.contentEquals(raw)) }

        val e = runCatching { connect(5905, listOf(RfbClient.ENC_RAW), "nope") }.exceptionOrNull()
        assertTrue("$e", e is VncException && "Login failed" in e.message!!)
    }

    @Test fun tigerVncKeyboardAndMouseReachTheDesktop() {
        assumeTrue(up(5905) && tigerPass.isNotBlank())
        val marker = File("/tmp/pideck_vnc_keys_tiger"); marker.delete()
        val c = connect(5905, RfbClient.DEFAULT_ENCODINGS, tigerPass)
        fullFrame(c)
        typeCommand(c, 200, 200, "echo PIDECK > ${marker.path}")
        c.close()
        waitFor { marker.exists() }
        assertEquals("PIDECK", marker.readText().trim())
    }

    // ------------------------------------------------------------------ helpers

    private fun typeCommand(c: RfbClient, x: Int, y: Int, cmd: String) {
        c.pointer(x, y, 0); c.pointer(x, y, 1); c.pointer(x, y, 0)     // click to focus the terminal
        Thread.sleep(300)
        c.typeText(cmd)
        c.tap(Keysyms.RETURN)
        Thread.sleep(500)
    }

    private fun waitFor(cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5000
        while (!cond() && System.currentTimeMillis() < deadline) Thread.sleep(100)
    }

    private fun readPpm(f: File): IntArray {
        val b = f.readBytes()
        var pos = 0
        fun token(): String {
            while (b[pos].toInt().toChar().isWhitespace()) pos++
            val s = pos; while (!b[pos].toInt().toChar().isWhitespace()) pos++
            return String(b, s, pos - s)
        }
        check(token() == "P6"); val w = token().toInt(); val h = token().toInt(); token(); pos++
        return IntArray(w * h) { i ->
            val o = pos + i * 3
            (0xFF shl 24) or ((b[o].toInt() and 0xFF) shl 16) or ((b[o + 1].toInt() and 0xFF) shl 8) or (b[o + 2].toInt() and 0xFF)
        }
    }
}
