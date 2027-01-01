package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.core.EngineRpmCard
import com.evolute.evodeck.core.EngineSignals
import com.evolute.evodeck.core.RangeSignals
import com.evolute.evodeck.ui.cluster.ClusterWidget.Kind
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Значки карточек приборки: что показать и что движется. Чистая логика без Android; рисует [ClusterGlyphPainter].
 *
 * Язык — как у штатной графики рядом: сплошной белый силуэт, один цветной живой элемент, без контуров-украшений и
 * свечения. Движение отвечает только на вопрос «идёт ли процесс и куда»: заряд поднимается, энергия бежит в сторону
 * расхода или батареи, поршень ходит при работающем ДВС. Уровни, дуги и стрелки меняются лишь с новыми данными.
 */
object ClusterGlyph {

    /** Нет типа — нет значка: двери рисует [DoorStatusPainter], медиа убрана. */
    fun has(kind: Kind): Boolean = kind != Kind.DOORS && kind != Kind.MEDIA && kind != Kind.TACHO

    /**
     * Состояние значка. [level] — 0..1 или null. [flow] — направление энергии: −1 в батарею, +1 из неё, 0 — покой.
     * [active] — процесс идёт (ДВС работает, машина едет, камера впереди).
     */
    data class State(
        val known: Boolean = false,
        val level: Float? = null,
        val tone: ClusterGauge.Tone = ClusterGauge.Tone.MUTED,
        val flow: Int = 0,
        val active: Boolean = false,
        /** Минуты от полуночи, −1 — времени нет. */
        val minutes: Int = -1,
        /** 0…3 — P R N D, −1 — неизвестно. */
        val gear: Int = -1,
        val brake: BrakeLampState = BrakeLampState.UNKNOWN
    )

    val NO_DATA = State()

    enum class Motion(val periodMs: Long, val frameMs: Long) {
        /** Секундная точка по ободу часов: настоящие секунды. */
        SECONDS(60_000L, 200L),
        /** Поверхность жидкости. Средний уровень стоит на месте. */
        WAVE(7_000L, 66L),
        /** Тёплый воздух у термометра, вода под датчиком ОЖ. */
        DRIFT(6_000L, 66L),
        /** Энергия: бегущая точка, стрелки, импульс. */
        FLOW(2_600L, 50L),
        /** Вентилятор: украшение, скорость обдува не передаёт. */
        FAN(24_000L, 66L),
        /** Поршень. Темп постоянный: обороты показывает число. */
        CRANK(2_600L, 40L),
        ROAD(2_600L, 50L),
        /** Стрелки рекуперации вокруг диска. */
        REGEN(12_000L, 66L),
        /** Волны от камеры. */
        SCAN(3_000L, 66L)
    }

    /** Кадр без движения: для всех значков понятен и ничего не теряет. */
    const val STATIC_PHASE = 0.25f

    /** Движение, которое у типа бывает вообще: от него зависит переключатель «Анимация». */
    fun motionOf(kind: Kind): Motion? = when (kind) {
        Kind.CLOCK -> Motion.SECONDS
        Kind.BATTERY, Kind.FUEL -> Motion.WAVE
        Kind.TEMP, Kind.COOLANT -> Motion.DRIFT
        Kind.POWER, Kind.CONSUMPTION, Kind.ENERGY, Kind.VOLTAGE -> Motion.FLOW
        Kind.CLIMATE -> Motion.FAN
        Kind.RPM -> Motion.CRANK
        Kind.RANGE -> Motion.ROAD
        Kind.BRAKE -> Motion.REGEN
        Kind.CAMERA -> Motion.SCAN
        // Скорость и передачу крупно показывает штатная приборка: второй движущийся прибор рядом не нужен.
        Kind.SPEED, Kind.GEAR, Kind.DOORS, Kind.MEDIA, Kind.TACHO -> null
    }

    /** Движется ли значок сейчас. Нет процесса — нет и кадров. */
    fun moves(kind: Kind, s: State): Boolean = when (motionOf(kind)) {
        null -> false
        Motion.SECONDS -> s.minutes >= 0
        Motion.FLOW -> if (kind == Kind.VOLTAGE) s.known else s.flow != 0
        Motion.CRANK, Motion.ROAD, Motion.SCAN -> s.active
        Motion.REGEN -> s.brake == BrakeLampState.REGEN
        Motion.WAVE, Motion.DRIFT, Motion.FAN -> s.known
    }

    /** Фаза 0..1. У разных карточек своя, чтобы они не двигались строем; у часов — секунды минуты. */
    fun phase(kind: Kind, uptimeMs: Long, wallMs: Long): Float {
        val m = motionOf(kind) ?: return STATIC_PHASE
        val t = if (m == Motion.SECONDS) wallMs else uptimeMs + kind.ordinal * 1_700L
        return Math.floorMod(t, m.periodMs).toFloat() / m.periodMs
    }

    /** Меньше — «0 кВт»: направления нет. Тот же порог, что у подписи карточки «Энергия». */
    const val FLOW_MIN_KW = 0.5
    /** Полная дуга мощности. Корень: 10 кВт в городе уже видны, 120 на трассе ещё помещаются. */
    const val POWER_FULL_KW = 120.0

    fun flow(kw: Double?): Int = when {
        kw == null || kw.isNaN() || abs(kw) <= FLOW_MIN_KW -> 0
        kw > 0 -> 1
        else -> -1
    }

    fun powerLevel(kw: Double?): Float? = kw?.takeIf { !it.isNaN() }
        ?.let { sqrt((abs(it) / POWER_FULL_KW).coerceIn(0.0, 1.0)).toFloat() }

    fun minutes(time: String): Int {
        val p = time.split(':')
        val h = p.getOrNull(0)?.toIntOrNull() ?: return -1
        val m = p.getOrNull(1)?.toIntOrNull() ?: return -1
        return if (p.size == 2 && h in 0..23 && m in 0..59) h * 60 + m else -1
    }

    const val SPEED_FULL = 180.0

    fun state(kind: Kind, d: ClusterData): State {
        if (kind == Kind.CLOCK) return minutes(d.time).let { State(known = it >= 0, tone = ClusterGauge.Tone.ACCENT, minutes = it) }
        if (kind == Kind.CAMERA) return (d.navi.firstOrNull() ?: ClusterCardText.NONE).let {
            State(known = it != ClusterCardText.NONE, tone = ClusterGauge.Tone.WARN, active = it != ClusterCardText.NONE)
        }
        if (kind == Kind.BRAKE) return State(known = d.brake.state != BrakeLampState.UNKNOWN, brake = d.brake.state)
        if (!d.fresh) return NO_DATA
        fun of(g: ClusterGauge.Gauge) = State(known = g.progress != null, level = g.progress, tone = g.tone)
        fun plain(known: Boolean) = if (known) State(known = true, tone = ClusterGauge.Tone.ACCENT) else NO_DATA
        val soc = d.soc?.takeIf { it >= 0.0 }
        return when (kind) {
            Kind.BATTERY -> of(ClusterGauge.battery(soc)).copy(flow = if (soc == null) 0 else flow(d.powerKw))
            Kind.TEMP -> of(ClusterGauge.batteryTemp(d.cabinC))
            Kind.COOLANT -> of(ClusterGauge.coolant(d.coolant.takeIf { EngineSignals.COOLANT_VERIFIED }))
            Kind.RPM -> of(ClusterGauge.rpm(d.engineRpm, d.rpmProven))
                .copy(active = EngineRpmCard.state(d.engineRpm, d.rpmProven) == EngineRpmCard.State.ON)
            Kind.POWER, Kind.CONSUMPTION -> plain(d.powerKw?.isNaN() == false)
                .copy(level = powerLevel(d.powerKw), flow = flow(d.powerKw))
            Kind.ENERGY -> plain(d.powerKw?.isNaN() == false)
                .copy(level = ClusterGauge.battery(soc).progress, flow = flow(d.powerKw))
            Kind.VOLTAGE -> plain((d.voltage ?: 0.0) > 0)
            Kind.CLIMATE -> plain((d.climateC ?: 0.0) > 0)
            Kind.SPEED -> d.speed?.takeIf { it >= 0 }
                ?.let { plain(true).copy(level = ClusterGauge.progress(it.toDouble(), 0.0, SPEED_FULL)) } ?: NO_DATA
            Kind.GEAR -> "PRND".indexOf(d.gear.take(1)).takeIf { d.gearKnown && d.gear.isNotEmpty() && it >= 0 }
                ?.let { plain(true).copy(gear = it) } ?: NO_DATA
            Kind.RANGE -> plain(RangeSignals.formatTotal(d.range) != ClusterCardText.NONE)
                .let { if (it.known) it.copy(active = d.moving) else it }
            Kind.FUEL -> RangeSignals.fuelFraction(d.fuel)?.let { plain(true).copy(level = it) } ?: NO_DATA
            Kind.TACHO -> NO_DATA
            else -> NO_DATA
        }
    }

    /** Цвет живого элемента. У температур норма — спокойный акцент: янтарный цвет типа совпал бы с «горячо». */
    fun liveColor(kind: Kind, s: State, base: Int, p: ClusterPalette): Int = when {
        !s.known || s.tone == ClusterGauge.Tone.MUTED -> p.muted
        s.tone == ClusterGauge.Tone.WARN -> p.warn
        kind == Kind.TEMP || kind == Kind.COOLANT -> p.accent
        // Энергия возвращается в батарею — зелёный, как на штатной полосе мощности.
        s.flow < 0 -> p.ok
        else -> base
    }
}
