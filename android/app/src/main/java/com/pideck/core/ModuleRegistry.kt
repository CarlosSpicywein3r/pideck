package com.pideck.core

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import com.pideck.modules.arduino.ArduinoModule
import com.pideck.modules.dashboard.DashboardModule
import com.pideck.modules.esp.EspUsbModule
import com.pideck.modules.settings.SettingsModule
import com.pideck.modules.soon.ComingSoonModule
import com.pideck.modules.terminal.TerminalModule
import com.pideck.modules.vnc.VncModule

/** The list of modules shown in the navigation rail, in order. Add new ones here. */
object ModuleRegistry {
    fun modules(app: AppContainer): List<DeckModule> = listOf(
        DashboardModule(app),
        TerminalModule(app),
        VncModule(app),
        ArduinoModule(),
        EspUsbModule(app),
        ComingSoonModule(
            "esp-wireless", "ESP32 Air", Icons.Filled.Share,
            "Wi-Fi OTA updates and Bluetooth serial console for ESP32 boards.",
        ),
        SettingsModule(),
    )
}
