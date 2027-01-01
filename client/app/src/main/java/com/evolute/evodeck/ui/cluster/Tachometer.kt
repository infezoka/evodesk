package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.core.EngineRpmCard
import com.evolute.evodeck.ui.cluster.Tachometer.COOLANT_TIMEOUT_MS
import com.evolute.evodeck.ui.cluster.Tachometer.COOLANT_WINDOW_MS
import com.evolute.evodeck.ui.cluster.Tachometer.ENGINE_OFF_HOLD_MS
import com.evolute.evodeck.ui.cluster.Tachometer.ENGINE_OFF_RPM
import com.evolute.evodeck.ui.cluster.Tachometer.ENGINE_ON_HOLD_MS
import com.evolute.evodeck.ui.cluster.Tachometer.ENGINE_ON_RPM
import com.evolute.evodeck.ui.cluster.Tachometer.LIVE_POLL_GRACE_MS
import com.evolute.evodeck.ui.cluster.Tachometer.POINTER_MAX_RPM_PER_S
import com.evolute.evodeck.ui.cluster.Tachometer.RPM_EMA_TAU_MS
import com.evolute.evodeck.ui.cluster.Tachometer.RPM_HYSTERESIS
import com.evolute.evodeck.ui.cluster.Tachometer.RPM_QUANT
import com.evolute.evodeck.ui.cluster.Tachometer.RPM_TIMEOUT_MS
import com.evolute.evodeck.ui.cluster.Tachometer.RPM_WINDOW_MS
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

data class TachometerSnapshot(
    val fresh: Boolean = false,
    val rpm: Double? = null,
    val rpmProven: Boolean? = null,
    val coolant: Double? = null,
    val brake: Boolean? = null,
    val ageMs: Long? = null,
    val live: Boolean = true,
    val sourceTimeMs: Long? = null
)

data class TachometerFrame(
    val rpm: Double? = null,
    val rpmText: String = "—",
    val engine: EngineState = EngineState.UNKNOWN,
    val coolant: Int? = null,
    val brake: Boolean? = null
) {
    enum class EngineState { UNKNOWN, OFF, ON }
}

object Tachometer {
    const val MAX_RPM = 6000.0
    const val REDLINE_RPM = 5000.0
    const val MAJOR_RPM = 1000.0
    const val MINOR_RPM = 250.0
    const val START_ANGLE = 150f
    const val SWEEP_ANGLE = 240f

    const val RPM_WINDOW_MS = 250L
    const val RPM_EMA_TAU_MS = 1000.0
    const val POINTER_MAX_RPM_PER_S = 1800.0
    const val RPM_TIMEOUT_MS = 1_500L
    const val LIVE_POLL_GRACE_MS = 0L
    const val COOLANT_WINDOW_MS = 5_000L
    const val COOLANT_TIMEOUT_MS = 8_000L
    const val ENGINE_ON_RPM = 500.0
    const val ENGINE_OFF_RPM = 300.0
    const val ENGINE_ON_HOLD_MS = 300L
    const val ENGINE_OFF_HOLD_MS = 1_000L
    const val RPM_QUANT = 50.0
    const val RPM_HYSTERESIS = 30.0

    fun angleFor(rpm: Double): Float {
        val v = if (rpm.isFinite()) rpm else 0.0
        return START_ANGLE + SWEEP_ANGLE * (v / MAX_RPM).coerceIn(0.0, 1.0).toFloat()
    }

    fun isRedline(rpm: Double?): Boolean = rpm != null && !rpm.isNaN() && rpm >= REDLINE_RPM

    fun rpmText(display: Int?): String = display?.toString() ?: "—"

    fun engineLabel(state: TachometerFrame.EngineState): String = when (state) {
        TachometerFrame.EngineState.ON -> "об/мин"
        TachometerFrame.EngineState.OFF -> "ДВС выкл"
        TachometerFrame.EngineState.UNKNOWN -> "ДВС ?"
    }

    fun flag(value: Any?): Boolean? = when (value) {
        is Boolean -> value
        is Number -> {
            val d = value.toDouble()
            if (d.isFinite()) d != 0.0 else null
        }
        else -> null
    }

    fun staticFrame(s: TachometerSnapshot): TachometerFrame {
        if (!s.fresh) return TachometerFrame()
        val age = if (s.live) s.ageMs?.coerceAtLeast(0L) ?: 0L else 0L
        val rpm = s.rpm?.takeIf {
            age <= RPM_TIMEOUT_MS && !it.isNaN() && it in 0.0..EngineRpmCard.MAX_RPM
        }
        val engine = when {
            rpm == null -> TachometerFrame.EngineState.UNKNOWN
            rpm > ENGINE_ON_RPM -> TachometerFrame.EngineState.ON
            s.rpmProven == false -> TachometerFrame.EngineState.UNKNOWN
            else -> TachometerFrame.EngineState.OFF
        }
        val coolant = s.coolant?.takeIf {
            age <= COOLANT_TIMEOUT_MS && !it.isNaN() && it in -60.0..150.0
        }?.roundToInt()
        val brake = if (age <= RPM_TIMEOUT_MS * 4) s.brake else null
        val display = rpm?.let { (it / RPM_QUANT).roundToInt() * RPM_QUANT.toInt() }
        return TachometerFrame(
            rpm = rpm,
            rpmText = rpmText(display),
            engine = engine,
            coolant = coolant,
            brake = brake
        )
    }

    fun sameFrame(a: TachometerFrame, b: TachometerFrame): Boolean {
        val rpmSame = when {
            a.rpm == null || b.rpm == null -> a.rpm == null && b.rpm == null
            else -> abs(a.rpm - b.rpm) < 0.5
        }
        return rpmSame &&
            a.rpmText == b.rpmText &&
            a.engine == b.engine &&
            a.coolant == b.coolant &&
            a.brake == b.brake
    }


    fun rpmContent(base: ClusterCardContent, frame: TachometerFrame, snapshot: TachometerSnapshot?): ClusterCardContent {
        val state = when {
            snapshot == null || !snapshot.fresh || frame.rpm == null -> EngineRpmCard.State.NO_DATA
            frame.engine == TachometerFrame.EngineState.ON -> EngineRpmCard.State.ON
            frame.engine == TachometerFrame.EngineState.OFF -> EngineRpmCard.State.OFF
            else -> EngineRpmCard.State.UNPROVEN
        }
        val text = when (state) {
            EngineRpmCard.State.NO_DATA -> ClusterCardText.NONE
            EngineRpmCard.State.ON -> frame.rpmText
            EngineRpmCard.State.OFF -> "выкл"
            EngineRpmCard.State.UNPROVEN -> frame.rpmText + "?"
        }
        val gauge = when (state) {
            EngineRpmCard.State.ON -> ClusterGauge.Gauge(
                ClusterGauge.progress(frame.rpm, 0.0, ClusterGauge.RPM_MAX, ClusterGauge.RPM_STEPS),
                ClusterGauge.Tone.ACCENT
            )
            EngineRpmCard.State.OFF -> ClusterGauge.Gauge(0f, ClusterGauge.Tone.MUTED)
            else -> ClusterGauge.NO_DATA
        }
        val glyph = ClusterGlyph.State(
            known = state == EngineRpmCard.State.ON || state == EngineRpmCard.State.OFF,
            level = gauge.progress,
            tone = gauge.tone,
            active = state == EngineRpmCard.State.ON
        )
        return base.copy(
            values = listOf(text),
            muted = state != EngineRpmCard.State.ON,
            glyph = glyph
        )
    }
}

class TachometerFilter {
    private data class Sample(val at: Long, val value: Double)

    private val rpmWindow = ArrayDeque<Sample>()
    private val coolantWindow = ArrayDeque<Sample>()
    private var rpmLastAt = -1L
    private var coolantLastAt = -1L
    private var brakeAt = -1L
    private var rpmProven: Boolean? = null
    private var live = true
    private var graceMs = 0L
    private var lastSourceTimeMs: Long? = null
    private var settledAtLastStep = true
    private var brake: Boolean? = null

    private var ema: Double? = null
    private var pointer: Double? = null
    private var lastStepAt = -1L
    private var shownRpm: Int? = null
    private var engineState = TachometerFrame.EngineState.UNKNOWN
    private var engineCandidate = TachometerFrame.EngineState.UNKNOWN
    private var engineSince = 0L
    private var coolantShown: Int? = null

    fun update(s: TachometerSnapshot, nowMs: Long) {
        if (!s.fresh) return
        live = s.live
        val hasSourceTime = s.sourceTimeMs != null
        val newSource = !live || !hasSourceTime || s.sourceTimeMs != lastSourceTimeMs
        if (live && hasSourceTime) lastSourceTimeMs = s.sourceTimeMs
        graceMs = if (live && hasSourceTime) LIVE_POLL_GRACE_MS else 0L
        val age = if (live) s.ageMs?.coerceAtLeast(0L) ?: 0L else 0L
        val sourceNow = if (live) (nowMs - age).coerceAtLeast(0L) else nowMs
        rpmProven = s.rpmProven
        brake = s.brake
        if (newSource) brakeAt = sourceNow

        if (newSource) {
            val rpm = s.rpm?.takeIf { !it.isNaN() && it in 0.0..EngineRpmCard.MAX_RPM }
            if (rpm != null) {
                if (rpmLastAt < 0L || (live && sourceNow - rpmLastAt > rpmTimeoutMs())) {
                    resetRpmSmoothing()
                    updateEngineReset()
                }
                val last = rpmWindow.lastOrNull()
                if (last == null || last.at != sourceNow || last.value != rpm) {
                    rpmWindow.addLast(Sample(sourceNow, rpm))
                }
                prune(rpmWindow, sourceNow - RPM_WINDOW_MS)
                rpmLastAt = sourceNow
            }

            val coolant = s.coolant?.takeIf { !it.isNaN() && it in -60.0..150.0 }
            if (coolant != null) {
                if (live && coolantLastAt >= 0L && sourceNow - coolantLastAt > coolantTimeoutMs()) {
                    coolantShown = null
                }
                val last = coolantWindow.lastOrNull()
                if (last == null || last.at != sourceNow || last.value != coolant) {
                    coolantWindow.addLast(Sample(sourceNow, coolant))
                }
                prune(coolantWindow, sourceNow - COOLANT_WINDOW_MS)
                coolantLastAt = sourceNow
            }
        }
    }

    fun step(nowMs: Long, resumeCap: Boolean = true): TachometerFrame {
        val rawDt = if (lastStepAt < 0L) 0L else (nowMs - lastStepAt).coerceAtLeast(0L)
        val dt = if (resumeCap && settledAtLastStep) rawDt.coerceAtMost(RESUME_DT_MS) else rawDt
        lastStepAt = nowMs

        val rpmValid = rpmLastAt >= 0L && rpmWindow.isNotEmpty() &&
            (!live || nowMs - rpmLastAt <= rpmTimeoutMs())
        if (!rpmValid) {
            resetRpmSmoothing()
            settledAtLastStep = true
        } else {
            val target = rpmWindow.sumOf { it.value } / rpmWindow.size
            val previousEma = ema
            var nextEma = if (previousEma == null) target else if (dt > 0L) {
                val alpha = 1.0 - exp(-dt.toDouble() / RPM_EMA_TAU_MS)
                previousEma + (target - previousEma) * alpha
            } else previousEma
            if (abs(nextEma - target) < 0.5) nextEma = target
            ema = nextEma
            val previousPointer = pointer
            var nextPointer = if (previousPointer == null) nextEma else {
                val maxDelta = POINTER_MAX_RPM_PER_S * dt.toDouble() / 1000.0
                previousPointer + (nextEma - previousPointer).coerceIn(-maxDelta, maxDelta)
            }
            if (abs(nextPointer - nextEma) < 0.5) nextPointer = nextEma
            pointer = nextPointer
            val quant = (nextEma / RPM_QUANT).roundToInt() * RPM_QUANT.toInt()
            shownRpm = shownRpm?.let { prev ->
                if (abs(nextEma - prev) >= RPM_HYSTERESIS) quant else prev
            } ?: quant
            settledAtLastStep = abs(nextEma - target) < 0.5 && abs(nextPointer - nextEma) < 0.5
        }

        updateEngine(nowMs, rpmValid)
        updateCoolant(nowMs)
        val brakeNow = if (brake == null) null
        else if (!live || (brakeAt >= 0L && nowMs - brakeAt <= brakeTimeoutMs())) brake else null
        return TachometerFrame(
            rpm = pointer,
            rpmText = Tachometer.rpmText(shownRpm),
            engine = engineState,
            coolant = coolantShown,
            brake = brakeNow
        )
    }

    fun stepStatic(nowMs: Long): TachometerFrame {
        lastStepAt = nowMs
        settledAtLastStep = true
        val rpmValid = rpmLastAt >= 0L && rpmWindow.isNotEmpty() &&
            (!live || nowMs - rpmLastAt <= rpmTimeoutMs())
        if (!rpmValid) {
            resetRpmSmoothing()
        } else {
            val target = rpmWindow.lastOrNull()?.value ?: (rpmWindow.sumOf { it.value } / rpmWindow.size)
            ema = target
            pointer = target
            val quant = (target / RPM_QUANT).roundToInt() * RPM_QUANT.toInt()
            shownRpm = shownRpm?.let { prev ->
                if (abs(target - prev) >= RPM_HYSTERESIS) quant else prev
            } ?: quant
        }
        updateEngine(nowMs, rpmValid)
        updateCoolant(nowMs)
        val brakeNow = if (brake == null) null
        else if (!live || (brakeAt >= 0L && nowMs - brakeAt <= brakeTimeoutMs())) brake else null
        return TachometerFrame(
            rpm = pointer,
            rpmText = Tachometer.rpmText(shownRpm),
            engine = engineState,
            coolant = coolantShown,
            brake = brakeNow
        )
    }

    fun isSettled(): Boolean {
        if (rpmLastAt < 0L || rpmWindow.isEmpty()) return true
        val target = rpmWindow.sumOf { it.value } / rpmWindow.size
        val e = ema ?: return false
        val p = pointer ?: return false
        return abs(e - target) < 0.5 && abs(p - e) < 0.5
    }

    fun nextDeadline(nowMs: Long): Long? {
        val deadlines = ArrayList<Long>(4)
        if (live && rpmLastAt >= 0L) {
            val d = rpmLastAt + rpmTimeoutMs() + 1
            if (d > nowMs) deadlines.add(d)
        }
        if (live && coolantLastAt >= 0L) {
            val d = coolantLastAt + coolantTimeoutMs() + 1
            if (d > nowMs) deadlines.add(d)
        }
        if (live && brakeAt >= 0L) {
            val d = brakeAt + brakeTimeoutMs() + 1
            if (d > nowMs) deadlines.add(d)
        }
        if (engineCandidate != TachometerFrame.EngineState.UNKNOWN && engineCandidate != engineState) {
            val hold = when (engineCandidate) {
                TachometerFrame.EngineState.ON -> ENGINE_ON_HOLD_MS
                TachometerFrame.EngineState.OFF -> ENGINE_OFF_HOLD_MS
                else -> 0L
            }
            val d = engineSince + hold
            if (d > nowMs) deadlines.add(d)
        }
        return deadlines.minOrNull()
    }

    fun reset() {
        rpmWindow.clear()
        coolantWindow.clear()
        rpmLastAt = -1L
        coolantLastAt = -1L
        brakeAt = -1L
        lastSourceTimeMs = null
        rpmProven = null
        brake = null
        resetRpmSmoothing()
        updateEngineReset()
        coolantShown = null
        settledAtLastStep = true
    }

    private fun resetRpmSmoothing() {
        rpmWindow.clear()
        rpmLastAt = -1L
        ema = null
        pointer = null
        shownRpm = null
    }

    private fun updateEngineReset() {
        engineState = TachometerFrame.EngineState.UNKNOWN
        engineCandidate = TachometerFrame.EngineState.UNKNOWN
        engineSince = 0L
    }

    private fun updateEngine(nowMs: Long, rpmValid: Boolean) {
        val current = if (rpmValid) rpmWindow.lastOrNull()?.value else null
        val desired = when {
            current == null -> TachometerFrame.EngineState.UNKNOWN
            current > ENGINE_ON_RPM -> TachometerFrame.EngineState.ON
            current < ENGINE_OFF_RPM -> TachometerFrame.EngineState.OFF
            else -> engineState
        }
        if (desired != engineCandidate) {
            engineCandidate = desired
            engineSince = nowMs
        }
        if (desired == TachometerFrame.EngineState.UNKNOWN) {
            engineState = TachometerFrame.EngineState.UNKNOWN
            engineSince = 0L
            return
        }
        val hold = when (desired) {
            TachometerFrame.EngineState.ON -> ENGINE_ON_HOLD_MS
            TachometerFrame.EngineState.OFF -> ENGINE_OFF_HOLD_MS
            else -> 0L
        }
        if (nowMs - engineSince >= hold) {
            engineState = if (desired == TachometerFrame.EngineState.OFF && rpmProven == false) {
                TachometerFrame.EngineState.UNKNOWN
            } else desired
        }
    }

    private fun updateCoolant(nowMs: Long) {
        val valid = coolantLastAt >= 0L && coolantWindow.isNotEmpty() &&
            (!live || nowMs - coolantLastAt <= coolantTimeoutMs())
        if (!valid) {
            coolantShown = null
            return
        }
        val avg = coolantWindow.sumOf { it.value } / coolantWindow.size
        val rounded = avg.roundToInt()
        coolantShown = coolantShown?.let { prev ->
            if (abs(avg - prev) >= 1.0) rounded else prev
        } ?: rounded
    }

    private val RESUME_DT_MS: Long get() = 100L
    private fun rpmTimeoutMs(): Long = RPM_TIMEOUT_MS + graceMs
    private fun coolantTimeoutMs(): Long = COOLANT_TIMEOUT_MS + graceMs
    private fun brakeTimeoutMs(): Long = RPM_TIMEOUT_MS * 4 + graceMs

    private fun prune(window: ArrayDeque<Sample>, minAt: Long) {
        while (window.isNotEmpty() && window.first().at < minAt) window.removeFirst()
    }
}
