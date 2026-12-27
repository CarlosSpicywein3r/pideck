package com.pideck

import android.Manifest
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.pideck.air.BleSerial
import com.pideck.core.ConnState
import com.pideck.modules.air.BleBoard
import com.pideck.modules.air.BleManager
import com.pideck.modules.air.BleReady
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBluetoothGatt
import java.time.Duration
import java.util.UUID

/** Drives BleManager through scripted connections, on Android 7's Bluetooth calls and the newer ones. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 30, 34], application = android.app.Application::class)
@Suppress("DEPRECATION")
class BleManagerTest {
    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val adapter = (context.getSystemService(BluetoothManager::class.java)).adapter
    private lateinit var m: BleManager
    private val board = BleBoard("24:0A:C4:12:34:56", "bench", -50, true)

    @Before fun setUp() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        shadowOf(adapter).setEnabled(true)
        m = BleManager(context, scope)
        shadowOf(context).grantPermissions(*m.permissions)
        shadowOf(context.getSystemService(LocationManager::class.java)).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(context.getSystemService(LocationManager::class.java)).setLocationEnabled(true)
    }
    @After fun tearDown() { m.disconnect(); scope.cancel() }

    private fun idle(ms: Long = 200) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun gatt(): BluetoothGatt = shadowOf(adapter.getRemoteDevice(board.address)).bluetoothGatts.last()
    private fun shadow(g: BluetoothGatt) = org.robolectric.shadow.api.Shadow.extract<ShadowBluetoothGatt>(g)
    private fun callback(g: BluetoothGatt): BluetoothGattCallback = shadow(g).gattCallback

    private fun uart() = BluetoothGattService(BleSerial.NUS_SERVICE, 0).apply {
        addCharacteristic(BluetoothGattCharacteristic(UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e"),
            BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE))
        addCharacteristic(BluetoothGattCharacteristic(UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e"),
            BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).apply { addDescriptor(BluetoothGattDescriptor(BleSerial.CCCD, BluetoothGattDescriptor.PERMISSION_WRITE)) })
    }

    @Test fun saysWhatIsInTheWay() {
        assertEquals(BleReady.OK, m.readiness())
        if (android.os.Build.VERSION.SDK_INT < 31) {
            shadowOf(context.getSystemService(LocationManager::class.java)).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
            shadowOf(context.getSystemService(LocationManager::class.java)).setProviderEnabled(LocationManager.NETWORK_PROVIDER, false)
            shadowOf(context.getSystemService(LocationManager::class.java)).setLocationEnabled(false)
            assertEquals(BleReady.LOCATION_OFF, m.readiness())
        }
        shadowOf(adapter).setEnabled(false)
        assertEquals(BleReady.BLUETOOTH_OFF, m.readiness())
        shadowOf(context).denyPermissions(*m.permissions)
        assertEquals(BleReady.NEEDS_PERMISSION, m.readiness())
    }

    // The simulator answers GATT calls from Android 8 on; 11 uses the same calls as the tablet's 7.
    @Config(sdk = [30, 34])
    @Test fun connectReceiveAndSendInOrder() {
        m.connect(board); idle()
        assertEquals(ConnState.Connecting, m.conn.value)
        val g = gatt(); val cb = callback(g)
        val sent = mutableListOf<ByteArray>()
        shadow(g).gattCallback = object : BluetoothGattCallback() {      // passes on what the simulator answers, noting each write
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) = cb.onConnectionStateChange(g, status, state)
            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = cb.onMtuChanged(g, 30, status)
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = cb.onServicesDiscovered(g, status)
            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = cb.onDescriptorWrite(g, d, status)
            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                sent += shadow(g).latestWrittenBytes; cb.onCharacteristicWrite(g, c, status)
            }
        }
        val uart = uart()
        shadow(g).addDiscoverableService(uart)
        uart.characteristics.forEach { shadow(g).allowCharacteristicNotification(it) }
        shadow(g).gattCallback.onConnectionStateChange(g, 0, BluetoothProfile.STATE_CONNECTED); idle()
        assertEquals(ConnState.Connected, m.conn.value)
        val service = g.getService(BleSerial.NUS_SERVICE)
        val tx = service.getCharacteristic(UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e"))
        assertEquals(ConnState.Connected, m.conn.value)

        // "°" split over two packets, with the shared value buffer overwritten straight after each callback.
        for (part in listOf("21.5 ".toByteArray() + 0xC2.toByte(), byteArrayOf(0xB0.toByte()) + "C\n".toByteArray())) {
            if (android.os.Build.VERSION.SDK_INT >= 33) cb.onCharacteristicChanged(g, tx, part)
            else { tx.value = part; cb.onCharacteristicChanged(g, tx); tx.value = byteArrayOf(0x3F) }
        }
        idle()
        assertTrue(m.console.value, "21.5 °C" in m.console.value)

        // A long line goes out in MTU-sized pieces, one at a time, in order.
        val text = (1..12).joinToString(",") { "item$it" } + "\n"
        m.send(text); idle()
        assertEquals(text, sent.joinToString("") { String(it) })
        assertTrue(sent.size > 2 && sent.all { it.size <= 27 })

        cb.onConnectionStateChange(g, 8, BluetoothProfile.STATE_DISCONNECTED); idle()
        assertTrue("Lost contact" in (m.conn.value as ConnState.Error).message)
        assertTrue(shadow(g).isClosed)
        cb.onConnectionStateChange(g, 0, BluetoothProfile.STATE_CONNECTED); idle()      // late callback from the old link
        assertTrue(m.conn.value is ConnState.Error)
    }

    @Test fun retriesAndroid133OnceThenGivesUp() {
        m.connect(board); idle()
        val first = gatt()
        callback(first).onConnectionStateChange(first, 133, BluetoothProfile.STATE_DISCONNECTED); idle(1000)
        val second = gatt()
        assertTrue(first !== second && shadow(first).isClosed)
        assertEquals(ConnState.Connecting, m.conn.value)
        callback(second).onConnectionStateChange(second, 133, BluetoothProfile.STATE_DISCONNECTED); idle(1000)
        assertTrue("code 133" in (m.conn.value as ConnState.Error).message)
    }

    @Test fun timesOutWhenNothingAnswers() {
        m.connect(board); idle(21_000)
        assertTrue("didn't answer" in (m.conn.value as ConnState.Error).message)
    }
}
