package com.pideck.modules.esp

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pideck.core.AppContainer
import com.pideck.core.ConnState
import com.pideck.core.DeckModule
import com.pideck.esp.FirmwareCheck
import com.pideck.esp.FlashImage

class EspUsbModule(app: AppContainer) : DeckModule {
    override val id = "esp-usb"
    override val title = "ESP32 USB"
    override val icon = Icons.Filled.Build
    override val connState = app.espUsb.conn

    @Composable
    override fun Screen(app: AppContainer) = EspUsbScreen(app.espUsb)
}

private val BAUDS = listOf(9600, 57600, 115200, 230400, 460800, 921600)

@Composable
private fun EspUsbScreen(m: EspUsbManager) {
    val boards by m.boards.collectAsStateWithLifecycle()
    val conn by m.conn.collectAsStateWithLifecycle()
    val connected by m.connected.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }

    LaunchedEffect(Unit) { m.refresh() }
    val requested by m.requestedTab.collectAsStateWithLifecycle()
    LaunchedEffect(requested) { requested?.let { tab = it; m.requestedTab.value = null } }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        // ---- Board picker
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(connected?.label ?: "ESP32 over USB", style = MaterialTheme.typography.titleLarge)
                Text(
                    when (val c = conn) {
                        ConnState.Connected -> "Connected"
                        ConnState.Connecting -> "Connecting… (allow USB access if asked)"
                        ConnState.Disconnected -> if (boards.isEmpty()) "No board found" else "Pick a board"
                        is ConnState.Error -> c.message
                    },
                    color = if (conn is ConnState.Error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(onClick = { m.refresh() }) { Text("Refresh") }
            if (connected != null) { Spacer(Modifier.width(8.dp)); OutlinedButton(onClick = { m.disconnect() }) { Text("Disconnect") } }
        }
        if (connected == null) {
            Spacer(Modifier.height(12.dp))
            if (boards.isEmpty()) {
                Text("Plug the ESP32 into the tablet with a USB OTG adapter (micro-USB male → USB-A female). " +
                    "Android will offer to open PiDeck. A charge-only cable won't work - it needs data lines.",
                    style = MaterialTheme.typography.bodyLarge)
            }
            boards.forEach { b ->
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(b.label, Modifier.weight(1f))
                        Button(onClick = { m.connect(b) }) { Text("Connect") }
                    }
                }
            }
            return@Column
        }

        Spacer(Modifier.height(8.dp))
        TabRow(selectedTabIndex = tab) {
            Tab(tab == 0, { tab = 0 }, text = { Text("Serial monitor") })
            Tab(tab == 1, { tab = 1 }, text = { Text("Flash firmware") })
        }
        Spacer(Modifier.height(12.dp))
        if (tab == 0) MonitorPane(m) else FlashPane(m)
    }
}

@Composable
private fun ColumnScope.MonitorPane(m: EspUsbManager) {
    val text by m.monitor.collectAsStateWithLifecycle()
    val baud by m.monitorBaud.collectAsStateWithLifecycle()
    var line by remember { mutableStateOf("") }
    var ending by rememberSaveable { mutableStateOf("\n") }
    val scroll = rememberScrollState()
    LaunchedEffect(text) { scroll.scrollTo(scroll.maxValue) }

    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Baud:")
        BAUDS.forEach { b -> FilterChip(selected = baud == b, onClick = { m.setMonitorBaud(b) }, label = { Text("$b") }) }
        Spacer(Modifier.width(12.dp))
        FilledTonalButton(onClick = { m.resetBoard() }) { Text("Reset board") }
        OutlinedButton(onClick = { m.clearMonitor() }) { Text("Clear") }
    }
    Spacer(Modifier.height(8.dp))
    Surface(color = Color(0xFF0C0F12), shape = MaterialTheme.shapes.medium, modifier = Modifier.weight(1f).fillMaxWidth()) {
        SelectionContainer(Modifier.verticalScroll(scroll)) {
            Text(text.ifEmpty { "Waiting for output from the board…" }, fontFamily = FontFamily.Monospace,
                fontSize = 13.sp, color = Color(0xFFB8F5B0), modifier = Modifier.padding(12.dp))
        }
    }
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(line, { line = it }, singleLine = true, modifier = Modifier.weight(1f),
            placeholder = { Text("Send to board") },
            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onSend = { m.send(line + ending); line = "" }))
        listOf("" to "None", "\n" to "LF", "\r\n" to "CRLF").forEach { (e, label) ->
            FilterChip(selected = ending == e, onClick = { ending = e }, label = { Text(label) })
        }
        Button(onClick = { m.send(line + ending); line = "" }, modifier = Modifier.height(56.dp)) { Text("Send") }
    }
}

private fun readUri(ctx: Context, uri: Uri): Pair<String, ByteArray> {
    val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    } ?: uri.lastPathSegment ?: "firmware.bin"
    val bytes = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
    require(bytes.size <= 16 shl 20) { "$name is bigger than 16 MB" }
    return name to bytes
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlashPane(m: EspUsbManager) {
    val ctx = LocalContext.current
    val chip by m.chip.collectAsStateWithLifecycle()
    val images by m.images.collectAsStateWithLifecycle()
    val state by m.flashState.collectAsStateWithLifecycle()
    val log by m.flashLog.collectAsStateWithLifecycle()
    var flashMb by rememberSaveable { mutableIntStateOf(4) }
    var flashBaud by rememberSaveable { mutableIntStateOf(460800) }
    var pickError by remember { mutableStateOf<String?>(null) }
    val busy = state is FlashState.Busy

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.forEach { uri ->
            runCatching { readUri(ctx, uri) }
                .onSuccess { (name, data) -> m.addImage(PendingImage(name, FirmwareCheck.suggestOffset(name, chip), data)) }
                .onFailure { pickError = it.message }
        }
    }
    val problems = FirmwareCheck.problems(images.map { FlashImage(it.name, it.offset, it.data) }, chip, flashMb shl 20)

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
        // ---- Chip
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Chip", style = MaterialTheme.typography.labelLarge)
                    Text(chip?.label ?: "Not detected yet", style = MaterialTheme.typography.headlineSmall)
                }
                OutlinedButton(onClick = { m.detectChip() }, enabled = !busy) { Text("Detect chip") }
            }
        }

        // ---- Files
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Files to flash", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy) { Text("Add .bin files") }
        }
        Text("Arduino IDE: Sketch → Export Compiled Binary, then copy the .bin files to the tablet. " +
            "Use the '.merged.bin' at 0x0 for a full install, or just the sketch '.bin' at 0x10000 to update the app.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        pickError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val source by m.imagesSource.collectAsStateWithLifecycle()
        source?.let { Text("From $it", color = MaterialTheme.colorScheme.secondary) }
        images.forEach { img -> ImageRow(img, enabled = !busy, onOffset = { m.setOffset(img, it) }, onRemove = { m.removeImage(img) }) }

        // ---- Options
        Spacer(Modifier.height(12.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Flash size:", Modifier.align(Alignment.CenterVertically))
            listOf(2, 4, 8, 16).forEach { mb -> FilterChip(flashMb == mb, { flashMb = mb }, label = { Text("$mb MB") }) }
            Spacer(Modifier.width(16.dp))
            Text("Speed:", Modifier.align(Alignment.CenterVertically))
            listOf(115200, 460800, 921600).forEach { b -> FilterChip(flashBaud == b, { flashBaud = b }, label = { Text("$b") }) }
        }
        Text("If flashing fails partway, drop to 115200 - some CH340 boards and long cables can't keep up.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        if (images.isNotEmpty() && problems.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            problems.forEach { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
        }
        if (chip == null && images.isNotEmpty())
            Text("Tip: Detect chip first so PiDeck can check the files match the board.", color = MaterialTheme.colorScheme.tertiary)

        Spacer(Modifier.height(12.dp))
        Button(onClick = { m.flash(flashMb shl 20, flashBaud) }, enabled = !busy && problems.isEmpty(),
            modifier = Modifier.fillMaxWidth().height(56.dp)) { Text("Flash", fontSize = 18.sp) }

        // ---- Progress
        Spacer(Modifier.height(12.dp))
        when (val s = state) {
            is FlashState.Busy -> {
                Text(s.stage)
                if (s.total > 0) LinearProgressIndicator(progress = { s.done.toFloat() / s.total }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            is FlashState.Done -> Text("✓ ${s.message}", color = Color(0xFF6BCB77))
            is FlashState.Failed -> Text("✗ ${s.message}", color = MaterialTheme.colorScheme.error)
            FlashState.Idle -> Unit
        }
        if (log.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Surface(color = Color(0xFF0C0F12), shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
                Text(log.joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                    color = Color(0xFFD7E3DA), modifier = Modifier.padding(12.dp))
            }
        }
    }
}

@Composable
private fun ImageRow(img: PendingImage, enabled: Boolean, onOffset: (Int) -> Unit, onRemove: () -> Unit) {
    var text by remember(img.offset) { mutableStateOf("0x%X".format(img.offset)) }
    val parsed = text.removePrefix("0x").removePrefix("0X").toIntOrNull(16)
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(img.name)
                Text("${img.data.size / 1024} KB", style = MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(
                value = text, singleLine = true, enabled = enabled, isError = parsed == null,
                onValueChange = { t -> text = t; t.removePrefix("0x").removePrefix("0X").toIntOrNull(16)?.let(onOffset) },
                label = { Text("Offset") }, modifier = Modifier.width(150.dp),
                textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace),
            )
            IconButton(onClick = onRemove, enabled = enabled) { Icon(Icons.Filled.Delete, "Remove") }
        }
    }
}
