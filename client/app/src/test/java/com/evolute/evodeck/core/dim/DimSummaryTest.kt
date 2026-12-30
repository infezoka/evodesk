package com.evolute.evodeck.core.dim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Подписи карточки «Обслуживание → Затемнение» (ГУ + приборка). */
class DimSummaryTest {

    @Test
    fun screenLabel() {
        assertEquals("выкл", DimSummary.screen(0))
        assertEquals("выкл", DimSummary.screen(-5))
        assertEquals("затемнение 40%", DimSummary.screen(40))
        assertEquals("затемнение 90%", DimSummary.screen(150))
    }

    @Test
    fun clusterLabel() {
        assertEquals("штатно", DimSummary.cluster(100))
        assertEquals("штатно", DimSummary.cluster(140))
        assertEquals("яркость 50%", DimSummary.cluster(50))
        assertEquals("яркость 0%", DimSummary.cluster(-1))
    }

    @Test
    fun shortValueFitsTile() {
        assertEquals("ГУ выкл · пр. 100%", DimSummary.value(0, 100))
        assertEquals("ГУ 40% · пр. 50%", DimSummary.value(40, 50))
        // Плитка обзора узкая (5 в ряд): значение не длиннее 20 символов.
        assertTrue(DimSummary.value(99, 100).length <= 20)
        assertTrue(DimSummary.value(0, 100).length <= 20)
    }

    @Test
    fun activeWhenAnythingDimmed() {
        assertFalse(DimSummary.active(0, 100))
        assertTrue(DimSummary.active(20, 100))
        assertTrue(DimSummary.active(0, 75))
        assertTrue(DimSummary.active(0, 100, nightOn = true))
    }

    @Test
    fun hintShowsNightWindow() {
        assertEquals("экран ГУ и яркость приборки", DimSummary.hint(ScreenDim.NightConfig()))
        assertEquals(
            "ночь 21:00–07:00 · ГУ 85%",
            DimSummary.hint(ScreenDim.NightConfig(enabled = true))
        )
    }

    @Test
    fun `night percent of older versions is shown clamped`() {
        assertTrue(DimSummary.hint(ScreenDim.NightConfig(enabled = true, percent = 99)).endsWith("ГУ 90%"))
        assertEquals("ГУ 90% · пр. 100%", DimSummary.value(99, 100))
    }
}
