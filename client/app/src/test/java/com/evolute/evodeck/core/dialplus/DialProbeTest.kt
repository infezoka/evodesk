package com.evolute.evodeck.core.dialplus

import com.evolute.evodeck.feature.FeatureCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DialProbeTest {

    @Test
    fun callLineShowsWhetherNumberWasFixed() {
        val p = DialProbe.parse("pid=6026 hook=4 flag=1 fixed=7 at=1797956235\n")
        assertEquals(DialProbe(6026, true, "1", 7, 1797956235L), p)
        assertTrue(p.describe(6), p.describe(6).startsWith("хук загружен pid=6026 flag=1 fixed=7 (+1), запись хука "))
        assertTrue(p.describe(7).contains("fixed=7 (+0)"))
        assertFalse("до звонка счётчик неизвестен", p.describe(null).contains("(+"))
    }

    @Test
    fun missingHookOrDialerIsVisible() {
        assertTrue(DialProbe.parse("pid=6026 hook=0 flag=1 fixed=3 at=1").describe(3).startsWith("хук НЕ загружен"))
        assertTrue(DialProbe.parse("pid= hook= flag=1 fixed=3 at=").describe(3).startsWith("хук НЕ загружен pid=нет"))
        assertNull(DialProbe.parse("error: closed").loaded)
    }

    @Test
    fun guardAnswerGivesCounter() {
        assertEquals(6, DialProbe.parse("APPLY_OK evo-dialplus already resident pid=6026 fixed=6").fixed)
        assertNull(DialProbe.parse("APPLY_OK evo-dialplus on pid=6026").fixed)
    }

    /** Экран показывает то, что держит сторож (настройку), а не оставшийся на диске статус скрипта. */
    @Test
    fun toggleShowsPreferenceNotStatusFile() {
        assertFalse(DialPlus.FEATURE_ID in FeatureCatalog.statusMap)
    }

    /** После ребута: звонилки ещё нет — 3, 5, 10… с, а не минута; нет ADB — раз в минуту. */
    @Test
    fun guardRetriesQuicklyWhileDialerStarts() {
        val fail = DialGuard.classify("APPLY_FAIL evo-dialplus no dialer pid")
        assertEquals(DialGuard.Result.SCRIPT_FAIL, fail)
        assertEquals(
            listOf(3_000L, 5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L),
            (1..7).map { DialGuard.nextDelayMs(fail, it) }
        )
        val ok = DialGuard.classify("APPLY_OK evo-dialplus on pid=6026")
        assertEquals(DialGuard.Result.OK, ok)
        assertEquals(60_000L, DialGuard.nextDelayMs(ok, 0))
        assertEquals(DialGuard.Result.OK, DialGuard.classify("APPLY_SKIP killed"))
        val adb = DialGuard.classify("ADB не подключён")
        assertEquals(DialGuard.Result.NO_ADB, adb)
        assertEquals(60_000L, DialGuard.nextDelayMs(adb, 1))
    }

    /** ADB нет надолго: раз в минуту — только взгляд на порт, полный подъём (DoIP) — не чаще хранителя. */
    @Test
    fun guardDoesNotRaiseAdbEveryMinute() {
        val no = DialGuard.Result.NO_ADB
        var probes = 0
        fun full(minutes: Int, listening: Boolean = false) = DialGuard.worthTrying(no, 0L, minutes * 60_000L) { probes++; listening }
        assertEquals(listOf(10), (1..10).filter { full(it) })
        assertTrue("порт ожил — сразу", full(1, listening = true))
        probes = 0
        for (r in listOf(DialGuard.Result.OK, DialGuard.Result.SCRIPT_FAIL)) assertTrue(DialGuard.worthTrying(r, 0L, 1L) { probes++; false })
        assertEquals("ADB жив — порт не трогаем", 0, probes)
        assertEquals(com.evolute.evodeck.core.keep.KeeperPlan.ADB_HEAL_GAP_MS, DialGuard.NO_ADB_FULL_MS)
    }
}
