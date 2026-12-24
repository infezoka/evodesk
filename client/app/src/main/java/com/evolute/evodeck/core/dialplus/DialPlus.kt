package com.evolute.evodeck.core.dialplus

import android.content.Context
import android.os.SystemClock
import com.evolute.evodeck.core.AdbAutoEnable
import com.evolute.evodeck.core.Applier
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.power.PowerGate
import java.io.File

/**
 * «Плюс в номерах (Bluetooth)» (docs/DIAL-PLUS.md).
 *
 * Основной и единственный рабочий путь — нативный ptrace-инжектор `evo-inject32` +
 * `.so`-хук `evo-dialhook32.so` в `com.seres.dialer`: хук подменяет номер до отправки
 * в телефон (`Parcel::writeString16`), поэтому первый звонок уходит сразу с «+79…»,
 * без сброса и перезвона. Инъекцию запускает `evo-dialplus-apply.sh` под коротким
 * permissive-окном с возвратом Enforcing; хук проверяет флаг `run/dialplus.on`.
 *
 * Сброс звонка и перезвон не используются: первый звонок не сбрасывается. Если хук
 * не загрузился, звонок идёт штатно.
 *
 * Тумблер: prefs `features/f_dial_plus` (по умолчанию выкл.). Журнал: `files/dialplus.log`.
 */
object DialPlus {

    const val FEATURE_ID = "dial_plus"
    const val SCRIPT = "evo-dialplus-apply.sh"
    private const val PREF_FILE = "features"
    private const val PREF_KEY = "f_$FEATURE_ID"
    private const val LOG_MAX = 64 * 1024L

    private val lock = Any()
    private val offLogged = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var guardThread: Thread? = null
    private var appCtx: Context? = null

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).getBoolean(PREF_KEY, false)

    /** Последний известный счётчик исправленных номеров (ответ сторожа или [onCall]). */
    @Volatile private var lastFixed: Int? = null

    /** Состояние хука одной командой, без binder: см. [DialProbe]. Только чтение. */
    private const val PROBE_CMD =
        "p=\$(pidof com.seres.dialer); p=\${p%% *}; l=/data/local/tmp/evodeck/logs/dialhook.log; " +
            "echo pid=\$p hook=\$(grep -c evo-dialhook32.so /proc/\$p/maps 2>/dev/null) " +
            "flag=\$(cat /data/local/tmp/evodeck/run/dialplus.on 2>/dev/null) " +
            "fixed=\$(grep -c 'dial number fixed' \$l 2>/dev/null) at=\$(stat -c %Y \$l 2>/dev/null)"

    /**
     * Начало/конец звонка (из [com.evolute.evodeck.core.CallResume]): строка со временем и приростом
     * счётчика. Сам хук времени не пишет, а по этой паре видно, исправил ли он номер этого звонка и был
     * ли вообще загружен в звонилку. Номер не читается и не пишется.
     */
    fun onCall(ctx: Context, started: Boolean) {
        if (!isEnabled(ctx)) return
        val app = ctx.applicationContext
        Thread({
            runCatching {
                val p = DialProbe.parse(Applier.shell(app, PROBE_CMD, Deadline.after(8_000L)))
                log(app, "call ${if (started) "start" else "end"}: ${p.describe(lastFixed)}")
                p.fixed?.let { lastFixed = it }
            }.onFailure { log(app, "call: состояние хука не прочитано — ${it.message ?: it.javaClass.simpleName}") }
        }, "evo-dialplus-call").apply { isDaemon = true }.start()
    }

    /** Тумблер из дашборда/API: сохранить и включить/выключить хук. */
    fun set(ctx: Context, on: Boolean): String {
        val app = ctx.applicationContext
        app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit().putBoolean(PREF_KEY, on).apply()
        return if (on) {
            ensure(app)
            Thread({ runApply(app, "on", "toggle") }, "evo-dialplus-inject").apply { isDaemon = true }.start()
            "хук «+» в звонилке включён"
        } else {
            stop(app)
            Thread({ runApply(app, "off", "toggle") }, "evo-dialplus-inject").apply { isDaemon = true }.start()
            "выключено"
        }
    }

    /** Идемпотентно: включено — сторож хука запущен; выключено — остановлен. */
    fun ensure(ctx: Context) {
        if (!isEnabled(ctx)) {
            stop(ctx)
            // Один раз за процесс: 22.12 хук не поднялся после ребута, а журнал об этом молчал.
            if (offLogged.compareAndSet(false, true)) {
                log(ctx.applicationContext, "тумблер выключен — хук не поднимаю")
                syncOff(ctx.applicationContext)
            }
            return
        }
        synchronized(lock) {
            if (guardThread?.isAlive == true) return
            val app = ctx.applicationContext
            appCtx = app
            val t = Thread({
                var fails = 0
                var res = DialGuard.Result.OK
                var triedAt = 0L
                while (isEnabled(app)) {
                    if (PowerGate.awake.value && PowerGate.screenOnFlow.value &&
                        DialGuard.worthTrying(res, triedAt, SystemClock.elapsedRealtime()) { AdbAutoEnable.tcpListening() }
                    ) {
                        triedAt = SystemClock.elapsedRealtime()
                        res = runApply(app, "on", "guard")
                        fails = if (res == DialGuard.Result.OK) 0 else fails + 1
                        // Выключили, пока шёл скрипт: его «вкл» могло лечь после «выкл» тумблера.
                        if (!isEnabled(app)) runApply(app, "off", "sync")
                    }
                    try {
                        Thread.sleep(DialGuard.nextDelayMs(res, fails))
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "evo-dialplus-guard")
            t.isDaemon = true
            t.start()
            guardThread = t
            log(app, "start")
        }
    }

    /**
     * Настройка явно «выкл», а на машине остался статус «вкл» (прошлый процесс не успел выключить) — довести
     * до «выкл»: уже загруженный хук перестаёт менять номера. Настройки нет вовсе — не трогаем.
     */
    private fun syncOff(app: Context) {
        if (!app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).contains(PREF_KEY)) return
        Thread({
            runCatching {
                val on = Applier.shell(app, "cat /data/local/tmp/evodeck/apply/status-dial_plus", Deadline.after(8_000L)).trim() == "on"
                if (on && !isEnabled(app)) runApply(app, "off", "sync")
            }
        }, "evo-dialplus-sync").apply { isDaemon = true }.start()
    }

    fun stop(ctx: Context) {
        synchronized(lock) {
            val app = appCtx ?: ctx.applicationContext
            val t = guardThread ?: return
            t.interrupt()
            guardThread = null
            log(app, "stop")
        }
    }

    private fun runApply(app: Context, arg: String, reason: String): DialGuard.Result {
        return runCatching {
            val out = Applier.applyScript(app, SCRIPT, arg)
            DialProbe.parse(out).fixed?.let { lastFixed = it }
            note(app, "hook $arg ($reason): ${out.lines().lastOrNull { it.isNotBlank() }?.take(160)}")
            DialGuard.classify(out)
        }.getOrElse {
            val msg = it.message ?: it.javaClass.simpleName
            note(app, "hook $arg ($reason): ошибка $msg")
            // Ненулевой код скрипта AdbShell.apply отдаёт исключением с текстом APPLY_FAIL.
            DialGuard.classify(msg)
        }
    }

    @Volatile private var lastNote = ""

    /** Сторож приходит раз в минуту с одним и тем же ответом: в журнал — только перемену (pid, счётчик, ошибка). */
    private fun note(app: Context, msg: String) {
        if (msg == lastNote) return
        lastNote = msg
        log(app, msg)
    }

    private fun log(app: Context, msg: String) {
        runCatching {
            val f = File(app.filesDir, "dialplus.log")
            if (f.length() > LOG_MAX) f.renameTo(File(app.filesDir, "dialplus.log.1"))
            f.appendText("${System.currentTimeMillis()} $msg\n")
        }
    }
}

/** Состояние хука из строки `ключ=значение`. Чистая логика, JVM-тесты. */
internal data class DialProbe(val pid: Int?, val loaded: Boolean?, val flag: String?, val fixed: Int?, val atEpochS: Long?) {

    /** [before] — счётчик до этого звонка (null — неизвестен). */
    fun describe(before: Int?): String {
        val delta = if (before != null && fixed != null && fixed >= before) " (+${fixed - before})" else ""
        val at = atEpochS?.let {
            java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(it * 1_000L))
        } ?: "-"
        val hook = when (loaded) { true -> "загружен"; false -> "НЕ загружен"; null -> "?" }
        return "хук $hook pid=${pid ?: "нет"} flag=${flag ?: "-"} fixed=${fixed ?: "-"}$delta, запись хука $at"
    }

    companion object {
        fun parse(out: String): DialProbe {
            val kv = Regex("(\\w+)=(\\S*)").findAll(out).associate { it.groupValues[1] to it.groupValues[2] }
            fun v(k: String) = kv[k]?.takeIf { it.isNotEmpty() }
            val pid = v("pid")?.toIntOrNull()
            return DialProbe(
                pid = pid,
                loaded = if (pid == null) (if ("hook" in kv) false else null) else v("hook")?.toIntOrNull()?.let { it > 0 },
                flag = v("flag"), fixed = v("fixed")?.toIntOrNull(), atEpochS = v("at")?.toLongOrNull()
            )
        }
    }
}

/**
 * Когда сторож пробует снова. После загрузки ГУ звонилка поднимается не сразу, поэтому отказ скрипта —
 * частые повторы с ростом паузы; нет ADB — раз в минуту смотрим на порт, а поднимаем его сами не чаще
 * [NO_ADB_FULL_MS]: каждая полная попытка — это DoIP, а лечит ADB хранитель.
 */
internal object DialGuard {
    enum class Result { OK, SCRIPT_FAIL, NO_ADB }

    const val STEADY_MS = 60_000L
    /** Как у хранителя ([com.evolute.evodeck.core.keep.KeeperPlan.ADB_HEAL_GAP_MS]). */
    const val NO_ADB_FULL_MS = 10 * 60_000L
    private val BACKOFF_MS = longArrayOf(3_000L, 5_000L, 10_000L, 20_000L, 40_000L)

    fun classify(out: String): Result = when {
        "APPLY_OK" in out || "APPLY_SKIP" in out -> Result.OK
        "APPLY_FAIL" in out -> Result.SCRIPT_FAIL
        else -> Result.NO_ADB
    }

    /** Запускать ли скрипт: после «нет ADB» — если порт ожил или с прошлой полной попытки прошло [NO_ADB_FULL_MS]. */
    fun worthTrying(last: Result, triedAt: Long, now: Long, listening: () -> Boolean): Boolean =
        last != Result.NO_ADB || now - triedAt >= NO_ADB_FULL_MS || listening()

    /** [fails] — отказов подряд, включая последний. */
    fun nextDelayMs(res: Result, fails: Int): Long =
        if (res != Result.SCRIPT_FAIL) STEADY_MS else BACKOFF_MS.getOrElse(fails - 1) { STEADY_MS }
}
