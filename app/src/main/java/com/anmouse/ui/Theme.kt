package com.anmouse.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object AnColors {
    val Background = Color(0xFF070A0E)
    val BackgroundTop = Color(0xFF0D141C)
    val Surface = Color(0xFF111922)
    val SurfaceRaised = Color(0xFF17222D)
    val SurfaceHigh = Color(0xFF1D2A37)
    val Border = Color(0xFF22303E)
    val BorderSoft = Color(0xFF1A2632)

    val Accent = Color(0xFFC8FF4D)
    val AccentDeep = Color(0xFF9BE015)
    val OnAccent = Color(0xFF0B1205)

    val TextPrimary = Color(0xFFF2F6F9)
    val TextSecondary = Color(0xFFA2B0BE)
    val TextMuted = Color(0xFF6E7E8E)

    val Connected = Color(0xFF57E391)
    val Warning = Color(0xFFFFBD59)
    val Danger = Color(0xFFFF7474)

    val Blue = Color(0xFF73C7FF)
}

private val AnMouseColorScheme = darkColorScheme(
    primary = AnColors.Accent,
    onPrimary = AnColors.OnAccent,
    secondary = AnColors.AccentDeep,
    onSecondary = AnColors.OnAccent,
    background = AnColors.Background,
    onBackground = AnColors.TextPrimary,
    surface = AnColors.Surface,
    onSurface = AnColors.TextPrimary,
    surfaceVariant = AnColors.SurfaceHigh,
    onSurfaceVariant = AnColors.TextSecondary,
    outline = AnColors.Border,
    error = AnColors.Danger
)

@Composable
fun AnMouseTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AnMouseColorScheme,
        content = content
    )
}
