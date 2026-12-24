package com.evolute.evodeck.ui.home

import android.animation.ValueAnimator
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoAccent2
import com.evolute.evodeck.ui.theme.EvoWarn
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/*
 * Декор главного экрана по docs/mockups/cosmic-v2.html: звёздное поле и туманность панели,
 * солнечная система в свободной части строки статуса, чёрная дыра под рейлом.
 *
 * Правила (DESIGN.md): только Canvas, без картинок и glow; декор лежит ПОД контентом панели и
 * только в свободных зонах ([DecorZones]); нет места — уменьшаем, совсем нет — не рисуем.
 *
 * Производительность:
 * - статичные слои (звёзды, орбиты, солнце) записываются один раз в отдельный graphicsLayer и
 *   перерисовываются только при смене размеров/зон;
 * - движутся только планеты и кольца чёрной дыры: время — один Long-state, читается лишь в
 *   draw-фазе → рекомпозиций на кадр нет, инвалидируются два слоя;
 * - кадры через withFrameNanos + delay(33): не чаще 30 fps, только пока Activity STARTED
 *   (repeatOnLifecycle: сам withFrameNanos в ON_STOP на ГУ НЕ замирал); в режиме правки
 *   и под диалогами — стоп;
 * - «Анимация отключена» (ANIMATOR_DURATION_SCALE = 0) → статичный кадр;
 * - в кадре нет аллокаций: кисти и точки строятся в drawWithCache.
 */

/** Свободные зоны главного экрана в координатах root; пишутся при раскладке, читаются в draw. */
@Stable
internal class DecorZones {
    /** Область панели (декор рисуется в её системе координат). */
    var panel by mutableStateOf(Rect.Zero)
    /** Пустое место в строке статуса / заголовке правки — для солнечной системы. */
    var top by mutableStateOf(Rect.Zero)
    /** Пустой низ рейла — для чёрной дыры. */
    var rail by mutableStateOf(Rect.Zero)
}

private const val FRAME_MS = 33L
/** НОК всех периодов (с), чтобы счётчик не рос бесконечно и фазы не прыгали. */
private const val CLOCK_WRAP_MS = 579_600_000L

/** Время декора, мс. Идёт только пока [running]. Системную ANIMATOR_DURATION_SCALE не учитываем:
 * на ГУ она выключена, а декор должен двигаться; отключается через настройки приложения. */
@Composable
private fun rememberDecorClock(running: Boolean): LongState {
    val clock = remember { mutableLongStateOf(0L) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(running, owner) {
        if (!running) return@LaunchedEffect
        // Проверено на ГУ (docs/CPU-LOAD.md): в ON_STOP Compose-кадры не замирают сами,
        // withFrameNanos продолжал тикать ~30 Гц за чужим приложением. Гейт явный.
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var last = -1L
            while (isActive) {
                withFrameNanos { now ->
                    if (last >= 0L) {
                        // После паузы (фон, выкл. экран) не телепортируемся: шаг не больше 100 мс.
                        val dt = ((now - last) / 1_000_000L).coerceIn(0L, 100L)
                        clock.longValue = (clock.longValue + dt) % CLOCK_WRAP_MS
                    }
                    last = now
                }
                delay(FRAME_MS)
            }
        }
    }
    return clock
}

private fun phase(ms: Long, periodS: Int, offsetS: Int = 0): Float {
    val p = periodS * 1000L
    return ((ms + offsetS * 1000L) % p).toFloat() / p
}

/** Декор панели. Кладётся первым ребёнком панели с matchParentSize. */
@Composable
internal fun PanelDecor(zones: DecorZones, running: Boolean, modifier: Modifier = Modifier) {
    val clock = rememberDecorClock(running)
    Box(modifier.onGloballyPositioned { zones.panel = it.boundsInRoot() }) {
        Spacer(Modifier.fillMaxSize().graphicsLayer().drawWithCache {
            val stars = buildStars(size, density, seed = 7L, perDp2 = 0.0002f, alpha = 0.85f)
            val rA = 520.dp.toPx()
            val rB = 460.dp.toPx()
            val nebA = Brush.radialGradient(
                listOf(Color(0x264A5FD0), Color.Transparent),
                center = Offset.Zero, radius = rA
            )
            val nebB = Brush.radialGradient(
                listOf(Color(0x2E5E3FA8), Color.Transparent),
                center = Offset.Zero, radius = rB
            )
            onDrawBehind {
                ellipseGlow(nebA, rA, Offset(size.width * 0.92f, size.height * 0.04f), 300f / 520f)
                ellipseGlow(nebB, rB, Offset(size.width * 0.04f, size.height * 1.04f), 340f / 460f)
                stars.draw(this)
            }
        })
        SolarSystem(zones, clock)
        BlackHole(zones, clock)
    }
}

/** Эллиптическое пятно туманности: круговой радиальный градиент, сжатый по вертикали. */
private fun DrawScope.ellipseGlow(brush: Brush, radius: Float, c: Offset, squash: Float) {
    translate(c.x, c.y) {
        scale(1f, squash, pivot = Offset.Zero) {
            drawCircle(brush, radius = radius, center = Offset.Zero)
        }
    }
}

// ---------------------------------------------------------------- stars

private val STAR_TINTS = arrayOf(
    Color(0xFFFFFFFF), Color(0xFFC9D4FF), Color(0xFFFFE8CC), Color(0xFFDDD2FF)
)

private class StarField(val x: FloatArray, val y: FloatArray, val r: FloatArray, val c: Array<Color>) {
    fun draw(scope: DrawScope) {
        for (i in x.indices) scope.drawCircle(c[i], r[i], Offset(x[i], y[i]))
    }
}

/** Детерминированное поле как в макете: редкие яркие звёзды + слабая «галактическая» полоса. */
private fun buildStars(size: Size, density: Float, seed: Long, perDp2: Float, alpha: Float): StarField {
    val rnd = java.util.Random(seed)
    fun r() = rnd.nextFloat()
    val w = size.width
    val h = size.height
    val n = ((w / density) * (h / density) * perDp2).roundToInt().coerceIn(0, 360)
    val m = (n * 0.6f).roundToInt()
    val xs = FloatArray(n + m)
    val ys = FloatArray(n + m)
    val rs = FloatArray(n + m)
    val cs = Array(n + m) { Color.Transparent }
    for (i in 0 until n) {
        xs[i] = r() * w
        ys[i] = r() * h
        val bright = r() > 0.94f
        rs[i] = (if (bright) 0.85f + r() * 0.55f else 0.3f + r() * 0.55f) * density
        val a = (if (bright) 0.32f + r() * 0.28f else 0.05f + r() * r() * 0.38f) * alpha
        val tint = if (r() < 0.7f) STAR_TINTS[0] else STAR_TINTS[1 + (r() * 3).toInt().coerceAtMost(2)]
        cs[i] = tint.copy(alpha = a)
    }
    for (j in 0 until m) {
        val i = n + j
        val t = r()
        val g = (r() + r() + r() - 1.5f) * 0.5f
        xs[i] = t * w + g * h * 0.12f
        ys[i] = h * (0.96f + (0.1f - 0.96f) * t) + g * h * 0.24f
        rs[i] = (0.25f + r() * 0.4f) * density
        val a = (0.035f + r() * 0.12f) * alpha
        cs[i] = (if (r() < 0.5f) STAR_TINTS[0] else STAR_TINTS[1]).copy(alpha = a)
    }
    return StarField(xs, ys, rs, cs)
}

// ---------------------------------------------------------------- solar system

private const val SOLAR_ALPHA = 0.46f
private const val SOLAR_TILT = -14f
private const val ORBIT_SQUASH = 0.295f

private class Planet(
    val rx: Float, val periodS: Int, val offsetS: Int, val radius: Float,
    val light: Color, val mid: Color
)

private val PLANETS = arrayOf(
    Planet(64f, 46, 9, 2.2f, Color(0xFFEEF2FF), Color(0xFF8E9ABF)),
    Planet(112f, 84, 30, 3.8f, Color(0xFFDCE3FF), Color(0xFF8EA6FF)),
    Planet(176f, 150, 8, 5.6f, Color(0xFFF1EAFF), Color(0xFFB79CFF)),
    Planet(352f, 300, 120, 3f, Color(0xFFE4FFF4), Color(0xFF62E6B0))
)
private val PLANET_DARK = Color(0xFF161D38)

/** Центр солнца (координаты панели) и масштаб (px на единицу макета) либо null — места нет. */
private fun solarPlacement(z: DecorZones, density: Float): Pair<Offset, Float>? {
    val top = z.top
    val panel = z.panel
    if (panel.width <= 0f || top.width < 64f * density || top.height <= 0f) return null
    val s = (top.width / (300f * density)).coerceIn(0.6f, 1f) * density
    val cx = top.right - min(top.width * 0.5f, 76f * density) - panel.left
    val cy = top.center.y - panel.top
    return Offset(cx, cy) to s
}

private fun planetBrush(p: Planet, s: Float): Brush {
    val r = p.radius * s
    return Brush.radialGradient(
        0f to p.light.copy(alpha = SOLAR_ALPHA),
        0.5f to p.mid.copy(alpha = SOLAR_ALPHA),
        1f to PLANET_DARK.copy(alpha = SOLAR_ALPHA),
        center = Offset(-0.34f * r, -0.4f * r),
        radius = 1.6f * r
    )
}

/** Точки на эллипсе примерно через [step] единиц длины дуги (в масштабе [s]). */
private fun ellipseDots(rx: Float, ry: Float, step: Float, s: Float): List<Offset> {
    val perim = PI.toFloat() * (3 * (rx + ry) - sqrt((3 * rx + ry) * (rx + 3 * ry)))
    val n = max(12, (perim / step).roundToInt())
    return List(n) { i ->
        val a = 2f * PI.toFloat() * i / n
        Offset(rx * cos(a) * s, ry * sin(a) * s)
    }
}

@Composable
private fun SolarSystem(zones: DecorZones, clock: LongState) {
    // Статичная часть: орбиты, пояс астероидов, солнце.
    Spacer(Modifier.fillMaxSize().graphicsLayer().drawWithCache {
        val place = solarPlacement(zones, density)
        if (place == null) {
            onDrawBehind { }
        } else {
            val (c, s) = place
            val a = SOLAR_ALPHA
            val orbits = floatArrayOf(64f, 112f, 176f, 352f).map { rx ->
                val ry = rx * ORBIT_SQUASH
                Triple(rx * s, ry * s, Brush.verticalGradient(
                    listOf(EvoAccent.copy(alpha = 0.14f * a), EvoAccent.copy(alpha = 0.62f * a)),
                    startY = -ry * s, endY = ry * s
                ))
            }
            val belt1 = ellipseDots(258f, 76f, 7f, s)
            val belt2 = ellipseDots(266f, 79f, 11f, s)
            val orbitStroke = Stroke(width = 1f * density)
            val sunHalo = Brush.radialGradient(
                listOf(EvoWarn.copy(alpha = 0.16f * a), EvoWarn.copy(alpha = 0f)),
                center = Offset.Zero, radius = 28f * s
            )
            val sunCore = Brush.radialGradient(
                0f to Color(0xFFFFF6E6).copy(alpha = a),
                0.55f to Color(0xFFFFDDAA).copy(alpha = a),
                1f to EvoWarn.copy(alpha = a),
                center = Offset(-1.12f * s, -1.68f * s), radius = 8.7f * s
            )
            onDrawBehind {
                withTransform({
                    translate(c.x, c.y)
                    rotate(SOLAR_TILT, pivot = Offset.Zero)
                }) {
                    orbits.forEach { (rx, ry, brush) ->
                        drawOval(brush, Offset(-rx, -ry), Size(2 * rx, 2 * ry), style = orbitStroke)
                    }
                    drawPoints(belt1, PointMode.Points, EvoAccent.copy(alpha = 0.5f * a),
                        strokeWidth = 1.4f * s, cap = StrokeCap.Round)
                    drawPoints(belt2, PointMode.Points, EvoAccent2.copy(alpha = 0.32f * a),
                        strokeWidth = 1.1f * s, cap = StrokeCap.Round)
                    drawCircle(sunHalo, 28f * s, Offset.Zero)
                    drawCircle(EvoWarn.copy(alpha = 0.22f * a), 13f * s, Offset.Zero, style = orbitStroke)
                    drawCircle(sunCore, 7f * s, Offset.Zero)
                }
            }
        }
    })
    // Движущаяся часть: планеты, луна, кольцо у третьей планеты.
    Spacer(Modifier.fillMaxSize().graphicsLayer().drawWithCache {
        val place = solarPlacement(zones, density)
        if (place == null) {
            onDrawBehind { }
        } else {
            val (c, s) = place
            val brushes = PLANETS.map { planetBrush(it, s) }
            val ringBack = Stroke(width = 0.8f * s)
            val moon = Color(0xFFEEF2FF).copy(alpha = 0.75f * SOLAR_ALPHA)
            val ringBackColor = Color(0xFFEEF2FF).copy(alpha = 0.38f * SOLAR_ALPHA)
            val ringFrontColor = Color(0xFFEEF2FF).copy(alpha = 0.55f * SOLAR_ALPHA)
            onDrawBehind {
                val ms = clock.longValue
                withTransform({
                    translate(c.x, c.y)
                    rotate(SOLAR_TILT, pivot = Offset.Zero)
                }) {
                    for (i in PLANETS.indices) {
                        val p = PLANETS[i]
                        // SVG: старт в (-rx, 0), дуга с sweep=1 → по часовой через верх.
                        val ang = PI.toFloat() * (1f + 2f * phase(ms, p.periodS, p.offsetS))
                        val px = p.rx * s * cos(ang)
                        val py = p.rx * ORBIT_SQUASH * s * sin(ang)
                        translate(px, py) {
                            if (i == 2) {
                                rotate(-18f, pivot = Offset.Zero) {
                                    drawOval(ringBackColor, Offset(-12f * s, -3.4f * s),
                                        Size(24f * s, 6.8f * s), style = ringBack)
                                    drawCircle(brushes[i], p.radius * s, Offset.Zero)
                                    drawArc(ringFrontColor, 0f, 180f, false, Offset(-12f * s, -3.4f * s),
                                        Size(24f * s, 6.8f * s), style = ringBack)
                                }
                            } else {
                                drawCircle(brushes[i], p.radius * s, Offset.Zero)
                            }
                            if (i == 1) {
                                val m = 2f * PI.toFloat() * phase(ms, 16)
                                drawCircle(moon, 1.1f * s, Offset(8.5f * s * cos(m), 8.5f * s * sin(m)))
                            }
                        }
                    }
                }
            }
        }
    })
}

// ---------------------------------------------------------------- black hole

private const val BH_ALPHA = 0.68f
private const val BH_TILT = -12f

private class Ring(val rx: Float, val ry: Float, val width: Float, val opacity: Float)

private val BH_RINGS = arrayOf(
    Ring(168f, 30f, 0.7f, 0.45f),
    Ring(118f, 21f, 1.6f, 0.9f),
    Ring(80f, 14f, 0.8f, 0.55f)
)
private val BH_DOTTED = Ring(140f, 25f, 1.1f, 0.75f)  // пунктир 1.5/6, 90 с
private val BH_DASHED = Ring(98f, 17.5f, 1f, 0.7f)    // штрих 3/5, 60 с

/** Центр и масштаб чёрной дыры в нижней части рейла; null — места нет. */
private fun blackHolePlacement(z: DecorZones, density: Float): Pair<Offset, Float>? {
    val panel = z.panel
    val rail = z.rail
    if (panel.width <= 0f || rail.width <= 0f) return null
    val free = panel.bottom - rail.top
    val k = ((free - 8f * density) / (113f * density)).coerceAtMost(1f)
    if (k < 0.45f) return null
    val s = k * density
    val cx = rail.left - panel.left + rail.width * 0.68f
    val cy = panel.height - 66f * s
    return Offset(cx, cy) to s
}

private fun diskBrush(rx: Float, s: Float): Brush = Brush.horizontalGradient(
    0f to Color(0xFFEEF2FF).copy(alpha = 0.7f),
    0.3f to EvoAccent2.copy(alpha = 0.55f),
    0.68f to EvoAccent.copy(alpha = 0.24f),
    1f to EvoAccent.copy(alpha = 0.06f),
    startX = -rx * s, endX = rx * s
)

@Composable
private fun BlackHole(zones: DecorZones, clock: LongState) {
    Spacer(Modifier.fillMaxSize().graphicsLayer().drawWithCache {
        val place = blackHolePlacement(zones, density)
        if (place == null) {
            onDrawBehind { }
        } else {
            val (c, s) = place
            val a = BH_ALPHA
            val halo = Brush.radialGradient(
                0f to EvoAccent2.copy(alpha = 0.12f * a),
                0.25f to EvoAccent2.copy(alpha = 0.12f * a),
                0.6f to Color(0xFF4A5FD0).copy(alpha = 0.05f * a),
                1f to Color(0x004A5FD0),
                center = Offset.Zero, radius = 150f * s
            )
            val core = Brush.radialGradient(
                0f to Color.Black.copy(alpha = a),
                0.8f to Color.Black.copy(alpha = a),
                0.93f to Color(0xFF03040A).copy(alpha = a),
                1f to Color(0xFF0B0F22).copy(alpha = a),
                center = Offset.Zero, radius = 47f * s
            )
            val lens = Brush.horizontalGradient(
                0f to EvoAccent2.copy(alpha = 0.6f),
                0.5f to Color(0xFFEEF2FF).copy(alpha = 0.35f),
                1f to EvoAccent.copy(alpha = 0.12f),
                startX = -58f * s, endX = 58f * s
            )
            val ringBrushes = BH_RINGS.map { diskBrush(it.rx, s) }
            val ringStrokes = BH_RINGS.map { Stroke(width = it.width * s) }
            val dottedBrush = diskBrush(BH_DOTTED.rx, s)
            val dashedBrush = diskBrush(BH_DASHED.rx, s)
            val lensOuter = Stroke(width = 0.6f * s)
            val lensInner = Stroke(width = 1.2f * s)
            val dottedN = 84
            val dashedN = 55

            fun DrawScope.rings(front: Boolean, ms: Long) {
                val start = if (front) 0f else 180f
                for (i in BH_RINGS.indices) {
                    val r = BH_RINGS[i]
                    drawArc(ringBrushes[i], start, 180f, false, Offset(-r.rx * s, -r.ry * s),
                        Size(2 * r.rx * s, 2 * r.ry * s), alpha = r.opacity * a, style = ringStrokes[i])
                }
                // Пунктир: 375 ед. смещения за 90 с ≈ 50 периодов штриха.
                val shiftDot = phase(ms, 90) * 50f
                for (j in 0 until dottedN) {
                    val ang = 2f * PI.toFloat() * (j + shiftDot) / dottedN
                    val sy = sin(ang)
                    if ((sy >= 0f) != front) continue
                    drawCircle(dottedBrush, 0.65f * s,
                        Offset(BH_DOTTED.rx * s * cos(ang), BH_DOTTED.ry * s * sy),
                        alpha = BH_DOTTED.opacity * a)
                }
                // Штрих: 320 ед. за 60 с = 40 периодов.
                val shiftDash = phase(ms, 60) * 40f
                val dashLen = 2f * PI.toFloat() * (3f / 8f) / dashedN
                for (j in 0 until dashedN) {
                    val ang = 2f * PI.toFloat() * (j + shiftDash) / dashedN
                    val sy = sin(ang)
                    if ((sy >= 0f) != front) continue
                    val ang2 = ang + dashLen
                    drawLine(dashedBrush,
                        Offset(BH_DASHED.rx * s * cos(ang), BH_DASHED.ry * s * sy),
                        Offset(BH_DASHED.rx * s * cos(ang2), BH_DASHED.ry * s * sin(ang2)),
                        strokeWidth = BH_DASHED.width * s, cap = StrokeCap.Round,
                        alpha = BH_DASHED.opacity * a)
                }
            }

            onDrawBehind {
                val ms = clock.longValue
                translate(c.x, c.y) {
                    drawCircle(halo, 150f * s, Offset.Zero)
                    rotate(BH_TILT, pivot = Offset.Zero) { rings(front = false, ms = ms) }
                    drawCircle(lens, 58f * s, Offset.Zero, alpha = 0.5f * a, style = lensOuter)
                    drawCircle(lens, 52f * s, Offset.Zero, alpha = a, style = lensInner)
                    drawCircle(core, 47f * s, Offset.Zero)
                    rotate(BH_TILT, pivot = Offset.Zero) { rings(front = true, ms = ms) }
                }
            }
        }
    })
}

// ---------------------------------------------------------------- brand + line icons

/** Логотип «орбита»: планета с наклонной орбитой и луной (как в макете и иконке приложения). */
@Composable
internal fun OrbitLogo(size: Dp, modifier: Modifier = Modifier) {
    Canvas(modifier.size(size)) {
        val k = this.size.minDimension / 30f
        val stroke = Stroke(width = 1f * k)
        translate(this.size.width / 2, this.size.height / 2) {
            rotate(-24f, pivot = Offset.Zero) {
                val tl = Offset(-13f * k, -5f * k)
                val sz = Size(26f * k, 10f * k)
                drawArc(EvoAccent.copy(alpha = 0.4f), 180f, 180f, false, tl, sz, style = stroke)
                drawCircle(EvoAccent, 5.5f * k, Offset.Zero)
                drawArc(EvoAccent.copy(alpha = 0.75f), 0f, 180f, false, tl, sz, style = stroke)
                drawCircle(EvoAccent2, 1.9f * k, Offset(10f * k, 3.2f * k))
            }
        }
    }
}

/** Линейная иконка 24×24 (обводка 1.7, круглые концы) — пути из макета cosmic-v2. */
@Composable
internal fun LineIcon(icon: Path, color: Color, size: Dp, modifier: Modifier = Modifier) {
    Spacer(modifier.size(size).drawBehind {
        val k = this.size.minDimension / 24f
        scale(k, k, pivot = Offset.Zero) {
            drawPath(icon, color, style = Stroke(width = 1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    })
}

internal object LineIcons {
    private fun svg(vararg d: String): Path = Path().apply {
        d.forEach { addPath(PathParser().parsePathString(it).toPath()) }
    }

    private fun Path.circle(cx: Float, cy: Float, r: Float) = apply { addOval(Rect(Offset(cx, cy), r)) }
    private fun Path.rrect(x: Float, y: Float, w: Float, h: Float, r: Float) =
        apply { addRoundRect(RoundRect(Rect(x, y, x + w, y + h), CornerRadius(r))) }

    val home by lazy { svg("M4 10.5 12 4l8 6.5V19a1 1 0 0 1-1 1h-4.5v-5.5h-5V20H5a1 1 0 0 1-1-1z") }
    val apps by lazy {
        Path().rrect(4f, 4f, 6.5f, 6.5f, 1.8f).rrect(13.5f, 4f, 6.5f, 6.5f, 1.8f)
            .rrect(4f, 13.5f, 6.5f, 6.5f, 1.8f).rrect(13.5f, 13.5f, 6.5f, 6.5f, 1.8f)
    }
    val tool by lazy {
        svg("M14.7 6.3a4 4 0 0 0-5.2 5.2l-5 5a1.4 1.4 0 0 0 0 2l1 1a1.4 1.4 0 0 0 2 0l5-5a4 4 0 0 0 5.2-5.2l-2.4 2.4-2.3-.3-.3-2.3z")
    }
    val sound by lazy { svg("M4 9.5h3.2L12 5.5v13l-4.8-4H4z", "M15.5 9a4 4 0 0 1 0 6", "M18 6.5a7.5 7.5 0 0 1 0 11") }
    val gauge by lazy { svg("M4.5 17a8 8 0 1 1 15 0", "M12 15l3.5-4").circle(12f, 15.2f, 1.2f) }
    val car by lazy {
        svg(
            "M3.5 15.5v-2.8l2-4.9a1.8 1.8 0 0 1 1.7-1.2h9.6a1.8 1.8 0 0 1 1.7 1.2l2 4.9v2.8a1 1 0 0 1-1 1h-15a1 1 0 0 1-1-1z",
            "M3.8 12.5h16.4M6.5 16.5v2M17.5 16.5v2"
        )
    }
    val spark by lazy { svg("M11 3.5l1.8 4.9 4.9 1.8-4.9 1.8L11 16.9l-1.8-4.9-4.9-1.8 4.9-1.8z", "M18.5 15.5v5M16 18h5") }
    val nav by lazy { svg("M12 3.5 19 20l-7-3.6L5 20z") }
    val music by lazy { svg("M9 17.5V6.2l10-2.2v11.5").circle(6.5f, 17.5f, 2.5f).circle(16.5f, 15.5f, 2.5f) }
    val phone by lazy {
        svg("M6.6 4h2.8l1.5 3.8-1.9 1.3a10.5 10.5 0 0 0 5.9 5.9l1.3-1.9 3.8 1.5v2.8a1.9 1.9 0 0 1-2 1.9A15 15 0 0 1 4.7 6a1.9 1.9 0 0 1 1.9-2z")
    }
    val cam by lazy { svg("M15.5 10.6 21 7.5v9l-5.5-3.1").rrect(3f, 7f, 12.5f, 10f, 2.2f) }
    val media by lazy { svg("M10.3 8.8v6.4l5-3.2z").circle(12f, 12f, 8.5f) }
    val play by lazy { svg("M8 5.5v13l10.5-6.5z") }
    val pause by lazy { svg("M8.5 5.5v13M15.5 5.5v13") }
    val prev by lazy { svg("M7 6v12", "M18 6.5 9 12l9 5.5z") }
    val next by lazy { svg("M17 6v12", "M6 6.5 15 12 6 17.5z") }
    val snow by lazy {
        svg("M12 3.5v17M4.6 7.75l14.8 8.5M4.6 16.25l14.8-8.5", "M9.8 5.3 12 7.2l2.2-1.9M9.8 18.7 12 16.8l2.2 1.9")
    }
    /** Сиденье в профиль: спинка, подушка и волны подогрева/обдува. */
    val seat by lazy {
        svg(
            "M9 20v-6.2c0-1.5 1-2.7 2.4-3l4.6-1V7.4a2.4 2.4 0 0 1 4.8 0v6.4a2.8 2.8 0 0 1-2.8 2.8H9",
            "M6.5 20h13",
            "M4.2 7.6c1.1-.8 2.2-.8 3.3 0M4.2 11.2c1.1-.8 2.2-.8 3.3 0"
        )
    }
    val download by lazy { svg("M12 4v10.5M7.5 10.5 12 15l4.5-4.5M5 19.5h14") }
    val power by lazy { svg("M12 3.5v8", "M7.2 6.8a7 7 0 1 0 9.6 0") }
    val shield by lazy { svg("M12 3.5 5 6.5v5c0 4.3 3 7.6 7 9 4-1.4 7-4.7 7-9v-5z", "M9 12l2 2 4-4") }
    val chevron by lazy { svg("M7 10l5 5 5-5") }
    val open by lazy { svg("M8 16 16 8M9.5 8H16v6.5") }
    val stats by lazy { svg("M5 19v-6M10 19V7M15 19v-9M20 19V4") }

    /** Иконка стандартного виджета по id (копии получают суффикс «_<время>»). */
    fun forWidget(id: String): Path? = when (id.substringBefore('_')) {
        "nav" -> nav
        "music" -> music
        "phone" -> phone
        "cams" -> cam
        "car" -> car
        "media" -> media
        "climate" -> snow
        "seat" -> seat
        "apk" -> download
        "autostart" -> power
        "perms" -> shield
        else -> null
    }
}
