package com.pideck.modules.arduino

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.List
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pideck.core.AppContainer
import com.pideck.core.ConnState
import com.pideck.core.DeckModule
import kotlinx.coroutines.delay

class ArduinoModule : DeckModule {
    override val id = "arduino"
    override val title = "Arduino"
    override val icon = Icons.Filled.List

    @Composable
    override fun Screen(app: AppContainer) = ArduinoScreen(app)
}

/** Boards most people mean; the full list (hundreds) is searchable. */
private val COMMON_BOARDS = listOf(
    Board("ESP32 Dev Module", "esp32:esp32:esp32"),
    Board("ESP32-S3 Dev Module", "esp32:esp32:esp32s3"),
    Board("ESP32-C3 Dev Module", "esp32:esp32:esp32c3"),
    Board("ESP32-S2 Dev Module", "esp32:esp32:esp32s2"),
    Board("ESP32-C6 Dev Module", "esp32:esp32:esp32c6"),
    Board("ESP32-H2 Dev Module", "esp32:esp32:esp32h2"),
)

@Composable
private fun ArduinoScreen(app: AppContainer) {
    val m = app.arduino
    val agentConn by app.agent.conn.collectAsStateWithLifecycle()
    val status by m.status.collectAsStateWithLifecycle()
    val error by m.error.collectAsStateWithLifecycle()

    LaunchedEffect(agentConn) { if (agentConn == ConnState.Connected) m.refresh() }

    if (agentConn != ConnState.Connected) {
        Centered("Connect to the Pi first (Pi tab or Settings). The Pi compiles the sketches.")
        return
    }
    val st = status
    if (st != null && !st.available) {
        Centered("arduino-cli isn't installed on the Pi.\n\nOn the Pi run:  sudo ./install-arduino.sh\n(in the pideck/pi-agent folder; needs ~8 GB free)")
        return
    }

    Row(Modifier.fillMaxSize()) {
        SketchList(m, Modifier.width(230.dp).fillMaxHeight())
        Box(Modifier.width(1.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surfaceVariant))
        Column(Modifier.weight(1f).fillMaxHeight().padding(12.dp)) {
            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(bottom = 6.dp))
            }
            if (st != null && st.cores.none { it.startsWith("esp32:esp32") }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("The ESP32 core isn't installed on the Pi yet.", Modifier.weight(1f), color = MaterialTheme.colorScheme.tertiary)
                    Button(onClick = { m.installCore() }) { Text("Install ESP32 core") }
                }
            }
            EditorPane(app, Modifier.weight(1f))
            JobPanel(app)
        }
    }
}

@Composable
private fun Centered(text: String) = Box(Modifier.fillMaxSize().padding(48.dp), contentAlignment = Alignment.Center) {
    Text(text, style = MaterialTheme.typography.bodyLarge)
}

@Composable
private fun SketchList(m: ArduinoManager, modifier: Modifier) {
    val sketches by m.sketches.collectAsStateWithLifecycle()
    val open by m.open.collectAsStateWithLifecycle()
    val status by m.status.collectAsStateWithLifecycle()
    var newDialog by remember { mutableStateOf(false) }
    var libsDialog by remember { mutableStateOf(false) }
    var confirmSwitch by remember { mutableStateOf<String?>(null) }

    Column(modifier.padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Sketches", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = { newDialog = true }) { Text("+ New") }
        }
        LazyColumn(Modifier.weight(1f)) {
            items(sketches, key = { it.name }) { s ->
                val selected = open?.name == s.name
                Column(Modifier.fillMaxWidth()
                    .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent, MaterialTheme.shapes.small)
                    .clickable { if (open?.dirty == true && !selected) confirmSwitch = s.name else m.openSketch(s.name) }
                    .padding(10.dp)) {
                    Text(s.name, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                    Text(s.fqbn?.substringAfterLast(':') ?: "no board", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        OutlinedButton(onClick = { libsDialog = true; m.loadLibraries() }, modifier = Modifier.fillMaxWidth()) { Text("Libraries") }
        OutlinedButton(onClick = { m.refresh() }, modifier = Modifier.fillMaxWidth()) { Text("Refresh") }
        status?.let { Text("arduino-cli ${it.version ?: "?"}\n${it.cores.joinToString()}", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }

    if (newDialog) {
        var template by remember { mutableStateOf(SketchTemplate.BLANK) }
        NameDialog("New sketch", "Name (e.g. Blink)", onDismiss = { newDialog = false }, extra = {
            SketchTemplate.entries.forEach { t ->
                Row(Modifier.fillMaxWidth().clickable { template = t }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = template == t, onClick = { template = t })
                    Column { Text(t.label); Text(t.about, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }) { m.newSketch(it, template); newDialog = false }
    }
    if (libsDialog) LibrariesDialog(m) { libsDialog = false }
    confirmSwitch?.let { target ->
        AlertDialog(onDismissRequest = { confirmSwitch = null },
            title = { Text("Unsaved changes") },
            text = { Text("Save ${open?.name} before opening $target?") },
            confirmButton = { TextButton(onClick = { m.save(); m.openSketch(target); confirmSwitch = null }) { Text("Save & open") } },
            dismissButton = { TextButton(onClick = { m.openSketch(target); confirmSwitch = null }) { Text("Discard") } })
    }
}

@Composable
private fun EditorPane(app: AppContainer, modifier: Modifier) {
    val m = app.arduino
    val open by m.open.collectAsStateWithLifecycle()
    val job by m.job.collectAsStateWithLifecycle()
    val busy by m.busy.collectAsStateWithLifecycle()
    var tab by rememberSaveable(open?.name) { mutableIntStateOf(0) }
    var boardDialog by remember { mutableStateOf(false) }
    var addFileDialog by remember { mutableStateOf(false) }
    val s = open
    if (s == null) {
        Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Text("Pick a sketch on the left, or create one.") }
        return
    }
    val building = job?.state == "running"

    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(s.name + if (s.dirty) " •" else "", style = MaterialTheme.typography.titleLarge)
            AssistChip(onClick = { boardDialog = true }, label = { Text(s.fqbn ?: "Pick a board…") })
            Spacer(Modifier.weight(1f))
            if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            OutlinedButton(onClick = { m.save() }, enabled = s.dirty && !busy) { Text("Save") }
            Button(onClick = { m.build() }, enabled = !building && s.fqbn != null) { Text(if (building) "Building…" else "Build") }
        }
        ScrollableTabRow(selectedTabIndex = tab.coerceIn(0, s.files.size), edgePadding = 0.dp) {
            s.files.forEachIndexed { i, f ->
                Tab(tab == i, { tab = i }, text = { Text(f.name + if (f.dirty) " •" else "") })
            }
            Tab(false, { addFileDialog = true }, text = { Text("+") })
        }
        val file = s.files.getOrNull(tab) ?: s.files.first()
        CodeEditor(file.content, { m.edit(file.name, it) }, Modifier.weight(1f).fillMaxWidth())
    }

    if (boardDialog) BoardDialog(m, s.fqbn, onDismiss = { boardDialog = false }) { m.setBoard(it); boardDialog = false }
    if (addFileDialog) {
        var err by remember { mutableStateOf<String?>(null) }
        NameDialog("Add file", "e.g. helpers.h", error = err, onDismiss = { addFileDialog = false }) { name ->
            err = m.addFile(name)
            if (err == null) { tab = s.files.size; addFileDialog = false }
        }
    }
}

/** Plain monospace editor. Big, no autocorrect; syntax highlighting can come later. */
@Composable
private fun CodeEditor(text: String, onChange: (String) -> Unit, modifier: Modifier) {
    Surface(color = Color(0xFF0E1216), shape = MaterialTheme.shapes.small, modifier = modifier.padding(top = 6.dp)) {
        val v = rememberScrollState()
        val h = rememberScrollState()
        Row(Modifier.verticalScroll(v)) {
            // Line numbers
            Text((1..maxOf(1, text.count { it == '\n' } + 1)).joinToString("\n"),
                style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 19.sp, color = Color(0xFF5A6570)),
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 10.dp))
            BasicTextField(
                value = text, onValueChange = onChange,
                textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 19.sp, color = Color(0xFFE2E8E4)),
                cursorBrush = SolidColor(Color(0xFF6BCB77)),
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                modifier = Modifier.horizontalScroll(h).padding(top = 10.dp, end = 24.dp, bottom = 200.dp).widthIn(min = 600.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JobPanel(app: AppContainer) {
    val m = app.arduino
    val job by m.job.collectAsStateWithLifecycle()
    val last by m.lastBuild.collectAsStateWithLifecycle()
    var expanded by rememberSaveable { mutableStateOf(true) }
    var portsDialog by remember { mutableStateOf(false) }
    val j = job ?: return

    Spacer(Modifier.height(8.dp))
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val (label, color) = when (j.state) {
                    "running" -> "⏳ ${j.title}…" to MaterialTheme.colorScheme.onSurface
                    "success" -> "✓ ${j.title}" to Color(0xFF6BCB77)
                    else -> "✗ ${j.title} failed" to MaterialTheme.colorScheme.error
                }
                Text(label, color = color, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide log" else "Show log") }
            }
            if (j.state == "running") LinearProgressIndicator(Modifier.fillMaxWidth())
            if (expanded) {
                val list = rememberLazyListState()
                LaunchedEffect(j.lines.size) { if (j.lines.isNotEmpty()) list.scrollToItem(j.lines.size - 1) }
                LazyColumn(state = list, modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp).background(Color(0xFF0C0F12)).padding(8.dp)) {
                    items(j.lines) { line ->
                        val c = when {
                            "error" in line.lowercase() -> Color(0xFFFF8A80)
                            "warning" in line.lowercase() -> Color(0xFFFFD54F)
                            "Sketch uses" in line || "Global variables" in line -> Color(0xFF6BCB77)
                            else -> Color(0xFFD7E3DA)
                        }
                        Text(line, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = c)
                    }
                }
            }
            val b = last
            if (b != null && j.state == "success" && j.result != null) {
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { m.sendToTablet(true) { app.navRequest.value = "esp-usb" } }, enabled = b.full.isNotEmpty()) {
                        Text("Flash via tablet USB - full install")
                    }
                    FilledTonalButton(onClick = { m.sendToTablet(false) { app.navRequest.value = "esp-usb" } }, enabled = b.app.isNotEmpty()) {
                        Text("App update by USB")
                    }
                    FilledTonalButton(onClick = { m.sendOverWifi { app.airTab.value = 0; app.navRequest.value = "esp-wireless" } }, enabled = b.app.isNotEmpty()) {
                        Text("Update over Wi-Fi")
                    }
                    OutlinedButton(onClick = { portsDialog = true; m.loadPorts() }) { Text("Upload via Pi USB…") }
                }
                Text("Full install replaces bootloader + partitions + app. App update is faster and keeps everything else.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (portsDialog) PortsDialog(m) { portsDialog = false }
}

@Composable
private fun BoardDialog(m: ArduinoManager, current: String?, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val results by m.boards.collectAsStateWithLifecycle()
    var q by remember { mutableStateOf("") }
    var fqbn by remember { mutableStateOf(current ?: "") }
    LaunchedEffect(q) { if (q.length >= 2) { delay(350); m.searchBoards(q) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Board") },
        text = {
            Column(Modifier.heightIn(max = 520.dp)) {
                Text("Common", style = MaterialTheme.typography.labelLarge)
                COMMON_BOARDS.forEach { b -> BoardRow(b) { fqbn = b.fqbn } }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(q, { q = it }, label = { Text("Search all boards (e.g. xiao, lolin, s3)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                if (q.length >= 2) LazyColumn(Modifier.heightIn(max = 200.dp)) { items(results) { b -> BoardRow(b) { fqbn = b.fqbn } } }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(fqbn, { fqbn = it.trim() }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text("Board id (FQBN) - add options like :CDCOnBoot=cdc") },
                    textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace))
            }
        },
        confirmButton = { TextButton(onClick = { onPick(fqbn) }, enabled = fqbn.count { it == ':' } >= 2) { Text("Use this board") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun BoardRow(b: Board, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp)) {
        Text(b.name)
        Text(b.fqbn, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun LibrariesDialog(m: ArduinoManager, onDismiss: () -> Unit) {
    val libs by m.libraries.collectAsStateWithLifecycle()
    val job by m.job.collectAsStateWithLifecycle()
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Libraries on the Pi") },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(name, { name = it }, singleLine = true, modifier = Modifier.weight(1f),
                        label = { Text("Library name, e.g. Adafruit NeoPixel") })
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { m.installLibrary(name); name = "" }, enabled = name.isNotBlank() && job?.state != "running") { Text("Install") }
                }
                Text("Progress shows in the log panel under the editor. Exact names: arduino.cc/reference/en/libraries",
                    style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                    if (libs.isEmpty()) Text("No extra libraries installed (the ESP32 core includes WiFi, BLE, etc.)")
                    libs.forEach { Text("• $it") }
                }
            }
        },
        confirmButton = { TextButton(onClick = { m.loadLibraries() }) { Text("Refresh") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun PortsDialog(m: ArduinoManager, onDismiss: () -> Unit) {
    val ports by m.ports.collectAsStateWithLifecycle()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Upload through the Pi's USB") },
        text = {
            Column {
                if (ports.isEmpty()) Text("No boards plugged into the Pi. Plug one in and tap Refresh.")
                ports.forEach { p ->
                    Row(Modifier.fillMaxWidth().clickable { m.uploadViaPi(p.address); onDismiss() }.padding(vertical = 10.dp)) {
                        Text(p.address, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
                        Text(p.label, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { m.loadPorts() }) { Text("Refresh") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun NameDialog(title: String, hint: String, error: String? = null, onDismiss: () -> Unit,
                       extra: @Composable () -> Unit = {}, onOk: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(text, { text = it.trim() }, singleLine = true, label = { Text(hint) }, isError = error != null)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                extra()
            }
        },
        confirmButton = { TextButton(onClick = { onOk(text) }, enabled = text.isNotBlank()) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
