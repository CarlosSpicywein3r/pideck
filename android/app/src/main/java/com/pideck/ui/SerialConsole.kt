package com.pideck.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Board output that follows the bottom, plus a send box with line endings. Used by USB and Bluetooth. */
@Composable
fun ColumnScope.SerialConsole(text: String, placeholder: String, onSend: (String) -> Unit) {
    var line by remember { mutableStateOf("") }
    var ending by rememberSaveable { mutableStateOf("\n") }
    val scroll = rememberScrollState()
    LaunchedEffect(text) { scroll.scrollTo(scroll.maxValue) }
    fun submit() { onSend(line + ending); line = "" }

    Surface(color = Color(0xFF0C0F12), shape = MaterialTheme.shapes.medium, modifier = Modifier.weight(1f).fillMaxWidth()) {
        SelectionContainer(Modifier.verticalScroll(scroll)) {
            Text(text.ifEmpty { placeholder }, fontFamily = FontFamily.Monospace,
                fontSize = 13.sp, color = Color(0xFFB8F5B0), modifier = Modifier.padding(12.dp))
        }
    }
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(line, { line = it }, singleLine = true, modifier = Modifier.weight(1f),
            placeholder = { Text("Send to board") },
            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onSend = { submit() }))
        listOf("" to "None", "\n" to "LF", "\r\n" to "CRLF").forEach { (e, label) ->
            FilterChip(selected = ending == e, onClick = { ending = e }, label = { Text(label) })
        }
        Button(onClick = { submit() }, modifier = Modifier.height(56.dp)) { Text("Send") }
    }
}
