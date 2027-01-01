package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.core.EngineSignals
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.roundToLong

object WidgetSmoothing {
    data class Spec(
        val windowMs: Long,
        val tauMs: Double?,
        val quant: Double,
        val hysteresis: Double,
        val timeoutMs: Long
    )

    data class Input(
        val value: Double?,
        val fresh: Boolean,
        val ageMs: Long?,
        val sourceTimeMs: Long?,
        val live: Boolean,
        val seq: Long = 0L
    )

    private val SPECS: Map<ClusterWidget.Kind, Spec> = mapOf(
        ClusterWidget.Kind.SPEED to Spec(250L, 1_000.0, 1.0, 1.0, 3_000L),
        ClusterWidget.Kind.POWER to Spec(250L, 1_000.0, 0.5, 0.5, 3_000L),
        ClusterWidget.Kind.CONSUMPTION to Spec(250L, 1_500.0, 0.1, 0.2, 5_000L),
        ClusterWidget.Kind.ENERGY to Spec(250L, 1_000.0, 0.5, 0.5, 3_000L),
        ClusterWidget.Kind.VOLTAGE to Spec(250L, 2_000.0, 1.0, 0.5, 5_000L),
        ClusterWidget.Kind.BATTERY to Spec(250L, 2_000.0, 1.0, 1.0, 8_000L),
        ClusterWidget.Kind.COOLANT to Spec(5_000L, null, 1.0, 1.0, 8_000L),
        ClusterWidget.Kind.TEMP to Spec(1_000L, 2_000.0, 0.5, 0.5, 8_000L),
        ClusterWidget.Kind.CLIMATE to Spec(1_000L, 2_000.0, 0.5, 1.0, 8_000L)
    )

    fun spec(kind: ClusterWidget.Kind): Spec? = SPECS[kind]

    fun create(kind: ClusterWidget.Kind): WidgetSmoother? =
        SPECS[kind]?.let { WidgetSmoother(it) }

    fun input(kind: ClusterWidget.Kind, d: ClusterData): Input? {
        if (kind !in SPECS) return null
        val live = d.sourceAgeMs != null
        fun inp(v: Double?) = Input(v, d.fresh, d.sourceAgeMs, d.sourceTimeMs, live, d.sourceSeq)
        fun range(v: Double?, lo: Double, hi: Double): Double? =
            v?.takeIf { it.isFinite() && it in lo..hi }
        return when (kind) {
            ClusterWidget.Kind.SPEED -> inp(range(d.speed?.toDouble(), 0.0, 400.0))
            ClusterWidget.Kind.POWER,
            ClusterWidget.Kind.CONSUMPTION,
            ClusterWidget.Kind.ENERGY -> inp(range(d.powerKw, -1_000.0, 1_000.0))
            ClusterWidget.Kind.BATTERY -> inp(range(d.soc, 0.0, 100.0))
            ClusterWidget.Kind.TEMP -> inp(range(d.cabinC, -50.0, 100.0))
            ClusterWidget.Kind.VOLTAGE -> inp(range(d.voltage, 1.0, 1_000.0))
            ClusterWidget.Kind.CLIMATE -> inp(range(d.climateC, 0.0001, 100.0))
            ClusterWidget.Kind.COOLANT -> inp(
                range(d.coolant, -60.0, 150.0)?.takeIf { EngineSignals.COOLANT_VERIFIED }
            )
            else -> null
        }
    }

    fun apply(kind: ClusterWidget.Kind, base: ClusterCardContent, value: Double?): ClusterCardContent {
        val none = ClusterCardText.NONE
        if (value == null || !value.isFinite()) {
            return base.copy(values = listOf(none), muted = true, glyph = ClusterGlyph.NO_DATA, smooth = null)
        }
        fun text(v: String, muted: Boolean = false) = base.copy(values = listOf(v), muted = muted, smooth = null)
        return when (kind) {
            ClusterWidget.Kind.SPEED -> {
                val v = value.coerceAtLeast(0.0)
                text(v.roundToInt().toString()).copy(
                    glyph = ClusterGlyph.State(
                        known = true,
                        level = ClusterGauge.progress(v, 0.0, ClusterGlyph.SPEED_FULL),
                        tone = ClusterGauge.Tone.ACCENT
                    )
                )
            }
            ClusterWidget.Kind.POWER, ClusterWidget.Kind.CONSUMPTION -> text(
                ClusterCardText.fmt("%.0f кВт", value)
            ).copy(
                glyph = ClusterGlyph.State(
                    known = true,
                    level = ClusterGlyph.powerLevel(value),
                    tone = ClusterGauge.Tone.ACCENT,
                    flow = ClusterGlyph.flow(value)
                )
            )
            ClusterWidget.Kind.ENERGY -> {
                val flow = ClusterGlyph.flow(value)
                val labels = when {
                    flow > 0 -> listOf("Расход ВВБ", "Расход")
                    flow < 0 && base.energyRegen -> listOf("Рекуперация", "Рекуп.")
                    else -> ClusterCardText.labels(ClusterWidget.Kind.ENERGY)
                }
                text(
                    ClusterCardText.fmt("%.1f кВт", if (flow == 0) 0.0 else abs(value))
                ).copy(
                    labels = labels,
                    glyph = base.glyph.copy(known = true, flow = flow)
                )
            }
            ClusterWidget.Kind.VOLTAGE -> text(
                ClusterCardText.fmt("%.0f В", value)
            ).copy(glyph = base.glyph.copy(known = true, tone = ClusterGauge.Tone.ACCENT))
            ClusterWidget.Kind.BATTERY -> {
                val g = ClusterGauge.battery(value)
                text(ClusterCardText.fmt("%.0f%%", value.coerceIn(0.0, 100.0))).copy(
                    glyph = ClusterGlyph.State(
                        known = g.progress != null,
                        level = g.progress,
                        tone = g.tone,
                        flow = base.glyph.flow
                    )
                )
            }
            ClusterWidget.Kind.TEMP -> {
                val g = ClusterGauge.batteryTemp(value)
                text(ClusterCardText.fmt("%.0f°C", value)).copy(
                    glyph = ClusterGlyph.State(known = g.progress != null, level = g.progress, tone = g.tone)
                )
            }
            ClusterWidget.Kind.CLIMATE -> text(
                ClusterCardText.fmt("%.0f°C", value)
            ).copy(glyph = ClusterGlyph.State(known = true, tone = ClusterGauge.Tone.ACCENT))
            ClusterWidget.Kind.COOLANT -> {
                val s = EngineSignals.formatCoolant(value).let { if (it == "-") none else it.replace('-', '−') }
                val g = ClusterGauge.coolant(value)
                text(s, muted = s == none).copy(
                    glyph = ClusterGlyph.State(known = g.progress != null, level = g.progress, tone = g.tone)
                )
            }
            else -> base
        }
    }
}

class WidgetSmoother(private val spec: WidgetSmoothing.Spec) {
    private data class Sample(val at: Long, val value: Double)

    private val window = ArrayDeque<Sample>()
    private var lastAt = -1L
    private var lastStepAt = -1L
    private var lastSourceTimeMs: Long? = null
    private var lastSeq = 0L
    private var live = true
    private var ema: Double? = null
    private var shown: Double? = null

    fun update(input: WidgetSmoothing.Input?, nowMs: Long) {
        if (input == null || !input.fresh) {
            reset()
            return
        }
        live = input.live
        val hasSeq = input.seq > 0L
        if (live && hasSeq && lastSeq > 0L && input.seq <= lastSeq) return
        val hasSourceTime = input.sourceTimeMs != null
        val newSource = when {
            !live -> true
            hasSeq -> true
            hasSourceTime -> input.sourceTimeMs != lastSourceTimeMs
            else -> true
        }
        if (live && hasSeq) lastSeq = input.seq
        if (live && hasSourceTime) lastSourceTimeMs = input.sourceTimeMs
        if (!newSource) return
        val age = if (live) input.ageMs?.coerceAtLeast(0L) ?: 0L else 0L
        val sourceNow = if (live) (nowMs - age).coerceAtLeast(0L) else nowMs
        val v = input.value?.takeIf { it.isFinite() } ?: return
        if (lastAt < 0L || (live && sourceNow - lastAt > spec.timeoutMs)) {
            window.clear()
            ema = null
            shown = null
        }
        val last = window.lastOrNull()
        if (last == null || last.at != sourceNow || last.value != v) {
            window.addLast(Sample(sourceNow, v))
        }
        while (window.isNotEmpty() && window.first().at < sourceNow - spec.windowMs) window.removeFirst()
        lastAt = sourceNow
    }

    fun value(nowMs: Long): Double? {
        val dt = if (lastStepAt < 0L) 0L else (nowMs - lastStepAt).coerceAtLeast(0L)
        lastStepAt = nowMs
        val valid = lastAt >= 0L && window.isNotEmpty() && (!live || nowMs - lastAt <= spec.timeoutMs)
        if (!valid) {
            reset()
            return null
        }
        val target = window.sumOf { it.value } / window.size
        val tau = spec.tauMs
        var nextEma = when {
            ema == null || tau == null -> target
            dt <= 0L -> ema!!
            else -> ema!! + (target - ema!!) * (1.0 - exp(-dt.toDouble() / tau))
        }
        if (abs(nextEma - target) < 0.05) nextEma = target
        val quant = (nextEma / spec.quant).roundToLong() * spec.quant
        val nextShown = shown?.let { prev ->
            if (abs(nextEma - prev) >= spec.hysteresis) quant else prev
        } ?: quant
        ema = nextEma
        shown = nextShown
        return nextShown
    }

    fun nextDeadline(nowMs: Long): Long? {
        if (!live || lastAt < 0L || window.isEmpty()) return null
        val d = lastAt + spec.timeoutMs + 1
        return if (d > nowMs) d else null
    }

    fun reset() {
        window.clear()
        lastAt = -1L
        lastStepAt = -1L
        lastSourceTimeMs = null
        lastSeq = 0L
        live = true
        ema = null
        shown = null
    }
}
