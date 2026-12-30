package com.evolute.sleepfix

import com.evolute.sleepfix.adb.Shell
import com.evolute.sleepfix.adb.ShellResult

/**
 * Машина в миниатюре для тестов [Maintenance]: помнит, есть ли задание 808 в очереди,
 * блокировку обрезки (с PID владельца), живые процессы, часы и что было запущено.
 * Понимает ровно те команды, которые формирует `FstrimFix`; неизвестная команда — ошибка
 * теста, а не молчаливый «успех».
 */
class FakeShell : Shell {

    /** Задание 808 в очереди, пока не выполнена команда отмены. */
    var jobPresent = true

    /** Команда отмены выполнена, но задание осталось (синтаксис не подошёл к прошивке). */
    var cancelIgnored = false

    /** Произвольный ответ `get-job-state`, если задан вместо стандартного. */
    var jobRaw: String? = null

    var bootId = "11111111-2222-3333-4444-555555555555"
    var uptimeSec: Long? = 30L
    var nowSec = 1_700_000_000L
    var ownStampSec: Long? = null
    var sysStampSec: Long? = null
    var uid = "0"

    /** Каталог-блокировка обрезки: null — свободен. Ключи — файлы: boot, until, start, pid. */
    var lock: MutableMap<String, String>? = null

    /** PID живых процессов-скриптов SleepFix. */
    val alivePids = HashSet<Long>()
    private var nextPid = 4000L

    /** Выполняется в момент попытки занять блокировку (до снятия брошенной) — имитация гонки. */
    var onLockAttempt: (() -> Unit)? = null

    /** Выполняется перед каждой командой: например, двигает часы срока. */
    var onRun: ((String) -> Unit)? = null

    /** Последняя команда запуска обрезки (вместе с блокировкой). */
    var trimLaunched: String? = null

    /** Shell не смог разобрать команду запуска: блокировка занята, скрипт не стартовал. */
    var trimLaunchFails = false

    /** Скрипт стартовал, записал PID и сразу умер. */
    var scriptDiesAtOnce = false

    /** Хвост журнала обрезки, который вернёт `tail`. */
    var log = ""

    /** Команды, пришедшие на машину, по порядку. */
    val commands = ArrayList<String>()

    private fun ok(text: String) = ShellResult(0, text)

    override fun run(cmd: String): ShellResult {
        onRun?.invoke(cmd)
        commands += cmd
        return when {
            cmd == FstrimFix.cancelCommand() -> {
                if (!cancelIgnored) jobPresent = false
                ok("")
            }
            cmd == FstrimFix.jobStateCommand() ->
                jobRaw?.let { ok(it) }
                    ?: if (jobPresent) ok("Waiting: ready=true") else ShellResult(1, "Job not found")
            cmd == FstrimFix.probeCommand() -> ok(probeOutput())
            cmd == FstrimFix.logTailCommand() -> ok(log)
            cmd == FstrimFix.verifyCommand() -> {
                val pid = lock?.get("pid")?.toLongOrNull()
                ok(if (pid != null && pid in alivePids) "OWNER_ALIVE $pid" else "OWNER_DEAD ${pid ?: ""}")
            }
            cmd.contains("if mkdir ${FstrimFix.LOCK} 2>/dev/null") -> start(cmd)
            cmd.startsWith(RELEASE_PREFIX) -> {
                release(cmd)
                ok("")
            }
            else -> error("FakeShell не знает команду: $cmd")
        }
    }

    /** Сколько секунд ждёт запущенный скрипт обрезки. */
    fun launchedDelaySec(): Long? =
        trimLaunched?.let { Regex("nohup sh -c '[^']*?sleep (\\d+);").find(it)?.groupValues?.get(1)?.toLongOrNull() }

    /** Сколько раз скрипт обрезки действительно стартовал (блокировка занята — не в счёт). */
    fun launches(): Int = launchCount

    private var launchCount = 0

    /** Условное снятие: только если boot и pid блокировки совпали с ожидаемыми. */
    private fun release(cmd: String) {
        val dir = Regex.escape(FstrimFix.LOCK)
        val boot = Regex("cat $dir/boot 2>/dev/null\\)\" = '([^']*)'").find(cmd)?.groupValues?.get(1)
            ?: error("нет boot в: $cmd")
        val pid = Regex("cat $dir/pid 2>/dev/null\\)\" = '([^']*)'").find(cmd)?.groupValues?.get(1)
            ?: error("нет pid в: $cmd")
        val l = lock ?: return
        if ((l["boot"] ?: "") == boot && (l["pid"] ?: "") == pid) lock = null
    }

    private fun start(cmd: String): ShellResult {
        onLockAttempt?.invoke()
        if (cmd.startsWith(RELEASE_PREFIX)) release(cmd.substringBefore("; mkdir -p "))
        if (lock != null) return ok("LOCK_BUSY")
        val dir = Regex.escape(FstrimFix.LOCK)
        fun text(name: String) = Regex("echo '([A-Za-z0-9-]+)' > $dir/$name").find(cmd)?.groupValues?.get(1)
        fun num(name: String) = Regex("echo (\\d+) > $dir/$name").find(cmd)?.groupValues?.get(1)
        val l = mutableMapOf(
            "boot" to (text("boot") ?: error("нет boot в: $cmd")),
            "until" to (num("until") ?: error("нет until в: $cmd")),
            "start" to (num("start") ?: error("нет start в: $cmd"))
        )
        lock = l
        if (trimLaunchFails) return ShellResult(2, "sh: syntax error")
        trimLaunched = cmd
        launchCount++
        val pid = nextPid++
        l["pid"] = pid.toString()
        if (!scriptDiesAtOnce) alivePids += pid
        return ok("LOCK_OK pid=$pid")
    }

    /** Ответ на команду-«зонд»: по одному `ключ=значение` на каждый `echo` из команды. */
    private fun probeOutput(): String =
        Regex("echo \"(\\w+)=").findAll(FstrimFix.probeCommand()).map { it.groupValues[1] }
            .joinToString("\n") { "$it=${value(it)}" }

    private fun value(key: String): String = when (key) {
        "boot" -> bootId
        "uptime" -> uptimeSec?.let { "$it.40 1234.50" } ?: ""
        "now" -> nowSec.toString()
        "stamp" -> ownStampSec?.toString() ?: ""
        "sys" -> sysStampSec?.toString() ?: ""
        "lockboot" -> lock?.get("boot") ?: ""
        "lockuntil" -> lock?.get("until") ?: ""
        "lockstart" -> lock?.get("start") ?: ""
        "uid" -> uid
        "lock" -> if (lock != null) "1" else "0"
        "lockpid" -> lock?.get("pid") ?: ""
        "lockalive" -> if (lock?.get("pid")?.toLongOrNull()?.let { it in alivePids } == true) "1" else "0"
        else -> error("FakeShell не знает ключ зонда: $key")
    }

    companion object {
        private val RELEASE_PREFIX = "[ \"\$(cat ${FstrimFix.LOCK}/boot"
    }
}
