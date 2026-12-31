package com.duallink.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DualLinkDarkColors = darkColorScheme(
    primary = Color(0xFF4F9CF9),
    secondary = Color(0xFF2DD4BF),
    tertiary = Color(0xFFF59E0B),
    background = Color(0xFF0B1120),
    surface = Color(0xFF111827),
    surfaceVariant = Color(0xFF1F2937),
    onPrimary = Color(0xFF061325),
    onSecondary = Color(0xFF042F2E),
    onBackground = Color(0xFFF3F4F6),
    onSurface = Color(0xFFF3F4F6),
    onSurfaceVariant = Color(0xFF9CA3AF),
    error = Color(0xFFF87171)
)

@Composable
fun DualLinkTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DualLinkDarkColors,
        content = content
    )
}
