package com.pideck.modules.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pideck.core.AppContainer
import com.pideck.core.DeckModule
import com.pideck.core.PiProfile
import kotlinx.coroutines.launch

class SettingsModule : DeckModule {
    override val id = "settings"
    override val title = "Settings"
    override val icon = Icons.Filled.Settings

    @Composable
    override fun Screen(app: AppContainer) = SettingsScreen(app)
}

@Composable
private fun SettingsScreen(app: AppContainer) {
    val saved by app.profiles.profile.collectAsStateWithLifecycle()
    var host by remember(saved) { mutableStateOf(saved.host) }
    var agentPort by remember(saved) { mutableStateOf(saved.agentPort.toString()) }
    var token by remember(saved) { mutableStateOf(saved.agentToken) }
    var sshPort by remember(saved) { mutableStateOf(saved.sshPort.toString()) }
    var sshUser by remember(saved) { mutableStateOf(saved.sshUser) }
    var sshPass by remember(saved) { mutableStateOf(saved.sshPassword) }
    var vncPort by remember(saved) { mutableStateOf(saved.vncPort.toString()) }
    var vncUser by remember(saved) { mutableStateOf(saved.vncUser) }
    var vncPass by remember(saved) { mutableStateOf(saved.vncPassword) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun current() = PiProfile(
        host = host.trim(), agentPort = agentPort.toIntOrNull() ?: 8765, agentToken = token.trim(),
        sshPort = sshPort.toIntOrNull() ?: 22, sshUser = sshUser.trim(), sshPassword = sshPass,
        vncPort = vncPort.toIntOrNull() ?: 5900, vncUser = vncUser.trim(), vncPassword = vncPass,
    )

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp).widthIn(max = 640.dp)) {
        Text("Raspberry Pi", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(4.dp))
        Text("Use the Pi's IP address if 'raspberrypi.local' doesn't resolve - Android 7 has patchy .local support.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(16.dp))
        Field("Host / IP address", host) { host = it }

        Text("Agent (dashboard)", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 20.dp, bottom = 8.dp))
        Field("Agent port", agentPort, KeyboardType.Number) { agentPort = it }
        Field("Agent token (printed by install.sh)", token) { token = it }

        Text("SSH (terminal)", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 20.dp, bottom = 8.dp))
        Field("SSH port", sshPort, KeyboardType.Number) { sshPort = it }
        Field("Username", sshUser) { sshUser = it }
        Field("Password", sshPass, KeyboardType.Password, secret = true) { sshPass = it }

        Text("Desktop (VNC)", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 20.dp, bottom = 8.dp))
        Field("VNC port", vncPort, KeyboardType.Number) { vncPort = it }
        Field("Username (blank = SSH username)", vncUser) { vncUser = it }
        Field("Password (blank = SSH password)", vncPass, KeyboardType.Password, secret = true) { vncPass = it }

        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = {
                app.profiles.save(current())
                message = "Saved."
                app.agent.connect(app.profiles.profile.value)
            }) { Text("Save & connect") }
            OutlinedButton(onClick = {
                message = "Testing…"
                scope.launch { message = app.agent.ping(current()).fold({ it }, { "Can't reach agent: ${it.message}" }) }
            }) { Text("Test agent") }
            OutlinedButton(onClick = { app.profiles.forgetHostKeys(); message = "Forgot saved SSH host keys and VNC certificates." }) {
                Text("Forget host keys")
            }
        }
        message?.let { Text(it, modifier = Modifier.padding(top = 12.dp)) }
    }
}

@Composable
private fun Field(
    label: String, value: String, type: KeyboardType = KeyboardType.Text,
    secret: Boolean = false, onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false),
        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    )
}
