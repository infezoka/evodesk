package com.evolute.evodeck.ui.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrakeCaptionTest {

    /** Строки карточки по «живым» данным потока — тот же вход, что подаёт ClusterOverlayService. */
    private fun lines(brake: Boolean?, power: Double?, regen: Boolean, featureNote: String? = null): BrakeCaption.Lines =
        BrakeCaption.of(fresh = true, brake = brake, powerKw = power, regen = regen, featureNote = featureNote).lines

    private val pedalLit = BrakeCaption.Lines("педаль", "горят")
    private val regenDark = BrakeCaption.Lines("рекуп.", "не горят")
    private val pedalReleased = BrakeCaption.Lines("педаль", "свободна")

    @Test
    fun pedalPressedMeansStockLampsLit() {
        // Педаль важнее рекуперации: стопы зажигает штатная проводка, стопы EvoDeck не нужны.
        assertEquals(pedalLit, lines(brake = true, power = -20.0, regen = true))
        assertEquals(pedalLit, lines(brake = true, power = 0.0, regen = false))
    }

    @Test
    fun strongRegenByPower() {
        assertEquals(regenDark, lines(brake = false, power = -5.0, regen = false))
        assertEquals(regenDark, lines(brake = false, power = -12.4, regen = false))
    }

    @Test
    fun strongRegenByFlag() {
        // Признак regen из vehicle.json достаточен, даже если мощность выше −5 кВт.
        assertEquals(regenDark, lines(brake = false, power = -2.0, regen = true))
        // Педали в данных нет: горят ли стопы, неизвестно — не угадываем.
        assertEquals(BrakeCaption.Lines("—", null), lines(brake = null, power = -9.0, regen = false))
    }

    @Test
    fun pedalReleasedWithoutStrongRegen() {
        assertEquals(pedalReleased, lines(brake = false, power = 0.0, regen = false))
        assertEquals(pedalReleased, lines(brake = false, power = 15.0, regen = false))
        // Слабая рекуперация без признака regen — не повод предупреждать.
        assertEquals(pedalReleased, lines(brake = false, power = -4.9, regen = false))
    }

    @Test
    fun noDataIsDash() {
        // Ключа brake нет и рекуперации нет; устаревшие данные — тоже «нет данных».
        assertEquals(BrakeCaption.Lines("—", null), lines(brake = null, power = 0.0, regen = false))
        assertEquals(
            BrakeCaption.Card(BrakeLampState.UNKNOWN, BrakeCaption.Lines("—", null)),
            BrakeCaption.of(fresh = false, brake = true, powerKw = -20.0, regen = true, featureNote = null)
        )
    }

    /** Значок и строки меняются вместе: педаль → BRAKE, рекуперация → REGEN, нет данных → UNKNOWN. */
    @Test
    fun iconStateMatchesLines() {
        fun state(brake: Boolean?, power: Double?, regen: Boolean) =
            BrakeCaption.of(fresh = true, brake = brake, powerKw = power, regen = regen, featureNote = null).state
        assertEquals(BrakeLampState.BRAKE, state(brake = true, power = -20.0, regen = true))
        assertEquals(BrakeLampState.REGEN, state(brake = false, power = -5.0, regen = false))
        assertEquals(BrakeLampState.REGEN, state(brake = false, power = 0.0, regen = true))
        assertEquals(BrakeLampState.IDLE, state(brake = false, power = -4.9, regen = false))
        assertEquals(BrakeLampState.UNKNOWN, state(brake = null, power = 0.0, regen = false))
    }

    /** Состояние автостопов и ПТФ — отдельно: педаль и штатные стопы видны всегда. */
    @Test
    fun featureNoteNeverReplacesPedal() {
        for (f in listOf("ПТФ: горят", "ПТФ-стоп: сбой", "ПТФ-стоп: нет связи", "автостоп: сбой", "автостоп: тест")) {
            assertEquals(pedalLit.copy(feature = f), lines(brake = true, power = 0.0, regen = false, featureNote = f))
            assertEquals(pedalReleased.copy(feature = f), lines(brake = false, power = 0.0, regen = false, featureNote = f))
            assertEquals(regenDark.copy(feature = f), lines(brake = false, power = -20.0, regen = true, featureNote = f))
        }
        // Пустая подпись — как отсутствие; данные устарели — подтвердить нечем.
        assertEquals(pedalLit, lines(brake = true, power = 0.0, regen = false, featureNote = "  "))
        assertNull(BrakeCaption.of(false, true, null, false, "ПТФ: горят").lines.feature)
    }

    @Test
    fun featureHasShortForm() {
        assertEquals(listOf("ПТФ-стоп: нет связи", "ПТФ: нет связи"), BrakeCaption.featureLabels("ПТФ-стоп: нет связи"))
        assertEquals(listOf("автостоп: нет"), BrakeCaption.featureLabels("автостоп: нет"))
        assertTrue(BrakeCaption.featureLabels(null).isEmpty())
    }

    /** В карточках по умолчанию и крупнее у подписи своя строка, и кегль педали от неё не меняется. */
    @Test
    fun featureHasItsOwnRow() {
        for ((w, h) in listOf(102 to 75, 120 to 88, 220 to 90, 300 to 200)) {
            val plain = ClusterCardStyle.layout(ClusterWidget.Kind.BRAKE, w.toFloat(), h.toFloat(), hasSub = true)
            val l = ClusterCardStyle.layout(ClusterWidget.Kind.BRAKE, w.toFloat(), h.toFloat(), hasSub = true, hasFeature = true)
            assertTrue("$w×$h", l.featureSize >= 9.5f)
            assertEquals("$w×$h", plain.valueSize, l.valueSize, 0f)
            assertTrue(l.featureBaseline <= if (l.centered) l.art!!.top + 0.5f else l.valueTop)
            assertTrue(l.featureBaseline - l.featureSize * 0.75f >= l.padV - 0.01f)
            l.art?.let { assertTrue("$w×$h: значок ${it.height}", it.height >= 20f && it.bottom <= if (l.centered) l.valueTop else h - l.padV + 0.01f) }
        }
        // Слишком низкая — подписи нет, педаль на месте.
        assertEquals(0f, ClusterCardStyle.layout(ClusterWidget.Kind.BRAKE, 116f, 54f, true, true).featureSize, 0f)
        assertEquals(0f, ClusterCardStyle.layout(ClusterWidget.Kind.BRAKE, 212f, 48f, true, true).featureSize, 0f)
    }

    @Test
    fun everyStateButUnknownHasSecondLine() {
        // Иначе крупная строка «педаль» осталась бы без пояснения.
        for (s in BrakeLampState.values()) {
            val note = BrakeCaption.lines(s, null).note
            if (s == BrakeLampState.UNKNOWN) assertNull(note) else assertTrue("$s: $note", !note.isNullOrBlank())
        }
    }

    @Test
    fun strongRegenThreshold() {
        assertTrue(BrakeCaption.strongRegen(BrakeCaption.STRONG_REGEN_KW, regen = false))
        assertFalse(BrakeCaption.strongRegen(-4.99, regen = false))
        assertTrue(BrakeCaption.strongRegen(-30.0, regen = false))
        assertFalse(BrakeCaption.strongRegen(3.0, regen = false))
        assertFalse(BrakeCaption.strongRegen(0.0, regen = false))
        assertTrue(BrakeCaption.strongRegen(0.0, regen = true))
        assertFalse(BrakeCaption.strongRegen(null, regen = false))
        assertFalse(BrakeCaption.strongRegen(Double.NaN, regen = false))
    }

    /** Подписи тормоза помещаются в карточку по умолчанию и в узкую 136×64, при общем размере 85%, и читаются. */
    @Test
    fun captionsFitDefaultAndNarrowCards() {
        for ((w, h) in listOf(120 to 88, 136 to 64, 220 to 90)) {
            val z = ClusterScale.effective(com.evolute.evodeck.layout.Zone(100, 100, 100 + w, 100 + h), 0.85f, 1f)
            val l = ClusterCardStyle.layout(ClusterWidget.Kind.BRAKE, z.width.toFloat(), z.height.toFloat(), hasSub = true)
            // Узкая карточка пишет одну строку — состояние стопов.
            val lines = if (l.centered) listOf(BrakeCaption.LIT, BrakeCaption.NOT_LIT, BrakeCaption.RELEASED)
            else listOf(BrakeCaption.LABEL_PEDAL, BrakeCaption.LABEL_REGEN)
            for (t in lines) {
                val size = minOf(l.valueSize, l.textWidth / ClusterCardText.width(t, 1f))
                assertTrue("'$t' в $w×$h: $size", size >= 12f)
            }
        }
    }
}
