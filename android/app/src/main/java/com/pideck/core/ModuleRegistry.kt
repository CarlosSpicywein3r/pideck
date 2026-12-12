package com.pideck.core

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import com.pideck.modules.dashboard.DashboardModule
import com.pideck.modules.settings.SettingsModule
import com.pideck.modules.soon.ComingSoonModule
import com.pideck.modules.terminal.TerminalModule

/** The list of modules shown in the navigation rail, in order. Add new ones here. */
object ModuleRegistry {
    fun modules(app: AppContainer): List<DeckModule> = listOf(
        DashboardModule(app),
        TerminalModule(app),
        ComingSoonModule(
            "vnc", "Desktop", Icons.Filled.Star,
            "VNC viewer for the Pi's desktop (wayvnc on Trixie). Coming in a later step.",
        ),
        ComingSoonModule(
            "esp-usb", "ESP32 USB", Icons.Filled.Build,
            "Serial monitor and firmware flashing for ESP32 boards over USB OTG. Coming next.",
        ),
        ComingSoonModule(
            "esp-wireless", "ESP32 Air", Icons.Filled.Share,
            "Wi-Fi OTA updates and Bluetooth serial console for ESP32 boards.",
        ),
        SettingsModule(),
    )
}
