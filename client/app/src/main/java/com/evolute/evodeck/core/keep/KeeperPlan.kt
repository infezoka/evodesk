package com.evolute.evodeck.core.keep

/**
 * Чистая логика «хранителя» включённых функций [FeatureKeeper] (JVM-тесты без Android).
 *
 * Агентские функции живут в чужом процессе и уходят вместе с ним: после ребута, сна ГУ
 * (вендор перезапускает часть system_app на ACC on) или убийства LMK. pid-маркер агента
 * лежит в tmpfs `/dev/evodeck` и пишется самим агентом из процесса хоста; маркер == pidof
 * хоста — агент на месте. Повторно инжектить в тот же pid нельзя (второй хук → SIGSEGV
 * хоста), поэтому переустановка — только при смене pid и с лимитом попыток на pid.
 * docs/FEATURE-PERSISTENCE.md.
 */
object KeeperPlan {

    /** Агент EvoDeck в чужом процессе: тумблер → apply-скрипт → хост → pid-маркер. */
    data class AgentSpec(
        val featureId: String,
        val script: String,
        val host: String,
        val marker: String,
        /** Нет сохранённого значения тумблера — включено (обложка, установка APK). */
        val defaultOn: Boolean = false,
        /**
         * Heartbeat-файл живого цикла агента (`<pid> <uptime_s> …`), если агент его пишет:
         * маркер == pid при протухшем heartbeat — скрипт агента выгружен, нужен «оживляющий» apply.
         */
        val heartbeat: String? = null
    )

    private const val PIDS = "/dev/evodeck"
    private const val RUN = "/data/local/tmp/evodeck/run"

    /** Heartbeat старше — цикл агента мёртв (агент пишет раз в ~2 с). */
    const val HB_MAX_AGE_SEC = 30L
    /** Хук обложки пишет cover.alive каждые ~1 с; свежесть до 60 с — жив. */
    const val COVER_ALIVE_MAX_SEC = 60L

    /**
     * Агенты, которые сторожит хранитель. Кнопки руля (`evo-keys`, маркер на /data и версия)
     * ведёт [com.evolute.evodeck.core.wheel.WheelAgentSync.guard] — хранитель только зовёт его.
     */
    val AGENTS: List<AgentSpec> = emptyList()

    /** pid-файл сторожа `evo-camrest.sh` (tmpfs, ребут его чистит). */
    const val CAMREST_PIDFILE = "$PIDS/evo-camrest.pid"

    // ---- интервалы -----------------------------------------------------------------------

    /** Шаг проверки, пока ГУ не спит: одна root-команда на всех агентов. */
    const val TICK_MS = 60_000L
    /** Первая проверка после пробуждения/старта: хосты успевают подняться после ACC on. */
    const val FIRST_TICK_AFTER_WAKE_MS = 20_000L
    /** Не больше попыток инжекта в один и тот же pid хоста (дальше — ждём смены pid). */
    const val MAX_TRIES_PER_PID = 2
    /** Пауза между неудачными попытками для того же pid. */
    const val RETRY_GAP_MS = 5 * 60_000L

    /** ADB не отвечает столько тиков подряд — один раз пробуем поднять его полностью (DoIP/AdbAutoEnable). */
    const val ADB_HEAL_AFTER_FAILS = 3
    /** Не чаще. */
    const val ADB_HEAL_GAP_MS = 10 * 60_000L

    // ---- проба: одна shell-команда -------------------------------------------------------

    /**
     * Состояние одного агента по пробе. [hbFresh]: null — агент heartbeat не ведёт (или uptime
     * не прочитан); true/false — heartbeat текущего pid свежий / протух или чужой.
     */
    data class Probe(val pid: String, val marker: String, val hbFresh: Boolean? = null)

    /** Результат одной пробы: агенты по featureId, camrest, обложка и установка APK. */
    data class Snapshot(
        val agents: Map<String, Probe>,
        val camrestAlive: Boolean,
        /** Хук обложки жив: heartbeat в cover.alive свежий (разница с uptime ≤ [COVER_ALIVE_MAX_SEC]). */
        val coverAlive: Boolean = false,
        /** bind-mount install_config.json на месте. */
        val installAllowMounted: Boolean = false,
        val ok: Boolean
    )

    /**
     * Одна команда на все агенты: `T <uptime_s>`, `A <id> p=<pid> m=<marker>[ h=<hbpid>:<hbuptime>]`
     * и `C <pid|->`. Только чтение (pidof/head/awk), без инжекта. Последняя строка `KEEP_END` —
     * признак полного ответа.
     */
    fun probeCommand(specs: List<AgentSpec>): String = buildString {
        append("echo \"T $(awk '{print int(\$1)}' /proc/uptime 2>/dev/null)\"; ")
        for (s in specs) {
            append("echo \"A ${s.featureId} p=$(pidof ${s.host} 2>/dev/null | awk '{print \$1}') ")
            append("m=$(head -n 1 ${s.marker} 2>/dev/null)")
            if (s.heartbeat != null) append(" h=$(awk -v OFS=: '{print \$1,\$2; exit}' ${s.heartbeat} 2>/dev/null)")
            append("\"; ")
        }
        append("c=$(head -n 1 $CAMREST_PIDFILE 2>/dev/null); ")
        append("if [ -n \"\$c\" ] && [ -d /proc/\$c ] && grep -qs evo-camrest /proc/\$c/cmdline; ")
        append("then echo \"C \$c\"; else echo \"C -\"; fi; ")
        // Обложка: heartbeat cover.alive содержит uptime в секундах; сравниваем с uptime пробы.
        append("echo \"CV \$(cat $PIDS/cover.alive 2>/dev/null)\"; ")
        // Установка APK: bind-mount install_config.json.
        append("if grep -qs /vendor/etc/data/install_config.json /proc/mounts; then echo \"IA 1\"; else echo \"IA 0\"; fi; ")
        append("echo KEEP_END")
    }

    fun parseProbe(out: String): Snapshot {
        val raw = HashMap<String, Triple<String, String, String?>>()
        var camrest = false
        var coverAlive = false
        var installAllowMounted = false
        var ok = false
        var uptime: Long? = null
        val rx = Regex("^A (\\S+) p=(\\d*) m=(\\d*)(?: h=(\\S*))?\\s*$")
        for (r in out.lines()) {
            val line = r.trim()
            when {
                line == "KEEP_END" -> ok = true
                line.startsWith("T ") -> uptime = line.substring(2).trim().toLongOrNull()
                line.startsWith("C ") -> camrest = line.substring(2).trim().let { it.isNotEmpty() && it != "-" }
                line.startsWith("CV ") -> {
                    val hbSec = line.substring(3).trim().toLongOrNull()
                    coverAlive = hbSec != null && uptime != null && (uptime - hbSec) in -2L..COVER_ALIVE_MAX_SEC
                }
                line.startsWith("IA ") -> installAllowMounted = line.substring(3).trim() == "1"
                else -> rx.find(line)?.let { m ->
                    val hb = if (line.contains(" h=")) m.groupValues[4] else null
                    raw[m.groupValues[1]] = Triple(m.groupValues[2], m.groupValues[3], hb)
                }
            }
        }
        val agents = raw.mapValues { (_, v) -> Probe(v.first, v.second, hbFresh(v.third, v.first, uptime)) }
        return Snapshot(agents, camrest, coverAlive, installAllowMounted, ok)
    }

    /** `<pid>:<uptime_s>` из heartbeat против pid хоста и uptime пробы. */
    fun hbFresh(hb: String?, pid: String, uptime: Long?, maxAgeSec: Long = HB_MAX_AGE_SEC): Boolean? {
        if (hb == null || uptime == null) return null
        val hp = hb.substringBefore(':')
        val ht = hb.substringAfter(':', "").toLongOrNull() ?: return false
        if (pid.isEmpty() || hp != pid) return false
        val age = uptime - ht
        return age in -2L..maxAgeSec
    }

    // ---- решение по агенту ---------------------------------------------------------------

    enum class Action {
        /** Тумблер выключен — не трогаем. */
        OFF,
        /** Агент в текущем pid. */
        RESIDENT,
        /** Хоста нет (не запущен, например установщик) — ждём, без попыток. */
        NO_HOST,
        /** Пора ставить агента: pid сменился / маркера нет. */
        REAPPLY,
        /** Для этого pid попытки исчерпаны или пауза между попытками не вышла. */
        BACKOFF
    }

    /** Попытки инжекта по featureId: в какой pid, сколько раз, когда последняя. */
    data class Tries(val pid: String, val count: Int, val lastAtMs: Long)

    fun decide(enabled: Boolean, probe: Probe?, tries: Tries?, nowMs: Long): Action {
        if (!enabled) return Action.OFF
        if (probe == null || probe.pid.isEmpty()) return Action.NO_HOST
        if (probe.marker.isNotEmpty() && probe.marker == probe.pid) {
            if (probe.hbFresh != false) return Action.RESIDENT
            // Маркер совпадает, а цикл агента мёртв (скрипт выгружен): apply сам решит — «пинок» или
            // подхват без второго хука (docs/CLUSTER-MEDIA-COVER.md §8.5). Лимит числа попыток
            // на pid тут не действует (успешный инжект его исчерпал), только пауза.
            return if (tries == null || tries.pid != probe.pid || nowMs - tries.lastAtMs >= RETRY_GAP_MS) {
                Action.REAPPLY
            } else {
                Action.BACKOFF
            }
        }
        if (tries == null || tries.pid != probe.pid) return Action.REAPPLY
        if (tries.count >= MAX_TRIES_PER_PID) return Action.BACKOFF
        return if (nowMs - tries.lastAtMs >= RETRY_GAP_MS) Action.REAPPLY else Action.BACKOFF
    }

    /** Учёт попытки: новый pid — счёт заново. */
    fun recordTry(prev: Tries?, pid: String, nowMs: Long): Tries =
        if (prev == null || prev.pid != pid) Tries(pid, 1, nowMs) else prev.copy(count = prev.count + 1, lastAtMs = nowMs)

    /** Успех (агент встал/уже стоял) — для этого pid попыток больше не нужно. */
    fun recordSuccess(pid: String, nowMs: Long): Tries = Tries(pid, MAX_TRIES_PER_PID, nowMs)

    /** Сторож camrest: тумблер включён, а процесс сторожа не найден — `evo-camrest.sh start`. */
    fun camrestNeedsStart(enabled: Boolean, snap: Snapshot): Boolean = enabled && snap.ok && !snap.camrestAlive

    /** Пробуждение: переход false→true (старт хранителя тоже считается пробуждением). */
    fun isWake(prev: Boolean?, now: Boolean): Boolean = now && prev != true

    // ---- «выкл» пользователя -------------------------------------------------------------

    /**
     * Фоновое «вкл» с оглядкой на тумблер. Скрипт ждёт своей очереди к ADB секунды: если за это время пользователь
     * выключил функцию, запоздавшее «вкл» легло бы поверх его «выкл» и держалось до перезагрузки. Тогда — [off].
     * null — тумблер выключен, [on] не звали.
     */
    fun applyUnlessOff(enabled: () -> Boolean, on: () -> String, off: () -> Unit): String? {
        if (!enabled()) return null
        try {
            return on()
        } finally {
            if (!enabled()) runCatching(off)
        }
    }

    // ---- ADB -----------------------------------------------------------------------------

    /** Поднимать ADB полностью (DoIP/AdbAutoEnable) — только после серии отказов и не чаще [ADB_HEAL_GAP_MS]. */
    fun shouldHealAdb(failsInRow: Int, lastHealAtMs: Long, nowMs: Long): Boolean =
        failsInRow >= ADB_HEAL_AFTER_FAILS && (lastHealAtMs <= 0L || nowMs - lastHealAtMs >= ADB_HEAL_GAP_MS)

    /** Антиспам журнала: одно и то же сообщение по ключу — один раз. */
    fun shouldLog(lastKey: String?, key: String): Boolean = lastKey != key
}
