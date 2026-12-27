package com.pideck

import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.pideck.core.ConnState
import com.pideck.core.DeckModule
import com.pideck.core.ModuleRegistry
import com.pideck.ui.PiDeckTheme

class MainActivity : ComponentActivity() {
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbIntent(intent)   // a board was plugged in while PiDeck was open
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = (application as PiDeckApp).container
        val modules = ModuleRegistry.modules(app)

        // Auto-connect the dashboard if the Pi is already configured.
        if (savedInstanceState == null && app.profiles.profile.value.isConfigured &&
            app.agent.conn.value == ConnState.Disconnected) {
            app.agent.connect(app.profiles.profile.value)
        }

        handleUsbIntent(intent)

        setContent {
            PiDeckTheme {
                var selected by rememberSaveable {
                    mutableStateOf(if (app.profiles.profile.value.isConfigured) modules.first().id else "settings")
                }
                val nav by app.navRequest.collectAsState()
                LaunchedEffect(nav) { nav?.let { selected = it; app.navRequest.value = null } }
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Row(Modifier.fillMaxSize()) {
                        NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceVariant) {
                            Spacer(Modifier.height(12.dp))
                            modules.forEach { m ->
                                NavigationRailItem(
                                    selected = selected == m.id,
                                    onClick = { selected = m.id },
                                    icon = { ModuleIcon(m) },
                                    label = { Text(m.title) },
                                    modifier = Modifier.alpha(if (m.ready) 1f else 0.45f),
                                )
                            }
                        }
                        Box(Modifier.weight(1f).fillMaxHeight()) {
                            modules.first { it.id == selected }.Screen(app)
                        }
                    }
                }
            }
        }
    }
}

private fun MainActivity.handleUsbIntent(intent: Intent?) {
    if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
        val app = (application as PiDeckApp).container
        app.espUsb.refresh()
        app.navRequest.value = "esp-usb"
    }
}

@Composable
private fun ModuleIcon(m: DeckModule) {
    val state = m.connState?.collectAsState()?.value
    BadgedBox(badge = {
        if (state != null) {
            val c = when (state) {
                ConnState.Connected -> Color(0xFF4CAF50)
                ConnState.Connecting -> Color(0xFFFFC107)
                is ConnState.Error -> Color(0xFFF44336)
                ConnState.Disconnected -> Color(0xFF666666)
            }
            Box(Modifier.offset(9.dp, (-3).dp).size(9.dp).background(c, CircleShape))
        }
    }) { Icon(m.icon, contentDescription = m.title) }
}
