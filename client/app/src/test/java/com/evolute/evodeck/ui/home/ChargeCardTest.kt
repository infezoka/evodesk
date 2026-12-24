package com.evolute.evodeck.ui.home

import com.evolute.evodeck.core.charge.Cable
import com.evolute.evodeck.core.charge.ChargePhase
import com.evolute.evodeck.core.charge.ChargeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Карточка зарядки на главном экране; числа — снимок машины 25.12.2026 на кабеле. */
class ChargeCardTest {

    private val raw = mapOf(
        ChargeState.MODE_ID to 2.0, ChargeState.CABLE_ID to 2.0, ChargeState.AC_PHASE_ID to 2.0, ChargeState.REMAIN_H_ID to 3.0,
        ChargeState.REMAIN_MIN_ID to 5.0, ChargeState.GRID_V_ID to 211.0, "0x21600123" to 23.6, "0x21600100" to 366.7,
        ChargeState.PACK_A_ID to -3.4, ChargeState.SOC_ID to 55.7
    )

    @Test
    fun chargingShowsTimeLeft() {
        assertEquals(
            ChargeCard.View("3 ч 5 мин", "до полной · 56 %", listOf("Заряжается", "В батарею 1.2 кВт", "Из розетки 5.0 кВт")),
            ChargeCard.of(raw, 0L)
        )
        assertEquals("обогрев берёт больше розетки", "Из батареи 1.0 кВт", ChargeCard.of(raw + (ChargeState.PACK_A_ID to 2.8), 0L).lines[1])
        val counting = ChargeCard.of(raw + mapOf(ChargeState.REMAIN_H_ID to 0.0, ChargeState.REMAIN_MIN_ID to 0.0), 0L)
        assertEquals("56 %" to "заряд ВВБ", counting.big to counting.note)
    }

    @Test
    fun idleShowsPercentAndNoPower() {
        val off = raw + mapOf(ChargeState.MODE_ID to 1.0, ChargeState.CABLE_ID to 0.0, ChargeState.AC_PHASE_ID to 0.0, ChargeState.PACK_A_ID to 40.0)
        assertEquals(ChargeCard.View("56 %", "заряд ВВБ", listOf("Не заряжается")), ChargeCard.of(off, 0L))
        val done = ChargeCard.view(ChargeState(cable = Cable.CHARGER, phase = ChargePhase.DONE, soc = 100.0))
        assertEquals(ChargeCard.View("100 %", "заряд ВВБ", listOf("Зарядка завершена", "Кабель зарядный")), done)
    }

    /** Поток встал — старый остаток времени выглядел бы живым. */
    @Test
    fun staleOrMissingStreamShowsNoNumbers() {
        assertEquals("3 ч 5 мин", ChargeCard.of(raw, ChargeCard.STALE_MS).big)
        for (age in listOf(null, ChargeCard.STALE_MS + 1)) assertEquals(ChargeCard.View("—", "нет данных", emptyList(), known = false), ChargeCard.of(raw, age))
    }

    /** 2×2, 3×2, 6×3 и крупный системный шрифт: текст внутри карточки, а стадия видна всегда. */
    @Test
    fun textFitsEveryCardSize() {
        val views = listOf(
            ChargeCard.of(raw, 0L),
            ChargeCard.of(raw + mapOf(ChargeState.REMAIN_H_ID to 12.0, ChargeState.REMAIN_MIN_ID to 55.0), 0L)
        ) + ChargePhase.entries.map { ChargeCard.view(ChargeState(cable = Cable.LOAD, phase = it, soc = 100.0)) }
        for (v in views) for ((w, h) in listOf(200f to 200f, 230f to 230f, 350f to 230f, 710f to 350f)) for (fs in listOf(1f, 1.3f)) {
            val s = CardScale.of(w, h)
            val bw = w - s.pad * 2
            val bh = h - s.pad * 2 - s.iconTileDp
            val big = ChargeCard.bigSp(s, v.big, bw, bh, fs)
            val lines = ChargeCard.fitting(v, s, big, bw, bh, fs)
            val at = "$w×$h ×$fs ${v.big} $big sp $lines"
            assertTrue(at, big >= 20f)
            assertTrue("$at ширина", v.big.length * 0.56f * big * fs <= bw + 0.5f)
            assertEquals("$at стадия", v.lines.first(), lines.firstOrNull())
            assertTrue("$at высота", (big + s.labelSp * (1 + lines.sumOf { ChargeCard.rows(it, s, bw, fs) })) * 1.35f * fs <= bh + 1f)
            if (fs == 1f && w >= 230f && v.big.contains("ч")) assertEquals("$at все строки", v.lines, lines)
        }
        val s = CardScale.of(200f, 200f)
        assertEquals("просьба о P — в две строки, без многоточия", 2, ChargeCard.rows("Не начнётся: нужна передача P", s, 200f - s.pad * 2, 1f))
    }

    @Test
    fun cardIsInCatalogAndSurvivesStorage() {
        val t = HomeCatalog.templates.single { it.kind == WidgetKind.CHARGE }
        assertEquals("charge", t.id)
        assertEquals(WidgetKind.CHARGE, HomeLayoutParse.kindOf("CHARGE"))
        val placed = HomeGrid.place(emptyList(), t)!!
        assertEquals(3 to 2, placed.spanX to placed.spanY)
        assertFalse(HomeCatalog.alreadyPlaced(listOf(placed), t))
        assertEquals("Зарядка: 3 ч 5 мин, до полной · 56 %, Заряжается, В батарею 1.2 кВт, Из розетки 5.0 кВт", ChargeCard.spoken("Зарядка", ChargeCard.of(raw, 0L)))
    }
}
