package com.evolute.evodeck.core.climate

import android.content.Context
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.VehicleGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

/** Условия, при которых сделан замер или идёт работа. null — неизвестно. [fan] — ступень карточки (сырое + 1). */
data class ClimateCondition(val power: Boolean? = null, val fan: Int? = null, val ac: Boolean? = null) {
    val label: String
        get() = when (power) {
            null -> "условия неизвестны"
            false -> "климат выключен"
            true -> "климат включён, вентилятор ${fan ?: "?"}, A/C ${acLabel(ac)}"
        }

    companion object {
        fun of(state: ClimateState) = ClimateCondition(state.power, state.fan, state.ac)

        internal fun acLabel(ac: Boolean?) = when (ac) { true -> "вкл"; false -> "выкл"; null -> "?" }

        /** По потоку машины в этом процессе; нет данных — всё неизвестно. */
        fun current(): ClimateCondition = runCatching {
            of(ClimateSignals.fromRaw(VehicleGateway.state.value.raw, 0L))
        }.getOrDefault(ClimateCondition())
    }
}

/** Замер внешним термометром: сырое `0x216004b0` и температура салона в тот же момент. */
data class CabinPoint(
    val raw: Double,
    val real: Double,
    val atMs: Long = 0L,
    val condition: ClimateCondition = ClimateCondition()
) {
    val errorC: Double get() = raw - real
}

/** Что сейчас происходит в машине. В файл калибровки не пишется. */
data class ClimateLive(
    val condition: ClimateCondition = ClimateCondition(),
    /** Последняя уставка, ушедшая в HVAC из EvoDeck, и компенсация внутри неё. */
    val sentWireC: Double? = null,
    val sentLoopC: Double = 0.0,
    /** Растёт, когда замер устарел или режим сменился: экран пересчитывается без нового показания датчика. */
    val revision: Int = 0
)

/** Слой 1 — цифра салона на экране. На команды не влияет. */
data class DisplayCorrection(
    val source: Source,
    val errorC: Double,
    val points: List<CabinPoint> = emptyList(),
    /** Замер свежий, но ошибка плывёт или сменились вентилятор/A/C: цифра примерная. */
    val approximate: Boolean = false,
    /** Сколько прошло с последнего замера, мс. */
    val ageMs: Long = 0L
) {
    enum class Source { NONE, MANUAL, MEASURED, STALE, OTHER_MODE }

    /** Применяется ли поправка сейчас. */
    val applied: Boolean get() = source == Source.MANUAL || source == Source.MEASURED
}

/** Слой 2 — прибавка к уставке, уходящей в HVAC. На показ салона не влияет. */
data class LoopCompensation(val reason: Reason, val errorC: Double? = null, val points: List<CabinPoint> = emptyList()) {
    enum class Reason(val text: String) {
        APPLIED("вкл"),
        OFF("выкл"),
        NO_DATA("нет данных о климате"),
        CLIMATE_OFF("климат выключен"),
        NO_POINTS("нет замеров при включённом климате"),
        STALE("последний замер старше ${ClimateCalibration.FRESH_MS / 60_000} минут"),
        OTHER_CONDITIONS("сейчас не те вентилятор или A/C, что при замерах"),
        FEW_POINTS("мало замеров в этих условиях"),
        SHORT_SPAN("замеры охватывают меньше ${ClimateCalibration.MIN_SPAN_MS / 60_000} минут"),
        SPREAD("ошибка датчика плывёт, замеры расходятся"),
        ZERO("датчик верен, поправлять нечего")
    }

    val applied: Boolean get() = reason == Reason.APPLIED

    /** Прибавка к уставке, °C. */
    val compensationC: Double get() = if (applied) errorC ?: 0.0 else 0.0
}

/**
 * Калибровка датчика температуры в салоне по внешнему термометру: `E = T_raw − T_real`.
 *
 * E зависит от режима и плывёт внутри него (машина, 2026-12-23: +2,5 °C при выключенном климате, при работающем
 * +4,7 → +8,5 за 50 минут), поэтому замер помнит условия и годен [FRESH_MS]. Замеры читают два независимых потребителя, друг через друга они не проходят:
 * - [display] — поправка показа. Берёт свежие замеры того же режима (вкл/выкл) либо ручную поправку [offsetC];
 * - [loop] — компенсация уставки. Только при [loopEnabled] и только если текущие условия совпадают с условиями
 *   замеров, последний свежий, их достаточно и ошибка не плывёт. Ручную поправку показа не использует.
 */
data class ClimateCalibration(
    /** Ручная поправка показа; при замерах — запасное значение для старых сборок. */
    val offsetC: Double = 0.0,
    val loopEnabled: Boolean = false,
    val points: List<CabinPoint> = emptyList(),
    /** Показ поправлен вручную поверх замеров; замеры остаются для компенсации. */
    val manualDisplay: Boolean = false,
    val live: ClimateLive = ClimateLive()
) {
    /** Поправка показа для условий [at]. */
    fun display(
        at: ClimateCondition = live.condition,
        nowMs: Long = System.currentTimeMillis()
    ): DisplayCorrection {
        val known = points.filter { it.condition.power != null }
        if (manualDisplay || known.isEmpty()) {
            return if (offsetC == 0.0) DisplayCorrection(DisplayCorrection.Source.NONE, 0.0)
            else DisplayCorrection(DisplayCorrection.Source.MANUAL, 0.0 - offsetC)
        }
        val same = known.filter { it.condition.power == at.power }
        if (same.isEmpty()) {
            val last = known.last()
            return DisplayCorrection(DisplayCorrection.Source.OTHER_MODE, groupError(listOf(last)), listOf(last), ageMs = nowMs - last.atMs)
        }
        val last = same.last()
        val fresh = same.filter { isFresh(it, nowMs) }
        if (fresh.isEmpty()) {
            return DisplayCorrection(DisplayCorrection.Source.STALE, groupError(listOf(last)), listOf(last), ageMs = nowMs - last.atMs)
        }
        // Замеры сходятся — медиана; ошибка плывёт — верен только последний.
        val drifts = spread(fresh) > MAX_SPREAD + 1e-9
        val newest = fresh.last()
        val moved = at.power == true && (newest.condition.fan != at.fan || newest.condition.ac != at.ac)
        return DisplayCorrection(
            DisplayCorrection.Source.MEASURED, groupError(if (drifts) listOf(newest) else fresh), fresh,
            approximate = drifts || moved, ageMs = nowMs - newest.atMs
        )
    }

    /** Компенсация уставки для условий [at]; [enabled] = true покажет, готова ли она, при выключенном тумблере. */
    fun loop(
        at: ClimateCondition = live.condition,
        nowMs: Long = System.currentTimeMillis(),
        enabled: Boolean = loopEnabled
    ): LoopCompensation {
        fun no(r: LoopCompensation.Reason, p: List<CabinPoint> = emptyList()) =
            LoopCompensation(r, if (p.isEmpty()) null else groupError(p), p)
        if (!enabled) return no(LoopCompensation.Reason.OFF)
        if (at.power == null) return no(LoopCompensation.Reason.NO_DATA)
        if (!at.power) return no(LoopCompensation.Reason.CLIMATE_OFF)
        val on = points.filter { it.condition.power == true }
        if (on.isEmpty()) return no(LoopCompensation.Reason.NO_POINTS)
        val same = on.filter { nowMs - it.atMs in -CLOCK_SLACK_MS..MAX_AGE_DAYS * DAY_MS }.filter { it.condition.ac != null && it.condition.ac == at.ac && it.condition.fan != null }
        val fans = same.mapNotNull { it.condition.fan }
        if (same.isEmpty() || at.fan == null || at.fan !in fans.min()..fans.max()) {
            return no(LoopCompensation.Reason.OTHER_CONDITIONS, same.ifEmpty { on })
        }
        return when {
            !isFresh(same.last(), nowMs) -> no(LoopCompensation.Reason.STALE, same)
            same.size < MIN_LOOP_POINTS -> no(LoopCompensation.Reason.FEW_POINTS, same)
            same.maxOf { it.atMs } - same.minOf { it.atMs } < MIN_SPAN_MS -> no(LoopCompensation.Reason.SHORT_SPAN, same)
            spread(same) > MAX_SPREAD + 1e-9 -> no(LoopCompensation.Reason.SPREAD, same)
            groupError(same) == 0.0 -> no(LoopCompensation.Reason.ZERO, same)
            else -> no(LoopCompensation.Reason.APPLIED, same)
        }
    }

    /** E, по которой поправлен показ сейчас; 0 — показ не поправлен. */
    val errorC: Double get() = display().let { if (it.applied) it.errorC else 0.0 }

    val displayOffsetC: Double get() = 0.0 - errorC

    /** Прибавка к уставке прямо сейчас. */
    val loopCompensationC: Double get() = loop().compensationC

    /** Разброс E у замеров текущего режима. */
    val spreadC: Double get() = spread(points.filter { it.condition.power == live.condition.power })

    val steady: Boolean get() = spreadC <= MAX_SPREAD + 1e-9

    /** Только показ: сырое минус ошибка своего режима. */
    fun apply(raw: Double?): Double? =
        raw?.takeIf { it.isFinite() }?.let { (it - errorC).coerceIn(MIN_RAW, MAX_RAW) }

    /** Поправка показа вручную. Замеры не трогает — компенсация уставки от неё не меняется. */
    fun withOffset(next: Double): ClimateCalibration = copy(offsetC = next, manualDisplay = true).validated()

    /** Добавить замер в условиях [at]. null — замер негоден ([measureError]). */
    fun withPoint(
        raw: Double?,
        real: Double?,
        atMs: Long,
        at: ClimateCondition = live.condition
    ): ClimateCalibration? {
        if (raw == null || real == null || measureError(raw, real) != null) return null
        // Замеры прежней сборки без условий смешаны из разных режимов — дальше не нужны.
        val next = points.filter { it.condition.power != null } + CabinPoint(raw, real, atMs, at)
        val same = next.filter { it.condition.power == at.power }.takeLast(MAX_POINTS)
        return copy(offsetC = 0.0 - groupError(same), points = next, manualDisplay = false).validated()
    }

    fun validated(): ClimateCalibration {
        val good = points.filter { measureError(it.raw, it.real) == null }
        // Лимит на режим: замеры на ходу не вытесняют замеры при выключенном климате.
        val keep = good.groupBy { it.condition.power }.values.flatMap { it.takeLast(MAX_POINTS) }.toSet()
        return copy(
            offsetC = if (!offsetC.isFinite()) 0.0
            else (Math.round(offsetC / STEP).toDouble() * STEP).coerceIn(MIN_OFFSET, MAX_OFFSET),
            points = good.filter { it in keep },
            manualDisplay = manualDisplay && good.isNotEmpty()
        )
    }

    companion object {
        const val MIN_OFFSET = -10.0
        const val MAX_OFFSET = 10.0
        const val STEP = 0.5
        /** Меньше — неотличимо от погрешности датчика и термометра. */
        const val MIN_ERROR = 1.0
        /**
         * Больший разброс при одинаковых условиях не объяснить шагом датчика (1 °C) и термометром (0,5 °C):
         * ошибка плывёт, постоянная прибавка к уставке не годится.
         */
        const val MAX_SPREAD = 1.5
        /** Замеров на каждый режим (вкл/выкл). */
        const val MAX_POINTS = 5
        const val MIN_LOOP_POINTS = 3
        /**
         * 23.12 ошибка выросла на 2 °C за 41 минуту при тех же вентиляторе и A/C. За 10 минут такой рост не виден
         * (около 0,5 °C), за 40 он выходит за [MAX_SPREAD].
         */
        const val MIN_SPAN_MS = 40 * 60_000L
        /** Сколько замер описывает текущую ошибку: 23.12 за первые 10 минут она ушла на 1,5–1,8 °C. */
        const val FRESH_MS = 15 * 60_000L
        private const val CLOCK_SLACK_MS = 60_000L
        const val MAX_AGE_DAYS = 30L
        private const val DAY_MS = 86_400_000L
        private const val MIN_RAW = -40.0
        private const val MAX_RAW = 85.0

        /** Время из будущего — часы сбивались, возраст неизвестен. */
        private fun isFresh(p: CabinPoint, nowMs: Long) = nowMs - p.atMs in -CLOCK_SLACK_MS..FRESH_MS

        /** Медиана E по группе, сетка 0,5; меньше [MIN_ERROR] — ноль. */
        private fun groupError(p: List<CabinPoint>): Double {
            val e = p.map { it.errorC }.sorted()
            val median = (e[(e.size - 1) / 2] + e[e.size / 2]) / 2
            return if (abs(median) < MIN_ERROR - 1e-9) 0.0 else Math.round(median / STEP).toDouble() * STEP
        }

        private fun spread(p: List<CabinPoint>): Double =
            if (p.size < 2) 0.0 else p.maxOf { it.errorC } - p.minOf { it.errorC }

        /** `E = raw − real`; null — нет данных или значение невозможно. */
        fun cabinError(raw: Double?, real: Double?): Double? =
            if (raw == null || real == null || measureError(raw, real) != null) null else raw - real

        /** Почему замер негоден; null — годен. */
        fun measureError(raw: Double?, real: Double?): String? = when {
            raw == null || !raw.isFinite() || raw !in MIN_RAW..MAX_RAW -> "нет показаний датчика"
            real == null || !real.isFinite() || real !in MIN_RAW..MAX_RAW -> "нет показаний термометра"
            abs(raw - real) > MAX_OFFSET + 1e-9 -> "разница больше ${MAX_OFFSET.toInt()} °C — такую не поправляем, проверьте термометр"
            else -> null
        }

        private fun flag(v: Boolean?) = when (v) { true -> "1"; false -> "0"; null -> "?" }

        /**
         * Замер: `raw:real:время:питание:вентилятор:A/C`. Старые форматы читаются: `offset=…` — ручная поправка показа;
         * замеры 1.105 без условий компенсацию не включают.
         */
        fun encode(c: ClimateCalibration): String = buildString {
            append("offset=").append(c.offsetC)
            if (c.loopEnabled) append(";loop=1")
            if (c.manualDisplay) append(";manual=1")
            if (c.points.isNotEmpty()) {
                append(";points=").append(
                    c.points.joinToString(",") {
                        "${it.raw}:${it.real}:${it.atMs}:${flag(it.condition.power)}:${it.condition.fan ?: "?"}:${flag(it.condition.ac)}"
                    }
                )
            }
        }

        fun decode(raw: String?): ClimateCalibration {
            val kv = raw.orEmpty().trim().split(';').mapNotNull { part ->
                val i = part.indexOf('=')
                if (i <= 0) null else part.substring(0, i).trim() to part.substring(i + 1).trim()
            }.toMap()
            fun bool(s: String?) = when (s) { "1" -> true; "0" -> false; else -> null }
            return ClimateCalibration(
                offsetC = kv["offset"]?.toDoubleOrNull() ?: 0.0,
                loopEnabled = kv["loop"] == "1",
                manualDisplay = kv["manual"] == "1",
                points = kv["points"].orEmpty().split(',').mapNotNull { p ->
                    val f = p.split(':')
                    val r = f.getOrNull(0)?.toDoubleOrNull()
                    val t = f.getOrNull(1)?.toDoubleOrNull()
                    if (r == null || t == null) null
                    else CabinPoint(
                        r, t, f.getOrNull(2)?.toLongOrNull() ?: 0L,
                        ClimateCondition(bool(f.getOrNull(3)), f.getOrNull(4)?.toIntOrNull(), bool(f.getOrNull(5)))
                    )
                }
            ).validated()
        }
    }
}

class ClimateCalibrationStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    /** Файл нужен процессу :cluster: SharedPreferences не видят запись из другого процесса. */
    private val file = java.io.File(context.applicationContext.filesDir, FILE)

    fun get(): ClimateCalibration {
        val raw = runCatching { if (file.exists()) file.readText() else null }.getOrNull()
            ?: prefs.getString(KEY, null)
        // Условия — из потока машины этого процесса: приборка живёт в отдельном.
        return ClimateCalibration.decode(raw).copy(live = ClimateLive(ClimateCondition.current()))
    }

    fun set(c: ClimateCalibration) {
        val v = c.validated()
        val raw = ClimateCalibration.encode(v)
        prefs.edit().putString(KEY, raw).apply()
        runCatching { file.writeText(raw) }
    }

    companion object {
        const val PREFS = "evodeck_climate_cal"
        private const val KEY = "calibration"
        private const val FILE = "climate_calibration.txt"
    }
}

/** Общий runtime для UI: настройка меняется из карточки климата, читается везде. */
object ClimateCalibrationRuntime {
    private val _calibration = MutableStateFlow(ClimateCalibration())
    /** Вместе с [ClimateCalibration.live]: смена режима климата тоже даёт новое значение. */
    val calibration: StateFlow<ClimateCalibration> = _calibration

    private const val KEY_SENT = "climate_sent"
    private var store: ClimateCalibrationStore? = null
    private var prefs: android.content.SharedPreferences? = null
    private var watch: Job? = null
    private var seen: Any? = null
    private const val REFRESH_MS = 30_000L

    fun configure(context: Context) {
        val s = ClimateCalibrationStore(context)
        store = s
        val p = context.applicationContext.getSharedPreferences(ClimateTuningStore.PREFS, Context.MODE_PRIVATE)
        prefs = p
        val sent = p.getString(KEY_SENT, null)?.split(':')?.mapNotNull { it.toDoubleOrNull() }.orEmpty()
        _calibration.value = s.get().copy(
            live = ClimateLive(ClimateCondition.current(), sent.getOrNull(0), sent.getOrNull(1) ?: 0.0)
        )
        watch?.cancel()
        watch = CoroutineScope(Dispatchers.Default).launch {
            launch {
                while (true) {
                    delay(REFRESH_MS)
                    refresh()
                }
            }
            VehicleGateway.state.map { ClimateCondition.of(ClimateSignals.fromRaw(it.raw, 0L)) }
                .distinctUntilChanged().collect(::onCondition)
        }
    }

    /** Замер устарел или режим сменился — новое значение потока и строки журнала; иначе ничего. */
    @Synchronized
    internal fun refresh(nowMs: Long = System.currentTimeMillis()) {
        val c = _calibration.value
        val d = c.display(nowMs = nowMs)
        val l = c.loop(nowMs = nowMs)
        val key = Triple(d.source, d.approximate, l.reason)
        if (key == seen) return
        seen = key
        _calibration.update { it.copy(live = it.live.copy(revision = it.live.revision + 1)) }
        runCatching {
            Journal.line("Климат display: ${displayLog(c, nowMs)}")
            Journal.line("Климат loop: ${loopLog(l)}; ${c.live.condition.label}")
        }
    }

    /** Режим сменился: показ и пригодность компенсации пересчитываются, в машину ничего не уходит. */
    internal fun onCondition(next: ClimateCondition) {
        _calibration.update { it.copy(live = it.live.copy(condition = next)) }
        refresh()
    }

    /** Уставка ушла в HVAC: по ней карточка пересчитает readback, даже если режим потом сменится. */
    internal fun onSent(wireC: Double, loopC: Double) {
        _calibration.update { it.copy(live = it.live.copy(sentWireC = wireC, sentLoopC = loopC)) }
        prefs?.edit()?.putString(KEY_SENT, "$wireC:$loopC")?.apply()
    }

    fun set(c: ClimateCalibration) {
        val old = _calibration.value
        val v = c.validated().copy(live = old.live)
        if (v == old) return
        store?.set(v)
        _calibration.update { v.copy(live = it.live) }
        seen = null
        refresh()
    }

    fun displayLog(c: ClimateCalibration, nowMs: Long = System.currentTimeMillis()): String = c.display(nowMs = nowMs).let {
        "displayE=${"%+.1f".format(Locale.ROOT, it.errorC)} source=${it.source} applied=${it.applied}" +
            " approx=${it.approximate} ageMin=${it.ageMs / 60_000} points=${it.points.size}"
    }

    fun loopLog(l: LoopCompensation): String =
        "loop=${"%+.1f".format(Locale.ROOT, l.compensationC)} applied=${l.applied} (${l.reason.text})" +
            (l.errorC?.let { " loopE=${"%+.1f".format(Locale.ROOT, it)}" } ?: "") + " points=${l.points.size}"
}

/**
 * Гистерезис показаний: не дёргать цифру на десятые доли.
 * Обновляет значение, только если оно ушло от показанного больше чем на [deadbandC].
 */
class TempHysteresis(private val deadbandC: Double = 0.2) {
    private var shown: Double? = null

    fun update(value: Double?): Double? {
        if (value == null) {
            shown = null
            return null
        }
        val prev = shown
        if (prev == null || abs(value - prev) >= deadbandC) shown = value
        return shown
    }

    /** Принудительно показать [value] (подтверждённая уставка): следующий джиттер меряется от него. */
    fun seed(value: Double?): Double? {
        shown = value
        return value
    }

    fun reset() {
        shown = null
    }
}
