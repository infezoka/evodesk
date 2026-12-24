package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelinuxWindowPolicyTest {

    @Test
    fun binderFailMatchesEvoCarDeadObject() {
        assertTrue(
            SelinuxWindowPolicy.binderFail(
                "EVOCAR_FAIL DeadObjectException: Transaction failed on small parcel; remote process probably died"
            )
        )
        assertTrue(SelinuxWindowPolicy.binderFail("EVOCAR_FAIL java.lang.SecurityException: denied"))
        assertFalse(SelinuxWindowPolicy.binderFail("EVOCAR_FAIL no property 0x1234"))
        assertFalse(SelinuxWindowPolicy.binderFail(null))
    }

    @Test
    fun parseEnforce() {
        assertEquals(true, SelinuxWindowPolicy.parseEnforce("Enforcing\n"))
        assertEquals(false, SelinuxWindowPolicy.parseEnforce("Permissive"))
        assertEquals(false, SelinuxWindowPolicy.parseEnforce("0"))
        assertNull(SelinuxWindowPolicy.parseEnforce("setenforce: Couldn't set enforcing status to '0': Permission denied"))
        assertNull(SelinuxWindowPolicy.parseEnforce(""))
    }

    @Test
    fun vehicleQuotaIsSeparate() {
        SelinuxWindowPolicy.resetForTest()
        repeat(SelinuxWindowPolicy.MAX_WINDOWS) { assertTrue(SelinuxWindowPolicy.claim("Климат", 0L)) }
        assertFalse("общая квота исчерпана", SelinuxWindowPolicy.claim("ПТФ-стоп", 0L))
        assertTrue("поток машины не страдает", SelinuxWindowPolicy.claim(SelinuxWindowPolicy.VEHICLE_TAG, 0L))
        SelinuxWindowPolicy.resetForTest()
        assertTrue(SelinuxWindowPolicy.WINDOW_MS <= 3_000L)
    }

    /** Обучение не оставляет климат и ПТФ без окон, а общее число окон в час прежнее. */
    @Test
    fun diagnosticsLeaveWindowsForClimateAndFog() {
        val p = SelinuxWindowPolicy
        p.resetForTest()
        val diag = p.MAX_WINDOWS - p.RESERVED
        for (i in 0 until diag) assertTrue(p.claim("compat", i * 1_000L))
        assertFalse(p.claim("compat", 60_000L))
        assertFalse("общая с обучением доля", p.claim("rpm-dump", 60_000L))
        assertFalse("сеанс обучения — в той же доле", p.claim(p.LEARN_TAG, 60_000L))
        assertEquals("ждать, пока выйдет самое старое", p.LIMIT_INTERVAL_MS - 60_000L, p.waitMs("compat", 60_000L))
        repeat(p.RESERVED) { assertTrue(p.claim(if (it % 2 == 0) "Климат" else "ПТФ-стоп", 60_000L)) }
        assertFalse("всего не больше ${p.MAX_WINDOWS}", p.claim("Климат", 60_000L))
        assertEquals(0L, p.waitMs(p.VEHICLE_TAG, 60_000L))
        // Климат занял запас: обучению ждать дольше, пока окон снова не станет меньше его доли.
        val w = p.waitMs("compat", 60_000L)
        assertFalse(p.claim("compat", 60_000L + w - 1))
        assertTrue(p.claim("compat", 60_000L + w))
        p.resetForTest()
    }

    @Test
    fun quotaNoteNamesTheReasonAndTime() {
        val n = com.evolute.evodeck.core.compat.CompatRuntime
        assertNull(n.quotaNote(0L))
        assertTrue(n.quotaNote(61_000L)!!.endsWith("через 2 мин"))
    }

    /** Лимит скользящий: процесс живёт неделями и не должен навсегда потерять окна. */
    @Test
    fun limitRecoversAfterInterval() {
        SelinuxWindowPolicy.resetForTest()
        val tag = SelinuxWindowPolicy.VEHICLE_TAG
        val hour = SelinuxWindowPolicy.LIMIT_INTERVAL_MS
        for (i in 0 until SelinuxWindowPolicy.MAX_WINDOWS) assertTrue(SelinuxWindowPolicy.claim(tag, i * 1_000L))
        assertFalse(SelinuxWindowPolicy.claim(tag, hour - 1))
        assertTrue("вышло самое старое окно", SelinuxWindowPolicy.claim(tag, hour))
        assertFalse("освободилось только одно", SelinuxWindowPolicy.claim(tag, hour + 1))
        for (i in 0 until SelinuxWindowPolicy.MAX_WINDOWS) assertTrue(SelinuxWindowPolicy.claim(tag, 3 * hour + i))
        SelinuxWindowPolicy.resetForTest()
    }

    /** Чужой живой hold (в т.ч. старый pid-файл EvoInstall) — Enforcing не возвращаем, метка в выводе. */
    @Test
    fun restoreRespectsOtherHolders() {
        val scan = SelinuxHoldPolicy.releaseScanCmd(SelinuxHoldPolicy.lockPath("evodeck", 42), owed = true)
        assertTrue(scan, scan.contains(SelinuxHoldPolicy.LEGACY_HOLD))
        assertTrue(scan, scan.contains("${SelinuxHoldPolicy.DIR}/evo-inject-*.lock"))
        assertTrue(SelinuxWindow.heldByOther("EVO_SELINUX_HOLD\nPermissive"))
        assertFalse(SelinuxWindow.heldByOther("Enforcing"))
        assertFalse(SelinuxWindow.heldByOther(null))
        SelinuxWindow.resetActiveForTest()
        assertEquals(0, SelinuxWindow.activeCount())
    }
}
