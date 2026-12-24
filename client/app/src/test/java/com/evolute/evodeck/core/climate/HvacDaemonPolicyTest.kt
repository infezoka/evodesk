package com.evolute.evodeck.core.climate

import com.evolute.evodeck.core.compat.WriteGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HvacDaemonPolicyTest {

    @Test
    fun versionCheckRetriesAfterFailureButNotOnEveryPress() {
        val p = HvacDaemonPolicy
        assertTrue(p.shouldCheckVersion(checked = false, lastAttemptAt = 0L, now = 1_000L))
        // ADB был недоступен: проверка не помечена, но и не повторяется сразу.
        assertFalse(p.shouldCheckVersion(false, 1_000L, 1_000L + 5_000L))
        assertTrue(p.shouldCheckVersion(false, 1_000L, 1_000L + HvacDaemonPolicy.VERSION_RETRY_MS))
        // Часы ушли назад — тоже повторяем.
        assertTrue(p.shouldCheckVersion(false, 100_000L, 1_000L))
        // Успешно проверено — больше не проверяем.
        assertFalse(p.shouldCheckVersion(true, 0L, 10_000_000L))
    }

    @Test
    fun permissiveRetryOnlyOncePerProcess() {
        HvacDaemonPolicy.resetForTest()
        assertTrue(HvacDaemonPolicy.claimPermissiveRetry())
        assertFalse(HvacDaemonPolicy.claimPermissiveRetry())
        assertFalse(HvacDaemonPolicy.claimPermissiveRetry())
        HvacDaemonPolicy.resetForTest()
    }

    @Test
    fun warmupOnlyOncePerProcessAndIndependentOfPermissive() {
        HvacDaemonPolicy.resetForTest()
        assertTrue(HvacDaemonPolicy.claimWarmup())
        assertFalse(HvacDaemonPolicy.claimWarmup())
        // Прогрев не расходует единственную попытку permissive для явных команд.
        assertTrue(HvacDaemonPolicy.claimPermissiveRetry())
        HvacDaemonPolicy.resetForTest()
    }

    /** Демон и окно Permissive — только когда писать можно; пока не известно — ждём, а не решаем. */
    @Test
    fun warmupFollowsWriteGate() {
        val p = HvacDaemonPolicy
        assertEquals(HvacDaemonPolicy.Warmup.START, p.warmup(null, 0L))
        assertEquals(HvacDaemonPolicy.Warmup.SKIP, p.warmup(WriteGate.OTHER, 0L))
        assertEquals(HvacDaemonPolicy.Warmup.WAIT, p.warmup(WriteGate.UNKNOWN, 0L))
        assertEquals("не вечно", HvacDaemonPolicy.Warmup.SKIP, p.warmup(WriteGate.UNKNOWN, HvacDaemonPolicy.WARMUP_WAIT_MS))
        p.resetForTest()
        assertTrue(p.claimBlockedLog(WriteGate.OTHER))
        assertFalse("одна строка на причину", p.claimBlockedLog(WriteGate.OTHER))
        assertTrue(p.claimBlockedLog(WriteGate.UNKNOWN))
        p.resetForTest()
    }

    /** Таблица машины тестера (260717): до запуска демона дело не доходит ни в прогреве, ни по команде. */
    @Test
    fun daemonIsNotStartedOnOtherLayout() {
        WriteGate.resetForTest()
        try {
            WriteGate.onNames(com.evolute.evodeck.core.compat.Names260717.TABLE)
            assertEquals(HvacDaemonPolicy.Warmup.SKIP, HvacDaemonPolicy.warmup(WriteGate.refusal(), 0L))
        } finally {
            WriteGate.resetForTest()
        }
        val src = listOf(
            java.io.File("src/main/java/com/evolute/evodeck/core/climate/HvacDaemon.kt"),
            java.io.File("app/src/main/java/com/evolute/evodeck/core/climate/HvacDaemon.kt")
        ).first { it.exists() }.readText()
        for (entry in listOf("fun ensureRunning(): Boolean {", "fun send(line: String): Reply {")) {
            val body = src.substringAfter(entry)
            val gate = body.indexOf("WriteGate.refusal()?.let")
            assertTrue(entry, gate >= 0 && gate < body.indexOf("tcp(") && gate < body.indexOf("adb()") && gate < body.indexOf("restart"))
        }
        // Других входов к запуску нет: restart и окно зовут только эти двое и сам restart.
        val code = src.lineSequence().filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }.joinToString("\n")
        assertEquals(3, Regex("\\brestart\\(").findAll(code).count())
        val transport = java.io.File(root(), "core/climate/CarPropClimateTransport.kt").readText()
            .substringAfter("override suspend fun set(")
        assertTrue("до чтений у демона", transport.indexOf("WriteGate.refusal()") in 0 until transport.indexOf("else fan(value)"))
        assertTrue("обойти его может только проверенная команда", transport.contains("if (!learned) WriteGate.refusal()?.let"))
    }

    private fun root() = listOf(java.io.File("src/main/java/com/evolute/evodeck"), java.io.File("app/src/main/java/com/evolute/evodeck")).first { it.isDirectory }

    @Test
    fun permissiveRetryClaimsBeforeModeAndReleasesOwnClaimOnFailure() {
        assertTrue(HvacDaemon.PERMISSIVE_WAIT_TRIES > 0)
        assertTrue(HvacDaemon.PERMISSIVE_WAIT_MS > 0)
        val src = listOf(
            java.io.File("src/main/java/com/evolute/evodeck/core/climate/HvacDaemon.kt"),
            java.io.File("app/src/main/java/com/evolute/evodeck/core/climate/HvacDaemon.kt")
        ).first { it.exists() }.readText()
        assertTrue("ждут чужое Permissive-окно", src.contains("mode == \"Permissive\""))
        val claimAt = src.indexOf("HvacDaemonPolicy.claimPermissiveRetry()")
        val modeAt = src.indexOf("var mode = enforce(a)")
        assertTrue("claim должен быть до чтения режима", claimAt in 1 until modeAt)
        assertTrue("неудачная попытка освобождает claim", src.contains("HvacDaemonPolicy.releasePermissiveRetry()"))
        assertTrue("не трогаем чужие окна force-restore", !src.contains("restoreIfLeft(ctx, \"Климат\")"))
    }

    /** Демон: DeadObject сначала лечится переоткрытием прокси, окно чтения — не чаще раза в 30 с. */
    @Test
    fun daemonReopensProxyBeforePermissiveAndThrottlesReadWindow() {
        val root = generateSequence(java.io.File("").absoluteFile) { it.parentFile }
            .first { java.io.File(it, "native/src").isDirectory }
        val src = java.io.File(root, "native/src/EvoHvacDaemon.java").readText()
        val readInt = src.substringAfter("private static int readInt(int id) {").substringBefore("private static int readIntRaw")
        val reopenAt = readInt.indexOf("after reopen")
        val permAt = readInt.indexOf("permissiveRead(id, first)")
        assertTrue("чтение: повтор на свежем прокси до окна", reopenAt in 1 until permAt)
        val setValue = src.substringAfter("private static void setValue(").substringBefore("PERM_READ_COOLDOWN_MS = ")
        val wReopenAt = setValue.indexOf("after reopen")
        val wPermAt = setValue.indexOf("permissiveWrite(id, area, type, raw, t)")
        assertTrue("запись: повтор на свежем прокси до окна", wReopenAt in 1 until wPermAt)
        assertTrue(src.contains("PERM_READ_COOLDOWN_MS = 30_000L"))
        val permRead = src.substringAfter("private static int permissiveRead(").substringBefore("private static void releaseHold")
        val claimAt = permRead.indexOf("claimPermissiveRead()")
        val setenforceAt = permRead.indexOf("setenforce 0")
        assertTrue("троттлинг до setenforce", claimAt in 1 until setenforceAt)
        assertTrue("исходная ошибка в логе (read)", permRead.contains("\" first=\" + rootMsg(first)"))
        val permWrite = src.substringAfter("private static void permissiveWrite(").substringBefore("private static int permissiveRead(")
        assertTrue("исходная ошибка в логе (write)", permWrite.contains("\" first=\" + rootMsg(first)"))
        assertTrue("запись не троттлится", !permWrite.contains("claimPermissiveRead"))
    }
}
