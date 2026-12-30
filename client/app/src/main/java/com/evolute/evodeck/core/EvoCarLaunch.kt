package com.evolute.evodeck.core

import java.io.File

/**
 * Как запускать поток `EvoCar stream` (чистая логика и команды, JVM-тесты).
 *
 * CarService отдаёт `ICarProperty` новым binder'ом, а политика прошивки запрещает передать его процессу в домене su:
 * `avc: denied { transfer } scontext=u:r:carservice_app:s0 tcontext=u:r:su:s0 tclass=binder` → DeadObjectException
 * (docs/FOG-BRAKE.md). Поэтому из su в Enforcing EvoCar не поднимается никогда, и пробовать незачем.
 *
 * [Path.SHELL] — основной путь: uid остаётся 0, домен — `u:r:shell:s0` (как `EvoAudio`), SELinux не трогаем.
 * [Path.WINDOW] — запасной: su в коротком окне [SelinuxWindow]. На него переходим, только если shell-домен
 * [SHELL_TRIES] раза подряд не дал ни одного настоящего значения. Доказанный shell-путь не бросаем: его обрывы — это
 * перезапуск CarService или ADB, окно их не лечит.
 */
internal class EvoCarLaunch(startWithWindow: Boolean = false) {

    enum class Path { SHELL, WINDOW }

    enum class End {
        /** EvoCar запускался и кончился сам: отказ binder, выход, молчание. */
        FAILED,
        /** [NO_DOMAIN]: runcon на этой прошивке не работает, пробовать ещё раз незачем. */
        NO_DOMAIN,
        /** До EvoCar дело не дошло или виноват не домен: ADB, evo.dex, старый dex. */
        UNRELATED
    }

    @Volatile var path: Path = if (startWithWindow) Path.WINDOW else Path.SHELL
        private set

    /** Shell-домен в этом процессе уже давал данные дольше [PROVEN_MS]. */
    @Volatile var shellProven = false
        private set
    private var fails = 0
    private var firstValueAt = -1L

    fun onStart() {
        firstValueAt = -1L
    }

    /**
     * Строка `EVOCAR_T` из shell-домена. Одних «ERR» мало, и одной строки мало: без права читать stdin поток выходит сразу
     * после неё. true — путь только что доказан.
     */
    fun onLine(line: String, nowMs: Long): Boolean {
        if (path != Path.SHELL || shellProven || !hasValue(line)) return false
        if (firstValueAt < 0L) firstValueAt = nowMs
        if (nowMs - firstValueAt < PROVEN_MS) return false
        shellProven = true
        fails = 0
        return true
    }

    /** Сессия кончилась не по нашей воле. true — с этого места запускаем через окно. */
    fun onEnd(end: End): Boolean {
        if (path != Path.SHELL || shellProven || end == End.UNRELATED) return false
        fails++
        if (end != End.NO_DOMAIN && fails < SHELL_TRIES) return false
        path = Path.WINDOW
        return true
    }

    /**
     * Память о том, что на этой прошивке нужен [Path.WINDOW]: процесс EvoDeck часто новый на каждом пробуждении и иначе
     * каждый раз заново проверял бы shell-домен. [key] — прошивка и версия EvoDeck; запись живёт [KEEP_MS].
     */
    class Memory(private val file: File, private val key: String) {
        fun needsWindow(nowMs: Long): Boolean {
            val lines = runCatching { file.readLines() }.getOrNull() ?: return false
            val at = lines.getOrNull(1)?.toLongOrNull() ?: return false
            return lines[0] == key && nowMs - at in 0 until KEEP_MS
        }

        /** Действующую запись не продлеваем: иначе при ежедневных поездках shell-домен не проверили бы больше никогда. */
        fun remember(nowMs: Long) {
            if (needsWindow(nowMs)) return
            runCatching { file.writeText("$key\n$nowMs\n") }
        }
    }

    companion object {
        const val SHELL_TRIES = 2
        const val PROVEN_MS = 3_000L
        const val KEEP_MS = 24 * 3_600_000L

        /** Сразу после загрузки CarService сам падает и перезапускается: по такому отказу вывод не запоминаем. */
        const val BOOT_MS = 3 * 60_000L

        const val FILE = "vehicle.launch"

        /** Ответ команды вместо запуска из su, который заведомо кончился бы отказом binder. */
        const val NO_DOMAIN = "EVOCAR_NO_DOMAIN"

        /** Есть ли в строке `EVOCAR_T t=… 0xID=значение …` хоть одно прочитанное значение. */
        fun hasValue(line: String): Boolean = line.startsWith("EVOCAR_T ") &&
            line.split(' ').any { it.startsWith("0x") && it.substringAfter('=', "ERR") !in setOf("ERR", "null", "") }

        /**
         * Команда запуска. [inWindow] — окно Permissive открыто, домен не меняем. Иначе — только shell-домен: при uid 0 через
         * runcon, при uid 2000 домен и так нужный. [timeoutS] — срок для разовых чтений.
         */
        fun command(args: String, inWindow: Boolean, timeoutS: Int = 0): String {
            val run = (if (timeoutS > 0) "timeout -s KILL $timeoutS " else "") + "app_process /system/bin EvoCar $args"
            val env = "export CLASSPATH=${EvoDex.DEX}; "
            return if (inWindow) "${env}exec $run"
            else BinderCmd.PROBE + "if [ -z \"\$_b\" ] && [ \"\$(id -u 2>/dev/null)\" = 0 ]; then echo $NO_DOMAIN; exit 1; fi; " +
                env + "exec \$_b $run"
        }
    }
}
