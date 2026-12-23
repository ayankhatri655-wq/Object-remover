package com.ayan.objectremover.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFFFF3B5C),
    onPrimary = Color.White,
    secondary = Color(0xFF6C63FF),
    onSecondary = Color.White,
    background = Color(0xFF0E0E12),
    onBackground = Color(0xFFF2F2F7),
    surface = Color(0xFF18181F),
    onSurface = Color(0xFFF2F2F7),
    surfaceVariant = Color(0xFF24242E),
    onSurfaceVariant = Color(0xFFA0A0B0)
)

@Composable
fun ObjectRemoverTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColorScheme,
        content = content
    )
}
