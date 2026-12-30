package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Правила OTA-загрузки: метаданные обязательны на любом канале, 4xx не повторяем. */
class UpdaterDownloadPolicyTest {

    private val sha = "a".repeat(64)

    @Test
    fun metaRequiresShaAndSizeOnAnyChannel() {
        assertNull(Updater.metaProblem(Updater.Latest(100, "1.99", sha, 1234L)))
        assertNotNull(Updater.metaProblem(Updater.Latest(100, "1.99", "", 1234L)))
        assertNotNull(Updater.metaProblem(Updater.Latest(100, "1.99", "abc", 1234L)))
        assertNotNull(Updater.metaProblem(Updater.Latest(100, "1.99", sha, 0L)))
        assertNull(Updater.metaProblem(Updater.Latest(100, "1.99", sha.uppercase(), 1L)))
    }

    @Test
    fun authAndMissingAreNotRetried() {
        for (c in listOf(400, 401, 403, 404, 410)) assertFalse("$c", Updater.retryable(c))
        for (c in listOf(408, 429, 500, 502, 503)) assertTrue("$c", Updater.retryable(c))
    }

    @Test
    fun downloadAsksForConcreteVersion() {
        assertEquals(
            "https://h/v1/app/download?channel=test&versionCode=100",
            Updater.downloadUrl("https://h", "test", 100)
        )
        assertEquals("https://h/v1/app/download?channel=test", Updater.downloadUrl("https://h", "test", -1))
    }

    /** Таймаут evod: та же версия с тем же lastUpdateTime — установки не было. */
    @Test
    fun evodTimeoutNeedsRealChange() {
        val s = { vc: Long, lu: String -> InstallVerifier.PkgState(vc, lu) }
        assertTrue(EvodInstaller.timeoutVerified(null, s(100, "t1"), 100))
        assertTrue(EvodInstaller.timeoutVerified(s(99, "t0"), s(100, "t1"), 100))
        assertTrue(EvodInstaller.timeoutVerified(s(100, "t0"), s(100, "t1"), 100))
        assertFalse(EvodInstaller.timeoutVerified(s(100, "t0"), s(100, "t0"), 100))
        assertFalse(EvodInstaller.timeoutVerified(s(100, ""), s(100, ""), 100))
        assertFalse(EvodInstaller.timeoutVerified(s(99, "t0"), s(99, "t0"), 100))
        assertFalse(EvodInstaller.timeoutVerified(s(99, "t0"), null, 100))
    }

    @Test
    fun healOnlyForReadValueAndRateLimited() {
        AdbShell.resetHealForTest()
        assertFalse("adb_enabled не прочитан — не лечим вслепую", AdbShell.healAllowed("", 1_000L))
        assertFalse(AdbShell.healAllowed("1", 1_000L))
        assertTrue(AdbShell.healAllowed("0", 1_000L))
        assertFalse("повтор раньше интервала", AdbShell.healAllowed("0", 2_000L))
        assertTrue(AdbShell.healAllowed("0", 1_000L + AdbShell.HEAL_MIN_INTERVAL_MS))
        AdbShell.resetHealForTest()
    }
}
