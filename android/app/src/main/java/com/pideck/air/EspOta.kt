package com.pideck.air

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PortUnreachableException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

class OtaException(message: String) : Exception(message)

/**
 * Updates a board over Wi-Fi with the ArduinoOTA protocol (what the Arduino IDE's network ports
 * use). We invite the board over UDP, prove we know the password, and the board then connects
 * back to us over TCP to fetch the firmware. Handles all three password schemes:
 * PBKDF2 (ESP32 core 3.3.1+), PBKDF2 with a stored MD5 hash, and plain MD5 (older cores).
 */
class EspOta(private val host: String, private val port: Int = 3232, private val password: String = "",
             private val log: (String) -> Unit = {}) {
    @Volatile private var cancelled = false
    @Volatile private var udp: DatagramSocket? = null
    @Volatile private var server: ServerSocket? = null
    @Volatile private var tcp: Socket? = null

    /** Stops an upload from another thread. The board keeps its current firmware. */
    fun cancel() { cancelled = true; closeAll() }

    private fun closeAll() { runCatching { udp?.close() }; runCatching { server?.close() }; runCatching { tcp?.close() } }

    /** Sends [image] (an app .bin) and returns once the board has checked and accepted it. Blocking. */
    fun upload(image: ByteArray, onProgress: (sent: Int, total: Int) -> Unit = { _, _ -> }) {
        try {
            val address = try { InetAddress.getByName(host) } catch (e: UnknownHostException) { throw OtaException("Can't find \"$host\" on the network") }
            val srv = ServerSocket(0, 1).also { server = it }
            udp = DatagramSocket().also { it.connect(InetSocketAddress(address, port)) }
            checkCancel()
            handshake("0 ${srv.localPort} ${image.size} ${hex("MD5", image)}\n")
            log("Accepted. Waiting for the board to connect back…")
            val s = accept(srv, address)
            tcp = s
            checkCancel()
            transfer(s, image, onProgress)
        } catch (e: IOException) {
            checkCancel()
            throw OtaException("Network error: ${e.message}")
        } finally { closeAll() }
    }

    private fun checkCancel() { if (cancelled) throw OtaException("Cancelled. The board keeps its current firmware.") }

    // ------------------------------------------------------------------ invitation and password

    private fun send(text: String) { val b = text.toByteArray(); udp!!.send(DatagramPacket(b, b.size)) }

    private fun receive(timeoutMs: Int): String? {
        val p = DatagramPacket(ByteArray(512), 512)
        udp!!.soTimeout = timeoutMs
        return try { udp!!.receive(p); String(p.data, 0, p.length).trim() }
        catch (e: SocketTimeoutException) { null }
    }

    private fun invite(message: String): String {
        var refused = false
        repeat(5) { attempt ->
            checkCancel()
            log(if (attempt == 0) "Inviting $host…" else "No answer yet, trying again…")
            try { send(message); receive(3000)?.let { return it } }
            catch (e: PortUnreachableException) { refused = true; Thread.sleep(700) }
        }
        throw OtaException(if (refused) "$host is there, but isn't listening for updates on port $port. Its sketch needs ArduinoOTA."
            else "No answer from $host. Is it powered, on the same Wi-Fi, and calling ArduinoOTA.handle() in loop()?")
    }

    private fun handshake(message: String) {
        var md5Password = false
        var lostReplies = 0
        while (true) {
            val reply = invite(message)
            if (reply == "OK") return
            val nonce = reply.removePrefix("AUTH ").trim()
            if (!reply.startsWith("AUTH ") || nonce.length !in setOf(32, 64)) throw OtaException("Unexpected answer from the board: $reply")
            if (password.isEmpty()) {
                send("200 0 0\n")          // otherwise the board keeps waiting and ignores the next invitation
                throw OtaException("This board wants its OTA password (ArduinoOTA.setPassword in its sketch)")
            }
            val oldScheme = nonce.length == 32
            log(if (oldScheme) "Logging in (older MD5 scheme)…" else "Logging in…")
            send(authMessage(password, nonce, newCnonce(oldScheme), md5Password))
            var answer: String?
            do { answer = receive(10_000) } while (answer?.startsWith("AUTH ") == true)   // late duplicate
            when {
                answer == "OK" -> return
                // Lost on the way, or the board got our invitation twice and gave up on the first: start over.
                answer == null -> if (++lostReplies >= 3) throw OtaException("The board stopped answering during login")
                // The board may have been given an MD5 hash with setPasswordHash(): try that once.
                !oldScheme && !md5Password -> md5Password = true
                else -> throw OtaException("Wrong OTA password")
            }
        }
    }

    private fun newCnonce(old: Boolean): String = hex(if (old) "MD5" else "SHA-256", ByteArray(32).also { SecureRandom().nextBytes(it) })

    // ------------------------------------------------------------------ transfer

    private fun accept(srv: ServerSocket, board: InetAddress): Socket {
        val deadline = System.currentTimeMillis() + 15_000
        while (true) {
            srv.soTimeout = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)
            val s = try { srv.accept() } catch (e: SocketTimeoutException) {
                throw OtaException("The board said yes but never connected back. Usually the sketch is too big for its " +
                    "OTA partition, or the Wi-Fi blocks devices from talking to each other (guest networks do).")
            }
            // Firmware often has Wi-Fi passwords in it: only ever hand it to the board we asked.
            if (s.inetAddress == board) return s
            s.close()
        }
    }

    private fun transfer(s: Socket, image: ByteArray, onProgress: (Int, Int) -> Unit) {
        s.sendBufferSize = 16 * 1024        // small, so progress is what the board has really taken
        s.tcpNoDelay = true
        // The board replies with byte counts run together ("146014601460"), then "OK" or an error text.
        val heard = StringBuffer()
        val reader = thread(isDaemon = true, name = "ota-replies") {
            runCatching {
                val buf = ByteArray(256)
                while (true) { val n = s.getInputStream().read(buf); if (n < 0) break; heard.append(String(buf, 0, n, Charsets.US_ASCII)) }
            }
        }
        val watchdog = Progress()
        val guard = thread(isDaemon = true, name = "ota-watchdog") {
            // Socket writes have no timeout of their own: if the board vanishes, close the socket.
            while (!watchdog.finished) { Thread.sleep(250); if (watchdog.stalledFor() > 20_000) { watchdog.timedOut = true; runCatching { s.close() }; break } }
        }
        var writeError: IOException? = null
        try {
            var off = 0
            onProgress(0, image.size)
            while (off < image.size) {
                val n = minOf(1460, image.size - off)
                s.getOutputStream().write(image, off, n)
                off += n
                watchdog.tick()
                onProgress(off, image.size)
            }
        } catch (e: IOException) { writeError = e } finally { watchdog.finished = true }
        guard.join(500)
        checkCancel()
        if (writeError == null) log("Sent. The board is checking it…")
        val deadline = System.currentTimeMillis() + if (writeError == null) 40_000 else 2_000
        while (reader.isAlive && "OK" !in heard && System.currentTimeMillis() < deadline) reader.join(100)
        checkCancel()
        val said = heard.toString()
        if ("OK" in said) return
        val problem = said.trimStart { it.isDigit() }.trim()
        throw OtaException(when {
            "Activate" in problem -> "The board refused the firmware (\"$problem\"). The file is damaged or built for a different ESP32 type."
            problem.isNotEmpty() -> "The board reported: $problem"
            watchdog.timedOut -> "The board stopped taking data. It keeps its current firmware."
            writeError != null -> "Connection lost during the update. The board keeps its current firmware."
            else -> "The board never confirmed the update. Check what it's running before trying again."
        })
    }

    private class Progress {
        @Volatile var finished = false
        @Volatile var timedOut = false
        @Volatile private var last = System.nanoTime()
        fun tick() { last = System.nanoTime() }
        fun stalledFor() = (System.nanoTime() - last) / 1_000_000
    }

    companion object {
        private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
        internal fun hex(algorithm: String, data: ByteArray) = MessageDigest.getInstance(algorithm).digest(data).toHex()

        /** The login packet. A 32-character [nonce] means the old MD5 scheme, 64 the PBKDF2 one. */
        internal fun authMessage(password: String, nonce: String, cnonce: String, md5Password: Boolean = false): String {
            val pw = password.toByteArray()
            val response = if (nonce.length == 32) hex("MD5", "${hex("MD5", pw)}:$nonce:$cnonce".toByteArray())
            else {
                val key = pbkdf2(hex(if (md5Password) "MD5" else "SHA-256", pw).toByteArray(), "$nonce:$cnonce".toByteArray(), 10_000).toHex()
                hex("SHA-256", "$key:$nonce:$cnonce".toByteArray())
            }
            return "200 $cnonce $response\n"
        }

        /** PBKDF2-HMAC-SHA256, one 32-byte block. Android only has this built in from version 8. */
        internal fun pbkdf2(password: ByteArray, salt: ByteArray, iterations: Int): ByteArray {
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(password, "HmacSHA256")) }
            var u = mac.doFinal(salt + byteArrayOf(0, 0, 0, 1))
            val out = u.copyOf()
            repeat(iterations - 1) { u = mac.doFinal(u); for (i in out.indices) out[i] = (out[i].toInt() xor u[i].toInt()).toByte() }
            return out
        }
    }
}
