package com.evolute.evodeck.core

import android.content.Context

/**
 * Кандидаты сигналов ДВС. НИ ОДИН НЕ ПОДТВЕРЖДЁН на машине (docs/ENGINE-SIGNALS.md):
 * «обороты» — счётчики колёс, у ОЖ известно имя, но не масштаб.
 * Значения показываются как есть, без подстановок и сглаживания.
 * Чистая часть (без Android) — для unit-тестов.
 */
object EngineSignals {

    data class Candidate(val id: String, val label: String, val note: String)

    val RPM_CANDIDATES = listOf(
        Candidate("0x2140019c", "Колесо ПП · 19c", "счётчик импульсов колеса, не обороты"),
        Candidate("0x2140019d", "Колесо ПЛ · 19d", "счётчик импульсов колеса, не обороты"),
        Candidate("0x214001a4", "Колесо ЗП · 1a4", "счётчик импульсов колеса, не обороты"),
        Candidate("0x214001a5", "Колесо ЗЛ · 1a5", "счётчик импульсов колеса, не обороты")
    )

    val COOLANT_CANDIDATES = listOf(
        // 0x214003b9…bb были громкостью каналов усилителя (EPA_CH*_VOL_STEP_STS).
        Candidate("0x21400174", "EMS_ENGCOOLANTTEMP", "°C без сдвига: холодная машина зимой 3–6, прогретый ДВС 83–87")
    )

    /**
     * SOC ВВБ, %. Раньше в документации был записан ещё и как «12 В» — это ошибка:
     * по дампам падает 15.0 → 13.2 → 12.1 синхронно с EV-запасом (docs/RANGE-SIGNALS.md, 2.4).
     * Имя константы оставлено ради совместимости.
     */
    const val SOC_OR_12V_ID = "0x21600102"

    const val DEFAULT_RPM = "0x2140019c"
    const val DEFAULT_COOLANT = "0x21400174"

    /**
     * Проверка на машине 06.12.2026: кандидаты `0x2140019c/9d/a4/a5` за поездку
     * выросли 0 → 65509 и обнулились на 65535 — это 16-битные счётчики, не обороты.
     * До подтверждения настоящего ID карточка показывает «—», а сырые значения
     * видны в «Диагностике сигналов».
     */
    const val RPM_VERIFIED = false

    /**
     * Масштаб — °C без сдвига, по снимкам с двух машин (docs/ENGINE-SIGNALS.md §9): стояла ночью в декабре — 3 и 6,
     * работающий ДВС на 260717 — 83…87. Со сдвигом −40 это были бы −37 и +47 °C.
     */
    const val COOLANT_VERIFIED = true

    /**
     * Порог «ДВС работает», об/мин. ТРЕБУЕТ ПРОВЕРКИ НА МАШИНЕ: холостые EREV
     * ожидаются 700–1500. Это про кандидатов (`0x2140019c`… — счётчики); сами обороты —
     * [VehicleGateway.ENGINE_RPM_ID], подтверждены (docs/ENGINE-SIGNALS.md §8).
     */
    const val ENGINE_ON_RPM = 400.0

    /** Все ID кандидатов — всегда в watch-списке, чтобы смена выбора не требовала перезапуска EvoCar. */
    val ALL_IDS: List<String> =
        (RPM_CANDIDATES + COOLANT_CANDIDATES).map { it.id } + SOC_OR_12V_ID

    /** Выбор кандидатов. [rangeSet] — набор запаса хода A/B/C (см. [RangeSignals]). */
    data class SignalMap(
        val rpmId: String = DEFAULT_RPM,
        val coolantId: String = DEFAULT_COOLANT,
        val rangeSet: RangeSignals.SetId = RangeSignals.DEFAULT
    )

    /** Только ID из списка кандидатов; иначе — значение по умолчанию. */
    fun sanitize(rpmId: String?, coolantId: String?, rangeSet: String? = null): SignalMap = SignalMap(
        rpmId = rpmId?.lowercase()?.takeIf { id -> RPM_CANDIDATES.any { it.id == id } } ?: DEFAULT_RPM,
        coolantId = coolantId?.lowercase()?.takeIf { id -> COOLANT_CANDIDATES.any { it.id == id } }
            ?: DEFAULT_COOLANT,
        rangeSet = RangeSignals.parseSet(rangeSet)
    )

    fun encode(m: SignalMap): String = "rpm=${m.rpmId};coolant=${m.coolantId};range=${m.rangeSet.name}"

    fun decode(raw: String?): SignalMap {
        val kv = raw.orEmpty().split(';').mapNotNull { part ->
            val i = part.indexOf('=')
            if (i <= 0) null else part.substring(0, i).trim() to part.substring(i + 1).trim()
        }.toMap()
        return sanitize(kv["rpm"], kv["coolant"], kv["range"])
    }

    fun engineOn(rpm: Double?): Boolean? = rpm?.takeIf { !it.isNaN() }?.let { it > ENGINE_ON_RPM }

    /** Текст карточки оборотов: «—» без данных, «ДВС выкл» ниже порога. */
    /** Строка карточки: без подтверждения — «—», иначе «ДВС выкл» / «N об/мин». */
    fun formatRpm(rpm: Double?, verified: Boolean = RPM_VERIFIED): String = when {
        !verified -> "—"
        rpm == null || rpm.isNaN() -> "-"
        rpm <= ENGINE_ON_RPM -> "ДВС выкл"
        else -> "%.0f об/мин".format(rpm)
    }

    fun formatCoolant(c: Double?, verified: Boolean = COOLANT_VERIFIED): String = when {
        !verified -> "—"
        c == null || c.isNaN() -> "-"
        else -> "%.0f°C".format(c)
    }
}

/**
 * Карточка RPM на приборке по `engineRpm` ([VehicleGateway.ENGINE_RPM_ID]). Чистая логика.
 *
 * Раньше любое число ≤ порога показывалось как «выкл». Но если на машине этот ID ДВС не
 * отражает (всегда 0), «выкл» маскирует отсутствие сигнала. Поэтому «выкл» — только когда
 * ID хоть раз на этой машине показал работу ДВС (`engineRpmProven`, файл в files/);
 * до этого — сырое значение с «?» («0?»), как сырой код передачи «3?».
 */
object EngineRpmCard {
    enum class State {
        /** Ключа нет, NaN, ERR или значение вне 0…[MAX_RPM]. */
        NO_DATA,
        /** Число ≤ порога, но ID ни разу не показывал работу ДВС: «выкл» не доказан. */
        UNPROVEN,
        OFF,
        ON
    }

    /** Выше — не обороты (16-битные счётчики доходят до 65535). */
    const val MAX_RPM = 12_000.0

    /**
     * [proven] null — старый формат vehicle.json без признака: поведение как раньше
     * (≤ порога — «выкл»).
     */
    fun state(rpm: Double?, proven: Boolean?, threshold: Double = VehicleGateway.ENGINE_ON_RPM_HV): State = when {
        rpm == null || rpm.isNaN() || rpm < 0.0 || rpm > MAX_RPM -> State.NO_DATA
        rpm > threshold -> State.ON
        proven == false -> State.UNPROVEN
        else -> State.OFF
    }

    fun text(rpm: Double?, proven: Boolean?, threshold: Double = VehicleGateway.ENGINE_ON_RPM_HV): String =
        when (state(rpm, proven, threshold)) {
            State.NO_DATA -> "—"
            State.UNPROVEN -> RpmCapture.fmt(rpm!!) + "?"
            State.OFF -> "выкл"
            State.ON -> String.format(java.util.Locale.ROOT, "%.0f", rpm!!)
        }
}

/**
 * Доказательство, что ID показывает обороты: полный цикл «0 → работа → 0» с колебаниями в работе.
 * Просто «несколько кадров выше порога» мало: 16-битный счётчик на пути к 65535 тоже проходит
 * 300…12000. Счётчик не падает обратно (или падает сразу в 0 без колебаний) и доказательством не
 * станет. Чистая логика, один поток.
 */
class EngineRpmProof(private val threshold: Double = VehicleGateway.ENGINE_ON_RPM_HV) {
    private enum class Phase { WAIT_ZERO, ZERO, RUN }

    private var phase = Phase.WAIT_ZERO
    private var streak = 0
    private var dips = 0
    private var last = 0.0
    private var lastAtMs = 0L

    /** Максимум за работу — для журнала. */
    var peak = 0.0
        private set

    /** Очередной кадр; true — цикл завершён. [rpm] null — сигнала нет (кадр пропускаем). */
    fun feed(rpm: Double?, atMs: Long): Boolean {
        if (rpm == null) return false
        // Разрыв потока (сон, перезапуск): счётчик мог обнулиться, пока мы не смотрели.
        if (atMs - lastAtMs > MAX_GAP_MS) reset()
        lastAtMs = atMs
        val zero = rpm in 0.0..RpmCapture.IDLE_ZERO
        val run = rpm > threshold && rpm <= EngineRpmCard.MAX_RPM
        when (phase) {
            Phase.WAIT_ZERO -> if (count(zero)) enter(Phase.ZERO)
            Phase.ZERO -> when {
                run -> if (count(true)) enter(Phase.RUN)
                zero -> streak = 0
                rpm > EngineRpmCard.MAX_RPM || rpm < 0.0 -> reset()
            }
            Phase.RUN -> when {
                run -> {
                    streak = 0
                    if (rpm < last) dips++
                }
                zero -> if (count(true)) {
                    if (dips >= MIN_DIPS) return true
                    enter(Phase.ZERO)
                }
                rpm > EngineRpmCard.MAX_RPM || rpm < 0.0 -> reset()
            }
        }
        if (run) peak = maxOf(peak, rpm)
        last = rpm
        return false
    }

    fun reset() {
        enter(Phase.WAIT_ZERO)
        peak = 0.0
    }

    private fun count(ok: Boolean): Boolean {
        streak = if (ok) streak + 1 else 0
        return streak >= STREAK
    }

    private fun enter(p: Phase) {
        phase = p
        streak = 0
        dips = 0
    }

    companion object {
        /** Кадров подряд, чтобы признать состояние (поток 5 Гц). */
        const val STREAK = 3
        /** Обороты живого ДВС колеблются; счётчик только растёт. */
        const val MIN_DIPS = 2
        const val MAX_GAP_MS = 5_000L
    }
}

/**
 * «Ловля оборотов» (docs/ENGINE-SIGNALS.md, раздел «Ловля оборотов»). Чистая логика без
 * Android: нормализация ID, трекер изменений сырого потока, разбор `EvoCar dump`, сравнение
 * снимков и ранжирование «похоже на обороты». Пишет только в files/rpm-capture.log
 * (см. VehicleGateway), в машину ничего не пишет.
 */
object RpmCapture {
    const val LOG_NAME = "rpm-capture.log"
    /** Лимит файла: дальше ловля останавливается сама. */
    const val MAX_BYTES = 1_000_000L
    /** Ловля сама выключается через 20 минут. */
    const val MAX_SESSION_MS = 20 * 60_000L
    /** Ручные ID в watch-списке EvoCar: не больше, чтобы не тормозить поток 200 мс. */
    const val MAX_PROBE_IDS = 16
    /** Обычный ID пишется не чаще раза в 2 с; «фокусные» (кандидаты, ручные) — каждое изменение. */
    const val OTHER_INTERVAL_MS = 2_000L
    const val FOCUS_INTERVAL_MS = 0L
    /** Строка контекста (скорость, мощность, передача) — раз в 5 с. */
    const val CONTEXT_INTERVAL_MS = 5_000L

    /** Диапазон «похоже на работающий ДВС», об/мин. */
    const val RUN_MIN = 500.0
    const val RUN_MAX = 8_000.0
    /** «Похоже на заглушенный»: ≤ этого значения. */
    const val IDLE_ZERO = 100.0

    /** «2140016C», «0x2140016c», « 0X2140016C » → «0x2140016c» (формат EvoCar `hex()`); мусор → null. */
    fun normalizeId(s: String?): String? {
        val raw = s?.trim()?.lowercase() ?: return null
        val hadPrefix = raw.startsWith("0x")
        val t = raw.removePrefix("0x")
        if (t.isEmpty() || t.length > 8 || !t.all { it in '0'..'9' || it in 'a'..'f' }) return null
        // Без 0x голое hex-слово из одних букв (bad/dead) — это текст, а не ID.
        if (!hadPrefix && t.none { it in '0'..'9' }) return null
        val v = t.toLong(16)
        if (v == 0L) return null
        return "0x" + java.lang.Long.toHexString(v)
    }

    /** Список ID из ввода (пробел, запятая, `;`, перевод строки), без повторов, не больше [MAX_PROBE_IDS]. */
    fun parseIdList(text: String?): List<String> =
        text.orEmpty().split(Regex("[\\s,;]+")).mapNotNull { normalizeId(it) }.distinct().take(MAX_PROBE_IDS)

    /** Целые — без дробной части, остальные — два знака; всегда с точкой (Locale.ROOT). */
    fun fmt(v: Double): String =
        if (v == Math.rint(v) && kotlin.math.abs(v) < 1e12) v.toLong().toString()
        else String.format(java.util.Locale.ROOT, "%.2f", v)

    fun rel(nowMs: Long, startMs: Long): String =
        String.format(java.util.Locale.ROOT, "+%.1fs", (nowMs - startMs).coerceAtLeast(0L) / 1000.0)

    class Stat(first: Double) {
        var first: Double = first; private set
        var last: Double = first; private set
        var min: Double = first; private set
        var max: Double = first; private set
        var changes: Int = 0; private set
        var ups: Int = 0; private set
        var downs: Int = 0; private set
        /** Был ли переход «≤ [IDLE_ZERO]» → «[RUN_MIN]…[RUN_MAX]» (похоже на пуск). */
        var startLike: Int = 0; private set
        internal var loggedAt: Long = Long.MIN_VALUE

        internal fun update(v: Double) {
            if (v == last) return
            changes++
            if (v > last) ups++ else downs++
            if (last <= IDLE_ZERO && v in RUN_MIN..RUN_MAX) startLike++
            last = v
            if (v < min) min = v
            if (v > max) max = v
        }
    }

    /**
     * Насколько ID похож на обороты. > 0 — стоит проверить. Чистая эвристика, не доказательство:
     * счётчики (растут без падений, доходят до 65535) уходят в минус.
     */
    fun score(s: Stat): Int {
        if (s.changes == 0) return Int.MIN_VALUE
        var p = 0
        if (s.max in RUN_MIN..RUN_MAX) p += 3
        if (s.min <= IDLE_ZERO) p += 1
        if (s.startLike > 0) p += 3
        if (s.ups > 0 && s.downs > 0) p += 1
        if (s.max > EngineRpmCard.MAX_RPM) p -= 4
        if (s.min < 0.0) p -= 2
        if (s.downs == 0 && s.changes >= 5) p -= 3
        return p
    }

    /**
     * Трекер ловли: что изменилось в очередном кадре потока → строки лога. Потокобезопасен: кадры
     * идут из потока чтения, итог и метки — из UI.
     */
    class Tracker(
        val startMs: Long,
        /** ID, изменения которых пишутся без прореживания (кандидаты + ручные + engineRpm). */
        private val focus: Set<String>,
        private val otherIntervalMs: Long = OTHER_INTERVAL_MS
    ) {
        val stats = LinkedHashMap<String, Stat>()
        private var lastContextAt = Long.MIN_VALUE
        var frames = 0; private set

        @Synchronized
        fun feed(nowMs: Long, raw: Map<String, Double>, context: String? = null): List<String> {
            frames++
            val out = ArrayList<String>()
            val t = rel(nowMs, startMs)
            raw.forEach { (id, v) ->
                if (v.isNaN()) return@forEach
                val st = stats[id]
                if (st == null) {
                    stats[id] = Stat(v).also { it.loggedAt = nowMs }
                    if (id in focus) out += "$t INIT $id=${fmt(v)}"
                    return@forEach
                }
                val prev = st.last
                if (v == prev) return@forEach
                val wasStart = st.startLike
                st.update(v)
                val interval = if (id in focus) FOCUS_INTERVAL_MS else otherIntervalMs
                val jump = st.startLike > wasStart
                if (jump || st.loggedAt == Long.MIN_VALUE || nowMs - st.loggedAt >= interval) {
                    st.loggedAt = nowMs
                    out += "$t ${if (jump) "JUMP" else "CHG"} $id ${fmt(prev)} -> ${fmt(v)} " +
                        "[${fmt(st.min)}..${fmt(st.max)} n=${st.changes}]"
                }
            }
            if (context != null && (lastContextAt == Long.MIN_VALUE || nowMs - lastContextAt >= CONTEXT_INTERVAL_MS)) {
                lastContextAt = nowMs
                out += "$t CTX $context"
            }
            return out
        }

        fun mark(nowMs: Long, text: String): String = "${rel(nowMs, startMs)} MARK ${text.replace('\n', ' ').take(120)}"

        /** Итог: ID с изменениями, лучшие «похоже на обороты» сверху. */
        @Synchronized
        fun summary(limit: Int = 20): List<String> = stats.entries
            .filter { it.value.changes > 0 }
            .sortedWith(compareByDescending<Map.Entry<String, Stat>> { score(it.value) }.thenByDescending { it.value.changes })
            .take(limit)
            .map { (id, s) ->
                "RANK ${score(s)} $id ${fmt(s.min)}..${fmt(s.max)} last=${fmt(s.last)} " +
                    "n=${s.changes} up=${s.ups} down=${s.downs} start=${s.startLike}"
            }
    }

    /**
     * Разбор `EvoCar dump`: строки `EVOCAR_VALUE id=0x… area=N value=V`. Только скалярные числа
     * и true/false; массивы, null и ошибки пропускаются. Зона ≠ 0 → ключ `0x…@N`.
     */
    fun parseDump(text: String): Map<String, Double> {
        val out = LinkedHashMap<String, Double>()
        val re = Regex("^EVOCAR_VALUE id=(0x[0-9a-fA-F]+) area=(-?\\d+) value=(\\S+)\\s*$")
        text.lineSequence().forEach { line ->
            val m = re.find(line.trim()) ?: return@forEach
            val (id, area, raw) = m.destructured
            val v = when (raw.lowercase()) {
                "true" -> 1.0
                "false" -> 0.0
                else -> raw.toDoubleOrNull()
            } ?: return@forEach
            if (v.isNaN()) return@forEach
            val key = if (area == "0") id.lowercase() else "${id.lowercase()}@$area"
            out[key] = v
        }
        return out
    }

    /** Последняя строка `EvoCar dump`: без неё вывод обрезан (срок, обрыв, Enforcing посреди чтения). */
    const val DUMP_END = "EVOCAR_DUMP_END"

    /** Значения только полного снимка; null — маркера конца нет, сравнивать такой снимок нельзя. */
    fun parseCompleteDump(text: String): Map<String, Double>? =
        if (text.lineSequence().any { it.trim() == DUMP_END }) parseDump(text) else null

    data class DumpDiff(val id: String, val before: Double?, val after: Double?, val score: Int)

    /** Сравнение снимков «ДВС выкл» → «ДВС работает»: изменившиеся ID, «похожие на обороты» сверху. */
    fun diffDumps(before: Map<String, Double>, after: Map<String, Double>): List<DumpDiff> =
        (before.keys + after.keys).distinct().mapNotNull { id ->
            val b = before[id]
            val a = after[id]
            if (b == a) return@mapNotNull null
            var p = 0
            if (a != null && a in RUN_MIN..RUN_MAX) p += 3
            if (b != null && b <= IDLE_ZERO && b >= 0.0) p += 2
            if (a != null && a > EngineRpmCard.MAX_RPM) p -= 3
            if (a == null || b == null) p -= 1
            DumpDiff(id, b, a, p)
        }.sortedWith(compareByDescending<DumpDiff> { it.score }.thenBy { it.id })

    fun formatDiff(d: DumpDiff): String =
        "DIFF ${d.score} ${d.id} ${d.before?.let { fmt(it) } ?: "нет"} -> ${d.after?.let { fmt(it) } ?: "нет"}"
}

/** Выбор ID оборотов, ОЖ и набора запаса хода, SharedPreferences `evodeck_signals`. */
class SignalMapStore(context: Context) {

    private val appCtx = context.applicationContext
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(): EngineSignals.SignalMap =
        EngineSignals.sanitize(
            prefs.getString(KEY_RPM, null),
            prefs.getString(KEY_COOLANT, null),
            prefs.getString(KEY_RANGE, null)
        )

    fun set(map: EngineSignals.SignalMap) {
        val clean = EngineSignals.sanitize(map.rpmId, map.coolantId, map.rangeSet.name)
        prefs.edit()
            .putString(KEY_RPM, clean.rpmId)
            .putString(KEY_COOLANT, clean.coolantId)
            .putString(KEY_RANGE, clean.rangeSet.name)
            .apply()
    }

    val rpmId: String get() = get().rpmId
    val coolantId: String get() = get().coolantId
    val rangeSet: RangeSignals.SetId get() = get().rangeSet

    fun candidates(): Pair<List<EngineSignals.Candidate>, List<EngineSignals.Candidate>> =
        EngineSignals.RPM_CANDIDATES to EngineSignals.COOLANT_CANDIDATES

    /** Наборы запаса хода A/B/C (итого, EV, топливо). */
    fun rangeCandidates(): List<RangeSignals.RangeSet> = RangeSignals.SETS

    /** Ручные ID для «Ловли оборотов»: добавляются в watch-список EvoCar (только чтение). */
    fun probeIds(): List<String> = RpmCapture.parseIdList(prefs.getString(KEY_PROBE, null))

    fun setProbeIds(ids: List<String>) {
        prefs.edit().putString(KEY_PROBE, RpmCapture.parseIdList(ids.joinToString(" ")).joinToString(" ")).apply()
    }

    /**
     * Показывал ли [id] хоть раз на этой машине работу ДВС (> порога). Файл, а не prefs:
     * признак пишет процесс-владелец потока, а читать его должен и другой процесс.
     * Файл без метки [PROVEN_CYCLE] — от версий до 1.103, где хватало трёх кадров: не верим.
     */
    fun engineRpmProven(id: String = rpmIdInCar()): Boolean =
        runCatching { provenFile(id).readText().trim().endsWith(PROVEN_CYCLE) }.getOrDefault(false)

    fun markEngineRpmProven(id: String = rpmIdInCar(), value: Double) {
        runCatching { provenFile(id).writeText("${System.currentTimeMillis()} ${RpmCapture.fmt(value)} $PROVEN_CYCLE\n") }
    }

    /** Забыть признак (кнопка в «Диагностике сигналов»): доказательство начнётся заново. */
    fun resetEngineRpmProven(id: String = rpmIdInCar()) {
        runCatching { provenFile(id).delete() }
    }

    /** Признак принадлежит номеру в самой машине: после смены прошивки доказательство начинается заново. */
    private fun rpmIdInCar(): String =
        com.evolute.evodeck.core.compat.CarIds.current.actual(VehicleGateway.ENGINE_RPM_ID) ?: VehicleGateway.ENGINE_RPM_ID

    private fun provenFile(id: String) = java.io.File(appCtx.filesDir, "engine-rpm-proven-$id")

    companion object {
        const val PREFS = "evodeck_signals"
        private const val KEY_RPM = "rpm_id"
        private const val KEY_COOLANT = "coolant_id"
        private const val KEY_RANGE = "range_set"
        private const val KEY_PROBE = "rpm_probe_ids"
        private const val PROVEN_CYCLE = "cycle"
    }
}
