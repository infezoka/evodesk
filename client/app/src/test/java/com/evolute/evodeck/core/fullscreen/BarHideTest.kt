package com.evolute.evodeck.core.fullscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Когда прячем полосы SystemUI, что считаем успехом и как повторяем. */
class BarHideTest {

    @Test
    fun barsAreHiddenOnlyWhileEvoDeckIsOnScreen() {
        assertTrue(BarHide.wanted(evoActive = true, evoVisible = true, mapsActive = false))
        assertFalse("ушли в другое приложение", BarHide.wanted(true, evoVisible = false, mapsActive = false))
        assertFalse("тумблер выключен", BarHide.wanted(false, evoVisible = true, mapsActive = false))
        assertFalse(BarHide.wanted(false, evoVisible = false, mapsActive = false))
    }

    @Test
    fun mapsFullscreenKeepsBarsHidden() {
        for (active in listOf(true, false)) for (visible in listOf(true, false)) {
            assertTrue(BarHide.wanted(active, visible, mapsActive = true))
        }
    }

    @Test
    fun leaseOutlivesSeveralRenewals() {
        assertEquals(listOf("hide", "180"), BarHide.args(true))
        assertEquals(listOf("show"), BarHide.args(false))
        // Одно пропущенное продление полосы не возвращает; хук принимает срок до 600 с.
        assertTrue(BarHide.LEASE_S * 1000L >= 2 * BarHide.RENEW_MS)
        assertTrue(BarHide.LEASE_S <= 600)
    }

    @Test
    fun onlyConfirmedAnswerIsSuccess() {
        assertTrue(BarHide.parse("шум\nAPPLY_OK evo-barhide hide done=2\n").ok)
        assertTrue(BarHide.parse("APPLY_OK evo-barhide show").ok)
        listOf(
            null, "", "сбой", "APPLY_SKIP killed", "APPLY_OK evo-bardim on pid=1",
            "APPLY_FAIL evo-barhide в SystemUI старый хук, нужна перезагрузка ГУ"
        ).forEach { assertFalse("$it", BarHide.parse(it).ok) }
        assertEquals("скрипт не ответил", BarHide.parse("").text)
        assertTrue(BarHide.parse("APPLY_FAIL evo-barhide в SystemUI старый хук, нужна перезагрузка ГУ").text.contains("перезагрузка"))
    }

    @Test
    fun retriesSlowDownAndStop() {
        assertEquals(BarHide.RENEW_MS, BarHide.nextDelayMs(want = true, ok = true, fails = 0))
        assertNull(BarHide.nextDelayMs(want = false, ok = true, fails = 0))
        assertEquals(listOf(10_000L, 20_000L, 40_000L, 80_000L, 160_000L, 300_000L, 300_000L),
            (1..7).map { BarHide.nextDelayMs(want = true, ok = false, fails = it) })
        assertEquals(10_000L, BarHide.nextDelayMs(want = false, ok = false, fails = 1))
        assertNull(BarHide.nextDelayMs(want = false, ok = false, fails = 6))
    }
}
