package com.evolute.evodeck.ui.cluster

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.withFrameMillis
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Та же орбита, что и в native-слое: Compose Canvas вызывает общий [ClusterOrbitPainter],
 * поэтому превью (ClusterActivity, редактор) совпадает с приборкой.
 *
 * Reduced motion: [MotionDurationScale] из контекста композиции (Compose берёт его из
 * Settings.Global.ANIMATOR_DURATION_SCALE) и, на всякий случай, ValueAnimator.areAnimatorsEnabled().
 * При 0 — статичный кадр, проверка раз в секунду. [animated] = false — цикла нет вовсе.
 * Фаза пишется в state и читается только в draw — рекомпозиций на кадр нет.
 */
@Composable
fun ClusterOrbitIcon(
    style: ClusterOrbit.Style,
    gauge: ClusterOrbit.Gauge?,
    orbitColor: Int,
    modifier: Modifier = Modifier,
    animated: Boolean = true,
    phaseOffsetMs: Long = 0L,
    palette: OrbitPalette = OrbitPalette.DEFAULT,
    /** Ширина в пикселях приборки: рисуем в них и масштабируем, чтобы толщина линий совпала со слоем. */
    logicalWidth: Float? = null
) {
    val painter = remember { ClusterOrbitPainter() }
    val phase = remember { mutableFloatStateOf(ClusterOrbit.STATIC_PHASE) }
    val radius = remember { mutableFloatStateOf(0f) }

    if (animated) {
        val owner = androidx.compose.ui.platform.LocalLifecycleOwner.current
        LaunchedEffect(style, phaseOffsetMs, owner) {
            val period = ClusterOrbit.periodMs(style)
            // withFrameMillis в ON_STOP на ГУ сам не замирает (docs/CPU-LOAD.md) — гейт явный.
            owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                while (isActive) {
                    withFrameMillis {
                        phase.floatValue = ClusterOrbit.phase(SystemClock.uptimeMillis(), period, phaseOffsetMs)
                    }
                    delay(ClusterOrbit.frameIntervalMs(radius.floatValue, period))
                }
            }
        }
    }

    Canvas(
        modifier.onSizeChanged {
            radius.floatValue = ClusterOrbit.orbitRadiusPx(style, it.width.toFloat(), it.height.toFloat())
        }
    ) {
        val p = if (animated) phase.floatValue else ClusterOrbit.STATIC_PHASE
        drawIntoCanvas {
            val c = it.nativeCanvas
            val k = if (logicalWidth != null && logicalWidth > 0f) size.width / logicalWidth else 1f
            c.save()
            c.scale(k, k)
            painter.draw(c, size.width / k, size.height / k, style, p, gauge, orbitColor, palette)
            c.restore()
        }
    }
}
