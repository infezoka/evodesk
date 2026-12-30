package com.evolute.evodeck.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Единый масштаб карточек: формула, классы, минимумы и FLIP-сдвиг. */
class CardScaleTest {

    private val eps = 0.01f

    @Test
    fun smallCardIsNarrowAndCompact() {
        val s = CardScale.of(109f, 109f)
        assertEquals(CardClass.NARROW, s.cardClass)
        assertTrue(s.compact)
        assertEquals(0f, s.scale, eps)
        assertEquals(12f, s.pad, eps)
        assertEquals(8f, s.gap, eps)
        assertEquals(16f, s.titleSp, eps)
        assertEquals(13f, s.labelSp, eps)
        assertEquals(32f, s.heroSp, eps)
        assertEquals(14f, s.unitSp, eps)
        assertEquals(32f, s.iconTileDp, eps)
        assertEquals(44f, s.icon1x1Dp, eps)
        assertEquals(56f, s.appIconDp, eps)
        assertEquals(88f, s.actionMinDp, eps)
        assertEquals(26f, s.headerRowDp, eps)
        assertEquals(4f, s.meterDp, eps)
    }

    @Test
    fun twoByOneSharesNarrowScale() {
        // 2×1: меньшая сторона та же, что у 1×1 — компактная раскладка, но строка.
        val s = CardScale.of(230f, 109f)
        assertEquals(CardClass.NARROW, s.cardClass)
        assertTrue(s.compact)
        assertEquals(16f, s.titleSp, eps)
        assertEquals(CardScale.WIDE_ROW_ICON_DP, 48f, eps)
        assertEquals(CardScale.WIDE_ROW_TITLE_SP, 18f, eps)
        assertEquals(CardScale.WIDE_ROW_VALUE_SP, 32f, eps)
    }

    @Test
    fun twoByTwoIntermediateValues() {
        val s = CardScale.of(230f, 230f)
        assertEquals(CardClass.COMPACT, s.cardClass)
        assertFalse(s.compact)
        assertEquals(0.468f, s.scale, eps)
        assertEquals(21f, s.titleSp, eps)
        assertEquals(15f, s.labelSp, eps)
        assertEquals(54f, s.heroSp, eps)
        assertEquals(25f, s.unitSp, eps)
        assertEquals(14f, s.statKeySp, eps)
        assertEquals(20f, s.statValueSp, eps)
        assertEquals(43f, s.iconTileDp, eps)
        assertEquals(75f, s.appIconDp, eps)
        assertEquals(99f, s.actionMinDp, eps)
        assertEquals(34f, s.headerRowDp, eps)
        assertEquals(5.87f, s.meterDp, eps)
    }

    @Test
    fun threeByTwoIsCompactClassButNotCompactLayout() {
        val s = CardScale.of(350f, 230f)
        assertEquals(CardClass.COMPACT, s.cardClass)
        assertFalse(s.compact)
        // Высота та же, что у 2×2 — кегли те же, раскладку решает ширина.
        assertEquals(21f, s.titleSp, eps)
        assertEquals(54f, s.heroSp, eps)
        assertEquals(99f, s.actionMinDp, eps)
    }

    @Test
    fun sixByTwoStaysCompactClass() {
        val s = CardScale.of(730f, 230f)
        assertEquals(CardClass.COMPACT, s.cardClass)
        assertEquals(21f, s.titleSp, eps)
        assertEquals(54f, s.heroSp, eps)
    }

    @Test
    fun sixByThreeIsRegularAndBig() {
        val s = CardScale.of(730f, 350f)
        assertEquals(CardClass.REGULAR, s.cardClass)
        assertEquals(0.948f, s.scale, eps)
        assertEquals(25f, s.titleSp, eps)
        assertEquals(17f, s.labelSp, eps)
        assertEquals(78f, s.heroSp, eps)
        assertEquals(35f, s.unitSp, eps)
        assertEquals(15f, s.statKeySp, eps)
        assertEquals(24f, s.statValueSp, eps)
        assertEquals(55f, s.iconTileDp, eps)
        assertEquals(94f, s.appIconDp, eps)
        assertEquals(111f, s.actionMinDp, eps)
        assertEquals(40f, s.headerRowDp, eps)
        assertEquals(7.79f, s.meterDp, eps)
    }

    @Test
    fun wideClassFromMinSide() {
        assertEquals(CardClass.WIDE, CardScale.of(900f, 800f).cardClass)
        assertEquals(CardClass.REGULAR, CardClass.of(330f))
        assertEquals(CardClass.COMPACT, CardClass.of(329.9f))
        assertEquals(CardClass.NARROW, CardClass.of(199.9f))
        assertEquals(CardClass.COMPACT, CardClass.of(200f))
    }

    @Test
    fun monotonicInMinSide() {
        var prev = CardScale.of(40f)
        for (side in 41..1000) {
            val cur = CardScale.of(side.toFloat())
            fun ok(name: String, a: Float, b: Float) =
                assertTrue("$name упал на $side: $a → $b", b >= a - eps)
            ok("pad", prev.pad, cur.pad)
            ok("gap", prev.gap, cur.gap)
            ok("title", prev.titleSp, cur.titleSp)
            ok("label", prev.labelSp, cur.labelSp)
            ok("hero", prev.heroSp, cur.heroSp)
            ok("unit", prev.unitSp, cur.unitSp)
            ok("statKey", prev.statKeySp, cur.statKeySp)
            ok("statValue", prev.statValueSp, cur.statValueSp)
            ok("iconTile", prev.iconTileDp, cur.iconTileDp)
            ok("appIcon", prev.appIconDp, cur.appIconDp)
            ok("action", prev.actionMinDp, cur.actionMinDp)
            ok("header", prev.headerRowDp, cur.headerRowDp)
            ok("meter", prev.meterDp, cur.meterDp)
            prev = cur
        }
    }

    @Test
    fun minimumsNeverDrop() {
        for (side in 20..1200) {
            val s = CardScale.of(side.toFloat())
            assertTrue("заголовок ${s.titleSp} на $side", s.titleSp >= 13f)
            assertTrue("подпись ${s.labelSp} на $side", s.labelSp >= 13f)
            assertTrue("кнопка ${s.actionMinDp} на $side", s.actionMinDp >= 88f)
            assertTrue("иконка 1×1 ${s.icon1x1Dp} на $side", s.icon1x1Dp >= 44f)
            assertTrue("иконка приложения ${s.appIconDp} на $side", s.appIconDp >= 56f)
            assertTrue("hero ${s.heroSp} на $side", s.heroSp >= 32f)
            assertTrue("шкала ${s.meterDp} на $side", s.meterDp >= 4f)
        }
    }

    @Test
    fun coverFollowsCardAndStaysInRange() {
        assertEquals(147f, CardScale.of(350f, 230f).coverDp(350f, 230f), eps)
        assertEquals(88f, CardScale.of(100f, 100f).coverDp(100f, 100f), eps)
        assertEquals(200f, CardScale.of(900f, 900f).coverDp(900f, 900f), eps)
    }

    @Test
    fun flipShiftPointsBackToOldCell() {
        val f = flipShift(oldCol = 3, oldRow = 2, newCol = 1, newRow = 1, stepX = 100f, stepY = 80f)
        assertEquals(200f, f.dx, eps)
        assertEquals(80f, f.dy, eps)
        val same = flipShift(1, 1, 1, 1, 100f, 80f)
        assertEquals(0f, same.dx, eps)
        assertEquals(0f, same.dy, eps)
    }
}
