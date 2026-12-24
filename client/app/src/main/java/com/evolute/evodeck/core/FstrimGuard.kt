package com.evolute.evodeck.core

import com.evolute.evodeck.BuildConfig
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Убирает FITRIM (idle maintenance) из окна ACC off.
 *
 * Проверено на машине 2026-12-10: на ACC off Android запускал системное задание
 * `MountServiceIdler` (jobId 808), vold резал свободное место (ioctl FITRIM) дольше
 * 20 секунд, очередь virtio-диска забивалась discard'ами, freeze не укладывался в
 * окно QNX и следовал `AllReboot` (холодный старт). После отмены задания 808 и
 * одной полной обрезки на ACC on машина заснула штатно (тот же boot_id).
 *
 * Что делаем на старте приложения (root ADB):
 * 1) отменяем задание 808 — оно больше не сработает на ACC off;
 * 2) если обрезки не было дольше [MAX_AGE_SEC], запускаем `sm fstrim` в фоне —
 *    не раньше [MIN_UPTIME_SEC] после загрузки.
 *
 * Отличие от прежней версии (`client/sleepfix/FstrimFix.kt`): приложение больше **не
 * ждёт** «uptime > 10 минут» и не выходит на старте, а сразу ставит root-скрипт, который
 * сам спит остаток до [MIN_UPTIME_SEC] + [START_MARGIN_SEC] и только потом вызывает
 * `sm fstrim`. На `BOOT_COMPLETED` uptime всегда 24–34 с
 * (`docs/COLD-REBOOT-DIAGNOSIS.md`), поэтому старая проверка `canTrimNow` на старте
 * всегда возвращала «нельзя», и обрезка в EvoDeck фактически не запускалась. Во сне
 * скрипт замерзает вместе с системой: `sleep` идёт по монотонным часам, которые не
 * тикают в suspend, — поэтому обрезка не попадает в окно ACC off.
 *
 * `sm fstrim` не обновляет `/data/system/last-fstrim` (проверено 2026-12-10),
 * поэтому ведём  штамп [STAMP] и учитываем оба времени.
 *
 * Блокировка — каталог [LOCK] (`mkdir` атомарен), внутри `boot`/`pid`/`until`/`start`.
 * Живость определяется по PID (`kill -0` + `/proc/<pid>/cmdline`), а не по сроку:
 * `/proc/uptime` идёт и во сне, а `sleep` скрипта — нет.
 *
 * Чистое удаление: отложенный скрипт перед обрезкой проверяет `pm list packages`
 * (точное совпадение `package:<pkg>`) и при отсутствии пакета молча выходит.
 *
 * Если установлен отдельный `com.evolute.sleepfix`, он сам держит обрезку: отложенный
 * скрипт пишет `skip sleepfix` в журнал и выходит, чтобы не резать диск дважды.
 *
 * Отключать `MountServiceIdler` через pm disable нельзя — bootloop.
 */
object FstrimGuard {
    const val JOB_ID = "808"

    /** Перезапускать обрезку, если последняя была раньше, чем 3 суток назад. */
    const val MAX_AGE_SEC = 3L * 24 * 3600

    /**
     * Порог по `/proc/uptime` (время без сна): раньше него обрезку не начинать — окно
     * ACC off может быть близко. Приложение не ждёт: остаток срока досыпает скрипт.
     */
    const val MIN_UPTIME_SEC = 600L

    /** Запас к [MIN_UPTIME_SEC], чтобы не стартовать на границе. */
    const val START_MARGIN_SEC = 15L

    /** Каталог вне sandbox, где живут штамп, журнал и блокировка. */
    const val BASE = "/data/local/tmp"

    /** Журнал обрезки (пишет root-скрипт). */
    const val LOG = "$BASE/evo-fstrim.log"

    /** штамп времени последней УСПЕШНОЙ обрезки (epoch, секунды). */
    const val STAMP = "$BASE/evo-fstrim.stamp"

    /**
     * Блокировка от параллельной обрезки: mkdir атомарен. Внутри: `boot` (boot_id),
     * `pid` (PID отложенного скрипта, пишет сам скрипт), `until`, `start` (uptime).
     */
    const val LOCK = "$BASE/evo-fstrim.lock"

    /**
     * Запасной срок блокировки, пока скрипт не записал PID, а также для блокировок
     * без PID. Блокировку с PID держит жизнь процесса, а не срок.
     */
    const val LOCK_GRACE_SEC = 900L

    const val LOG_MAX_BYTES = 64 * 1024

    /** Отдельное приложение SleepFix: если установлено, обрезку EvoDeck не запускаем. */
    const val SLEEPFIX_PKG = "com.evolute.sleepfix"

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
            "\\b$JOB_ID\\b[^\\n]*not found|no matching job|" +
            // F515: `unknown(1000/jid808)` первой строкой ответа get-job-state.
            "^\\s*unknown\\s*(\\([^)\\n]*\\))?\\s*$",
        RegexOption.MULTILINE
    )

    /**
     * Срок одной `cmd jobscheduler …`, секунды. Проверено на машине 2026-12-21: в SELinux
     * Enforcing из контекста `u:r:su:s0` `cmd` печатает ответ меньше чем за 1 с, но **не
     * завершается**: обратный binder-вызов результата `system_server → su` режется
     * (`avc: denied { call } scontext=u:r:system_server:s0 tcontext=u:r:su:s0`). Без
     * `timeout` shell висел до socketTimeout/закрытия общей сессии Dadb → `EOFException`
     * в журнале на каждом старте. Сама отмена при этом проходит.
     */
    const val CMD_TIMEOUT_SEC = 3

    /** Код `timeout` при истечении срока: для `cmd` под Enforcing это штатно. */
    const val RC_TIMEOUT = 124

    private const val CANCEL_RC = "__CANCEL_RC="
    private const val STATE_RC = "__STATE_RC="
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
        /** Процесс [lockPid] жив и это скрипт обрезки EvoDeck (`kill -0` + cmdline). */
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

    /** Защита от двойного запуска из BootReceiver и DashboardActivity (один процесс). */
    private val running = AtomicBoolean(false)

    // ---------------------------------------------------------------- команды

    fun cancelCommand(): String = "cmd jobscheduler cancel android $JOB_ID"

    /** Состояние задания: после отмены его нет в очереди, ответ «Job not found». */
    fun jobStateCommand(): String = "cmd jobscheduler get-job-state android $JOB_ID"

    /**
     * `cmd` со сроком [CMD_TIMEOUT_SEC] (TERM, не KILL — код 124 разбирает [CancelReport]) и без
     * stdin: см. [CMD_TIMEOUT_SEC]. Домен — [BinderCmd].
     */
    private fun bounded(cmd: String): String = "timeout $CMD_TIMEOUT_SEC ${BinderCmd.inDomain(cmd)} </dev/null 2>&1"

    /**
     * Отмена и проверка одним вызовом shell (≤ 2×[CMD_TIMEOUT_SEC] с): после каждой команды
     * маркер с её кодом возврата. Разбор — [parseCancelReport].
     */
    fun cancelAndCheckCommand(): String =
        "${BinderCmd.PROBE}${bounded(cancelCommand())}; echo \"$CANCEL_RC\$?\"; " +
            "${bounded(jobStateCommand())}; echo \"$STATE_RC\$?\""

    /** Ответ [cancelAndCheckCommand]: вывод и код каждой команды; код null — маркера нет. */
    data class CancelReport(
        val cancelOut: String,
        val cancelRc: Int?,
        val stateOut: String,
        val stateRc: Int?
    ) {
        val state: JobState get() = parseJobState(stateOut)

        /** Код возврата — не сбой: 0 или срок `timeout` (cmd висит на callback, ответ уже есть). */
        fun rcOk(rc: Int?): Boolean = rc == 0 || rc == RC_TIMEOUT
    }

    fun parseCancelReport(raw: String): CancelReport {
        val text = raw.replace("\r", "")
        val ci = text.indexOf(CANCEL_RC)
        val cancelOut = (if (ci >= 0) text.substring(0, ci) else text).trim()
        val afterCancel = if (ci >= 0) text.substring(ci + CANCEL_RC.length) else ""
        val cancelRc = afterCancel.takeWhile { it.isDigit() }.toIntOrNull()
        val rest = afterCancel.substringAfter('\n', "")
        val si = rest.indexOf(STATE_RC)
        val stateOut = (if (si >= 0) rest.substring(0, si) else rest).trim()
        val stateRc = if (si >= 0) rest.substring(si + STATE_RC.length).takeWhile { it.isDigit() }.toIntOrNull() else null
        return CancelReport(cancelOut, if (ci >= 0) cancelRc else null, stateOut, stateRc)
    }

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
        // Владелец жив и это скрипт EvoDeck: PID после смерти мог достаться другому процессу.
        "lockalive" to "p=\$(cat $LOCK/pid 2>/dev/null); [ x\$p != x ] && kill -0 \$p 2>/dev/null && " +
            "grep -q evo-fstrim /proc/\$p/cmdline 2>/dev/null && echo 1 || echo 0"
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
    fun startCommand(
        untilSec: Long,
        startSec: Long,
        bootId: String,
        delaySec: Long,
        pkg: String = BuildConfig.APPLICATION_ID,
        stale: LockOwner? = null
    ): String {
        val boot = safeBootId(bootId)
        val release = stale?.let { releaseCommand(it) + "; " } ?: ""
        return release + "mkdir -p $BASE; if mkdir $LOCK 2>/dev/null; then " +
            "echo '$boot' > $LOCK/boot; echo $untilSec > $LOCK/until; echo $startSec > $LOCK/start; " +
            trimCommand(delaySec, pkg) + " echo \"LOCK_OK pid=\$!\"; else echo LOCK_BUSY; fi"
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

    /** Имя пакета для shell: только буквы, цифры, точка и подчёркивание. */
    fun safePackage(pkg: String): String =
        pkg.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '_' }
            .ifBlank { BuildConfig.APPLICATION_ID }

    /** Снять блокировку, только если она всё ещё принадлежит этому скрипту: `$$` — PID самого скрипта. */
    private const val RELEASE_OWN = "[ \"\$(cat $LOCK/pid 2>/dev/null)\" = \"\$\$\" ] && rm -rf $LOCK"

    /**
     * Обрезка в фоне. Первым делом скрипт пишет PID в блокировку: пока он жив,
     * блокировка живая независимо от времени сна. `sleep` держит uptime-условие, штамп
     * пишем только после успешного завершения (rc=0): если обрезку прервали ребутом,
     * следующая попытка не будет ждать 3 суток. `nohup` и перенаправление ввода-вывода —
     * переживает adb-сессию. Блокировку снимает, только если она всё ещё его.
     */
    fun trimCommand(delaySec: Long, pkg: String = BuildConfig.APPLICATION_ID): String {
        val d = delaySec.coerceAtLeast(0L)
        val p = safePackage(pkg)
        return "nohup sh -c 'echo \$\$ > $LOCK/pid; sleep $d; ${BinderCmd.PROBE}" +
            "[ -f $LOG ] && [ \"\$(wc -c < $LOG)\" -gt $LOG_MAX_BYTES ] && : > $LOG; " +
            "if ! ${BinderCmd.part("pm list packages $p", 30)} 2>/dev/null | grep -qx \"package:$p\"; " +
            "then echo \"skip removed \$(date +%s)\" >> $LOG; $RELEASE_OWN; exit 0; fi; " +
            // Отдельный SleepFix сам запускает sm fstrim: вторая обрезка не нужна.
            "if ${BinderCmd.part("pm list packages $SLEEPFIX_PKG", 30)} 2>/dev/null | grep -qx \"package:$SLEEPFIX_PKG\"; " +
            "then echo \"skip sleepfix \$(date +%s)\" >> $LOG; $RELEASE_OWN; exit 0; fi; " +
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

    /** Обрезку можно стартовать прямо сейчас: прошло [MIN_UPTIME_SEC] + [START_MARGIN_SEC]. */
    fun canStartNow(uptimeSec: Long?): Boolean =
        uptimeSec != null && trimDelaySec(uptimeSec) == 0L

    /** Прежнее имя [canStartNow]; оставлено для совместимости с вызовами и тестами. */
    fun canTrimNow(uptimeSec: Long?): Boolean = canStartNow(uptimeSec)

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
     * известные формулировки; всё остальное — UNKNOWN с исходным текстом в журнале.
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

    // ---------------------------------------------------------------- машина

    /**
     * Отменить job 808 и **проверить** результат по `get-job-state`: «not found»/«unknown»
     * значит, задания в очереди нет (отмена удалась); `RUNNING` — задание уже выполняется,
     * обрезка может совпасть с окном ACC off (предупреждение в журнал). Ошибка самой
     * команды тоже пишется в журнал, а не теряется.
     *
     * Обе команды — одним вызовом shell и со сроком `timeout` ([cancelAndCheckCommand]):
     * под Enforcing `cmd` не завершается сам (см. [CMD_TIMEOUT_SEC]). Сбой транспорта
     * (EOF/IOException: общую сессию Dadb закрыл другой поток) — одна повторная попытка,
     * через [reopen] (свежая сессия), если он задан; успешный повтор журнал не засоряет.
     *
     * @param reopen свежий Adb для повтора; null — повтор по той же сессии
     * @return вывод `cmd jobscheduler cancel`; null — ADB недоступен/команда не выполнилась
     */
    fun cancel(adb: Adb, reopen: (() -> Adb?)? = null): String? =
        cancelWith(
            shellFor = { attempt ->
                val a = if (attempt == 0) adb else (reopen?.let { runCatching { it() }.getOrNull() } ?: adb)
                a::shell
            },
            log = Journal::line
        )?.cancelOut

    /**
     * Чистая логика [cancel]: [shellFor] даёт shell для попытки 0..[attempts]-1 (null —
     * попытку пропустить), [log] — строка журнала, [pause] — пауза между попытками (мс).
     */
    fun cancelWith(
        shellFor: (attempt: Int) -> ((String) -> ShellResult)?,
        log: (String) -> Unit,
        attempts: Int = 2,
        pause: (Long) -> Unit = { runCatching { Thread.sleep(it) } }
    ): CancelReport? {
        var error: Throwable? = null
        var report: CancelReport? = null
        for (i in 0 until attempts.coerceAtLeast(1)) {
            if (i > 0) pause(RETRY_PAUSE_MS)
            val shell = shellFor(i) ?: continue
            try {
                report = parseCancelReport(shell(cancelAndCheckCommand()).output)
                break
            } catch (t: Throwable) {
                error = t
            }
        }
        if (report == null) {
            val why = error?.let { it.message?.let { m -> "${it.javaClass.simpleName}: $m" } ?: it.javaClass.simpleName }
                ?: "ADB недоступен"
            log("FITRIM: отменить job $JOB_ID не удалось ($attempts попытки): $why")
            return null
        }
        if (!report.rcOk(report.cancelRc)) {
            log("FITRIM: cancel вернул ${report.cancelRc ?: "?"}: ${report.cancelOut.take(120)}")
        }
        // Ответ get-job-state не пришёл, но cancel сам сказал «нет такого задания» — тоже отсутствует.
        val state = report.state.takeIf { it != JobState.UNKNOWN }
            ?: parseJobState(report.cancelOut).takeIf { it == JobState.CANCELLED }
            ?: JobState.UNKNOWN
        when (state) {
            JobState.CANCELLED -> Unit
            JobState.SCHEDULED -> log("FITRIM: job $JOB_ID всё ещё в очереди")
            JobState.RUNNING -> log("FITRIM: job $JOB_ID уже выполняется — обрезка может совпасть с окном ACC off")
            JobState.UNKNOWN -> log(
                "FITRIM: состояние job $JOB_ID не распознано (rc=${report.stateRc ?: "?"}): " +
                    report.stateOut.ifBlank { report.cancelOut }.replace('\n', ' ').take(120)
            )
        }
        return report
    }

    private const val RETRY_PAUSE_MS = 700L

    /** Снимок состояния машины; null — машина не ответила. */
    fun probe(adb: Adb): Probe? = runCatching { parseProbe(adb.shell(probeCommand()).output) }.getOrNull()

    /**
     * Запустить отложенную обрезку, если она давно не проходила. Возвращает true, если
     * скрипт поставлен (сразу или с задержкой). Ошибки не пробрасываются: это фоновая
     * оптимизация, а не критичный путь.
     *
     * @param pkg пакет EvoDeck: отложенный скрипт проверит, что приложение ещё установлено
     */
    @Synchronized
    fun trimIfNeeded(adb: Adb, pkg: String = BuildConfig.APPLICATION_ID): Boolean {
        if (!running.compareAndSet(false, true)) return false
        try {
            val probe = probe(adb) ?: return false
            val now = probe.nowSec ?: (System.currentTimeMillis() / 1000L)
            if (!needsTrim(probe.lastTrimSec, now)) return false
            val delay = trimDelaySec(probe.uptimeSec) ?: return false
            val uptime = probe.uptimeSec ?: return false
            val boot = probe.bootId?.takeIf { it.isNotBlank() } ?: return false
            if (probe.lockState == LockState.LIVE) return false
            val stale = if (probe.lockState == LockState.STALE) probe.lockOwner else null
            val out = runCatching {
                adb.shell(
                    startCommand(lockUntil(uptime, delay), uptime + delay, boot, delay, pkg, stale)
                ).output
            }.getOrNull() ?: return false
            if (out.contains("LOCK_BUSY")) return false
            val pid = startedPid(out)
            if (pid == null) {
                runCatching { adb.shell(releaseCommand(LockOwner(boot, null))) }
                return false
            }
            // Скрипт мог упасть сразу (нет sh, нет прав): проверяем, что он жив.
            val verify = runCatching { parseVerify(adb.shell(verifyCommand()).output) }.getOrNull()
            if (verify != null && !verify.first && delay > 0L) {
                runCatching { adb.shell(releaseCommand(LockOwner(boot, verify.second))) }
                return false
            }
            return true
        } catch (_: Throwable) {
            return false
        } finally {
            running.set(false)
        }
    }

    /** Полный цикл: отмена задания + обрезка при необходимости. */
    fun apply(adb: Adb, pkg: String = BuildConfig.APPLICATION_ID, reopen: (() -> Adb?)? = null): Boolean {
        cancel(adb, reopen)
        // Сессию мог закрыть другой поток (тот же сбой, что лечит повтор в cancel).
        val live = if (reopen != null && !adb.alive()) runCatching { reopen() }.getOrNull() ?: adb else adb
        return trimIfNeeded(live, pkg)
    }
}
