package com.evolute.evodeck.ui.home

import com.evolute.evodeck.core.VehicleGateway
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Модель карточки «Педаль тормоза»: значение × свежесть, подписи, раскладка. */
class BrakeWidgetTest {

    private val stale = BrakeDisplay.STALE_MS

    @Test
    fun freshPressedIsAlert() {
        val d = BrakeDisplay.of(true, 0L)
        assertEquals(BrakeState.PRESSED, d.state)
        assertEquals("ТОРМОЗ", d.headline)
        assertEquals("нажат", d.caption)
        assertTrue(d.alert)
        assertTrue(d.hasData)
        // Граница включительно: ровно STALE_MS — ещё свежий.
        assertEquals(BrakeState.PRESSED, BrakeDisplay.of(true, stale).state)
    }

    @Test
    fun freshReleasedIsCalm() {
        val d = BrakeDisplay.of(false, 500L)
        assertEquals(BrakeState.RELEASED, d.state)
        assertEquals("свободна", d.headline)
        assertEquals("педаль не нажата", d.caption)
        assertFalse(d.alert)
        assertTrue(d.hasData)
    }

    @Test
    fun stalePressedIsUnknownAndNotRed() {
        val d = BrakeDisplay.of(true, stale + 1)
        assertEquals(BrakeState.UNKNOWN, d.state)
        assertEquals("нет данных", d.headline)
        assertFalse("застывшее «нажат» не должно гореть красным", d.alert)
        assertFalse(d.hasData)
        assertNotEquals("ТОРМОЗ", d.headline)
    }

    @Test
    fun staleReleasedIsUnknown() {
        val d = BrakeDisplay.of(false, 60_000L)
        assertEquals(BrakeState.UNKNOWN, d.state)
        assertNotEquals("свободна", d.headline)
        assertFalse(d.alert)
    }

    @Test
    fun missingAgeIsUnknown() {
        assertEquals(BrakeState.UNKNOWN, BrakeDisplay.of(true, null).state)
        assertEquals(BrakeState.UNKNOWN, BrakeDisplay.of(false, null).state)
        assertFalse(BrakeDisplay.of(true, null).alert)
    }

    @Test
    fun missingSignalIsUnknown() {
        val d = BrakeDisplay.of(null, 0L)
        assertEquals(BrakeState.UNKNOWN, d.state)
        assertEquals("нет данных", d.headline)
        assertEquals("сигнал не пришёл", d.caption)
        assertFalse("нет данных не должно выглядеть как нажатый тормоз", d.alert)
        assertFalse(d.hasData)
    }

    @Test
    fun ageOfSample() {
        assertNull(BrakeDisplay.ageMs(null, 1_000L))
        assertNull("0 — метки нет", BrakeDisplay.ageMs(0L, 1_000L))
        assertEquals(500L, BrakeDisplay.ageMs(1_000L, 1_500L))
        // Тикер отстал от свежего образца — возраст 0, а не отрицательный.
        assertEquals(0L, BrakeDisplay.ageMs(2_000L, 1_500L))
    }

    @Test
    fun fromVehicleStateUsesReceivedAt() {
        val fresh = VehicleGateway.State(brake = true, receivedAtMs = 10_000L)
        assertEquals(BrakeState.PRESSED, BrakeDisplay.of(fresh, 10_300L).state)
        // Поток встал: состояние то же, время ушло вперёд — карточка гаснет.
        assertEquals(BrakeState.UNKNOWN, BrakeDisplay.of(fresh, 10_000L + stale + 1).state)
        // Снимок не из потока (нет метки) — «нет данных».
        assertEquals(BrakeState.UNKNOWN, BrakeDisplay.of(VehicleGateway.State(brake = true), 10_000L).state)
    }

    @Test
    fun gatewayParsesBrakeById() {
        val on = VehicleGateway.parseLine("EVOCAR_T t=1 ${VehicleGateway.BRAKE_ID}=1")
        assertEquals(true, on.brake)
        // Метку приёма ставит только parse() потока, чистый разбор её не выдумывает.
        assertNull(on.receivedAtMs)
        assertEquals(false, VehicleGateway.parseLine("EVOCAR_T t=1 ${VehicleGateway.BRAKE_ID}=0").brake)
    }

    // ---------------------------------------------------------------- layout

    /** Типичные размеры (dp): 2×2 (мелкая и обычная), 3×2, 4×2, 6×3. */
    private val sizes = listOf(
        190f to 180f,
        210f to 200f,
        320f to 200f,
        430f to 200f,
        650f to 310f
    )
    private val headlines = listOf("ТОРМОЗ", "свободна", "нет данных")

    @Test
    fun layoutIsFiniteAndPedalVisible() {
        for ((w, h) in sizes) for (fs in listOf(1f, 1.3f, 1.5f)) for (head in headlines) {
            val l = BrakeLayout.of(w, h, fs, "Педаль тормоза", head)
            val tag = "${w}x$h fs=$fs '$head'"
            for (v in listOf(l.titleSp, l.headSp, l.captionSp, l.pedalDp, l.pad, l.gap)) {
                assertTrue("$tag: $v", v.isFinite())
            }
            assertTrue("$tag: кегль ≥ минимума", l.headSp >= BrakeLayout.MIN_TEXT_SP)
            assertTrue("$tag: педаль ${l.pedalDp}", l.pedalDp >= 40f)
        }
    }

    @Test
    fun captionShownAtNormalFontScale() {
        for ((w, h) in sizes) {
            assertTrue("${w}x$h", BrakeLayout.of(w, h, 1f, "Педаль тормоза", "нет данных").showCaption)
        }
    }

    @Test
    fun bigFontShrinksHeadlineAndHidesCaptionWhenTight() {
        val normal = BrakeLayout.of(210f, 200f, 1f, "Педаль тормоза", "нет данных")
        val big = BrakeLayout.of(210f, 200f, 1.5f, "Педаль тормоза", "нет данных")
        assertTrue(big.headSp <= normal.headSp)
        assertTrue(big.titleSp <= normal.titleSp)
        val huge = BrakeLayout.of(210f, 200f, 3f, "Педаль тормоза", "нет данных")
        assertFalse("при огромном шрифте подпись уступает место педали", huge.showCaption)
        assertTrue(huge.pedalDp > 0f)
    }

    @Test
    fun wideOnlyForLongCards() {
        assertFalse(BrakeLayout.of(210f, 200f, 1f, "t", "ТОРМОЗ").wide)
        assertTrue(BrakeLayout.of(430f, 200f, 1f, "t", "ТОРМОЗ").wide)
        assertTrue(BrakeLayout.of(650f, 310f, 1f, "t", "ТОРМОЗ").wide)
    }

    @Test
    fun degenerateInputsDoNotProduceNaN() {
        val l = BrakeLayout.of(Float.NaN, 0f, Float.NaN, "", "")
        for (v in listOf(l.titleSp, l.headSp, l.captionSp, l.pedalDp, l.pad, l.gap)) {
            assertTrue("$v", v.isFinite())
        }
        assertTrue(l.pedalDp >= 0f)
    }
}
