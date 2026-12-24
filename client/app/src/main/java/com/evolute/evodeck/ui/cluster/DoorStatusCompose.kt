package com.evolute.evodeck.ui.cluster

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import com.evolute.evodeck.core.DoorState
import com.evolute.evodeck.core.VehicleGateway
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Тот же виджет дверей, что и в native-слое: Compose Canvas вызывает общий [DoorStatusPainter],
 * поэтому превью/редактор совпадают с приборкой. Пульсация — только если что-то открыто
 * и [animated]; яркость пишется в state и читается только в draw (без рекомпозиций на кадр).
 */
@Composable
fun DoorStatusIcon(
    state: DoorState?,
    modifier: Modifier = Modifier.fillMaxSize(),
    moving: Boolean = false,
    animated: Boolean = true,
    label: String = DoorStatus.label(state),
    note: String? = DoorStatus.note(state),
    skin: ClusterSkin = ClusterSkin.DEFAULT
) {
    val painter = remember(skin) { DoorStatusPainter(DoorPalette.of(skin)) }
    val pulse = remember { mutableFloatStateOf(1f) }
    val pulsing = DoorStatus.pulses(state, animated)

    val owner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    LaunchedEffect(pulsing, owner) {
        if (!pulsing) {
            pulse.floatValue = 1f
            return@LaunchedEffect
        }
        // withFrameMillis в ON_STOP на ГУ сам не замирает (docs/CPU-LOAD.md) — гейт явный.
        owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (isActive) {
                withFrameMillis { pulse.floatValue = DoorStatus.pulse(SystemClock.uptimeMillis()) }
                delay(DoorStatus.FRAME_MS)
            }
        }
    }

    Canvas(modifier) {
        val k = if (pulsing) pulse.floatValue else 1f
        drawIntoCanvas {
            painter.draw(
                it.nativeCanvas, size.width, size.height, state, moving, k,
                label = label, note = note
            )
        }
    }
}

/** Двери из потока VehicleGateway (основной процесс): нет данных — null. */
fun doorState(v: VehicleGateway.State): DoorState? =
    if (v.ts > 0L && v.doors.hasData) v.doors else null

/** Пример для редактора: открыта водительская дверь и багажник — виджет узнаётся сразу. */
val DOOR_PREVIEW = DoorState(fl = true, fr = false, rl = false, rr = false, trunk = true, frunk = false, locked = false)
