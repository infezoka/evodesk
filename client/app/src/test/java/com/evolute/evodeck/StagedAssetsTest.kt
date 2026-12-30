package com.evolute.evodeck

import com.evolute.evodeck.core.StageFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Раскладка ассетов на устройстве: `AdbShell.stage()` при смене версии удаляет файлы ассетов
 * прошлых версий в `apply/agents/bin`, но сохраняет статусы, `killed` и флаги.
 */
class StagedAssetsTest {

    private fun moduleFile(path: String): File =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    private val adbShellKt by lazy { moduleFile("src/main/java/com/evolute/evodeck/core/AdbShell.kt") }

    private fun body(signature: String, next: String): String {
        val text = adbShellKt.readText()
        val from = text.indexOf(signature)
        assertTrue("в AdbShell.kt нет $signature", from >= 0)
        val to = text.indexOf(next, from)
        assertTrue("после $signature нет $next", to > from)
        return text.substring(from, to)
    }

    @Test
    fun stageReplacesOnlyAssetFilesOnVersionChange() {
        val stage = body("private fun stage(", "fun trimLogs(")
        val names = File(moduleFile("src/main/assets/evodeck").path).list()!!.sorted()
        val items = StageFiles.plan(names) { File(moduleFile("src/main/assets/evodeck"), it).readBytes() }
        assertEquals("каждый ассет должен попадать на машину", names, items.map { it.asset }.distinct())
        assertEquals("/data/local/tmp/evodeck", StageFiles.BASE)
        val purge = StageFiles.purgeCommand(items)
        assertTrue("статусы, killed и флаги диагностики сохраняются", purge.contains("apply/status-*|apply/killed|apply/sysrq-on|apply/early-suspend"))
        assertTrue(purge.contains("for f in ${StageFiles.BASE}/apply/* ${StageFiles.BASE}/agents/* ${StageFiles.BASE}/bin/*;"))
        assertFalse("нельзя удалять каталоги целиком", purge.contains("rm -rf ${StageFiles.BASE}"))
        assertFalse("нельзя трогать данные чужих пакетов", (purge + stage).contains("/data/data"))
        assertTrue("раскладка должна быть под общим lock", stage.contains("STAGE_LOCK.tryLock("))
    }

    /**
     * Защита от порчи при массовой замене имён: в shell-присваиваниях и путях
     * не должно быть кириллицы (`TMP=$RUN/<рус. слово> x` ломает скрипт).
     * Комментарии (целые строки и хвост после ` #`) и текст в кавычках не проверяются.
     */
    @Test
    fun shellScriptsHaveNoCorruptedAssignments() {
        val assign = Regex("^(?:local\\s+|export\\s+)?[A-Za-z_][A-Za-z0-9_]*=[^\"'\\s]*[А-Яа-яЁё]")
        val bad = moduleFile("src/main/assets/evodeck").listFiles().orEmpty()
            .filter { it.isFile && it.extension == "sh" }
            .flatMap { f ->
                f.readLines().mapIndexedNotNull { i, line ->
                    val code = line.trim().replace(Regex("\\s#.*$"), "")
                    if (code.startsWith("#")) return@mapIndexedNotNull null
                    if (assign.containsMatchIn(code) || PATH_WITH_CYRILLIC.containsMatchIn(code)) {
                        "${f.name}:${i + 1}: $code"
                    } else null
                }
            }
        assertTrue("в скриптах есть присваивания/пути с кириллицей: $bad", bad.isEmpty())
    }

    /** Пути в shell-скриптах (без агентов) — только латиница. */

    /** `docs/ASSETS.lock.json` совпадает с файлами `assets/evodeck` (имена, размеры, sha256). */
    @Test
    fun assetsLockMatchesFiles() {
        val lockFile = listOf(File("../../docs/ASSETS.lock.json"), File("../docs/ASSETS.lock.json"))
            .firstOrNull { it.isFile } ?: return // запуск вне репозитория — нечего сверять
        val entry = Regex(
            "\"file\"\\s*:\\s*\"client/app/src/main/assets/evodeck/([^\"]+)\"\\s*,\\s*" +
                "\"sha256\"\\s*:\\s*\"([0-9a-f]{64})\"\\s*,\\s*\"size\"\\s*:\\s*(\\d+)"
        )
        val lock = entry.findAll(lockFile.readText())
            .associate { it.groupValues[1] to (it.groupValues[2] to it.groupValues[3].toLong()) }
        val files = moduleFile("src/main/assets/evodeck").listFiles().orEmpty().filter { it.isFile }
        assertEquals("набор файлов в ASSETS.lock.json", files.map { it.name }.toSortedSet(), lock.keys.toSortedSet())
        for (f in files) {
            val (sha, size) = lock.getValue(f.name)
            assertEquals("размер ${f.name} в ASSETS.lock.json", size, f.length())
            val md = java.security.MessageDigest.getInstance("SHA-256")
            f.inputStream().use { s ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            val actual = md.digest().joinToString("") { "%02x".format(it) }
            assertEquals("sha256 ${f.name} в ASSETS.lock.json", sha, actual)
        }
    }

    private companion object {
        /** `/<латинский сегмент>/` сразу за которым кириллица без пробела. */
        val PATH_WITH_CYRILLIC = Regex("/[A-Za-z0-9_.\\-]+/[A-Za-z0-9_.\\-]*[А-Яа-яЁё]")
    }

    @Test
    fun stagedScriptsUseOwnNames() {
        val scripts = moduleFile("src/main/assets/evodeck").listFiles().orEmpty()
            .filter { it.isFile && it.extension in setOf("sh", "js", "json") }
            .map { it.name }
        assertTrue(scripts.isNotEmpty())
        for (name in scripts) {
            assertTrue("скрипт $name должен иметь имя evo*", name.startsWith("evo"))
        }
    }
}
