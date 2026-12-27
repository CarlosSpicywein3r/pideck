package com.pideck.modules.air

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pideck.core.AppContainer
import com.pideck.core.ConnState
import com.pideck.core.DeckModule
import com.pideck.esp.FirmwareCheck
import com.pideck.modules.esp.FlashState
import com.pideck.modules.esp.PendingImage
import com.pideck.modules.esp.readUri
import com.pideck.ui.SerialConsole

class AirModule(app: AppContainer) : DeckModule {
    override val id = "esp-wireless"
    override val title = "ESP32 Air"
    override val icon = Icons.Filled.Share
    override val connState = app.ble.conn

    @Composable
    override fun Screen(app: AppContainer) {
        val tab by app.airTab.collectAsStateWithLifecycle()
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            TabRow(selectedTabIndex = tab) {
                Tab(tab == 0, { app.airTab.value = 0 }, text = { Text("Wi-Fi update") })
                Tab(tab == 1, { app.airTab.value = 1 }, text = { Text("Bluetooth console") })
            }
            Spacer(Modifier.height(12.dp))
            if (tab == 0) OtaPane(app.ota) else BlePane(app.ble)
        }
    }
}

// ---------------------------------------------------------------------- Wi-Fi update

@Composable
private fun OtaPane(m: OtaManager) {
    val ctx = LocalContext.current
    val boards by m.boards.collectAsStateWithLifecycle()
    val scanning by m.scanning.collectAsStateWithLifecycle()
    val scanError by m.scanError.collectAsStateWithLifecycle()
    val target by m.target.collectAsStateWithLifecycle()
    val password by m.password.collectAsStateWithLifecycle()
    val image by m.image.collectAsStateWithLifecycle()
    val source by m.imageSource.collectAsStateWithLifecycle()
    val state by m.state.collectAsStateWithLifecycle()
    val log by m.log.collectAsStateWithLifecycle()
    var manual by remember { mutableStateOf("") }
    var manualError by remember { mutableStateOf<String?>(null) }
    var pickError by remember { mutableStateOf<String?>(null) }
    var confirmLastUpdate by remember { mutableStateOf(false) }
    val busy = state is FlashState.Busy

    LaunchedEffect(Unit) { m.scan() }
    // Android may drop Wi-Fi when the screen goes off, so keep it on while sending.
    val view = LocalView.current
    DisposableEffect(busy) { view.keepScreenOn = busy; onDispose { view.keepScreenOn = false } }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching { readUri(ctx, uri) }
            .onSuccess { (name, data) -> pickError = null; m.setImage(PendingImage(name, 0x10000, data), null) }
            .onFailure { pickError = it.message }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("1. Board", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            if (scanning) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = { m.scan() }, enabled = !scanning && !busy) { Text("Search again") }
        }
        scanError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        boards.forEach { b ->
            PickRow(target?.name == b.name && target?.host == b.host, enabled = !busy, onClick = { m.select(b) },
                title = b.name, detail = listOfNotNull(b.host, b.variant, if (b.needsPassword) "password" else null).joinToString(" · "))
        }
        if (boards.isEmpty() && !scanning) Text(
            "No boards found. A board shows up here once it runs a sketch with ArduinoOTA on this Wi-Fi. In the Arduino tab, " +
                "New sketch → Wi-Fi updates gives you one; flash it once over USB.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(manual, { manual = it; manualError = null }, singleLine = true, enabled = !busy, isError = manualError != null,
                label = { Text(manualError ?: "Or enter its IP address") }, modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri))
            OutlinedButton(onClick = { manualError = m.selectManual(manual) }, enabled = !busy && manual.isNotBlank()) { Text("Use") }
        }
        val t = target
        if (t != null) {
            Text("Updating: ${t.name}" + if (t.host != t.name) " (${t.host})" else "", color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.padding(top = 8.dp))
            OutlinedTextField(password, { m.password.value = it }, singleLine = true, enabled = !busy,
                label = { Text(if (t.needsPassword) "OTA password (from the sketch)" else "OTA password, if the sketch sets one") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
        }

        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("2. New firmware", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy) { Text("Choose .bin") }
        }
        pickError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val img = image
        val problems = remember(img, t) { if (img == null) emptyList() else FirmwareCheck.otaProblems(img.name, img.data, t?.variant) }
        val keepsOta = remember(img) { img == null || FirmwareCheck.hasArduinoOta(img.data) }
        if (img == null) Text("Build a sketch in the Arduino tab and tap \"Update over Wi-Fi\", or choose the sketch's .ino.bin file.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        else {
            Text("${img.name} · ${img.data.size / 1024} KB")
            source?.let { Text("From $it", color = MaterialTheme.colorScheme.secondary) }
            problems.forEach { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
            if (problems.isEmpty() && !keepsOta) Text(
                "⚠ This sketch doesn't include ArduinoOTA, so after this update the board can only be updated by USB.",
                color = MaterialTheme.colorScheme.tertiary)
        }

        Spacer(Modifier.height(16.dp))
        if (busy) OutlinedButton(onClick = { m.cancel() }, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text("Cancel") }
        else Button(onClick = { if (keepsOta) m.start() else confirmLastUpdate = true },
            enabled = t != null && img != null && problems.isEmpty() && (!t.needsPassword || password.isNotEmpty()),
            modifier = Modifier.fillMaxWidth().height(56.dp)) { Text("Update over Wi-Fi", fontSize = 18.sp) }

        Spacer(Modifier.height(12.dp))
        when (val s = state) {
            is FlashState.Busy -> {
                Text(s.stage)
                if (s.total > 0 && s.done < s.total) LinearProgressIndicator(progress = { s.done.toFloat() / s.total }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            is FlashState.Done -> Text("✓ ${s.message}", color = Color(0xFF6BCB77))
            is FlashState.Failed -> Text("✗ ${s.message}", color = MaterialTheme.colorScheme.error)
            FlashState.Idle -> Unit
        }
        if (log.isNotEmpty()) Text(log.joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
    }

    if (confirmLastUpdate) AlertDialog(
        onDismissRequest = { confirmLastUpdate = false },
        title = { Text("Last update over Wi-Fi?") },
        text = { Text("This sketch doesn't include ArduinoOTA. Once it's on ${target?.name}, you'll need a USB cable for the next update.") },
        confirmButton = { TextButton(onClick = { confirmLastUpdate = false; m.start() }) { Text("Update anyway") } },
        dismissButton = { TextButton(onClick = { confirmLastUpdate = false }) { Text("Cancel") } })
}

@Composable
private fun PickRow(selected: Boolean, enabled: Boolean, onClick: () -> Unit, title: String, detail: String) {
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable(enabled = enabled, onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(title)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// ---------------------------------------------------------------------- Bluetooth console

@Composable
private fun ColumnScope.BlePane(m: BleManager) {
    val conn by m.conn.collectAsStateWithLifecycle()
    val connected by m.connected.collectAsStateWithLifecycle()
    val text by m.console.collectAsStateWithLifecycle()
    val last by m.last.collectAsStateWithLifecycle()

    if (conn == ConnState.Connected) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(connected?.name ?: connected?.address ?: "", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = { m.clear() }) { Text("Clear") }
            OutlinedButton(onClick = { m.disconnect() }) { Text("Disconnect") }
        }
        Spacer(Modifier.height(8.dp))
        SerialConsole(text, "Waiting for output from the board…", m::send)
        return
    }

    when (val c = conn) {
        is ConnState.Error -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(c.message, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
            last?.let { b -> Button(onClick = { m.connect(b) }) { Text("Reconnect") } }
        }
        ConnState.Connecting -> Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Text("Connecting to ${connected?.name ?: connected?.address}…", Modifier.weight(1f).padding(start = 12.dp))
            OutlinedButton(onClick = { m.disconnect() }) { Text("Cancel") }
        }
        else -> Unit
    }
    if (conn != ConnState.Connecting) BleScan(m)
}

@Composable
private fun ColumnScope.BleScan(m: BleManager) {
    val ctx = LocalContext.current
    val boards by m.boards.collectAsStateWithLifecycle()
    val scanning by m.scanning.collectAsStateWithLifecycle()
    val message by m.message.collectAsStateWithLifecycle()
    var ready by remember { mutableStateOf(m.readiness()) }
    var denied by remember { mutableStateOf(false) }
    // Re-check whenever we come back, e.g. from Android's settings.
    LifecycleResumeEffect(Unit) { ready = m.readiness(); onPauseOrDispose { m.stopScan() } }

    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        ready = m.readiness(); denied = r.values.any { !it }
        if (ready == BleReady.OK) m.startScan()
    }
    val turnOn = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        ready = m.readiness()
        if (r.resultCode == Activity.RESULT_OK && ready == BleReady.OK) m.startScan()
    }

    @Composable
    fun Blocker(text: String, button: String?, onClick: () -> Unit = {}) = Column(Modifier.padding(vertical = 24.dp)) {
        Text(text, style = MaterialTheme.typography.bodyLarge)
        if (button != null) Button(onClick = onClick, modifier = Modifier.padding(top = 12.dp)) { Text(button) }
    }

    when (ready) {
        BleReady.NO_BLE -> Blocker("This tablet has no Bluetooth LE.", null)
        BleReady.NEEDS_PERMISSION ->
            if (denied) Blocker("PiDeck still needs the permission. If Android no longer asks, allow it under App info → Permissions.", "Open App info") {
                ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
                denied = false
            } else Blocker("Android asks for permission before an app may search for Bluetooth devices" +
                (if (android.os.Build.VERSION.SDK_INT < 31) " (this version calls it \"location\"; PiDeck doesn't look up where you are)." else "."),
                "Allow") { ask.launch(m.permissions) }
        BleReady.BLUETOOTH_OFF -> Blocker("Bluetooth is off.", "Turn on") { turnOn.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
        BleReady.LOCATION_OFF -> Blocker("Location is off. This Android version finds no Bluetooth devices until it's on.", "Open Location settings") {
            ctx.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        }
        BleReady.OK -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (scanning) "Searching…" else "Bluetooth devices nearby", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (scanning) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Button(onClick = { if (scanning) m.stopScan() else m.startScan() }) { Text(if (scanning) "Stop" else "Search") }
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (boards.isEmpty() && !scanning) Text("The board needs a sketch with a Bluetooth serial service. In the Arduino tab, New sketch → " +
                "Bluetooth console gives you one. The ESP32-S2 has no Bluetooth.", color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp))
            LazyColumn(Modifier.weight(1f)) {
                items(boards, key = { it.address }) { b ->
                    PickRow(false, enabled = true, onClick = { m.connect(b) }, title = b.name ?: "(no name)",
                        detail = listOfNotNull(if (b.hasUart) "Serial console" else null, b.address, "${b.rssi} dBm").joinToString(" · "))
                }
            }
        }
    }
}
