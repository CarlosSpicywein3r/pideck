package com.pideck.modules.dashboard

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pideck.core.AppContainer
import com.pideck.core.ConnState
import com.pideck.core.DeckModule
import kotlinx.coroutines.launch

class DashboardModule(app: AppContainer) : DeckModule {
    override val id = "dashboard"
    override val title = "Pi"
    override val icon = Icons.Filled.Home
    override val connState = app.agent.conn

    @Composable
    override fun Screen(app: AppContainer) = DashboardScreen(app)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DashboardScreen(app: AppContainer) {
    val state by app.agent.state.collectAsStateWithLifecycle()
    val profile by app.profiles.profile.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var lastResult by remember { mutableStateOf<String?>(null) }
    var busyAction by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<AgentAction?>(null) }

    fun run(a: AgentAction) {
        busyAction = a.id
        scope.launch {
            lastResult = app.agent.runAction(a.id).fold(
                { "$ ${a.label}  (exit ${it.exitCode})\n${it.output}" },
                { "$ ${a.label}  FAILED: ${it.message}" },
            )
            busyAction = null
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp)) {
        // ---- Header / connect bar
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(state.status?.hostname ?: profile.host, style = MaterialTheme.typography.headlineMedium)
                Text(
                    when (val c = state.conn) {
                        ConnState.Connected -> "Connected · ${state.status?.ip ?: ""}"
                        ConnState.Connecting -> "Connecting…"
                        ConnState.Disconnected -> "Not connected"
                        is ConnState.Error -> "Error: ${c.message} (retrying)"
                    },
                    color = if (state.conn is ConnState.Error) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.conn == ConnState.Disconnected) {
                Button(onClick = { app.agent.connect(profile) }, enabled = profile.isConfigured) { Text("Connect") }
            } else {
                OutlinedButton(onClick = { app.agent.disconnect() }) { Text("Disconnect") }
            }
        }
        if (!profile.isConfigured) {
            Spacer(Modifier.height(12.dp))
            Text("Set the Pi's address and agent token in Settings first.", color = MaterialTheme.colorScheme.tertiary)
        }

        // ---- Stats
        state.status?.let { s ->
            Spacer(Modifier.height(20.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard("CPU", "%.0f%%".format(s.cpuPercent), "load ${s.load.joinToString(" ")}")
                StatCard("Temp", s.cpuTempC?.let { "%.1f°C".format(it) } ?: "–",
                    if ((s.cpuTempC ?: 0.0) > 75) "hot!" else "ok", warn = (s.cpuTempC ?: 0.0) > 75)
                StatCard("Memory", "${s.memUsedMb * 100 / maxOf(1, s.memTotalMb)}%", "${s.memUsedMb} / ${s.memTotalMb} MB")
                StatCard("Disk", "${(s.diskUsedGb * 100 / maxOf(0.1, s.diskTotalGb)).toInt()}%", "${s.diskUsedGb} / ${s.diskTotalGb} GB")
                StatCard("Uptime", formatUptime(s.uptimeS), "")
            }
        }

        // ---- GPIO
        if (state.pins.isNotEmpty() || state.gpioError != null) {
            Section("GPIO")
            state.gpioError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                state.pins.forEach { pin ->
                    Card(Modifier.width(200.dp)) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(pin.name, fontWeight = FontWeight.Bold)
                                Text("GPIO${pin.pin} · ${if (pin.isOutput) "out" else "in"}",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            if (pin.isOutput) {
                                Switch(checked = pin.value == 1, onCheckedChange = { on ->
                                    scope.launch {
                                        app.agent.setPin(pin.name, on).onFailure { lastResult = "GPIO ${pin.name}: ${it.message}" }
                                    }
                                })
                            } else {
                                Box(Modifier.size(22.dp).background(
                                    if (pin.value == 1) Color(0xFF4CAF50) else Color(0xFF555555), CircleShape))
                            }
                        }
                    }
                }
            }
        }

        // ---- Actions
        if (state.actions.isNotEmpty()) {
            Section("Actions")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                state.actions.forEach { a ->
                    val colors = if (a.confirm) ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer) else ButtonDefaults.filledTonalButtonColors()
                    FilledTonalButton(
                        onClick = { if (a.confirm) confirm = a else run(a) },
                        enabled = busyAction == null && state.conn == ConnState.Connected,
                        colors = colors,
                        modifier = Modifier.heightIn(min = 56.dp),
                    ) {
                        if (busyAction == a.id) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else Text(a.label, fontSize = 16.sp)
                    }
                }
            }
        }

        lastResult?.let {
            Section("Output")
            Surface(color = Color(0xFF101418), shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
                SelectionContainer {
                    Text(it, fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = Color(0xFFB8F5B0),
                        modifier = Modifier.padding(16.dp))
                }
            }
        }
    }

    confirm?.let { a ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("${a.label}?") },
            text = { Text("This runs '${a.label}' on the Pi.") },
            confirmButton = { TextButton(onClick = { confirm = null; run(a) }) { Text("Do it") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Section(title: String) {
    Spacer(Modifier.height(28.dp))
    Text(title, style = MaterialTheme.typography.titleLarge)
    Spacer(Modifier.height(12.dp))
}

@Composable
private fun StatCard(label: String, value: String, sub: String, warn: Boolean = false) {
    Card(Modifier.width(170.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.headlineSmall,
                color = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun formatUptime(s: Long): String {
    val d = s / 86400; val h = (s % 86400) / 3600; val m = (s % 3600) / 60
    return if (d > 0) "${d}d ${h}h" else "${h}h ${m}m"
}
