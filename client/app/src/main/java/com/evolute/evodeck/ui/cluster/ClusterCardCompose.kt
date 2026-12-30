package com.evolute.evodeck.ui.cluster

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.lifecycle.repeatOnLifecycle
import com.evolute.evodeck.core.GearMapper
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.climate.ClimateCalibrationRuntime
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Та же карточка, что в `:cluster`: [ClusterCardPainter] рисует её в пикселях приборки ([w]×[h] — размер окна), а
 * превью только масштабирует. Поэтому шрифты, отступы и радиусы совпадают с живым слоем.
 */
@Composable
fun ClusterCard(
    content: ClusterCardContent,
    w: Int,
    h: Int,
    animated: Boolean,
    modifier: Modifier = Modifier,
    skin: ClusterSkin = ClusterSkin.DEFAULT
) {
    val painter = remember(skin) { ClusterCardPainter(skin) }
    val pulse = remember { mutableFloatStateOf(1f) }
    val pulsing = content.kind == ClusterWidget.Kind.DOORS && DoorStatus.pulses(content.doors, animated)
    val owner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    LaunchedEffect(pulsing, owner) {
        pulse.floatValue = 1f
        if (!pulsing) return@LaunchedEffect
        // withFrameMillis в ON_STOP на ГУ сам не замирает (docs/CPU-LOAD.md) — гейт явный.
        owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (isActive) {
                withFrameMillis { pulse.floatValue = DoorStatus.pulse(SystemClock.uptimeMillis()) }
                delay(DoorStatus.FRAME_MS)
            }
        }
    }
    val moves = animated && ClusterGlyph.moves(content.kind, content.glyph)
    val phase = remember { mutableFloatStateOf(ClusterGlyph.STATIC_PHASE) }
    LaunchedEffect(content.kind, moves, owner) {
        phase.floatValue = ClusterGlyph.STATIC_PHASE
        val frame = ClusterGlyph.motionOf(content.kind)?.frameMs
        if (!moves || frame == null) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (isActive) {
                withFrameMillis {
                    phase.floatValue = ClusterGlyph.phase(content.kind, SystemClock.uptimeMillis(), System.currentTimeMillis())
                }
                delay(frame)
            }
        }
    }
    val glyph = remember(skin) { ClusterGlyphPainter(skin) }
    Box(modifier) {
        Canvas(Modifier.fillMaxSize()) {
            scaled(w, h) { painter.draw(it, w.toFloat(), h.toFloat(), content, if (pulsing) pulse.floatValue else 1f) }
        }
        // Отдельный холст: кадры значка не перерисовывают текст.
        val art = ClusterCardStyle.layout(content, w.toFloat(), h.toFloat()).art
        if (art != null && ClusterGlyph.has(content.kind)) Canvas(Modifier.fillMaxSize()) {
            val size = minOf(art.width, art.height)
            scaled(w, h) {
                glyph.draw(
                    it, content.kind, art.left + (art.width - size) / 2f, art.top + (art.height - size) / 2f, size,
                    content.glyph, phase.floatValue, skin.kindColor(content.kind), moves
                )
            }
        }
    }
}

/** Рисование в пикселях приборки [w]×[h], растянутое на холст превью. */
private inline fun DrawScope.scaled(w: Int, h: Int, draw: (android.graphics.Canvas) -> Unit) = drawIntoCanvas {
    val c = it.nativeCanvas
    c.save()
    c.scale(size.width / w, size.height / h)
    draw(c)
    c.restore()
}

/** Кадр данных из потока VehicleGateway (основной процесс) — по тем же правилам, что из vehicle.json. */
fun clusterData(v: VehicleGateway.State, time: String, featureNote: String? = null): ClusterData {
    val rpm = v.engineRpm
    val batt = v.battKw
    return ClusterData(
        fresh = v.ts > 0L,
        time = time,
        speed = v.speedKmh,
        gear = GearMapper.label(v.gearSelector, v.reverse),
        gearKnown = GearMapper.known(v.gearSelector, v.reverse),
        powerKw = batt,
        soc = v.soc,
        cabinC = ClimateCalibrationRuntime.calibration.value.apply(v.cabinTemp),
        voltage = v.voltage,
        climateC = v.climate,
        range = v.range,
        fuel = v.fuel,
        engineRpm = rpm,
        rpmProven = VehicleGateway.engineRpmProven,
        coolant = v.coolant,
        brake = brakeLampCard(v, featureNote),
        doors = doorState(v),
        moving = DoorStatus.moving(v.speedKmh)
    )
}
