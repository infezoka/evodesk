package com.evolute.evodeck.ui.cluster

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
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
    BoxWithConstraints(modifier) {
        Canvas(Modifier.fillMaxSize()) {
            drawIntoCanvas {
                val c = it.nativeCanvas
                c.save()
                c.scale(size.width / w, size.height / h)
                painter.draw(c, w.toFloat(), h.toFloat(), content, if (pulsing) pulse.floatValue else 1f)
                c.restore()
            }
        }
        val style = ClusterOrbit.styleFor(content.kind)
        val box = when (style) {
            ClusterOrbit.Style.HALO -> ClusterCardStyle.Box(0f, 0f, w.toFloat(), h.toFloat())
            ClusterOrbit.Style.ICON -> ClusterCardStyle.layout(content.kind, w.toFloat(), h.toFloat()).art
            null -> null
        }
        if (style != null && box != null) {
            val k = maxWidth / w
            ClusterOrbitIcon(
                style, content.gauge, skin.kindColor(content.kind),
                Modifier.offset(k * box.left, k * box.top).size(k * box.width, k * box.height),
                animated = animated,
                phaseOffsetMs = ClusterOrbit.phaseOffsetMs(content.kind),
                palette = OrbitPalette.of(skin),
                logicalWidth = box.width
            )
        }
    }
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
