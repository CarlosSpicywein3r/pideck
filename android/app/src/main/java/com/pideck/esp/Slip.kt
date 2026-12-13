package com.pideck.esp

import java.io.ByteArrayOutputStream

/** SLIP framing used by the ESP serial bootloader (0xC0 delimits, 0xDB escapes). */
object Slip {
    const val END = 0xC0.toByte()
    const val ESC = 0xDB.toByte()

    fun encode(packet: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(packet.size + 8)
        out.write(0xC0)
        for (b in packet) when (b) {
            END -> { out.write(0xDB); out.write(0xDC) }
            ESC -> { out.write(0xDB); out.write(0xDD) }
            else -> out.write(b.toInt())
        }
        out.write(0xC0)
        return out.toByteArray()
    }
}

/** Pulls SLIP frames out of a [SerialLink], ignoring boot-log text between frames. */
class SlipReader(private val link: SerialLink) {
    private val buf = ByteArray(4096)
    private var pos = 0
    private var len = 0

    private fun nextByte(deadline: Long): Int {
        while (pos >= len) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return -1
            len = link.read(buf, left.coerceAtMost(200).toInt())
            pos = 0
        }
        return buf[pos++].toInt() and 0xFF
    }

    fun clear() { pos = 0; len = 0 }

    /** Returns the next frame, or null if none arrived before the timeout. */
    fun readFrame(timeoutMs: Long): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        // find the start
        while (true) {
            val b = nextByte(deadline)
            if (b < 0) return null
            if (b == 0xC0) break
        }
        val out = ByteArrayOutputStream()
        var escaped = false
        while (true) {
            val b = nextByte(deadline)
            if (b < 0) return null
            when {
                escaped -> {
                    escaped = false
                    out.write(when (b) { 0xDC -> 0xC0; 0xDD -> 0xDB; else -> return null })
                }
                b == 0xDB -> escaped = true
                b == 0xC0 -> {
                    if (out.size() == 0) continue   // back-to-back delimiters: this was the real start
                    return out.toByteArray()
                }
                else -> out.write(b)
            }
        }
    }
}
