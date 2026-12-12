package com.pideck.modules.terminal

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pideck.core.AppContainer
import com.pideck.core.ConnState
import com.pideck.core.DeckModule

class TerminalModule(app: AppContainer) : DeckModule {
    override val id = "terminal"
    override val title = "Terminal"
    override val icon = Icons.Filled.Edit
    override val connState = app.ssh.conn

    @Composable
    override fun Screen(app: AppContainer) = TerminalScreen(app)
}

private val QUICK = listOf(
    "ls -la", "df -h", "free -h", "ip -br a",
    "systemctl status pideck-agent --no-pager", "journalctl -n 30 --no-pager", "ls /dev/tty{USB,ACM}*",
)

@Composable
private fun TerminalScreen(app: AppContainer) {
    val ssh = app.ssh
    val conn by ssh.conn.collectAsStateWithLifecycle()
    val screen by ssh.screen.collectAsStateWithLifecycle()
    val profile by app.profiles.profile.collectAsStateWithLifecycle()
    var line by remember { mutableStateOf("") }
    val vScroll = rememberScrollState()
    val connected = conn == ConnState.Connected

    LaunchedEffect(screen) { vScroll.scrollTo(vScroll.maxValue) }

    fun submit() { ssh.send(line + "\r"); line = "" }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${profile.sshUser}@${profile.host}", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            when (val c = conn) {
                is ConnState.Error -> Text(c.message, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(end = 12.dp))
                ConnState.Connecting -> CircularProgressIndicator(Modifier.size(20.dp).padding(end = 8.dp), strokeWidth = 2.dp)
                else -> Unit
            }
            OutlinedButton(onClick = { ssh.clearScreen() }) { Text("Clear") }
            Spacer(Modifier.width(8.dp))
            if (connected || conn == ConnState.Connecting) OutlinedButton(onClick = { ssh.disconnect() }) { Text("Disconnect") }
            else Button(onClick = { ssh.connect(profile) }, enabled = profile.host.isNotBlank()) { Text("Connect SSH") }
        }
        Spacer(Modifier.height(12.dp))

        Surface(color = Color(0xFF0C0F12), shape = MaterialTheme.shapes.medium, modifier = Modifier.weight(1f).fillMaxWidth()) {
            SelectionContainer(Modifier.verticalScroll(vScroll).horizontalScroll(rememberScrollState())) {
                Text(
                    screen.ifEmpty { "Press 'Connect SSH' to open a shell on the Pi." },
                    fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 17.sp,
                    color = Color(0xFFD7E3DA), softWrap = false, modifier = Modifier.padding(12.dp),
                )
            }
        }
        Spacer(Modifier.height(8.dp))

        // Special keys the on-screen keyboard can't send
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val keys = listOf(
                "Ctrl-C" to byteArrayOf(3), "Ctrl-D" to byteArrayOf(4), "Ctrl-Z" to byteArrayOf(26),
                "Esc" to byteArrayOf(27), "↑" to "\u001B[A".toByteArray(), "↓" to "\u001B[B".toByteArray(),
                "←" to "\u001B[D".toByteArray(), "→" to "\u001B[C".toByteArray(),
            )
            keys.forEach { (label, bytes) ->
                FilledTonalButton(onClick = { ssh.sendBytes(bytes) }, enabled = connected,
                    contentPadding = PaddingValues(horizontal = 14.dp)) { Text(label) }
            }
            // Tab: send what's typed so far, then Tab, so the Pi's shell can complete it
            FilledTonalButton(onClick = { ssh.send(line + "\t"); line = "" }, enabled = connected) { Text("Tab") }
            QUICK.forEach { cmd ->
                AssistChip(onClick = { ssh.send(cmd + "\r") }, label = { Text(cmd) }, enabled = connected)
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = line, onValueChange = { line = it }, singleLine = true,
                placeholder = { Text("Type a command and press Enter") },
                textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onSend = { submit() }),
                enabled = connected, modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = { submit() }, enabled = connected, modifier = Modifier.height(56.dp)) { Text("Enter") }
        }
    }
}
