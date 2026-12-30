package com.evolute.evodeck.core

import java.io.IOException

/**
 * evod не поставил APK. [message] — для пользователя; что делать дальше, решают по [code] ([EvodPolicy]).
 */
class EvodFailure(val code: String, message: String) : IOException("$code: $message")

/** Итог установки неизвестен: она могла пройти или ещё идёт. Повторять и ставить другим путём нельзя. */
class InstallPending(message: String) : IOException(message)

/** Сам APK не годится (подпись, версия, повреждён): хранить его незачем. */
class ApkRejected(message: String) : IOException(message)

/**
 * Один запуск root-процесса `EvoInstall` на shell-командах (без Android — JVM-тесты `EvodJobTest`).
 *
 * До 26.12.2026 смотрели только на появление JSON: `app_process`, упавший сразу (пустой `evo.dex` — код 134), выглядел как
 * «ещё ставит» все 180 с. Теперь процесс запускает оболочка, которая пишет свой pid и код выхода, поэтому конец без
 * результата виден на ближайшем опросе.
 */
internal class EvodJob(
    private val id: String,
    private val shell: (String) -> ShellResult,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) }
) {
    sealed class End {
        /** Результат `EvoInstall` (он пишется атомарно, поэтому целый). */
        data class Json(val raw: String) : End()
        /** Процесс завершился, результата нет. [code] = null — исчез, не записав код; [reached] — мог дойти до PackageInstaller. */
        data class Exited(val code: Int?, val out: String, val reached: Boolean = false) : End()
        /** Оболочка не запустилась; запоздалый старт отменён. */
        object NotStarted : End()
        /** Срок вышел, но процесс жив: установка может ещё пройти. */
        object Running : End()
        /** Связь с adbd пропала: чем кончилось, неизвестно. */
        object AdbLost : End()
    }

    private val base = "${EvoDex.DIR}/evod-$id"
    val result = "$base.json"

    /** [args] — готовые (в кавычках) аргументы `EvoInstall install`: APK, JSON, пакет, версия, sha256, откат. */
    fun run(args: String, timeoutMs: Long): End {
        val started = attempt(launchCmd(args)) ?: return End.AdbLost
        if (started.exitCode != 0) return if (cancel()) End.NotStarted else End.AdbLost
        val begin = now()
        var gone = 0
        var silent = 0
        var cancelled = false
        while (true) {
            val s = attempt(pollCmd())?.let { parse(it.output) }
            if (s == null) {
                if (++silent >= MAX_SILENT) return End.AdbLost
            } else {
                silent = 0
                if (s.json.startsWith("{")) return End.Json(s.json).also { cleanup() }
                if (s.code != null) return if (s.code == RC_CANCELLED) End.NotStarted.also { cleanup() } else exited(s.code)
                // Код пишется после смерти процесса: одного «не вижу» мало.
                gone = if (s.pid && !s.alive) gone + 1 else 0
                if (gone >= 3) return exited(null)
                if (!s.pid && now() - begin >= START_MS) {
                    // Запрет остаётся лежать: оболочка может проснуться и после нашего ухода ([busyCmd] уберёт его через час).
                    if (cancelled) return End.NotStarted
                    // Прежде чем ставить иначе, запрещаем этому запуску начаться позже.
                    if (!cancel()) return End.AdbLost
                    cancelled = true
                }
            }
            if (now() - begin >= timeoutMs) return End.Running
            sleep(POLL_MS)
        }
    }

    private fun cancel(): Boolean = attempt("touch '$base.cancel'")?.exitCode == 0

    private fun exited(code: Int?): End {
        val text = attempt("[ -e '$base.pi' ]; echo \"evod:\$?\"; tail -c 1500 '$base.out' 2>/dev/null")?.output.orEmpty()
        val mark = Regex("(?m)^evod:(\\d+)\\s*$").find(text)
        cleanup()
        // Метку не прочитали — считаем, что установка могла начаться.
        return End.Exited(code, text.substring(mark?.range?.last?.plus(1) ?: 0).trim(), reached = mark?.groupValues?.get(1) != "1")
    }

    internal fun launchCmd(args: String): String {
        // Предел KILL_S: зависший evod не должен вечно занимать установку ([busyCmd]).
        // Без pid (нет места) не запускаем: EvoDeck решил бы, что процесса нет, и поставил бы APK вторым путём.
        val body = "echo \$\$ > '$base.pid'; [ \"\$(cat '$base.pid' 2>/dev/null)\" = \$\$ ] || exit $RC_NO_PID; " +
            "if [ -e '$base.cancel' ]; then r=$RC_CANCELLED; " +
            "elif [ ! -s ${EvoDex.DEX} ]; then echo 'evo.dex пуст'; r=$RC_NO_DEX; " +
            "else CLASSPATH=${EvoDex.DEX} timeout -s KILL $KILL_S app_process /system/bin EvoInstall install $args; r=\$?; fi; " +
            "echo \$r > '$base.rc'"
        return "setsid nohup sh -c ${quote(body)} > '$base.out' 2>&1 </dev/null &"
    }

    /** Сначала код, потом JSON: раз код уже есть, то и JSON, если он был, записан раньше. */
    internal fun pollCmd(): String =
        "c=\$(cat '$base.rc' 2>/dev/null); p=\$(cat '$base.pid' 2>/dev/null); a=0; " +
            "[ -n \"\$p\" ] && grep -aq 'evod-$id' /proc/\$p/cmdline 2>/dev/null && a=1; " +
            "echo \"evod:\$a:\${p:+1}:\$c\"; cat '$result' 2>/dev/null"

    private class State(val alive: Boolean, val pid: Boolean, val code: Int?, val json: String)

    private fun parse(out: String): State? {
        // Перед ответом бывают предупреждения самого shell.
        val m = Regex("(?m)^evod:([01]):(1?):(\\d*)\\s*").find(out) ?: return null
        return State(
            alive = m.groupValues[1] == "1", pid = m.groupValues[2] == "1",
            code = m.groupValues[3].toIntOrNull(), json = out.substring(m.range.last + 1).trim()
        )
    }

    private fun attempt(cmd: String): ShellResult? = try {
        shell(cmd)
    } catch (e: InterruptedException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun cleanup() {
        attempt("rm -f '$base.pid' '$base.rc' '$base.cancel' '$base.pi'")
    }

    companion object {
        const val RC_NO_DEX = 97
        const val RC_CANCELLED = 98
        private const val RC_NO_PID = 99
        /** `EvoInstall` сам ждёт до 120 с сессию и до 125 с запасной `cmd package install`. */
        const val KILL_S = 420
        const val POLL_MS = 1_000L
        const val START_MS = 15_000L
        const val MAX_SILENT = 5

        fun quote(v: String): String = "'" + v.replace("'", "'\\''") + "'"

        /**
         * Печатает id живого evod прошлой установки; следы завершившихся убирает. `evod-other` — `EvoInstall` работает, а
         * его оболочки уже нет (её убили) или его запустила версия до 1.137.
         */
        fun busyCmd(): String =
            "n=; for f in ${EvoDex.DIR}/evod-*.pid; do [ -f \"\$f\" ] || continue; p=\$(cat \"\$f\"); b=\${f%.pid}; " +
                "if [ -n \"\$p\" ] && grep -aq \"\${b##*/}\" /proc/\$p/cmdline 2>/dev/null; then echo \"\${b##*/}\"; n=1; " +
                "else rm -f \"\$f\" \"\$b.rc\" \"\$b.cancel\" \"\$b.pi\"; fi; done; " +
                // [E] — чтобы не найти саму эту команду.
                "[ -z \"\$n\" ] && [ -n \"\$(grep -al '[E]voInstall' /proc/[0-9]*/cmdline 2>/dev/null)\" ] && echo evod-other; " +
                "find ${EvoDex.DIR} -maxdepth 1 -name 'evod-*.cancel' -mmin +60 -exec rm -f {} + 2>/dev/null; true"
    }
}

/** Что делать с итогом [EvodJob] (JVM-тесты `EvodJobTest`). */
internal object EvodPolicy {

    const val DEX = "DEX"
    const val CRASH = "EVOD_CRASH"
    const val START = "EVOD_START"
    const val LOST = "EVOD_LOST"
    const val RUNNING = "EVOD_RUNNING"
    const val ADB = "ADB_LOST"
    const val BUSY = "BUSY"
    /** Сессия отдана системе, ответа за срок нет. */
    const val TIMEOUT = "TIMEOUT"
    const val ABORTED = "ABORTED"
    private const val LAUNCHES = 2

    sealed class Verdict {
        /** Разобрать JSON результата задания [id]. */
        data class Result(val id: String, val raw: String) : Verdict()
        /** JSON нет, но PackageManager видит целевую версию. */
        data class Installed(val id: String) : Verdict()
        data class Failed(val id: String, val code: String, val message: String) : Verdict()
    }

    /** До PackageInstaller дело не дошло: тот же проверенный APK можно отдать системному установщику. */
    fun mayFallback(code: String): Boolean = code in setOf(DEX, CRASH, START)

    /** evod может ещё работать и читать APK на машине: файл там не трогаем. */
    fun isPending(code: String): Boolean = code in setOf(RUNNING, ADB, ABORTED)

    /** Чем кончилось, неизвестно: ни повтора, ни другого пути. */
    fun isUnknown(code: String): Boolean = isPending(code) || code in setOf(LOST, TIMEOUT, "NEEDS_USER_ACTION")

    /** Отказ не из-за APK: он проверен до установки, и повтор не должен качать его заново. */
    fun apkIsFine(code: String): Boolean = code !in setOf("SIGNATURE", "DOWNGRADE", "INVALID")

    /**
     * Сколько ещё ждать после неизвестного итога, мс, если спросить машину нельзя (нет ADB): дольше [EvodJob.KILL_S] evod не
     * живёт. [at] и [now] — `elapsedRealtime`; после перезагрузки счёт начинается заново, и evod уже нет.
     */
    fun waitLeftMs(at: Long, now: Long): Long =
        if (at <= 0L || now < at) 0L else (EvodJob.KILL_S * 1_000L - (now - at)).coerceAtLeast(0L)

    /**
     * Весь путь до итога. [prepare] — проверить и при нужде переложить `evo.dex`: null или причина отказа; без него
     * [launch] не зовём. Перезапуск один и только если между проверкой и падением `evo.dex` испортился ([intact] = false).
     * [installed] — видит ли PackageManager новую версию.
     */
    fun run(
        prepare: () -> String?,
        launch: () -> Pair<String, EvodJob.End>,
        intact: () -> Boolean,
        installed: () -> Boolean,
        note: (String) -> Unit = {}
    ): Verdict {
        var last: Verdict = Verdict.Failed("", DEX, "evo.dex не подготовлен")
        for (n in 1..LAUNCHES) {
            prepare()?.let { return Verdict.Failed("", DEX, "установщик не подготовлен: $it") }
            val (id, end) = launch()
            if (end is EvodJob.End.Json) return Verdict.Result(id, end.raw)
            if (end is EvodJob.End.AdbLost) {
                return Verdict.Failed(id, ADB, "связь с ADB пропала во время установки; она могла пройти — проверьте версию перед повтором")
            }
            // В журнал — сразу: проверка PackageManager ниже занимает секунды.
            val broken = end is EvodJob.End.Exited && !end.reached && DONE !in end.out &&
                (end.code == EvodJob.RC_NO_DEX || dexInOutput(end.out) || !intact())
            if (end is EvodJob.End.Exited) note(
                "evod завершился без результата: код ${end.code ?: "?"}, evo.dex ${if (broken) "испорчен" else "цел"}, " +
                    "до PackageInstaller ${if (end.reached) "мог дойти" else "не дошёл"}, вывод «${end.out.takeLast(200)}»"
            )
            if (installed()) return Verdict.Installed(id)
            if (end is EvodJob.End.Running) {
                return Verdict.Failed(id, RUNNING, "установка ещё идёт дольше обычного; итог появится при следующем открытии EvoDeck, пока не повторяйте")
            }
            if (end is EvodJob.End.NotStarted) return Verdict.Failed(id, START, "root-установщик не запустился")
            last = classify(id, end as EvodJob.End.Exited, broken)
            if (!broken) return last
        }
        return last
    }

    private fun classify(id: String, end: EvodJob.End.Exited, broken: Boolean): Verdict.Failed {
        val code = end.code
        return when {
            broken -> Verdict.Failed(id, DEX, "evo.dex на машине портится: root-установщик не может запуститься")
            // EvoInstall ловит свои ошибки и пишет JSON. Без него код до 126 — не записался результат, 137 — процесс
            // убили снаружи: в обоих случаях сессия уже могла уйти системе. Упал после метки [EvodJob.End.Exited.reached] — тоже.
            !end.reached && code != null && code >= 126 && code != 137 -> Verdict.Failed(id, CRASH, "root-установщик аварийно завершился (код $code)")
            else -> Verdict.Failed(id, LOST, "root-установщик завершился без результата (код ${code ?: "неизвестен"}); проверьте версию перед повтором")
        }
    }

    /** Последняя строка `EvoInstall`: дошёл до конца, а JSON не записал. */
    private const val DONE = "EVOINST_DONE"

    private fun dexInOutput(out: String): Boolean =
        listOf("ClassNotFoundException", "Unable to load dex", "No original dex files").any { it in out }
}
