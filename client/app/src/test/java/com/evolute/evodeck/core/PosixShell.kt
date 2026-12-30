package com.evolute.evodeck.core

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Настоящий POSIX shell для тестов скриптов — один на все классы (docs/TESTING.md).
 *
 * Порядок: `EVODECK_SH`, затем `/bin/sh` (Linux, macOS) или Git Bash (Windows: обычные места установки и каталог `git.exe`
 * из `PATH`). `System32\bash.exe` — это WSL, его не берём. Ошибка в `EVODECK_SH` — падение, а не пропуск.
 */
internal object PosixShell {

    private const val NOT_FOUND = "POSIX shell не найден: поставьте Git для Windows или задайте EVODECK_SH (docs/TESTING.md)"

    val windows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")

    /** Команда запуска; null — shell нет. */
    private val command: List<String>? by lazy { find(System::getenv, windows) { File(it).isFile } }

    internal fun find(env: (String) -> String?, windows: Boolean, isFile: (String) -> Boolean): List<String>? {
        env("EVODECK_SH")?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            // Кавычки остаются от `set EVODECK_SH="C:\Program Files\…"`.
            val sh = raw.removeSurrounding("\"")
            if (isFile(sh)) return posix(sh)
            // «/bin/busybox sh»: программа с аргументами.
            val words = sh.split(' ').filter { it.isNotEmpty() }
            check(words.size > 1 && isFile(words[0])) { "EVODECK_SH указывает на несуществующий файл: $sh" }
            return words
        }
        if (!windows) return listOf("/bin/sh").takeIf { isFile(it[0]) }
        val roots = listOf("ProgramFiles", "ProgramW6432", "ProgramFiles(x86)").mapNotNull(env) +
            listOfNotNull(env("LOCALAPPDATA")?.let { "$it\\Programs" }) + "C:\\Program Files" + "C:\\Program Files (x86)"
        val fromPath = (env("PATH") ?: env("Path")).orEmpty().split(';').map { it.trim().removeSurrounding("\"").trimEnd('\\') }
            .filter { it.isNotEmpty() && isFile("$it\\git.exe") }
            // …\Git\cmd, …\Git\bin или …\Git\mingw64\bin.
            .flatMap { d -> d.substringBeforeLast('\\').let { listOf(it, it.substringBeforeLast('\\')) } }
        return (roots.map { "$it\\Git" } + fromPath).map { "$it\\bin\\bash.exe" }.firstOrNull(isFile)?.let(::posix)
    }

    /** bash из Git ближе к mksh машины в режиме POSIX. */
    private fun posix(sh: String) = if (sh.endsWith("bash.exe", ignoreCase = true)) listOf(sh, "--posix") else listOf(sh)

    /** Нет shell — тест пропускается с причиной. */
    fun require() = assumeTrue(NOT_FOUND, command != null)

    /** Тот же shell для вызова из скрипта-драйвера. */
    val quoted: String get() = command!!.joinToString(" ") { "'${it.replace('\\', '/')}'" }

    /** Путь, понятный shell: Git Bash делит `PATH` по двоеточию, поэтому `C:\x` → `/c/x`. */
    fun path(f: File): String = path(f.absolutePath, command.orEmpty().any { it.endsWith("bash.exe", ignoreCase = true) })

    internal fun path(absolute: String, gitBash: Boolean): String {
        if (!gitBash) return absolute
        val p = absolute.replace('\\', '/')
        val m = Regex("^([A-Za-z]):/(.*)$").matchEntire(p) ?: return p
        return "/${m.groupValues[1].lowercase()}/${m.groupValues[2]}"
    }

    /**
     * Временная папка, путь которой можно подставлять в команды машины без кавычек. Пользователь Windows с пробелом или
     * кириллицей в имени — не повод для пропуска: тогда папка создаётся в `build`.
     */
    fun tempFolder(): TemporaryFolder {
        val usual = File(System.getProperty("java.io.tmpdir").orEmpty()).absoluteFile
        if (plain(usual.path)) return TemporaryFolder()
        val own = File("build/tmp/shell-tests").absoluteFile
        check(plain(own.path)) { "в пути к проекту пробел или не-ASCII, команды машины так не проверить: $own" }
        own.mkdirs()
        return TemporaryFolder(own)
    }

    internal fun plain(path: String) = path.none { it == ' ' || it.code > 127 }

    class Result(val code: Int, val out: String)

    /** Выполнить [script]. Вывод идёт в файл: зависший или оставленный в фоне процесс не держит тест дольше [timeoutS]. */
    fun run(script: File, vararg args: String, timeoutS: Long = 60): Result {
        val out = File.createTempFile("sh-out", ".txt", script.parentFile)
        val p = ProcessBuilder(command!! + path(script) + args).redirectErrorStream(true).redirectOutput(out)
            // Текст скриптов — UTF-8 при любой локали среды.
            .apply { environment()["LC_ALL"] = "C.UTF-8" }.start()
        p.outputStream.close()
        val done = p.waitFor(timeoutS, TimeUnit.SECONDS)
        if (!done) p.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        val text = out.readText()
        assertTrue("shell не завершился за $timeoutS с: $text", done)
        return Result(p.exitValue(), text)
    }

    /** Команда одной строкой, как её получает `sh -c` на машине. Через файл: аргументы Windows портят кавычки и кириллицу. */
    fun eval(dir: File, command: String, timeoutS: Long = 60): Result =
        run(File.createTempFile("cmd", ".sh", dir).apply { writeText(command + "\n") }, timeoutS = timeoutS)
}
