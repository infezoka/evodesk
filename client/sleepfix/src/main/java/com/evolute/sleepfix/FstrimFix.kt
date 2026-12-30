package com.evolute.sleepfix

/**
 * Убирает FITRIM (idle maintenance) из окна ACC off. Логика та же, что в EvoDeck
 * `core/FstrimGuard.kt` (проверено на машине 2026-12-10), но файлы — только и только
 * внутри [DIR]. Без Android-классов, покрыт unit-тестами.
 *
 * Причина (docs/SLEEP-FIX.md, «FITRIM»): на ACC off Android запускает системное задание
 * `MountServiceIdler` (jobId 808), vold дольше 20 с режет свободное место (ioctl FITRIM),
 * freeze не укладывается в окно QNX → AllReboot (холодный старт).
 *
 * 1) отменяем задание 808 — до следующей загрузки оно не сработает на ACC off;
 * 2) обрезку делаем сами, заранее: если последняя была старше [MAX_AGE_SEC], в фоне
 *    запускается `sm fstrim` — не раньше [MIN_UPTIME_SEC] после загрузки.
 *
 * Отличие от FstrimGuard: на BOOT_COMPLETED uptime всегда меньше 10 минут (24–34 с,
 * COLD-REBOOT-DIAGNOSIS.md), поэтому проверка «uptime > 10 мин» на старте ничего бы не
 * запускала, а экран SleepFix открывается сразу после загрузки. Здесь это условие читается
 * как «не раньше»: root-скрипт сначала досыпает остаток срока ([trimCommand]), и только
 * потом обрезает. Во сне ГУ скрипт замерзает вместе с системой: `sleep` идёт по
 * монотонным часам, которые не тикают в suspend.
 *
 * `sm fstrim` не обновляет /data/system/last-fstrim (проверено 2026-12-10), поэтому ведём
 *  штамп [STAMP] и учитываем оба времени.
 *
 * Отключать `MountServiceIdler` через pm disable нельзя — bootloop.
 *
 * Чистое удаление: после `pm uninstall` отложенный скрипт перед обрезкой проверяет, стоит
 * ли ещё пакет [PKG], и молча выходит; больше ничего вне папки приложения не остаётся,
 * кроме маленьких файлов в [DIR].
 */
object FstrimFix {
    const val JOB_ID = "808"

    /** Повторять обрезку, если последняя была раньше, чем 3 суток назад. */
    const val MAX_AGE_SEC = 3L * 24 * 3600

    /** Не запускать обрезку раньше, чем через 10 минут после загрузки: окно ACC off может быть близко. */
    const val MIN_UPTIME_SEC = 600L

    /** Запас к [MIN_UPTIME_SEC], чтобы не стартовать на границе. */
    const val START_MARGIN_SEC = 15L

    /** Единственный каталог SleepFix вне папки приложения. */
    const val DIR = "/data/local/tmp/sleepfix"

    /** Журнал обрезки (пишет root-скрипт). */
    const val LOG = "$DIR/fstrim.log"

    /** Штамп времени последней успешной обрезки (epoch, секунды). */
    const val STAMP = "$DIR/trim.stamp"

    /**
     * Блокировка от параллельной обрезки: mkdir атомарен. Внутри: `boot` (boot_id),
     * `pid` (PID отложенного скрипта, пишет сам скрипт), `until`, `start` (uptime).
     */
    const val LOCK = "$DIR/trim.lock"

    /**
     * Запасной срок блокировки, пока скрипт не записал PID (доли секунды после mkdir),
     * а также для блокировок без PID. Блокировку с PID держит жизнь процесса, а не срок:
     * `/proc/uptime` идёт и во сне, а `sleep` скрипта — нет.
     */
    const val LOCK_GRACE_SEC = 900L

    const val LOG_MAX_BYTES = 64 * 1024

    /** пакет: отложенный скрипт проверяет, что приложение ещё установлено. */
    const val PKG = "com.evolute.sleepfix"

    /** Штатная отметка системы — только читается. */
    const val SYS_STAMP = "/data/system/last-fstrim"

    enum class JobState { CANCELLED, SCHEDULED, RUNNING, UNKNOWN }

    /**
     * FREE — блокировки нет; LIVE — её держит живой скрипт этой загрузки; STALE — брошена
     * (прошлая загрузка, владелец умер, либо без PID и срок вышел) и её можно снять.
     */
    enum class LockState { FREE, LIVE, STALE }

    /** Владелец блокировки, как его увидел зонд: снимаем, только если на месте тот же. */
    data class LockOwner(val bootId: String?, val pid: Long?)

    /** Отсутствие именно задания (а не службы или пакета): «Can't find service» — не отмена. */
    private val JOB_ABSENT = Regex(
        "job\\s+not\\s+found|could not find (a )?job|unknown job|no such job|job[^\\n]*does not exist|" +
            "\\b$JOB_ID\\b[^\\n]*not found"
    )
    private val JOB_RUNNING = Regex("\\bactive\\b|\\brunning\\b")
    private val JOB_SCHEDULED = Regex("\\bwaiting\\b|\\bready\\b|\\bpending\\b")
    private val RUN_LINE = Regex("\\brc=(\\d+)\\s+(\\d+)")

    /** Снимок состояния машины: один вызов shell, ключ=значение в строках. */
    data class Probe(
        val bootId: String?,
        /** uptime без времени сна, секунды. */
        val uptimeSec: Long?,
        /** Часы устройства, epoch секунды. */
        val nowSec: Long?,
        val ownStampSec: Long?,
        val sysStampSec: Long?,
        val lockBootId: String?,
        val lockUntilSec: Long?,
        /** uptime (в этой загрузке), в который запланирован старт обрезки. */
        val lockStartSec: Long?,
        val uid: String?,
        /** Каталог блокировки существует. */
        val lockPresent: Boolean = false,
        /** PID скрипта-владельца; null — ещё не записан или старая блокировка. */
        val lockPid: Long? = null,
        /** Процесс [lockPid] жив и это скрипт SleepFix (`kill -0` + cmdline). */
        val lockOwnerAlive: Boolean = false
    ) {
        /** Состояние блокировки: см. [LockState]. */
        val lockState: LockState
            get() = when {
                !lockPresent -> LockState.FREE
                bootId.isNullOrBlank() || lockBootId != bootId -> LockState.STALE
                lockPid != null -> if (lockOwnerAlive) LockState.LIVE else LockState.STALE
                lockUntilSec != null && uptimeSec != null && uptimeSec < lockUntilSec -> LockState.LIVE
                else -> LockState.STALE
            }

        val lockOwner: LockOwner get() = LockOwner(lockBootId, lockPid)

        /** Последняя известная обрезка: более поздняя из двух отметок. */
        val lastTrimSec: Long?
            get() = listOfNotNull(ownStampSec, sysStampSec).filter { it > 0L }.maxOrNull()

        /** Возраст последней обрезки; null — обрезки не было или часы машины неизвестны. */
        fun trimAgeSec(): Long? {
            val now = nowSec ?: return null
            return lastTrimSec?.let { now - it }
        }

        /** Обрезка запланирована или идёт: блокировку держит живой скрипт этой загрузки. */
        val trimPending: Boolean
            get() = lockState == LockState.LIVE

        /**
         * Сколько секунд осталось до запланированного старта; 0 — обрезка уже должна идти.
         * Оценка: если ГУ спало, скрипт стартует позже — его `sleep` во сне не идёт.
         */
        fun trimStartsInSec(): Long? =
            if (trimPending && lockStartSec != null && uptimeSec != null) (lockStartSec - uptimeSec).coerceAtLeast(0L)
            else null
    }

    /** Итог одной обрезки из журнала root-скрипта: код возврата `sm fstrim` и время. */
    data class Run(val rc: Int?, val atSec: Long?)

    // ---------------------------------------------------------------- команды

    fun cancelCommand(): String = "cmd jobscheduler cancel android $JOB_ID"

    /** Состояние задания: после отмены его нет в очереди, ответ «Job not found». */
    fun jobStateCommand(): String = "cmd jobscheduler get-job-state android $JOB_ID"

    fun probeCommand(): String = listOf(
        "boot" to "cat /proc/sys/kernel/random/boot_id",
        "uptime" to "cat /proc/uptime",
        "now" to "date +%s",
        "stamp" to "cat $STAMP",
        "sys" to "stat -c %Y $SYS_STAMP",
        "lockboot" to "cat $LOCK/boot",
        "lockuntil" to "cat $LOCK/until",
        "lockstart" to "cat $LOCK/start",
        "uid" to "id -u",
        "lock" to "[ -d $LOCK ] && echo 1 || echo 0",
        "lockpid" to "cat $LOCK/pid",
        // Владелец жив и это скрипт: PID после смерти мог достаться другому процессу.
        "lockalive" to "p=\$(cat $LOCK/pid 2>/dev/null); [ x\$p != x ] && kill -0 \$p 2>/dev/null && " +
            "grep -q sleepfix /proc/\$p/cmdline 2>/dev/null && echo 1 || echo 0"
    ).joinToString("; ") { (key, cmd) -> "echo \"$key=\$($cmd 2>/dev/null)\"" }

    /** Последние строки журнала обрезки. */
    fun logTailCommand(): String = "tail -n 40 $LOG"

    /**
     * Снять блокировку, только если её владелец всё ещё тот, кого зонд признал мёртвым
     * или чужой загрузкой. Новую блокировку параллельного запуска не трогает.
     */
    fun releaseCommand(owner: LockOwner): String {
        val boot = owner.bootId?.let { safeBootId(it) } ?: ""
        val pid = owner.pid?.toString() ?: ""
        return "[ \"\$(cat $LOCK/boot 2>/dev/null)\" = '$boot' ] && " +
            "[ \"\$(cat $LOCK/pid 2>/dev/null)\" = '$pid' ] && rm -rf $LOCK"
    }

    /**
     * Одна команда: при необходимости снять брошенную блокировку [stale], занять (mkdir
     * атомарен) и сразу запустить скрипт обрезки. Ответ — `LOCK_OK pid=<n>` или `LOCK_BUSY`.
     *
     * [untilSec] — запасной срок блокировки, пока скрипт не записал PID (см. [LOCK_GRACE_SEC]);
     * [startSec] — uptime, в который запланирован старт (для строки статуса);
     * [bootId] — та же загрузка: после перезагрузки блокировка прошлой загрузки не считается.
     */
    fun startCommand(untilSec: Long, startSec: Long, bootId: String, delaySec: Long, stale: LockOwner? = null): String {
        val boot = safeBootId(bootId)
        val release = stale?.let { releaseCommand(it) + "; " } ?: ""
        return release + "mkdir -p $DIR; if mkdir $LOCK 2>/dev/null; then " +
            "echo '$boot' > $LOCK/boot; echo $untilSec > $LOCK/until; echo $startSec > $LOCK/start; " +
            trimCommand(delaySec) + " echo \"LOCK_OK pid=\$!\"; else echo LOCK_BUSY; fi"
    }

    /** PID из ответа [startCommand]; null — блокировку не заняли или скрипт не запустился. */
    fun startedPid(output: String): Long? =
        Regex("LOCK_OK pid=(\\d+)").find(output)?.groupValues?.get(1)?.toLongOrNull()

    /**
     * Проверить, что скрипт обрезки действительно работает: ждём, пока он запишет PID
     * (до 3 с), и проверяем процесс. Ответ — `OWNER_ALIVE <pid>` или `OWNER_DEAD <pid?>`.
     */
    fun verifyCommand(): String =
        "for i in 1 2 3; do p=\$(cat $LOCK/pid 2>/dev/null); [ x\$p != x ] && break; sleep 1; done; " +
            "if [ x\$p != x ] && kill -0 \$p 2>/dev/null; then echo \"OWNER_ALIVE \$p\"; else echo \"OWNER_DEAD \$p\"; fi"

    /** Разбор ответа [verifyCommand]: жив ли владелец и его PID. null — ответ не распознан. */
    fun parseVerify(output: String): Pair<Boolean, Long?>? {
        val m = Regex("OWNER_(ALIVE|DEAD) ?(\\d*)").find(output) ?: return null
        return (m.groupValues[1] == "ALIVE") to m.groupValues[2].toLongOrNull()
    }

    /** Только буквы, цифры и дефис: значение уходит в одинарных кавычках shell. */
    fun safeBootId(bootId: String): String =
        bootId.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }

    /** Строка `pm list packages`, означающая, что SleepFix установлен (точное совпадение). */
    const val PKG_LINE = "package:$PKG"

    /** Снять блокировку, только если она всё ещё : `$$` — PID самого скрипта. */
    private const val RELEASE_OWN = "[ \"\$(cat $LOCK/pid 2>/dev/null)\" = \"\$\$\" ] && rm -rf $LOCK"

    /**
     * Обрезка в фоне. Первым делом скрипт пишет PID в блокировку: пока он жив,
     * блокировка живая независимо от времени сна. `sleep` держит uptime-условие, штамп
     * пишем только после успешного завершения (rc=0): если обрезку прервали ребутом,
     * следующая попытка не будет ждать 3 суток. `nohup` и перенаправление ввода-вывода —
     * переживает adb-сессию. Блокировку снимает, только если она всё ещё его.
     */
    fun trimCommand(delaySec: Long): String {
        val d = delaySec.coerceAtLeast(0L)
        return "nohup sh -c 'echo \$\$ > $LOCK/pid; sleep $d; " +
            "[ -f $LOG ] && [ \"\$(wc -c < $LOG)\" -gt $LOG_MAX_BYTES ] && : > $LOG; " +
            "if ! pm list packages $PKG 2>/dev/null | grep -qx \"$PKG_LINE\"; " +
            "then echo \"skip removed \$(date +%s)\" >> $LOG; $RELEASE_OWN; exit 0; fi; " +
            "echo \"start \$(date +%s)\" >> $LOG; " +
            "sm fstrim >> $LOG 2>&1; rc=\$?; echo \"rc=\$rc \$(date +%s)\" >> $LOG; " +
            "[ \$rc -eq 0 ] && date +%s > $STAMP; $RELEASE_OWN' </dev/null >/dev/null 2>&1 &"
    }

    // ---------------------------------------------------------------- логика

    /**
     * `lastSec` — последняя известная обрезка (epoch), `null`/0 — обрезки не было.
     * Штамп из будущего (часы прыгнули) не ждём: иначе можно застрять на 3 суток.
     */
    fun needsTrim(lastSec: Long?, nowSec: Long): Boolean = when {
        lastSec == null || lastSec <= 0L -> true
        lastSec > nowSec + 3600L -> true
        else -> nowSec - lastSec > MAX_AGE_SEC
    }

    /** Сколько секунд ждать до обрезки; null — uptime неизвестен, обрезку не запускаем. */
    fun trimDelaySec(uptimeSec: Long?): Long? {
        if (uptimeSec == null) return null
        return (MIN_UPTIME_SEC + START_MARGIN_SEC - uptimeSec).coerceAtLeast(0L)
    }

    fun canStartNow(uptimeSec: Long?): Boolean =
        uptimeSec != null && trimDelaySec(uptimeSec) == 0L

    /** uptime, после которого блокировка считается брошенной. */
    fun lockUntil(uptimeSec: Long, delaySec: Long): Long =
        uptimeSec + delaySec.coerceAtLeast(0L) + LOCK_GRACE_SEC

    fun parseProbe(raw: String): Probe {
        val m = HashMap<String, String>()
        for (line in raw.lineSequence()) {
            val i = line.indexOf('=')
            if (i <= 0) continue
            val key = line.substring(0, i).trim()
            if (key in m) continue
            m[key] = line.substring(i + 1).trim()
        }
        fun num(key: String) = m[key]?.toLongOrNull()
        return Probe(
            bootId = m["boot"]?.takeIf { it.isNotBlank() },
            // «1234.56 5678.90»: берём целую часть первого числа
            uptimeSec = m["uptime"]?.substringBefore(' ')?.substringBefore('.')?.toLongOrNull(),
            nowSec = num("now"),
            ownStampSec = num("stamp"),
            sysStampSec = num("sys"),
            lockBootId = m["lockboot"]?.takeIf { it.isNotBlank() },
            lockUntilSec = num("lockuntil"),
            lockStartSec = num("lockstart"),
            uid = m["uid"],
            // Без ключа `lock` (старый формат) о каталоге судим по его файлам.
            lockPresent = m["lock"]?.let { it == "1" }
                ?: (!m["lockboot"].isNullOrBlank() || num("lockuntil") != null),
            lockPid = num("lockpid"),
            lockOwnerAlive = m["lockalive"] == "1"
        )
    }

    /**
     * Состояние задания 808 по ответу `get-job-state`. Уверенно распознаём только
     * известные формулировки; всё остальное — UNKNOWN с исходным текстом в журнале,
     * чтобы пополнить шаблоны по выводу с машины.
     */
    fun parseJobState(output: String): JobState {
        val t = output.lowercase()
        return when {
            JOB_ABSENT.containsMatchIn(t) -> JobState.CANCELLED
            JOB_RUNNING.containsMatchIn(t) -> JobState.RUNNING
            JOB_SCHEDULED.containsMatchIn(t) -> JobState.SCHEDULED
            else -> JobState.UNKNOWN
        }
    }

    /** Последняя строка `rc=<код> <epoch>` журнала обрезки. */
    fun lastRun(logTail: String): Run? = logTail.lineSequence().mapNotNull { line ->
        RUN_LINE.find(line)?.let { Run(it.groupValues[1].toIntOrNull(), it.groupValues[2].toLongOrNull()) }
    }.lastOrNull()

    fun ageText(ageSec: Long?): String = when {
        ageSec == null -> "ещё не было"
        ageSec < 60L -> "$ageSec с назад"
        ageSec < 3600L -> "${ageSec / 60L} мин назад"
        ageSec < 86400L -> "${ageSec / 3600L} ч назад"
        else -> "${ageSec / 86400L} дн назад"
    }

    fun delayText(delaySec: Long): String = when {
        delaySec < 60L -> "меньше минуты"
        else -> "${(delaySec + 59L) / 60L} мин"
    }
}
