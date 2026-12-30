package com.evolute.evodeck.scenario

import kotlin.math.abs

/**
 * Метка загрузки ГУ: [count] — `Settings.Global.BOOT_COUNT` (null, если не прочитан),
 * [wallMs] — `currentTimeMillis() - elapsedRealtime()` (момент загрузки по настенным часам).
 */
internal data class BootMark(val count: Int?, val wallMs: Long) {
    fun encode(): String = "${count ?: ""}|$wallMs"

    companion object {
        fun decode(s: String?): BootMark? {
            if (s.isNullOrBlank()) return null
            val i = s.indexOf('|')
            if (i < 0) return null
            val wall = s.substring(i + 1).toLongOrNull() ?: return null
            return BootMark(s.substring(0, i).toIntOrNull(), wall)
        }
    }
}

/** Чистая логика рантайма сценариев (JVM-тесты): загрузка, минуты, свежесть данных. */
internal object ScenarioTiming {

    /** Снимок старше этого — данные «замороженные» (поток стоит, сон, зависание). */
    const val MAX_SIGNAL_AGE_MS = 3_000L

    /**
     * Допуск сравнения по настенным часам, если BOOT_COUNT недоступен:
     * `wall - elapsed` дрожит на миллисекунды, но синхронизация времени может его сдвинуть.
     */
    const val BOOT_WALL_TOLERANCE_MS = 60_000L

    fun isNewBoot(prev: BootMark?, cur: BootMark): Boolean {
        if (prev == null) return true
        if (prev.count != null && cur.count != null) return prev.count != cur.count
        return abs(prev.wallMs - cur.wallMs) > BOOT_WALL_TOLERANCE_MS
    }

    /** Пропуски движка, которые стоит писать в журнал: ошибки и лимиты, не COOLDOWN. */
    fun isJournalWorthy(skip: String): Boolean =
        listOf(" ошибка ", " не выполнено", " лимит ", " запрещено").any { skip.contains(it) }

    fun isFresh(receivedAtMs: Long?, nowMs: Long, maxAgeMs: Long = MAX_SIGNAL_AGE_MS): Boolean =
        receivedAtMs != null && nowMs - receivedAtMs in 0..maxAgeMs

    /**
     * Значения для тика: во сне или на устаревшем снимке — пустая карта, а не
     * последние замороженные значения (иначе пороги/условия «видят» данные часовой давности).
     */
    fun tickValues(
        awake: Boolean,
        receivedAtMs: Long?,
        nowMs: Long,
        values: () -> Map<String, Double>
    ): Map<String, Double> =
        if (awake && isFresh(receivedAtMs, nowMs)) values() else emptyMap()
}

/**
 * BOOT_READY один раз за загрузку ГУ: метка последней отработанной загрузки
 * хранится через [load]/[save] (на устройстве — SharedPreferences), поэтому
 * повторное открытие Home или перезапуск процесса событие не повторяют.
 */
internal class BootOnce(private val load: () -> String?, private val save: (String) -> Unit) {
    @Synchronized
    fun shouldFire(cur: BootMark): Boolean {
        if (!ScenarioTiming.isNewBoot(BootMark.decode(load()), cur)) return false
        save(cur.encode())
        return true
    }
}

/** TIME раз в минуту на процесс: перезапуск рантайма (смена профиля) ту же минуту не повторяет. */
internal class MinuteGate {
    private var last: String? = null

    @Synchronized
    fun next(minute: String): Boolean {
        if (minute == last) return false
        last = minute
        return true
    }
}

/**
 * Когда рантайму сценариев поднимать поток машины самому. Только при включённых правилах,
 * после [minUptimeMs] с загрузки ГУ (не нагружать первые минуты, docs/SLEEP-FIX.md), если
 * поток не запущен дольше [graceMs] (Home сам поднимет его при открытии), и не чаще
 * [retryMs] (поток может держать другой процесс — тогда start() только ставит повтор).
 * [now] — elapsedRealtime, он же uptime.
 */
internal class FeedKeeper(
    private val graceMs: Long = 30_000L,
    private val retryMs: Long = 60_000L,
    private val minUptimeMs: Long = 120_000L
) {
    private var downSince: Long? = null
    private var lastStart: Long? = null

    fun shouldStart(hasRules: Boolean, running: Boolean, now: Long): Boolean {
        if (!hasRules || running) {
            downSince = null
            return false
        }
        val since = downSince ?: now.also { downSince = it }
        if (now < minUptimeMs || now - since < graceMs) return false
        val last = lastStart
        if (last != null && now - last < retryMs) return false
        lastStart = now
        return true
    }

    enum class Step { NONE, START, HOLD, RELEASE }

    /**
     * Что рантайму сделать со своим держателем потока. Поток уже идёт — встаём рядом с экраном ([Step.HOLD]): раньше уход главного
     * экрана гасил поток и при включённых правилах, а поднимался он только через [graceMs]. Правил не стало — отпускаем.
     */
    fun step(need: Boolean, running: Boolean, held: Boolean, now: Long): Step {
        val start = shouldStart(need, running, now)
        return when {
            !need -> if (held) Step.RELEASE else Step.NONE
            running -> if (held) Step.NONE else Step.HOLD
            start -> Step.START
            else -> Step.NONE
        }
    }

    /** Сон: отсчёт «поток не запущен» начинается заново после пробуждения. */
    fun reset() {
        downSince = null
    }
}

/**
 * Отложенное событие (BOOT_READY, ACC_ON) до первых свежих данных машины.
 *
 * Раньше BOOT_READY подавался тиком с пустой картой сразу при старте, а ACC_ON — в первый
 * тик после пробуждения, когда снимок ещё устаревший (пустая карта). Любое условие по
 * сигналу («салон < 10 °C») было ложным, событие расходовалось — правило не срабатывало
 * никогда. Теперь событие ждёт тика со свежими значениями, но не дольше [maxWaitMs]
 * (правила без условий по сигналам не должны висеть без потока).
 */
internal class PendingEvent(private val maxWaitMs: Long) {
    private var since: Long? = null

    val pending: Boolean get() = since != null

    /** Событие произошло в [now]; повтор до выдачи не сдвигает отсчёт. */
    fun arm(now: Long) {
        if (since == null) since = now
    }

    /** Отдать событие в этом тике: есть данные или ожидание истекло. */
    fun take(now: Long, haveData: Boolean): Boolean {
        val s = since ?: return false
        if (!haveData && now - s < maxWaitMs) return false
        since = null
        return true
    }

    fun clear() {
        since = null
    }
}

/** ACC_ON по переходу «сон → бодрствование»; первое значение переходом не считается. */
internal class WakeEdge {
    private var prev: Boolean? = null
    @Volatile private var pending = false

    @Synchronized
    fun onAwake(awake: Boolean) {
        if (awake && prev == false) pending = true
        if (!awake) pending = false
        prev = awake
    }

    /** Забрать накопленное событие пробуждения. */
    @Synchronized
    fun take(): Boolean {
        val p = pending
        pending = false
        return p
    }
}
