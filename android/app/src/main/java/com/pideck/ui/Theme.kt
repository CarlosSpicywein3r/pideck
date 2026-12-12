package com.pideck.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Colors = darkColorScheme(
    primary = Color(0xFFC51A4A),          // Raspberry
    onPrimary = Color.White,
    primaryContainer = Color(0xFF5C0E26),
    secondary = Color(0xFF6BCB77),         // circuit-board green
    tertiary = Color(0xFFFFC857),
    background = Color(0xFF14171A),
    surface = Color(0xFF14171A),
    surfaceVariant = Color(0xFF22272C),
)

@Composable
fun PiDeckTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = Colors, content = content)
