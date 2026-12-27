package com.pideck.air

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/** A board on the network running ArduinoOTA. [variant] is the Arduino board variant, e.g. "esp32c3". */
data class OtaBoard(val name: String, val host: String, val port: Int, val variant: String?, val needsPassword: Boolean)

/**
 * Finds ArduinoOTA boards with a one-shot mDNS query for _arduino._tcp. Done by hand because
 * Android 7's NsdManager loses the TXT records (board type, password needed) and resolves only one
 * service at a time. Queries go out from a normal port, so boards reply straight to us and no
 * multicast lock or extra permission is needed.
 */
object ArduinoMdns {
    private const val SERVICE = "_arduino._tcp.local"
    private const val PTR = 12; private const val A = 1; private const val TXT = 16; private const val SRV = 33

    fun query(): ByteArray = ByteArrayOutputStream().apply {
        write(byteArrayOf(0x50, 0x44, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))   // id, flags, 1 question
        SERVICE.split('.').forEach { write(it.length); write(it.toByteArray()) }
        write(byteArrayOf(0, 0, PTR.toByte(), 0x80.toByte(), 1))       // PTR, class IN, unicast reply please
    }.toByteArray()

    private class Reader(val b: ByteArray, val end: Int, var pos: Int = 0) {
        fun u8(): Int { require(pos < end) { "short packet" }; return b[pos++].toInt() and 0xFF }
        fun u16() = (u8() shl 8) or u8()
        fun skip(n: Int) { require(n >= 0 && pos + n <= end) { "short packet" }; pos += n }

        /** A DNS name as labels (a label may itself contain dots), following compression pointers. */
        fun name(): List<String> {
            val labels = mutableListOf<String>()
            var after = -1
            var hops = 0
            while (true) {
                val len = u8()
                when {
                    len == 0 -> break
                    len >= 0xC0 -> {
                        val target = ((len and 0x3F) shl 8) or u8()
                        if (after < 0) after = pos
                        require(++hops < 20) { "name loop" }
                        pos = target
                    }
                    len > 63 -> throw IllegalArgumentException("bad label")
                    else -> { val s = pos; skip(len); labels += String(b, s, len, Charsets.UTF_8) }
                }
            }
            if (after >= 0) pos = after
            return labels
        }
    }

    /** Boards described by one reply. [sender] is used when the reply has no address record. Bad packets give none. */
    fun parse(packet: ByteArray, length: Int, sender: String): List<OtaBoard> = try {
        val r = Reader(packet, length)
        r.skip(4)
        val questions = r.u16()
        val records = r.u16() + r.u16() + r.u16()
        repeat(questions) { r.name(); r.skip(4) }
        val service = SERVICE.split('.')
        val instances = linkedSetOf<List<String>>()
        val srv = HashMap<List<String>, Pair<Int, List<String>>>()
        val txt = HashMap<List<String>, Map<String, String>>()
        val addr = HashMap<List<String>, String>()
        fun key(n: List<String>) = n.map { it.lowercase() }
        repeat(records) {
            val name = r.name()
            val type = r.u16()
            r.skip(6)                                                   // class, TTL
            val len = r.u16()
            val next = r.pos + len
            require(next <= length) { "short record" }
            when (type) {
                PTR -> if (key(name) == service) instances += r.name()
                SRV -> { r.skip(4); val port = r.u16(); srv[key(name)] = port to r.name(); if (key(name.drop(1)) == service) instances += name }
                TXT -> txt[key(name)] = buildMap {
                    while (r.pos < next) {
                        val n = r.u8(); val s = r.pos; r.skip(n)
                        val kv = String(packet, s, n, Charsets.UTF_8)
                        put(kv.substringBefore('=').lowercase(), kv.substringAfter('=', ""))
                    }
                }
                A -> if (len == 4) addr[key(name)] = (0 until 4).joinToString(".") { "${r.u8()}" }
            }
            r.pos = next
        }
        instances.distinctBy(::key).mapNotNull { inst ->
            val (port, target) = srv[key(inst)] ?: return@mapNotNull null
            val t = txt[key(inst)].orEmpty()
            OtaBoard(inst.first(), addr[key(target)] ?: sender, port, t["board"]?.ifBlank { null }, t["auth_upload"] == "yes")
        }
    } catch (e: IllegalArgumentException) { emptyList() }

    /** Asks every network interface for boards during [millis]; [onFound] may repeat a board. Blocking. */
    fun browse(millis: Long = 4000, onFound: (OtaBoard) -> Unit) {
        val group = InetSocketAddress(InetAddress.getByName("224.0.0.251"), 5353)
        val sockets = NetworkInterface.getNetworkInterfaces().toList().filter { nif ->
            runCatching { nif.isUp && !nif.isLoopback && nif.supportsMulticast() && nif.inetAddresses.toList().any { it.address.size == 4 } }.getOrDefault(false)
        }.mapNotNull { nif ->
            runCatching { MulticastSocket(0).apply { networkInterface = nif; timeToLive = 255; soTimeout = 50 } }.getOrNull()
        }
        if (sockets.isEmpty()) throw java.io.IOException("No network - is Wi-Fi on?")
        try {
            val q = query()
            val start = System.currentTimeMillis()
            // Ask more than once: Wi-Fi drops multicast, and a busy board may miss one.
            val sendAt = ArrayDeque(listOf(0L, 400L, 1200L, 2400L).filter { it < millis })
            val buf = ByteArray(9000)
            while (System.currentTimeMillis() - start < millis) {
                if (sendAt.isNotEmpty() && System.currentTimeMillis() - start >= sendAt.first()) {
                    sendAt.removeFirst()
                    sockets.forEach { s -> runCatching { s.send(DatagramPacket(q, q.size, group)) } }
                }
                for (s in sockets) {
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (e: SocketTimeoutException) { continue }
                    parse(buf, p.length, p.address.hostAddress ?: continue).forEach(onFound)
                }
            }
        } finally { sockets.forEach { it.close() } }
    }
}
