package com.evolute.evodeck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Гейт перед сборкой: ловит ровно случай 1.135, когда на машине оказался
 * `evo.dex` 0 байт при верном маркере, и OTA/`EvoCar` молча ломались.
 * Запускается в `testReleaseUnitTest`; `scripts/release.ps1` гоняет тесты
 * отдельным шагом до `assembleRelease`.
 */
class PrebuildGuardTest {

    private val root: File by lazy {
        generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "scripts/release.ps1").isFile }
    }

    private fun sha(b: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test
    fun `asset evo dex is a real non-empty dex`() {
        val dex = File(root, "client/app/src/main/assets/evodeck/evo.dex")
        assertTrue("нет ${dex.path}", dex.isFile)
        val bytes = dex.readBytes()
        assertTrue("evo.dex слишком мал: ${bytes.size} Б", bytes.size > 1024)
        assertEquals("dex\n", String(bytes, 0, 4, Charsets.US_ASCII))
        val manifest = File(root, "native/evo.dex.src.sha256").readLines()
            .filter { it.startsWith("dex=") }.first().substringAfter('=').trim()
        assertEquals("evo.dex не совпадает с манифестом", manifest, sha(bytes))
    }

    private fun core(name: String) = File(root, "client/app/src/main/java/com/evolute/evodeck/core/$name").readText()

    /** Поведение — в `EvodJobTest` и `EvoDexSyncTest`; здесь — что установщик действительно идёт через них. */
    @Test
    fun `evod launches only through verified dex`() {
        val src = core("EvodInstaller.kt")
        val prepare = src.indexOf("prepare = { EvoDex.prepare(ctx, adb) }")
        assertTrue("нет проверки evo.dex перед запуском", prepare in 0 until src.indexOf("job.run("))
        assertFalse("evod запускается только через EvodJob", src.contains("app_process /system/bin"))
        assertFalse("ожидание — в EvodJob", src.contains("while ("))
        val job = core("EvodJob.kt")
        assertEquals("одно место запуска", 2, job.split("app_process /system/bin EvoInstall").size)
        val dex = core("EvoDex.kt")
        assertTrue("EvoDex должен сверять размер удалённого файла", dex.contains("remoteSize(shell, DEX) == size"))
        assertTrue("EvoDex должен проверять sha256 перед подменой", dex.contains("verified(shell, tmp, size, sha)"))
        assertTrue("нулевой файл с верным маркером лечится перекладкой", dex.contains("val tmp = \"\$DEX.tmp."))
    }

    /** Запасной путь — один раз, с теми же проверками подписи и версии и без обхода запретов. */
    @Test
    fun `system installer fallback keeps all checks`() {
        val shell = core("AdbShell.kt").replace("\r\n", "\n")
        val apk = shell.substringAfter("fun installApk(").substringBefore("private fun checkInstalled(")
        assertTrue(apk.contains("if (EvodPolicy.mayFallback(e.code)) {\n                    return installWithoutEvod(file, expected, e, InstallVerifier.state("))
        val fallback = shell.substringAfter("private fun installWithoutEvod(").substringBefore("fun copyForInspection(")
        assertTrue(fallback.indexOf("checkInstalled(expected, current)") in 0 until fallback.indexOf("SystemInstaller.install("))
        assertFalse("второй раз evod не зовём", fallback.contains("installRemote("))
        for (bad in listOf("setenforce", "InstallAllowBridge", "WriteGate")) {
            assertFalse(bad, listOf("EvodJob.kt", "EvodInstaller.kt", "EvodResults.kt").any { core(it).contains(bad) } || fallback.contains(bad))
        }
        val system = core("SystemInstaller.kt")
        assertTrue("после SUCCESS сверяем версию и подпись", system.indexOf("SystemInstallPolicy.mismatch(") > system.indexOf("val problem ="))
        val install = core("Updater.kt").substringAfter("adbShell.installApk(apk)").substringBefore("internal fun metaProblem(")
        assertEquals("скачанный APK удаляем, только если не годится он сам", 2, install.split("deleteWithMeta").size)
        assertTrue(install.indexOf("catch (e: ApkRejected)") in 0 until install.indexOf("deleteWithMeta"))
        assertFalse(install.substringAfter("deleteWithMeta").contains("catch ("))
        assertTrue(core("UpdateSession.kt").contains("if (t !is InstallPending) clearMarker(app)"))
    }

    /** Две установки сразу: вторая затёрла бы и удалила APK, который читает evod первой. */
    @Test
    fun `whole install is exclusive and busy is checked before push`() {
        val shell = core("AdbShell.kt")
        assertTrue(shell.contains("fun installApk(file: File): String = EvodInstaller.exclusive {"))
        assertTrue(shell.contains("fun installRemoteVerified(remote: String): String = EvodInstaller.exclusive {"))
        val body = shell.substringAfter("private fun installExclusive(").substringBefore("private fun checkInstalled(")
        assertTrue(body.indexOf("EvodInstaller.busy(ctx, a)") in 0 until body.indexOf("a.push(file, remote"))
        val noAdb = shell.substringAfter("private fun installWithoutAdb(").substringBefore("private fun installWithoutEvod(")
        assertTrue("после неизвестного итога без ADB второй путь закрыт", noAdb.indexOf("busyWithoutAdb(") in 0 until noAdb.indexOf("SystemInstaller.install("))
    }

    /** Метка «дошёл до PackageInstaller» ставится до сессии, и `evo.dex` собран уже с ней. */
    @Test
    fun `evo install marks the point of no return`() {
        val java = File(root, "native/src/EvoInstall.java").readText()
        val mark = java.indexOf("markReached(resultPath);")
        assertTrue(mark in 0 until java.indexOf("pi = installWithPackageInstaller("))
        val dex = File(root, "client/app/src/main/assets/evodeck/evo.dex").readBytes().toString(Charsets.ISO_8859_1)
        assertTrue(dex.contains("markReached"))
    }

    @Test
    fun `release script runs tests before build and preflights dex`() {
        val src = File(root, "scripts/release.ps1").readText()
        val tests = src.indexOf("gradlew.bat @testTasks")
        val build = src.indexOf("gradlew.bat @buildTasks")
        assertTrue("в release.ps1 нет отдельного запуска тестов", tests >= 0)
        assertTrue("тесты должны идти до сборки", build > tests)
        assertFalse("нельзя снова объединять тесты и сборку в один вызов", src.contains("gradlew.bat @tasks"))
        val preflight = src.indexOf("preflight: evo.dex слишком мал")
        assertTrue("preflight — до Gradle", preflight in 0 until tests)
        assertTrue("упавшие тесты останавливают сборку", src.substring(tests, build).contains("if (\$LASTEXITCODE -ne 0) { throw"))
        assertTrue("без --rerun Gradle берёт прошлый результат", src.contains(":testReleaseUnitTest\", \"--rerun\""))
        assertEquals("assembleRelease только в \$buildTasks", 2, src.split(":assembleRelease").size)
        assertTrue("нет preflight проверки размера evo.dex", src.contains("preflight: evo.dex слишком мал"))
        assertTrue("evo.dex сверяется и внутри готового APK", src.indexOf("GetEntry(\"assets/evodeck/evo.dex\")") > build)
        assertTrue("нет preflight проверки сигнатуры dex", src.contains("preflight: evo.dex не начинается с dex"))
    }

    /** PowerShell 5.1 читает файл без BOM как ANSI: на русской Windows «—» и «ф» превращались в кавычки, и скрипт не разбирался. */
    @Test
    fun `release script is readable by windows powershell`() {
        val b = File(root, "scripts/release.ps1").readBytes()
        assertEquals("нужен UTF-8 BOM", listOf(0xEF, 0xBB, 0xBF), b.take(3).map { it.toInt() and 0xFF })
    }
}
