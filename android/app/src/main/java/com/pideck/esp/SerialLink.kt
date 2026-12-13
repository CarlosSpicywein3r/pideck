package com.pideck.esp

import java.io.Closeable

/**
 * A byte pipe to a board, with the two modem lines ESP32 boards use for auto-reset.
 * Android's USB implementation lives in modules/esp; tests use a TCP socket.
 */
interface SerialLink : Closeable {
    /** True for the built-in USB-Serial/JTAG of ESP32-S3/C3/C6/H2 (needs a different reset dance). */
    val isUsbJtagSerial: Boolean

    fun write(data: ByteArray)

    /** Reads up to buf.size bytes, waiting at most [timeoutMs]. Returns 0 on timeout. */
    fun read(buf: ByteArray, timeoutMs: Int): Int

    fun setDtr(on: Boolean)
    fun setRts(on: Boolean)
    fun setBaud(baud: Int)
    fun purgeInput() {
        val b = ByteArray(1024)
        while (read(b, 5) > 0) Unit
    }
}
