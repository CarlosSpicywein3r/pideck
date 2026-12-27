package com.pideck.core

import com.pideck.modules.air.AirModule
import com.pideck.modules.arduino.ArduinoModule
import com.pideck.modules.dashboard.DashboardModule
import com.pideck.modules.esp.EspUsbModule
import com.pideck.modules.settings.SettingsModule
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
        AirModule(app),
        SettingsModule(),
    )
}
