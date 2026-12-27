package com.pideck.core

import android.content.Context
import com.pideck.modules.air.BleManager
import com.pideck.modules.air.OtaManager
import com.pideck.modules.arduino.ArduinoManager
import com.pideck.modules.dashboard.AgentClient
import com.pideck.modules.esp.EspUsbManager
import com.pideck.modules.terminal.SshSession
import com.pideck.modules.vnc.VncSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow

/** App-wide singletons. Lives in the Application, so connections survive screen rotation. */
class AppContainer(context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val profiles = ProfileStore(context)
    val agent = AgentClient(scope)
    val ssh = SshSession(scope, profiles)
    val vnc = VncSession(scope, profiles)
    val espUsb = EspUsbManager(context.applicationContext, scope)
    val ota = OtaManager(scope, profiles)
    val ble = BleManager(context.applicationContext, scope)
    val arduino = ArduinoManager(scope, agent, queueForWifi = ota::setImage, queueForFlash = espUsb::queueImages)

    /** Tab of the ESP32 Air screen: 0 = Wi-Fi update, 1 = Bluetooth console. */
    val airTab = MutableStateFlow(0)

    /** Lets non-UI code (e.g. a USB board being plugged in) ask the UI to switch module. */
    val navRequest = MutableStateFlow<String?>(null)
}
