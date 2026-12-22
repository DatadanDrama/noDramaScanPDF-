package com.datadandrama.nodramascanpdf.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val EmeraldMain = Color(0xFF10B981)
val EmeraldDark = Color(0xFF059669)
val EmeraldDeep = Color(0xFF064E3B)
val StudioIndigo = Color(0xFF6366F1)
val StudioAmber = Color(0xFFF59E0B)
val StudioPink = Color(0xFFEC4899)
val StudioCyan = Color(0xFF06B6D4)
val StudioRed = Color(0xFFEF4444)
val StudioViolet = Color(0xFF8B5CF6)
val StudioSky = Color(0xFF0EA5E9)
val StudioBlueWord = Color(0xFF2563EB)

private val DarkPalette = darkColorScheme(
    primary = EmeraldMain,
    onPrimary = Color(0xFF052E16),
    secondary = StudioIndigo,
    background = Color(0xFF0D121D),
    surface = Color(0xFF151C2C),
    surfaceVariant = Color(0xFF1C2538),
    onBackground = Color(0xFFF8FAFC),
    onSurface = Color(0xFFF8FAFC),
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = Color(0xFF242E42)
)

private val LightPalette = lightColorScheme(
    primary = EmeraldDark,
    onPrimary = Color.White,
    secondary = StudioIndigo,
    background = Color(0xFFF4F7FA),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFEAF0F6),
    onBackground = Color(0xFF0F172A),
    onSurface = Color(0xFF0F172A),
    onSurfaceVariant = Color(0xFF64748B),
    outline = Color(0xFFDCE4EE)
)

@Composable
fun NoDramaScanTheme(darkTheme: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkPalette else LightPalette,
        content = content
    )
}
