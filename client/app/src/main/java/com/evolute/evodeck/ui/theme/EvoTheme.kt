package com.evolute.evodeck.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// Космическая палитра EvoDeck 2.0: глубокий космос, звёздная пыль, мягкая аврора.
val EvoBg = Color(0xFF05060D)
val EvoBg2 = Color(0xFF0B0F22)
val EvoRail = Color(0xFF070913)
val EvoCard = Color(0xFF10152A)
val EvoCard2 = Color(0xFF161D38)
val EvoLine = Color(0xFF252E4E)
val EvoFg = Color(0xFFEEF2FF)
val EvoMuted = Color(0xFF8E9ABF)
val EvoAccent = Color(0xFF8EA6FF)
val EvoAccent2 = Color(0xFFB79CFF)
val EvoAccentSoft = Color(0x268EA6FF)
val EvoOnAccent = Color(0xFF080B1A)
val EvoOk = Color(0xFF62E6B0)
val EvoWarn = Color(0xFFFFC57A)
val EvoDanger = Color(0xFFFF7E9B)

val EvoBgGradient = Brush.verticalGradient(listOf(EvoBg2, EvoBg))
val EvoPanelGradient = Brush.verticalGradient(
    listOf(Color(0xF20F152C), Color(0xF20A0E1E))
)
val EvoCardGradient = Brush.linearGradient(listOf(EvoCard, EvoCard2))
val EvoAurora = Brush.radialGradient(
    listOf(Color(0x334A5FD0), Color(0x145E3FA8), Color.Transparent)
)

// v2 «стекло»: полупрозрачные поверхности поверх декора панели (cosmic-v2.html).
/** Карточка виджета: EvoCard @ 90 % → EvoCard2 @ 84 %, диагональ. */
val EvoGlassGradient = Brush.linearGradient(listOf(Color(0xE610152A), Color(0xD6161D38)))
/** Чипы статуса, плашка профиля, вторичные кнопки: EvoCard @ 74 %. */
val EvoGlass = Color(0xBD10152A)
/** Рейл: плотный сверху, почти прозрачный снизу — там живёт чёрная дыра. */
val EvoRailGradient = Brush.verticalGradient(
    0f to Color(0xEB070913),
    0.62f to Color(0xB8070913),
    1f to Color(0x33070913)
)
/** Активный пункт рейла v2: заливка и граница акцента. */
val EvoAccentFill = Color(0x1F8EA6FF)
val EvoAccentEdge = Color(0x428EA6FF)

private val Colors = darkColorScheme(
    primary = EvoAccent,
    onPrimary = EvoOnAccent,
    background = EvoBg,
    onBackground = EvoFg,
    surface = EvoCard,
    onSurface = EvoFg,
    surfaceVariant = EvoCard2,
    onSurfaceVariant = EvoMuted,
    outline = EvoLine
)

private val Type = Typography(
    headlineLarge = TextStyle(fontSize = 30.sp, fontWeight = FontWeight.SemiBold),
    headlineMedium = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.SemiBold),
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 16.sp),
    bodyMedium = TextStyle(fontSize = 14.sp),
    labelLarge = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontSize = 12.sp)
)

@Composable
fun EvoTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Colors, typography = Type, content = content)
}
