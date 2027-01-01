package com.evolute.evodeck.ui.cluster

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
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
    val isTacho = content.kind == ClusterWidget.Kind.TACHO
    val isRpm = content.kind == ClusterWidget.Kind.RPM
    val isTach = isTacho || isRpm
    val tachFilter = remember(content.kind) { if (isTach) TachometerFilter() else null }
    val tachState = remember(content.kind) { mutableStateOf(TachometerFrame()) }
    val smoother = remember(content.kind) { WidgetSmoothing.create(content.kind) }
    val smoothValue = remember(content.kind) { mutableStateOf<Double?>(null) }
    val display = when {
        isRpm -> Tachometer.rpmContent(content, tachState.value, content.engine)
        smoother != null -> WidgetSmoothing.apply(content.kind, content, smoothValue.value)
        else -> content
    }
    val pulsing = content.kind == ClusterWidget.Kind.DOORS && DoorStatus.pulses(content.doors, animated)
    val owner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    LaunchedEffect(content.tach, content.engine, animated, owner, isTach) {
        if (!isTach || tachFilter == null) return@LaunchedEffect
        val snap = if (isRpm) content.engine ?: TachometerSnapshot() else content.tach ?: TachometerSnapshot()
        val start = SystemClock.uptimeMillis()
        tachFilter.update(snap, start)
        if (!animated) {
            tachState.value = tachFilter.step(start, resumeCap = false)
            owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                while (isActive) {
                    val now = SystemClock.uptimeMillis()
                    val next = tachFilter.step(now, resumeCap = false)
                    if (!Tachometer.sameFrame(next, tachState.value)) tachState.value = next
                    val deadline = tachFilter.nextDeadline(now) ?: break
                    delay((deadline - now).coerceAtLeast(33L))
                }
            }
            return@LaunchedEffect
        }
        tachState.value = tachFilter.step(start)
        owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (isActive) {
                val now = SystemClock.uptimeMillis()
                val next = tachFilter.step(now)
                if (!Tachometer.sameFrame(next, tachState.value)) tachState.value = next
                if (!tachFilter.isSettled()) {
                    delay(33L)
                    continue
                }
                val deadline = tachFilter.nextDeadline(now)
                if (deadline == null) break
                delay((deadline - now).coerceAtLeast(33L))
            }
        }
    }
    LaunchedEffect(content.kind, content.smooth, owner) {
        if (smoother == null) return@LaunchedEffect
        val start = SystemClock.uptimeMillis()
        smoother.update(content.smooth, start)
        smoothValue.value = smoother.value(start)
        if (smoother.nextDeadline(start) == null) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (isActive) {
                val now = SystemClock.uptimeMillis()
                val next = smoother.value(now)
                if (next != smoothValue.value) smoothValue.value = next
                val deadline = smoother.nextDeadline(now) ?: break
                delay((deadline - now).coerceAtLeast(33L))
            }
        }
    }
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
    val moves = animated && ClusterGlyph.moves(display.kind, display.glyph)
    val phase = remember { mutableFloatStateOf(ClusterGlyph.STATIC_PHASE) }
    LaunchedEffect(display.kind, display.glyph.active, display.glyph.flow, display.glyph.known, display.glyph.minutes, moves, owner) {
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
            scaled(w, h) {
                if (isTacho) painter.drawTach(it, w.toFloat(), h.toFloat(), tachState.value)
                else painter.draw(it, w.toFloat(), h.toFloat(), display, if (pulsing) pulse.floatValue else 1f)
            }
        }
        // Отдельный холст: кадры значка не перерисовывают текст.
        val art = ClusterCardStyle.layout(display, w.toFloat(), h.toFloat()).art
        if (art != null && ClusterGlyph.has(display.kind)) Canvas(Modifier.fillMaxSize()) {
            val size = minOf(art.width, art.height)
            scaled(w, h) {
                glyph.draw(
                    it, display.kind, art.left + (art.width - size) / 2f, art.top + (art.height - size) / 2f, size,
                    display.glyph, phase.floatValue, skin.kindColor(display.kind), moves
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
    val ageMs = v.receivedAtMs?.let { (android.os.SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) }
    return ClusterData(
        fresh = v.ts > 0L && (ageMs == null || ageMs < 6_000L),
        sourceAgeMs = ageMs,
        sourceTimeMs = (v.receivedAtMs ?: v.ts).takeIf { it > 0L },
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
        brakePedal = v.brakePedal,
        doors = doorState(v),
        moving = DoorStatus.moving(v.speedKmh)
    )
}
