package com.pideck.core

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import kotlinx.coroutines.flow.StateFlow

/** Connection state shared by every module that talks to a device. */
sealed interface ConnState {
    data object Disconnected : ConnState
    data object Connecting : ConnState
    data object Connected : ConnState
    data class Error(val message: String) : ConnState
}

/**
 * One screen/feature of the app. To add a feature (VNC, ESP32 flasher, MQTT, ...),
 * implement this interface and register it in [ModuleRegistry]. Nothing else changes.
 */
interface DeckModule {
    val id: String
    val title: String
    val icon: ImageVector

    /** False shows the module greyed out as "coming soon". */
    val ready: Boolean get() = true

    /** Optional live connection status, shown as a coloured dot in the navigation rail. */
    val connState: StateFlow<ConnState>? get() = null

    @Composable
    fun Screen(app: AppContainer)
}
