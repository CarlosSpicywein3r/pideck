package com.pideck.air

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID

data class GattChar(val uuid: UUID, val canNotify: Boolean, val canIndicate: Boolean, val canWrite: Boolean, val canWriteNoResponse: Boolean)
data class GattService(val uuid: UUID, val chars: List<GattChar>)

/** Which characteristics to use as a serial link. [fromBoard] notifies us, [toBoard] is written by us. */
data class SerialProfile(val service: UUID, val fromBoard: GattChar, val toBoard: GattChar, val label: String)

/** The parts of the Bluetooth console that don't need Android, so they can be unit tested. */
object BleSerial {
    val NUS_SERVICE: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    private val NUS_RX = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
    private val NUS_TX = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private fun isStandard(u: UUID) = u.toString().let { it.startsWith("0000") && it.endsWith("-0000-1000-8000-00805f9b34fb") }

    /**
     * Picks the serial link: the Nordic UART Service if there is one (Arduino's BLEStream and most
     * examples), otherwise a custom service that can both notify and be written, e.g. HM-10 style FFE0.
     */
    fun pick(services: List<GattService>): SerialProfile? {
        services.firstOrNull { it.uuid == NUS_SERVICE }?.let { s ->
            val tx = s.chars.firstOrNull { it.uuid == NUS_TX }; val rx = s.chars.firstOrNull { it.uuid == NUS_RX }
            if (tx != null && rx != null) return SerialProfile(s.uuid, tx, rx, "Nordic UART")
        }
        // Standard services (battery, device info...) are never a console, except the HM-10's FFEx range.
        return services.filter { !isStandard(it.uuid) || it.uuid.toString().startsWith("0000ffe") }.firstNotNullOfOrNull { s ->
            val tx = s.chars.firstOrNull { it.canNotify } ?: s.chars.firstOrNull { it.canIndicate }
            val writable = s.chars.filter { it.canWrite || it.canWriteNoResponse }
            val rx = writable.firstOrNull { it != tx } ?: writable.firstOrNull()
            if (tx != null && rx != null) SerialProfile(s.uuid, tx, rx, "Custom service ${s.uuid.toString().take(8)}") else null
        }
    }

    /** Splits data into packets that fit one write ([mtu] minus 3 header bytes; 20 bytes by default). */
    fun chunks(data: ByteArray, mtu: Int): List<ByteArray> {
        val size = (mtu - 3).coerceIn(20, 512)
        return (data.indices step size).map { data.copyOfRange(it, minOf(it + size, data.size)) }
    }
}

/** Decodes UTF-8 that arrives in pieces, so "é" or "°" split across two packets still comes out right. */
class Utf8Stream {
    private val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var rest = ByteArray(0)

    fun feed(data: ByteArray, length: Int = data.size): String {
        val input = ByteBuffer.wrap(rest + data.copyOf(length))
        val out = CharBuffer.allocate(input.remaining() + 1)
        decoder.decode(input, out, false)
        rest = ByteArray(input.remaining()).also { input.get(it) }
        out.flip()
        return out.toString()
    }
}
