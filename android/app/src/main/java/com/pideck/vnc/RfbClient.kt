package com.pideck.vnc

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.zip.Inflater
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

class VncException(message: String) : Exception(message)

/** Decodes a JPEG (Tight encoding) to ARGB pixels; Android uses BitmapFactory, tests use ImageIO. */
fun interface JpegDecoder { fun decode(data: ByteArray, w: Int, h: Int): IntArray? }

/**
 * Pure-Kotlin RFB (VNC) client: protocol 3.3/3.7/3.8; security None, VNC password and VeNCrypt
 * (TLS + username/password, what wayvnc on Raspberry Pi OS uses); encodings Raw, CopyRect, ZRLE and
 * Tight (incl. JPEG), plus desktop-resize and cursor pseudo-encodings.
 */
class RfbClient(private val jpeg: JpegDecoder?, private val listener: Listener = object : Listener {}) {
    interface Listener {
        fun onResize(width: Int, height: Int) {}
        /** Cursor image as ARGB (transparent where masked), with its hotspot. */
        fun onCursor(argb: IntArray, width: Int, height: Int, hotX: Int, hotY: Int) {}
        fun onBell() {}
        fun onClipboard(text: String) {}
    }

    companion object {
        const val ENC_RAW = 0; const val ENC_COPYRECT = 1; const val ENC_TIGHT = 7; const val ENC_ZRLE = 16
        const val ENC_DESKTOP_SIZE = -223; const val ENC_LAST_RECT = -224; const val ENC_CURSOR = -239
        const val ENC_EXT_DESKTOP_SIZE = -308
        fun jpegQuality(q: Int) = -32 + q.coerceIn(0, 9)
        fun compressLevel(l: Int) = -256 + l.coerceIn(0, 9)

        /** Good over Wi-Fi on an old tablet: Tight with JPEG for photos/gradients, lossless for the rest. */
        val DEFAULT_ENCODINGS = listOf(ENC_TIGHT, ENC_ZRLE, ENC_COPYRECT, ENC_RAW, ENC_DESKTOP_SIZE,
            ENC_EXT_DESKTOP_SIZE, ENC_CURSOR, ENC_LAST_RECT, jpegQuality(6), compressLevel(6))

        private const val SEC_NONE = 1; private const val SEC_VNC = 2; private const val SEC_VENCRYPT = 19
        private const val VENC_X509_NONE = 260; private const val VENC_X509_VNC = 261; private const val VENC_X509_PLAIN = 262

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(":") { "%02X".format(it) }
    }

    var desktopName = ""; private set
    var securityUsed = ""; private set
    lateinit var fb: Framebuffer; private set
    var encodings: List<Int> = DEFAULT_ENCODINGS

    private var socket: Socket? = null
    private lateinit var input: DataInputStream
    private lateinit var output: DataOutputStream
    @Volatile private var closed = false

    // ------------------------------------------------------------------ connect

    /**
     * Connects and logs in. [certCheck] gets the server certificate's SHA-256 fingerprint (VeNCrypt)
     * and returns true to trust it. Username is used for VeNCrypt; password for both methods.
     */
    fun connect(host: String, port: Int, username: String, password: String,
                certCheck: (String) -> Boolean, timeoutMs: Int = 8000) {
        val s = Socket()
        s.connect(InetSocketAddress(host, port), timeoutMs)
        s.soTimeout = timeoutMs
        s.tcpNoDelay = true
        socket = s
        setStreams(s)

        val ver = String(readN(12), Charsets.US_ASCII)
        if (!ver.startsWith("RFB ")) throw VncException("Not a VNC server")
        val minor = ver.substring(8, 11).toIntOrNull() ?: 3
        val use = when { minor >= 8 -> 8; minor == 7 -> 7; else -> 3 }
        output.write("RFB 003.00$use\n".toByteArray()); output.flush()

        val type: Int
        if (use == 3) {
            type = input.readInt()
            if (type == 0) throw VncException("Server refused: ${readReason()}")
        } else {
            val n = input.readUnsignedByte()
            if (n == 0) throw VncException("Server refused: ${readReason()}")
            val types = (0 until n).map { input.readUnsignedByte() }
            type = when {
                SEC_VENCRYPT in types && username.isNotBlank() -> SEC_VENCRYPT
                SEC_VNC in types -> SEC_VNC
                SEC_NONE in types -> SEC_NONE
                SEC_VENCRYPT in types -> SEC_VENCRYPT
                else -> throw VncException("Server only offers login methods PiDeck doesn't support yet: $types")
            }
            output.writeByte(type); output.flush()
        }

        when (type) {
            SEC_NONE -> securityUsed = "none"
            SEC_VNC -> { vncAuth(password); securityUsed = "VNC password" }
            SEC_VENCRYPT -> veNCrypt(host, port, username, password, certCheck)
            else -> throw VncException("Unsupported security type $type")
        }
        if (use >= 8 || type != SEC_NONE) {
            if (input.readInt() != 0) {
                val reason = if (use >= 8) readReason() else ""
                throw VncException("Login failed${if (reason.isNotBlank()) ": $reason" else " - check username/password"}")
            }
        }

        output.writeByte(1); output.flush()          // ClientInit: shared session
        val w = input.readUnsignedShort(); val h = input.readUnsignedShort()
        readN(16)                                    // server pixel format: we set our own
        desktopName = String(readN(input.readInt()), Charsets.UTF_8)
        fb = Framebuffer(w, h)
        s.soTimeout = 0                              // updates can be quiet for a long time

        sendPixelFormat()
        sendEncodings()
        requestUpdate(false)
    }

    private fun setStreams(s: Socket) {
        input = DataInputStream(BufferedInputStream(s.getInputStream(), 1 shl 16))
        output = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 1 shl 14))
    }

    private fun readN(n: Int): ByteArray = ByteArray(n).also { input.readFully(it) }
    private fun readReason(): String = String(readN(input.readInt().coerceIn(0, 4096)), Charsets.UTF_8)

    private fun vncAuth(password: String) {
        output.write(VncAuth.response(password, readN(16))); output.flush()
    }

    private fun veNCrypt(host: String, port: Int, user: String, pass: String, certCheck: (String) -> Boolean) {
        val major = input.readUnsignedByte(); val minor = input.readUnsignedByte()
        if (major == 0 && minor < 2) throw VncException("VeNCrypt $major.$minor is too old")
        output.writeByte(0); output.writeByte(2); output.flush()
        if (input.readUnsignedByte() != 0) throw VncException("Server rejected VeNCrypt 0.2")
        val subs = (0 until input.readUnsignedByte()).map { input.readInt() }
        val sub = listOf(VENC_X509_PLAIN, VENC_X509_VNC, VENC_X509_NONE).firstOrNull { it in subs }
            ?: throw VncException("No supported TLS login method (server offers $subs)")
        output.writeInt(sub); output.flush()
        if (input.readUnsignedByte() != 1) throw VncException("Server rejected login method $sub")

        // TLS with the server's (usually self-signed) certificate checked by fingerprint, like SSH.
        var rejectedFp: String? = null
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                throw java.security.cert.CertificateException("PiDeck is the client here")
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {
                val fp = sha256(chain[0].encoded)
                if (!certCheck(fp)) { rejectedFp = fp; throw java.security.cert.CertificateException("untrusted $fp") }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        val tls = ctx.socketFactory.createSocket(socket, host, port, true) as SSLSocket
        try { tls.startHandshake() } catch (e: Exception) {
            rejectedFp?.let { throw VncException("CERTIFICATE CHANGED for $host:$port (now $it). If you reinstalled the Pi, forget saved keys in Settings.") }
            throw VncException("TLS failed: ${e.message}")
        }
        socket = tls
        setStreams(tls)
        when (sub) {
            VENC_X509_PLAIN -> {
                val u = user.toByteArray(Charsets.UTF_8); val p = pass.toByteArray(Charsets.UTF_8)
                output.writeInt(u.size); output.writeInt(p.size); output.write(u); output.write(p); output.flush()
                securityUsed = "TLS + username/password"
            }
            VENC_X509_VNC -> { vncAuth(pass); securityUsed = "TLS + VNC password" }
            else -> securityUsed = "TLS"
        }
    }

    // ------------------------------------------------------------------ client -> server

    private fun sendPixelFormat() = synchronized(output) {
        output.writeByte(0); output.write(ByteArray(3))
        // 32 bpp, depth 24, little-endian, true colour, 8 bits each, R<<16 G<<8 B: matches ARGB ints.
        output.write(byteArrayOf(32, 24, 0, 1)); output.writeShort(255); output.writeShort(255); output.writeShort(255)
        output.write(byteArrayOf(16, 8, 0, 0, 0, 0)); output.flush()
    }

    /** Changes encodings mid-session (e.g. a quality toggle); takes effect from the next update. */
    fun updateEncodings(list: List<Int>) { encodings = list; sendEncodings() }

    private fun sendEncodings() = synchronized(output) {
        output.writeByte(2); output.writeByte(0); output.writeShort(encodings.size)
        encodings.forEach(output::writeInt); output.flush()
    }

    fun requestUpdate(incremental: Boolean) = synchronized(output) {
        output.writeByte(3); output.writeByte(if (incremental) 1 else 0)
        output.writeShort(0); output.writeShort(0); output.writeShort(fb.width); output.writeShort(fb.height); output.flush()
    }

    /** [buttons]: bit 0 left, 1 middle, 2 right, 3 wheel up, 4 wheel down. */
    fun pointer(x: Int, y: Int, buttons: Int) = synchronized(output) {
        output.writeByte(5); output.writeByte(buttons)
        output.writeShort(x.coerceIn(0, fb.width - 1)); output.writeShort(y.coerceIn(0, fb.height - 1)); output.flush()
    }

    fun key(keysym: Int, down: Boolean) = synchronized(output) {
        output.writeByte(4); output.writeByte(if (down) 1 else 0); output.writeShort(0); output.writeInt(keysym); output.flush()
    }

    /** Types text as key presses, holding [modifiers] (keysyms) and adding Shift where a US layout needs it. */
    fun typeText(text: String, modifiers: List<Int> = emptyList()) {
        modifiers.forEach { key(it, true) }
        for (ch in text) {
            val sym = Keysyms.forChar(ch)
            val shift = Keysyms.needsShift(ch) && Keysyms.SHIFT_L !in modifiers
            if (shift) key(Keysyms.SHIFT_L, true)
            key(sym, true); key(sym, false)
            if (shift) key(Keysyms.SHIFT_L, false)
        }
        modifiers.asReversed().forEach { key(it, false) }
    }

    /** Taps one key (keysym) with [modifiers] held. */
    fun tap(keysym: Int, modifiers: List<Int> = emptyList()) {
        modifiers.forEach { key(it, true) }
        key(keysym, true); key(keysym, false)
        modifiers.asReversed().forEach { key(it, false) }
    }

    // While paused (screen hidden) no new updates are requested, so the server stops sending.
    private val pausedFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    private val owedRequest = java.util.concurrent.atomic.AtomicBoolean(false)
    fun setPaused(paused: Boolean) {
        pausedFlag.set(paused)
        if (!paused && owedRequest.getAndSet(false)) runCatching { requestUpdate(true) }
    }

    fun clipboard(text: String) = synchronized(output) {
        val b = text.toByteArray(Charsets.ISO_8859_1)
        output.writeByte(6); output.write(ByteArray(3)); output.writeInt(b.size); output.write(b); output.flush()
    }

    fun close() {
        closed = true
        runCatching { socket?.close() }
    }

    // ------------------------------------------------------------------ server -> client

    /** Processes server messages until the connection closes. Throws on protocol/network errors. */
    fun runLoop() {
        try {
            while (!closed) {
                when (val t = input.readUnsignedByte()) {
                    0 -> {
                        readUpdate()
                        if (!pausedFlag.get()) requestUpdate(true)
                        else { owedRequest.set(true); if (!pausedFlag.get() && owedRequest.getAndSet(false)) requestUpdate(true) }
                    }
                    1 -> { input.readByte(); input.readUnsignedShort(); readN(input.readUnsignedShort() * 6) }
                    2 -> listener.onBell()
                    3 -> { readN(3); listener.onClipboard(String(readN(input.readInt().coerceIn(0, 1 shl 20)), Charsets.ISO_8859_1)) }
                    else -> throw VncException("Unknown server message $t")
                }
            }
        } catch (e: EOFException) {
            if (!closed) throw VncException("Server closed the connection")
        } catch (e: java.net.SocketException) {
            if (!closed) throw VncException("Connection lost: ${e.message}")
        }
    }

    /** Reads exactly one FramebufferUpdate (exposed for tests). */
    fun readOneUpdate() {
        val t = input.readUnsignedByte()
        if (t != 0) throw VncException("Expected an update, got message $t")
        readUpdate()
    }

    private fun readUpdate() {
        input.readByte()
        val n = input.readUnsignedShort()
        var i = 0
        while (n == 0xFFFF || i < n) {
            val x = input.readUnsignedShort(); val y = input.readUnsignedShort()
            val w = input.readUnsignedShort(); val h = input.readUnsignedShort()
            val enc = input.readInt()
            if (enc == ENC_LAST_RECT) break
            rect(x, y, w, h, enc)
            i++
        }
    }

    private fun rect(x: Int, y: Int, w: Int, h: Int, enc: Int) {
        when (enc) {
            ENC_RAW -> {
                val px = IntArray(w * h)
                val b = readN(w * h * 4)
                for (i in px.indices) px[i] = argb(b[i * 4 + 2], b[i * 4 + 1], b[i * 4])
                fb.put(x, y, w, h, px)
            }
            ENC_COPYRECT -> fb.copyRect(input.readUnsignedShort(), input.readUnsignedShort(), x, y, w, h)
            ENC_ZRLE -> zrle(x, y, w, h)
            ENC_TIGHT -> tight(x, y, w, h)
            ENC_DESKTOP_SIZE -> { fb.resize(w, h); listener.onResize(w, h) }
            ENC_EXT_DESKTOP_SIZE -> {
                val screens = input.readUnsignedByte(); readN(3); readN(screens * 16)
                if (y == 0 && w > 0 && h > 0) { fb.resize(w, h); listener.onResize(w, h) }   // y = status, 0 = ok
            }
            ENC_CURSOR -> {
                val px = readN(w * h * 4); val maskRow = (w + 7) / 8; val mask = readN(maskRow * h)
                val out = IntArray(w * h) { i ->
                    val visible = (mask[(i / w) * maskRow + (i % w) / 8].toInt() shr (7 - (i % w) % 8)) and 1
                    if (visible == 1) argb(px[i * 4 + 2], px[i * 4 + 1], px[i * 4]) else 0
                }
                listener.onCursor(out, w, h, x, y)
            }
            else -> throw VncException("Server sent unsupported encoding $enc")
        }
    }

    private fun argb(r: Byte, g: Byte, b: Byte) =
        (0xFF shl 24) or ((r.toInt() and 0xFF) shl 16) or ((g.toInt() and 0xFF) shl 8) or (b.toInt() and 0xFF)

    // ------------------------------------------------------------------ ZRLE

    private val zrleInflater = Inflater()

    private fun inflateExact(inf: Inflater, size: Int): ByteArray {
        val out = ByteArray(size)
        var off = 0
        while (off < size) {
            val n = inf.inflate(out, off, size - off)
            if (n == 0 && (inf.needsInput() || inf.needsDictionary())) throw VncException("Compressed data ended early")
            off += n
        }
        return out
    }

    private fun zrle(x: Int, y: Int, w: Int, h: Int) {
        zrleInflater.setInput(readN(input.readInt()))
        // A tiny pull-reader over the persistent zlib stream.
        var buf = ByteArray(0); var pos = 0
        fun byte(): Int {
            if (pos >= buf.size) { buf = ByteArray(4096).let { b ->
                val n = zrleInflater.inflate(b)
                if (n == 0) throw VncException("ZRLE data ended early"); b.copyOf(n) }; pos = 0 }
            return buf[pos++].toInt() and 0xFF
        }
        fun cpixel(): Int { val b = byte(); val g = byte(); val r = byte(); return (0xFF shl 24) or (r shl 16) or (g shl 8) or b }

        var ty = y
        while (ty < y + h) {
            val th = minOf(64, y + h - ty)
            var tx = x
            while (tx < x + w) {
                val tw = minOf(64, x + w - tx)
                val tile = IntArray(tw * th)
                val sub = byte()
                when {
                    sub == 0 -> for (i in tile.indices) tile[i] = cpixel()
                    sub == 1 -> tile.fill(cpixel())
                    sub in 2..16 -> {
                        val pal = IntArray(sub) { cpixel() }
                        val bits = if (sub == 2) 1 else if (sub <= 4) 2 else 4
                        for (row in 0 until th) {
                            var cur = 0; var left = 0
                            for (col in 0 until tw) {
                                if (left == 0) { cur = byte(); left = 8 }
                                left -= bits
                                tile[row * tw + col] = pal[(cur shr left) and ((1 shl bits) - 1)]
                            }
                        }
                    }
                    sub == 128 || sub >= 130 -> {
                        val pal = if (sub >= 130) IntArray(sub - 128) { cpixel() } else null
                        var i = 0
                        while (i < tile.size) {
                            val color: Int; var run = 1
                            if (pal == null) {
                                color = cpixel()
                                run = 1; var b: Int; do { b = byte(); run += b } while (b == 255)
                            } else {
                                val idx = byte()
                                color = pal[idx and 0x7F]
                                if (idx and 0x80 != 0) { run = 1; var b: Int; do { b = byte(); run += b } while (b == 255) }
                            }
                            if (i + run > tile.size) throw VncException("ZRLE run overflows tile")
                            tile.fill(color, i, i + run); i += run
                        }
                    }
                    else -> throw VncException("Bad ZRLE subencoding $sub")
                }
                fb.put(tx, ty, tw, th, tile)
                tx += 64
            }
            ty += 64
        }
    }

    // ------------------------------------------------------------------ Tight

    private val tightInflaters = Array(4) { Inflater() }

    private fun compactLen(): Int {
        var b = input.readUnsignedByte(); var len = b and 0x7F
        if (b and 0x80 != 0) { b = input.readUnsignedByte(); len = len or ((b and 0x7F) shl 7)
            if (b and 0x80 != 0) { b = input.readUnsignedByte(); len = len or (b shl 14) } }
        return len
    }

    private fun tightData(stream: Int, size: Int): ByteArray =
        if (size < 12) readN(size)
        else { tightInflaters[stream].setInput(readN(compactLen())); inflateExact(tightInflaters[stream], size) }

    /** Tight sends colours as 3 bytes in R, G, B order for our 24-bit format. */
    private fun tpixel(b: ByteArray, o: Int) =
        (0xFF shl 24) or ((b[o].toInt() and 0xFF) shl 16) or ((b[o + 1].toInt() and 0xFF) shl 8) or (b[o + 2].toInt() and 0xFF)

    private fun tight(x: Int, y: Int, w: Int, h: Int) {
        val ctrl = input.readUnsignedByte()
        for (i in 0..3) if (ctrl and (1 shl i) != 0) { tightInflaters[i].end(); tightInflaters[i] = Inflater() }
        val comp = ctrl shr 4
        when {
            comp == 8 -> fb.fill(x, y, w, h, tpixel(readN(3), 0))
            comp == 9 -> {
                val data = readN(compactLen())
                val px = jpeg?.decode(data, w, h) ?: throw VncException("Can't decode JPEG")
                fb.put(x, y, w, h, px)
            }
            comp > 9 -> throw VncException("Bad Tight compression $comp")
            else -> {
                val stream = comp and 3
                val filter = if (comp and 4 != 0) input.readUnsignedByte() else 0
                val px = IntArray(w * h)
                when (filter) {
                    0 -> { val d = tightData(stream, w * h * 3); for (i in px.indices) px[i] = tpixel(d, i * 3) }
                    1 -> {
                        val n = input.readUnsignedByte() + 1
                        val pd = readN(n * 3); val pal = IntArray(n) { tpixel(pd, it * 3) }
                        if (n == 2) {
                            val rowBytes = (w + 7) / 8
                            val d = tightData(stream, rowBytes * h)
                            for (r in 0 until h) for (c in 0 until w)
                                px[r * w + c] = pal[(d[r * rowBytes + c / 8].toInt() shr (7 - c % 8)) and 1]
                        } else {
                            val d = tightData(stream, w * h)
                            for (i in px.indices) px[i] = pal[(d[i].toInt() and 0xFF).coerceAtMost(n - 1)]
                        }
                    }
                    2 -> {
                        val d = tightData(stream, w * h * 3)
                        val cur = IntArray(w * 3); val prev = IntArray(w * 3)
                        for (r in 0 until h) {
                            for (c in 0 until w) for (k in 0..2) {
                                val left = if (c > 0) cur[(c - 1) * 3 + k] else 0
                                val up = prev[c * 3 + k]
                                val upLeft = if (c > 0) prev[(c - 1) * 3 + k] else 0
                                val pred = (left + up - upLeft).coerceIn(0, 255)
                                cur[c * 3 + k] = (pred + (d[(r * w + c) * 3 + k].toInt() and 0xFF)) and 0xFF
                            }
                            for (c in 0 until w) px[r * w + c] = (0xFF shl 24) or (cur[c * 3] shl 16) or (cur[c * 3 + 1] shl 8) or cur[c * 3 + 2]
                            System.arraycopy(cur, 0, prev, 0, cur.size)
                        }
                    }
                    else -> throw VncException("Bad Tight filter $filter")
                }
                fb.put(x, y, w, h, px)
            }
        }
    }
}
