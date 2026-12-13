package com.pideck.modules.esp

import com.hoho.android.usbserial.driver.UsbSerialPort
import com.pideck.esp.SerialLink

/** [SerialLink] over an Android USB-serial port (usb-serial-for-android). */
class UsbSerialLink(private val port: UsbSerialPort, override val isUsbJtagSerial: Boolean) : SerialLink {
    override fun write(data: ByteArray) = port.write(data, 3000)
    // Buffers passed in are >= 1 KB, larger than any full/high-speed packet these chips use.
    override fun read(buf: ByteArray, timeoutMs: Int): Int = port.read(buf, maxOf(1, timeoutMs))
    override fun setDtr(on: Boolean) { port.dtr = on }
    override fun setRts(on: Boolean) { port.rts = on }
    override fun setBaud(baud: Int) =
        port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
    override fun close() { runCatching { port.close() } }
}
