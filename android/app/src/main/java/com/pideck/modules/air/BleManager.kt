package com.pideck.modules.air

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.pideck.air.BleSerial
import com.pideck.air.GattChar
import com.pideck.air.GattService
import com.pideck.air.SerialProfile
import com.pideck.air.Utf8Stream
import com.pideck.core.ConnState
import com.pideck.modules.terminal.TermBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class BleBoard(val address: String, val name: String?, val rssi: Int, val hasUart: Boolean)

/** What stands between the user and a Bluetooth scan. */
enum class BleReady { OK, NO_BLE, NEEDS_PERMISSION, BLUETOOTH_OFF, LOCATION_OFF }

/**
 * Bluetooth LE serial console. All state lives on the main thread: GATT callbacks arrive on
 * binder threads and are posted there, and only one GATT operation is ever in flight, because
 * Android silently drops overlapping ones.
 */
@SuppressLint("MissingPermission")     // every entry point goes through readiness()
@Suppress("DEPRECATION")               // the pre-Android 13 GATT calls are the ones the Tab S2 has
class BleManager(private val context: Context, private val scope: CoroutineScope) {
    private val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    val conn = MutableStateFlow<ConnState>(ConnState.Disconnected)
    val connected = MutableStateFlow<BleBoard?>(null)
    val boards = MutableStateFlow<List<BleBoard>>(emptyList())
    val scanning = MutableStateFlow(false)
    val message = MutableStateFlow<String?>(null)
    val console = MutableStateFlow("")

    /** The board we last tried, so a dropped link can be re-opened with one tap. */
    val last = MutableStateFlow<BleBoard?>(null)

    private val term = TermBuffer(maxLines = 800)
    private var dirty = false
    private var decoder = Utf8Stream()

    init {
        scope.launch { while (isActive) { if (dirty) { dirty = false; console.value = term.snapshot() }; delay(80) } }
    }

    // ------------------------------------------------------------------ readiness

    /** Android 7-11 count a Bluetooth scan as finding your location; 12+ have their own permissions. */
    val permissions: Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    fun readiness(): BleReady {
        if (adapter == null || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return BleReady.NO_BLE
        if (permissions.any { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }) return BleReady.NEEDS_PERMISSION
        if (!adapter.isEnabled) return BleReady.BLUETOOTH_OFF
        // With the location switch off, Android 7 scans "successfully" and finds nothing at all.
        if (Build.VERSION.SDK_INT < 31 && !LocationManagerCompat.isLocationEnabled(context.getSystemService(Context.LOCATION_SERVICE) as LocationManager)) return BleReady.LOCATION_OFF
        return BleReady.OK
    }

    // ------------------------------------------------------------------ scan

    private val seen = LinkedHashMap<String, BleBoard>()
    private var scanJob: Job? = null
    private val scanStarts = ArrayDeque<Long>()

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            scope.launch {
                val r = result.scanRecord
                val old = seen[result.device.address]
                // The name and the service list can come in separate packets: keep what we already know.
                seen[result.device.address] = BleBoard(result.device.address, r?.deviceName ?: result.device.name ?: old?.name, result.rssi,
                    old?.hasUart == true || r?.serviceUuids?.contains(ParcelUuid(BleSerial.NUS_SERVICE)) == true)
            }
        }
        override fun onScanFailed(errorCode: Int) {
            scope.launch { stopScan(); message.value = "Bluetooth scan failed (code $errorCode). Turn Bluetooth off and on, then retry." }
        }
    }

    fun startScan() {
        if (scanning.value || readiness() != BleReady.OK) return
        val scanner = adapter?.bluetoothLeScanner ?: return
        // Android ignores a 6th scan within 30 s without saying so; say so instead.
        val now = System.currentTimeMillis()
        while (scanStarts.isNotEmpty() && now - scanStarts.first() > 30_000) scanStarts.removeFirst()
        if (scanStarts.size >= 5) { message.value = "Too many scans in a row for Android. Wait half a minute."; return }
        scanStarts += now
        seen.clear(); boards.value = emptyList(); message.value = null
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback)
        scanning.value = true
        scanJob = scope.launch {
            repeat(24) { delay(500); publish() }
            stopScan()
        }
    }

    private fun publish() {
        boards.value = seen.values.sortedWith(compareByDescending<BleBoard> { it.hasUart }.thenByDescending { it.name != null }.thenByDescending { it.rssi })
    }

    fun stopScan() {
        if (!scanning.value) return
        scanning.value = false
        scanJob?.cancel()
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        publish()
    }

    // ------------------------------------------------------------------ connection

    private var gatt: BluetoothGatt? = null
    private var serial: SerialProfile? = null
    private var mtu = 23
    private var timeout: Job? = null
    private val outbox = ArrayDeque<ByteArray>()
    private var writing = false
    private var retried = false

    fun connect(b: BleBoard) { retried = false; open(b) }

    private fun open(b: BleBoard) {
        if (readiness() != BleReady.OK) { conn.value = ConnState.Error("Bluetooth isn't ready"); return }
        stopScan()       // scanning while connecting is the main cause of failed connections
        closeGatt()
        last.value = b
        connected.value = b
        conn.value = ConnState.Connecting
        mtu = 23; decoder = Utf8Stream()
        timeout = scope.launch { delay(20_000); fail("${b.name ?: b.address} didn't answer. Is it still on and in range?") }
        gatt = adapter!!.getRemoteDevice(b.address).connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        if (gatt == null) fail("Android couldn't open a Bluetooth connection")
    }

    fun disconnect() { closeGatt(); connected.value = null; conn.value = ConnState.Disconnected }

    private fun closeGatt() {
        timeout?.cancel(); timeout = null
        gatt?.let { g -> runCatching { g.disconnect() }; runCatching { g.close() } }    // Android has only a few GATT slots: always close
        gatt = null; serial = null; outbox.clear(); writing = false
    }

    private fun fail(why: String) { closeGatt(); connected.value = null; conn.value = ConnState.Error(why) }

    /** Runs [block] on the main thread, unless it's from a connection we've since closed. */
    private fun on(g: BluetoothGatt, block: () -> Unit) { scope.launch { if (g === gatt) block() } }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = on(g) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                // Bigger packets first; onMtuChanged continues. Some stacks refuse: carry on with 23.
                if (!g.requestMtu(247)) g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val b = connected.value
                val wasOpen = conn.value == ConnState.Connected
                // 133 is Android's catch-all "didn't work"; a second try usually does.
                if (status == 133 && !wasOpen && !retried && b != null) {
                    retried = true; closeGatt()
                    scope.launch { delay(600); if (gatt == null && connected.value == b) open(b) }
                } else {
                    if (wasOpen) print("\r\n[Disconnected]\r\n")
                    fail(when (status) {
                        8 -> "Lost contact (out of range, or the board restarted)"
                        19, 0 -> "The board closed the connection"
                        else -> "Couldn't connect (Android code $status). Reset the board and try again."
                    })
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) = on(g) {
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
            if (serial == null) g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = on(g) {
            if (serial != null) return@on
            val p = BleSerial.pick(g.services.map { s -> GattService(s.uuid, s.characteristics.map(::describe)) })
            if (p == null) { fail("This device has no serial console. The sketch needs a Bluetooth UART service (see New sketch → Bluetooth console)."); return@on }
            serial = p
            val c = g.getService(p.service).getCharacteristic(p.fromBoard.uuid)
            g.setCharacteristicNotification(c, true)
            val d = c.getDescriptor(BleSerial.CCCD)
            if (d == null) { opened(p); return@on }
            val v = if (p.fromBoard.canNotify) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            val ok = if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, v) == BluetoothStatusCodes.SUCCESS else { d.value = v; g.writeDescriptor(d) }
            if (!ok) fail("Couldn't subscribe to the board's output")
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = on(g) {
            val p = serial ?: return@on
            when (status) {
                BluetoothGatt.GATT_SUCCESS -> opened(p)
                5, 8, 15 -> fail("This board wants pairing. Pair it in Android's Bluetooth settings, then connect again.")
                else -> fail("Couldn't subscribe to the board's output (code $status)")
            }
        }

        // Android 12 and older call this one; the value must be copied before the next packet overwrites it.
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) { c.value?.copyOf()?.let { received(g, it) } }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) = received(g, value)

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) = on(g) {
            writing = false
            if (status != BluetoothGatt.GATT_SUCCESS) { outbox.clear(); print("\r\n[Send failed, code $status]\r\n") }
            writeNext()
        }
    }

    private fun describe(c: BluetoothGattCharacteristic): GattChar {
        fun has(p: Int) = c.properties and p != 0
        return GattChar(c.uuid, has(BluetoothGattCharacteristic.PROPERTY_NOTIFY), has(BluetoothGattCharacteristic.PROPERTY_INDICATE),
            has(BluetoothGattCharacteristic.PROPERTY_WRITE), has(BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE))
    }

    private fun opened(p: SerialProfile) {
        timeout?.cancel()
        conn.value = ConnState.Connected
        print("[Connected to ${connected.value?.name ?: connected.value?.address} · ${p.label}]\r\n")
    }

    private fun received(g: BluetoothGatt, value: ByteArray) = on(g) { print(decoder.feed(value)) }

    // ------------------------------------------------------------------ console

    private fun print(s: String) { term.feed(s); dirty = true }
    fun clear() { term.clear(); dirty = true }

    fun send(text: String) {
        if (conn.value != ConnState.Connected) return
        outbox += BleSerial.chunks(text.toByteArray(), mtu)
        writeNext()
    }

    private fun writeNext() {
        val g = gatt ?: return
        val p = serial ?: return
        if (writing) return
        val data = outbox.removeFirstOrNull() ?: return
        val c = g.getService(p.service).getCharacteristic(p.toBoard.uuid)
        // Confirmed writes when possible, so a long paste can't overrun the board.
        val type = if (p.toBoard.canWrite) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        writing = true       // before the call: the answer can arrive at any moment after it
        val ok = if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, data, type) == BluetoothStatusCodes.SUCCESS
            else { c.writeType = type; c.value = data; g.writeCharacteristic(c) }
        if (!ok) { writing = false; outbox.clear(); print("\r\n[Couldn't send]\r\n") }
    }
}
