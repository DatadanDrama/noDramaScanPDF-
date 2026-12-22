package com.datadandrama.nodramascanpdf.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val StudioBg = Color(0xFF0D121D)
val StudioCard = Color(0xFF151C2C)
val StudioCardBorder = Color(0xFF242E42)
val StudioEmerald = Color(0xFF10B981)
val StudioEmeraldDark = Color(0xFF059669)
val StudioIndigo = Color(0xFF6366F1)
val StudioTextPrimary = Color(0xFFF8FAFC)
val StudioTextSecondary = Color(0xFF94A3B8)

private val DarkColors = darkColorScheme(
    primary = StudioEmerald,
    onPrimary = Color(0xFF052E16),
    secondary = StudioIndigo,
    background = StudioBg,
    surface = StudioCard,
    onBackground = StudioTextPrimary,
    onSurface = StudioTextPrimary,
    outline = StudioCardBorder
)

@Composable
fun NoDramaScanTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColors,
        content = content
    )
}
