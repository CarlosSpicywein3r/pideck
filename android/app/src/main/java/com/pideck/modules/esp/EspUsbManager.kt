package com.pideck.modules.esp

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.pideck.air.Utf8Stream
import com.pideck.core.ConnState
import com.pideck.esp.EspChip
import com.pideck.esp.EspLoader
import com.pideck.esp.FlashImage
import com.pideck.modules.terminal.TermBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class UsbBoard(val device: UsbDevice, val driver: UsbSerialDriver, val label: String, val isUsbJtag: Boolean) {
    val key get() = device.deviceName
}

/** A .bin waiting to be flashed. */
data class PendingImage(val name: String, val offset: Int, val data: ByteArray)

sealed interface FlashState {
    data object Idle : FlashState
    data class Busy(val stage: String, val done: Int = 0, val total: Int = 0) : FlashState
    data class Done(val message: String) : FlashState
    data class Failed(val message: String) : FlashState
}

/**
 * Owns the USB connection to one ESP32 board. The serial monitor and the flasher share the
 * port, so the monitor is paused (and the port lock taken) while the bootloader is in use.
 */
class EspUsbManager(private val context: Context, private val scope: CoroutineScope) {
    private val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val permissionAction = context.packageName + ".USB_PERMISSION"

    val boards = MutableStateFlow<List<UsbBoard>>(emptyList())
    val conn = MutableStateFlow<ConnState>(ConnState.Disconnected)
    val connected = MutableStateFlow<UsbBoard?>(null)
    val chip = MutableStateFlow<EspChip?>(null)
    val monitorBaud = MutableStateFlow(115200)
    val images = MutableStateFlow<List<PendingImage>>(emptyList())
    val flashState = MutableStateFlow<FlashState>(FlashState.Idle)
    val flashLog = MutableStateFlow<List<String>>(emptyList())

    /** Set by other modules to open a specific tab (0 = monitor, 1 = flash). */
    val requestedTab = MutableStateFlow<Int?>(null)

    /** Where the queued images came from, e.g. "Arduino build: Blink for ESP32 Dev Module". */
    val imagesSource = MutableStateFlow<String?>(null)

    private val term = TermBuffer(maxLines = 800)
    private val _monitor = MutableStateFlow("")
    val monitor: StateFlow<String> = _monitor
    @Volatile private var dirty = false

    private var link: UsbSerialLink? = null
    private var monitorJob: Job? = null
    private val portLock = Mutex()
    private var pendingConnect: UsbBoard? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                permissionAction -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val b = pendingConnect; pendingConnect = null
                    if (granted && b != null) open(b)
                    else conn.value = ConnState.Error("USB permission denied")
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> refresh()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    refresh()
                    val gone = connected.value?.let { b -> boards.value.none { it.key == b.key } } ?: false
                    if (gone) { disconnect(); conn.value = ConnState.Error("Board unplugged") }
                }
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(permissionAction)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        scope.launch {
            while (isActive) {
                if (dirty) { dirty = false; _monitor.value = term.snapshot() }
                delay(80)
            }
        }
        refresh()
    }

    // ------------------------------------------------------------ devices

    private fun probe(d: UsbDevice): UsbSerialDriver? =
        UsbSerialProber.getDefaultProber().probeDevice(d)
            ?: if (d.vendorId == 0x303A) CdcAcmSerialDriver(d) else null   // any Espressif native-USB CDC

    private fun describe(d: UsbDevice): String {
        val chipName = when (d.vendorId) {
            0x10C4 -> "CP210x"; 0x1A86 -> "CH340/CH9102"; 0x0403 -> "FTDI"; 0x067B -> "PL2303"
            0x303A -> if (d.productId == 0x1001) "ESP native USB (JTAG/serial)" else "ESP native USB"
            else -> "USB serial"
        }
        val product = runCatching { d.productName }.getOrNull()
        return listOfNotNull(product, chipName).distinct().joinToString(" · ") +
            " (%04X:%04X)".format(d.vendorId, d.productId)
    }

    fun refresh() {
        boards.value = usb.deviceList.values.mapNotNull { d ->
            probe(d)?.let { UsbBoard(d, it, describe(d), d.vendorId == 0x303A && d.productId == 0x1001) }
        }
    }

    fun connect(b: UsbBoard) {
        if (usb.hasPermission(b.device)) { open(b); return }
        pendingConnect = b
        conn.value = ConnState.Connecting
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(context, 0, Intent(permissionAction).setPackage(context.packageName), flags)
        usb.requestPermission(b.device, pi)
    }

    private fun open(b: UsbBoard) {
        disconnect()
        conn.value = ConnState.Connecting
        try {
            val dc = usb.openDevice(b.device) ?: error("Couldn't open device (permission?)")
            val port = b.driver.ports.first()
            port.open(dc)
            val l = UsbSerialLink(port, b.isUsbJtag)
            l.setBaud(monitorBaud.value)
            // Make sure we aren't holding the board in reset/boot mode.
            l.setDtr(false); l.setRts(false)
            link = l
            connected.value = b
            chip.value = null
            conn.value = ConnState.Connected
            print("[Connected to ${b.label} at ${monitorBaud.value} baud]\r\n")
            startMonitor()
        } catch (e: Exception) {
            conn.value = ConnState.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    fun disconnect() {
        monitorJob?.cancel(); monitorJob = null
        link?.close(); link = null
        connected.value = null
        conn.value = ConnState.Disconnected
    }

    // ------------------------------------------------------------ monitor

    private fun print(s: String) { term.feed(s); dirty = true }

    fun clearMonitor() { term.clear(); dirty = true }

    private fun startMonitor() {
        val l = link ?: return
        monitorJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(4096)
            val utf8 = Utf8Stream()
            portLock.withLock {
                while (isActive) {
                    val n = try { l.read(buf, 100) } catch (e: Exception) {
                        if (isActive) launch(Dispatchers.Main) { conn.value = ConnState.Error("Read failed: ${e.message}") }
                        break
                    }
                    if (n > 0) print(utf8.feed(buf, n))
                }
            }
        }
    }

    private suspend fun pauseMonitor() { monitorJob?.cancelAndJoin(); monitorJob = null }

    fun send(text: String) {
        val l = link ?: return
        scope.launch(Dispatchers.IO) { runCatching { l.write(text.toByteArray(Charsets.UTF_8)) } }
    }

    fun setMonitorBaud(baud: Int) {
        monitorBaud.value = baud
        val l = link ?: return
        scope.launch(Dispatchers.IO) { runCatching { l.setBaud(baud) }; print("\r\n[Baud $baud]\r\n") }
    }

    /** Restarts the board's firmware (EN pulse), keeping the monitor running. */
    fun resetBoard() {
        val l = link ?: return
        scope.launch(Dispatchers.IO) {
            print("\r\n[Reset]\r\n")
            runCatching { EspLoader(l).hardReset() }
        }
    }

    // ------------------------------------------------------------ bootloader jobs

    private fun log(s: String) { flashLog.update { (it + s).takeLast(200) } }

    /** Runs [block] with the bootloader connected, then restores the monitor and resets the board. */
    private fun withBootloader(firstStage: String, block: suspend (EspLoader) -> String) {
        val l = link ?: return
        if (flashState.value is FlashState.Busy) return
        flashState.value = FlashState.Busy(firstStage)
        flashLog.value = emptyList()
        scope.launch(Dispatchers.IO) {
            pauseMonitor()
            portLock.withLock {
                val loader = EspLoader(l) { msg -> scope.launch { log(msg) } }
                try {
                    l.setBaud(115200)
                    val c = loader.connect()
                    chip.value = c
                    val msg = block(loader)
                    flashState.value = FlashState.Done(msg)
                } catch (e: Exception) {
                    flashState.value = FlashState.Failed(e.message ?: e.javaClass.simpleName)
                    log("Error: ${e.message}")
                } finally {
                    runCatching { l.setBaud(monitorBaud.value) }
                    runCatching { loader.hardReset() }
                }
            }
            print("\r\n[Board restarted]\r\n")
            startMonitor()
        }
    }

    fun detectChip() = withBootloader("Connecting to bootloader…") { loader ->
        "Board is ${loader.chip!!.label}"
    }

    fun flash(flashSize: Int, flashBaud: Int) {
        val imgs = images.value.map { FlashImage(it.name, it.offset, it.data) }
        val total = imgs.sumOf { it.data.size }
        withBootloader("Connecting to bootloader…") { loader ->
            loader.changeBaud(flashBaud)
            val before = IntArray(imgs.size).also { for (i in 1 until imgs.size) it[i] = it[i - 1] + imgs[i - 1].data.size }
            val start = System.currentTimeMillis()
            loader.flash(imgs, flashSize) { idx, done, _ ->
                flashState.value = FlashState.Busy("Writing ${imgs[idx].name}", before[idx] + done, total)
            }
            "Flashed ${imgs.size} file(s), ${total / 1024} KB in %.1f s - verified".format((System.currentTimeMillis() - start) / 1000.0)
        }
    }

    // ------------------------------------------------------------ image list

    fun addImage(img: PendingImage) = images.update { (it + img).sortedBy { i -> i.offset } }

    /** Replaces the queue (e.g. with an Arduino build's files) and opens the Flash tab. */
    fun queueImages(list: List<PendingImage>, source: String) {
        images.value = list.sortedBy { it.offset }
        imagesSource.value = source
        flashState.value = FlashState.Idle
        requestedTab.value = 1
    }
    fun removeImage(img: PendingImage) { images.update { it - img }; if (images.value.isEmpty()) imagesSource.value = null }
    fun setOffset(img: PendingImage, offset: Int) =
        images.update { list -> list.map { if (it === img) it.copy(offset = offset) else it }.sortedBy { it.offset } }
}
