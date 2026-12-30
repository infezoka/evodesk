package com.evolute.evodeck.core.compat

import com.evolute.evodeck.core.RpmCapture
import com.evolute.evodeck.core.SelinuxWindowPolicy
import com.evolute.evodeck.core.ShellResult

/**
 * Запуск `EvoCar` ради чтения: чем кончился, что повторить и как назвать причину. Без Android — JVM-тесты.
 *
 * 26.12.2026 (260717): `evo.dex` на устройстве был пуст, `EvoCar` падал с кодом 134 до первой строки, а в журнале стояло
 * «список свойств оборван (0)», хотя список никто не читал. Код возврата и пустой вывод теперь различаются.
 */
internal object CarDump {

    enum class Trouble {
        /** Процесс не поднялся: класс не найден, `evo.dex` пуст или повреждён. */
        DEX,
        /** SELinux не пустил к CarService. */
        BINDER,
        /** Не уложился в срок. */
        TIMEOUT,
        /** Вывод кончился раньше последней строки. */
        CUT,
        /** CarService ответил, но списка не дал. */
        NONE,
        /** Другая ошибка самого EvoCar. */
        FAIL
    }

    /** SIGABRT: так `app_process` завершается, когда не нашёл класс. */
    private const val ABORT = 134
    private const val KILLED = 137
    private val NO_CLASS = Regex("ClassNotFoundException|Unable to load dex|No original dex files|Could not find class")

    private fun rows(out: String): Int = out.lineSequence().count { it.trim().startsWith("EVOCAR_DUMP id=") }
    private fun failLine(out: String): String? = out.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("EVOCAR_FAIL") }

    /** null — ответ годится. [full] — ждём весь список, а не одно значение. */
    fun trouble(r: ShellResult, full: Boolean = true): Trouble? {
        val fail = failLine(r.output)
        return when {
            fail != null -> if (SelinuxWindowPolicy.binderFail(fail)) Trouble.BINDER else Trouble.FAIL
            "EVOCAR_" !in r.output && (r.exitCode == ABORT || NO_CLASS.containsMatchIn(r.output)) -> Trouble.DEX
            r.output.lineSequence().any { it.trim() == RpmCapture.DUMP_END } -> null
            !full && "EVOCAR_" in r.output -> null
            r.exitCode == KILLED -> Trouble.TIMEOUT
            r.output.lineSequence().any { it.trim() == "EVOCAR_DUMP none" } -> Trouble.NONE
            else -> Trouble.CUT
        }
    }

    /** Причина словами; в скобках — то, что нужно разработчику. */
    fun explain(r: ShellResult, full: Boolean = true): String {
        val n = rows(r.output)
        val tail = r.output.trim().lines().last().take(100).let { if (it.isEmpty() || it.startsWith("EVOCAR_")) "" else ", «$it»" }
        return when (trouble(r, full)) {
            null -> "прочитан"
            Trouble.DEX -> "EvoCar не запустился (код ${r.exitCode}$tail): evo.dex на устройстве пуст или повреждён"
            Trouble.BINDER -> "SELinux не пустил к CarService: ${failLine(r.output).orEmpty().take(120)}"
            Trouble.TIMEOUT -> "EvoCar не уложился в срок и остановлен, успел прочитать свойств: $n"
            Trouble.NONE -> "CarService ответил, но списка свойств не дал — ещё не готов"
            Trouble.FAIL -> failLine(r.output).orEmpty().take(160)
            Trouble.CUT ->
                if (n == 0) "EvoCar ничего не вывел (код ${r.exitCode}$tail)"
                else "список свойств оборван на $n (код ${r.exitCode}$tail)"
        }
    }

    /**
     * Прочитать с повторами, каждая мера — не больше раза: `evo.dex` перекладываем, при отказе SELinux зовём
     * [viaWindow], обрыв и срок повторяем через [RETRY_MS]. После окна обрыв не повторяем: повтору снова понадобился бы
     * Permissive. Не вышло — исключение с причиной.
     *
     * @param viaWindow тот же запуск внутри SELinux-окна; сам бросает, если окон на этот час больше нет
     */
    fun read(
        full: Boolean,
        run: () -> ShellResult,
        repairDex: () -> Boolean,
        viaWindow: () -> ShellResult,
        log: (String) -> Unit,
        sleep: (Long) -> Unit = Thread::sleep
    ): String {
        var r = run()
        if (trouble(r, full) == Trouble.DEX) {
            log("${explain(r, full)}; проверяю и перекладываю")
            check(repairDex()) { "${explain(r, full)}, переложить не удалось, причина — в строке «evo.dex:»" }
            r = run()
            check(trouble(r, full) != Trouble.DEX) { "EvoCar не запускается (код ${r.exitCode}), хотя evo.dex цел: нужен device-logcat" }
            log("evo.dex исправен, EvoCar запускается")
        }
        if (trouble(r, full) in AGAIN) {
            log("${explain(r, full)}; повторяю")
            sleep(RETRY_MS)
            r = run()
        }
        if (trouble(r, full) == Trouble.BINDER) r = viaWindow()
        // Отдельное значение разбирает тот, кто спросил: там и отказ — ответ.
        check(!full || trouble(r, full) == null) { explain(r, full) }
        return r.output
    }

    private val AGAIN = setOf(Trouble.TIMEOUT, Trouble.CUT, Trouble.NONE)
    const val RETRY_MS = 3_000L

    private val DEX_STATE = Regex("(?m)^evo\\.dex size=(\\d*) marker=(\\S*)")

    /** Приписка к `device-compat`: на чём стоит решение о записи и жив ли `EvoCar`. */
    fun note(raw: String, gate: String, error: String): String = buildString {
        append("=== итог\n").append(gate).append('\n')
        if (error.isNotEmpty()) append("последняя проверка не удалась: ").append(error).append('\n')
        val m = DEX_STATE.find(raw) ?: return@buildString
        val (size, marker) = m.destructured
        if ((size.toLongOrNull() ?: 0L) == 0L) append("evo.dex ")
            .append(if (size.isEmpty()) "нет на устройстве" else "ПУСТ")
            .append(if (marker.isEmpty()) "" else ", хотя отметка версии стоит")
            .append(": EvoCar не запускается, поэтому нет ни потока, ни списка свойств, ни установки обновлений\n")
    }
}
