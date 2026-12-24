package com.evolute.evodeck.core

import com.evolute.evodeck.core.SystemInstallPolicy.Lock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Установка без ADB: запрет прошивки, итог сессии, сохранность скачанного APK. */
class SystemInstallPolicyTest {

    private val off = """{"installEnabled" : false,"adbEnabled":false}"""
    private val on = """{"installEnabled": true}"""
    private val mounted = "/dev/block/dm-3 /vendor/etc/data/install_config.json ext4 rw 0 0\n"

    @Test
    fun vendorLock() {
        assertEquals(Lock.CLOSED, SystemInstallPolicy.lock(listOf(off, null), ""))
        assertEquals(Lock.OPEN, SystemInstallPolicy.lock(listOf(on, off), mounted))
        assertEquals("запасной файл", Lock.CLOSED, SystemInstallPolicy.lock(listOf(null, off), ""))
        assertEquals("конфиг не читается, подмена на месте", Lock.OPEN, SystemInstallPolicy.lock(listOf(null, null), mounted))
        assertEquals("не знаем — пробуем", Lock.UNKNOWN, SystemInstallPolicy.lock(listOf(null, null), "/dev/x /vendor ext4"))
        assertEquals(Lock.UNKNOWN, SystemInstallPolicy.lock(listOf("{}", null), null))
    }

    @Test
    fun sessionResult() {
        assertNull(SystemInstallPolicy.problem("SUCCESS", "", asked = true))
        assertTrue(SystemInstallPolicy.problem(null, "", asked = true)!!.contains("не подтверждена"))
        assertTrue(SystemInstallPolicy.problem(null, "", asked = false)!!.contains("не ответил"))
        assertTrue(SystemInstallPolicy.problem("CONFLICT", "signatures", true)!!.contains("CONFLICT (signatures)"))
        for (n in listOf(null, "ABORTED", "BLOCKED", "STORAGE")) assertTrue("$n", SystemInstallPolicy.apkIsFine(n))
        for (n in listOf("INVALID", "CONFLICT", "INCOMPATIBLE", "FAILURE")) assertFalse(n, SystemInstallPolicy.apkIsFine(n))
    }

    private fun src(p: String) = listOf(File("src/main/$p"), File("app/src/main/$p")).first { it.isFile }.readText()

    /** ADB не поднялся — не конец установки, но проверки версии и подписи те же. */
    @Test
    fun updateDoesNotStopAtMissingAdb() {
        val shell = src("java/com/evolute/evodeck/core/AdbShell.kt")
        val apk = shell.substringAfter("fun installApk(").substringBefore("private fun checkInstalled(")
        assertTrue(apk.contains("return installWithoutAdb(file, expected, e)"))
        assertTrue(apk.indexOf("expected.signer == null") < apk.indexOf("installWithoutAdb("))
        val fallback = shell.substringAfter("private fun installWithoutAdb(")
        assertTrue(fallback.indexOf("checkInstalled(expected, null)") in 0 until fallback.indexOf("SystemInstaller.install("))
        val updater = src("java/com/evolute/evodeck/core/Updater.kt")
        val keep = updater.substringAfter("catch (e: InstallUnavailable)").substringBefore("catch (e: IOException)")
        assertFalse("проверенный APK не качаем заново", keep.contains("deleteWithMeta"))
        assertTrue(src("AndroidManifest.xml").contains("android.permission.REQUEST_INSTALL_PACKAGES"))
    }

    @Test
    fun vendorLockAndSelinuxAreNotTouched() {
        val s = src("java/com/evolute/evodeck/core/SystemInstaller.kt")
        for (bad in listOf("setenforce", "writeText", "mount -o", "Runtime.getRuntime", "installFlags")) assertFalse(bad, s.contains(bad))
    }
}
