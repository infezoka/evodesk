package com.evolute.evodeck

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Контракт `AdbShell.stage()` / `AdbShell.installApk()`, проверяемый по тексту исходника.
 *
 * Оба поведения — «на машине должно случиться что-то в shell» и «в release нельзя ставить
 * APK без подписи» — нельзя проверить юнит-тестом без устройства. Поэтому тест читает
 * `AdbShell.kt` и требует наличия конкретных строк: если кто-то вырежет вызов, тест упадёт.
 */
class AdbShellStageTest {

    /** Тесты Gradle идут из client/app; на всякий случай поддерживаем запуск из client/. */
    private fun moduleFile(path: String): File =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    private val adbShellKt by lazy { moduleFile("src/main/java/com/evolute/evodeck/core/AdbShell.kt") }
    private val text by lazy { adbShellKt.readText() }

    private fun body(signature: String, next: String): String {
        val from = text.indexOf(signature)
        assertTrue("в AdbShell.kt нет $signature", from >= 0)
        val to = text.indexOf(next, from)
        assertTrue("после $signature нет $next", to > from)
        return text.substring(from, to)
    }

    private val stage by lazy { body("private fun stage(", "fun trimLogs(") }
    private val trimLogs by lazy { body("fun trimLogs(", "private fun pushAsset(") }
    private val installApk by lazy { body("fun installApk(", "/** Установка APK с флешки") }

    /**
     * Квоту логов раньше держал внешний watcher. Он удалён из APK, значит вызов
     * `trimLogs` должен жить в `stage()` — иначе `/data/local/tmp` распухнет.
     */
    @Test
    fun stageTrimsLogsAndReplacesStaleAssets() {
        assertTrue("stage() не вызывает trimLogs(a)", stage.contains("trimLogs(a)"))
        assertTrue(
            "stage() не очищает файлы ассетов перед заливкой",
            stage.contains("for f in \$base/apply/*")
        )
        val purgeAt = stage.indexOf("for f in \$base/apply/*")
        val trimAt = stage.indexOf("trimLogs(a)")
        val stampAt = stage.indexOf(".stage;")
        assertTrue("trimLogs должен идти после очистки ассетов", trimAt > purgeAt)
        assertTrue("trimLogs должен идти до записи .stage", stampAt > trimAt)
    }

    /** Переименованный/удалённый долгоживущий скрипт прошлой версии останавливается до удаления файлов. */
    @Test
    fun stageStopsOrphanScriptsBeforePurge() {
        val stopAt = stage.indexOf("stopOrphanScriptsCmd(")
        val purgeAt = stage.indexOf("for f in \$base/apply/*")
        assertTrue("stage() не останавливает скрипты прошлых версий", stopAt >= 0)
        assertTrue("остановка должна быть до удаления файлов", stopAt < purgeAt)
        val cmd = com.evolute.evodeck.core.AdbShell.stopOrphanScriptsCmd(
            "/data/local/tmp/evodeck", listOf("evo-camrest.sh", "evo-common.sh", "bad name;rm")
        )
        assertTrue(cmd, cmd.contains("keep=' evo-camrest.sh evo-common.sh '"))
        assertFalse("имена со спецсимволами в shell не попадают", cmd.contains("bad name"))
        assertTrue(cmd.contains("'^/data/local/tmp/evodeck/apply/[^/]*\\.sh\$'"))
        // Один проход grep по всем cmdline вместо tr|grep на каждый pid; без -F (toybox -F
        // не видит текст после NUL — проверено на F515).
        assertTrue(cmd, cmd.contains("grep -al '/data/local/tmp/evodeck/apply/' /proc/[0-9]*/cmdline"))
        assertFalse("нельзя перебирать все /proc/[0-9]*", cmd.contains("for p in /proc/"))
        assertFalse(cmd.contains("grep -alF"))
        assertTrue("старой копии сначала штатный stop", cmd.indexOf(" stop ") < cmd.indexOf("kill "))
        assertFalse(cmd.contains("rm "))
    }

    @Test
    fun pushAssetComparesSha256AndReplacesAtomically() {
        val push = body("private fun pushAsset(", "private fun updateTime(")
        assertTrue("pushAsset должен сравнивать sha256, а не размер", push.contains("sha256sum"))
        assertTrue("локальный хеш должен считаться через InstallVerifier.sha256", push.contains("InstallVerifier.sha256"))
        assertTrue("заливка должна идти во временный файл", push.contains(".evo-tmp"))
        assertTrue("замена должна быть через mv -f", push.contains("mv -f"))
        assertTrue("старые stage-копии должны чиститься", text.contains("cleanupStageCache()"))
    }

    @Test
    fun trimLogsKeepsQuota() {
        assertTrue("логи не старше 7 дней не удаляются", trimLogs.contains("-mtime +7"))
        assertTrue("большие логи не обнуляются (-size +5M)", trimLogs.contains("-size +5M"))
        assertTrue(
            "обнуление через truncate может не существовать в toybox",
            trimLogs.contains(": > ")
        )
        assertTrue("ошибки обрезки логов должны игнорироваться", trimLogs.contains("2>/dev/null"))

        // Путь задан константой LOG_DIR и используется в trimLogs (в теле — через имя).
        assertTrue(
            "LOG_DIR должен указывать на /data/local/tmp/evodeck/logs",
            text.contains("const val LOG_DIR = \"/data/local/tmp/evodeck/logs\"")
        )
        assertTrue("trimLogs не использует LOG_DIR", trimLogs.contains("LOG_DIR"))
        assertFalse("нельзя трогать данные чужого пакета", trimLogs.contains("/data/data"))
    }

    /** На любом канале неизвестная подпись = подмена APK; установку надо отклонить до пуша. */
    @Test
    fun installApkRejectsUnreadableSignerOnAnyChannel() {
        assertFalse("проверка подписи не должна зависеть от канала", installApk.contains("BuildConfig.CHANNEL"))
        assertTrue("нет проверки непрочитанной подписи", installApk.contains("if (expected.signer == null)"))
        assertTrue(
            "нечитаемая подпись установленной версии тоже отказ",
            installApk.contains("подпись установленной версии не прочитана")
        )
        assertTrue("нет отказа от установки", installApk.contains("throw IOException("))

        // Проверка должна стоять до передачи файла: иначе тратим трафик зря.
        val checkAt = installApk.indexOf("expected.signer == null")
        val pushAt = installApk.indexOf("a.push(")
        assertTrue("проверка подписи должна быть до a.push", pushAt > checkAt)
    }

    /**
     * Подпись установленной версии сравнивается только если её запросили у PackageManager.
     * С флагами 0 она всегда пустая, и самообновление отклоняется на любой машине.
     */
    @Test
    fun installedPackageIsRequestedWithSigner() {
        val src = moduleFile("src/main/java/com/evolute/evodeck/core/InstallVerifier.kt").readText()
        assertTrue("installed() должен запрашивать подпись", src.contains("getPackageInfo(pkg, signerFlags())"))
        assertTrue("подпись файла — тем же флагом", src.contains("getPackageArchiveInfo(file.absolutePath, signerFlags())"))
        assertFalse("запрос пакета без подписи", src.contains("getPackageInfo(pkg, 0)"))
        assertTrue(src.contains("PackageManager.GET_SIGNING_CERTIFICATES"))
        assertTrue("сравнение подписей должно остаться", installApk.contains("installedSigner != expected.signer"))
    }
}
