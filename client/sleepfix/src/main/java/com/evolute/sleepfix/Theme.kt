package com.evolute.sleepfix

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Палитра «Космос» — та же, что в EvoDeck (ui/theme/EvoTheme.kt) и FogBrake.
// Копия вместо зависимости: SleepFix не делит код с :app.
val Bg = Color(0xFF05060D)
val Bg2 = Color(0xFF0B0F22)
val Card = Color(0xFF10152A)
val Card2 = Color(0xFF161D38)
val Line = Color(0xFF252E4E)
val Fg = Color(0xFFEEF2FF)
val Muted = Color(0xFF8E9ABF)
val Accent = Color(0xFF8EA6FF)
val OnAccent = Color(0xFF080B1A)
val Ok = Color(0xFF62E6B0)
val Warn = Color(0xFFFFC57A)
val Danger = Color(0xFFFF7E9B)

private val Colors = darkColorScheme(
    primary = Accent,
    onPrimary = OnAccent,
    background = Bg,
    onBackground = Fg,
    surface = Card,
    onSurface = Fg,
    surfaceVariant = Card2,
    onSurfaceVariant = Muted,
    outline = Line
)

@Composable
fun SleepFixTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Colors, content = content)
}
