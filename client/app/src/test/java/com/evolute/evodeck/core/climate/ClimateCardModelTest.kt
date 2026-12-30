package com.evolute.evodeck.core.climate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Кнопки карточки климата: команда, активность, доступность, шаг температуры. */
class ClimateCardModelTest {

    private val now = 10_000L
    private val all = ClimateControl.entries.toSet()
    private val fresh = ClimateState(
        targetTemp = 22.0, fan = 3, airflow = Airflow.FACE, ac = false,
        auto = false, defrost = false, power = true,
        rearDefrost = false, recirc = false, receivedAt = now - 100
    )

    private fun btn(key: ClimateCardKey, s: ClimateState = fresh, confirmed: Set<ClimateControl> = all, ready: Boolean = true) =
        ClimateCardModel.button(key, ready, confirmed, s, now)

    @Test
    fun autoOnSendsAutoKey() {
        val b = btn(ClimateCardKey.AUTO)
        assertTrue(b.enabled)
        assertFalse(b.active)
        assertEquals("ID_HVAC_AUTO_ON", b.command!!.key)
        assertEquals("1", b.command!!.value)
    }

    @Test
    fun autoAlreadyOnStaysTappable() {
        val b = btn(ClimateCardKey.AUTO, fresh.copy(auto = true))
        assertTrue(b.active)
        assertTrue("AUTO не блокируется: нажатие безвредно, карточка поясняет (autoHint)", b.enabled)
        assertEquals("ID_HVAC_AUTO_ON", b.command!!.key)
        assertEquals("1", b.command!!.value)
    }

    @Test
    fun airflowCyclesToNextMode() {
        val b = btn(ClimateCardKey.AIRFLOW)
        assertEquals("лицо", b.value)
        assertEquals("ID_HVAC_BLOWER_MODE", b.command!!.key)
        assertEquals(Airflow.FACE_FOOT.adapterValue.toString(), b.command!!.value)
    }

    @Test
    fun fanAcDefrostMapping() {
        assertEquals("4", btn(ClimateCardKey.FAN).command!!.value)
        assertEquals("1", btn(ClimateCardKey.AC).command!!.value)
        assertEquals("0", btn(ClimateCardKey.AC, fresh.copy(ac = true)).command!!.value)
        assertEquals("1", btn(ClimateCardKey.DEFROST).command!!.value)
        assertEquals("ID_HVAC_DEFROST_NOW", btn(ClimateCardKey.DEFROST).command!!.key)
    }

    @Test
    fun heatHasNoCommandButRecircToggles() {
        val heat = btn(ClimateCardKey.HEAT)
        assertFalse(heat.enabled)
        assertNull(heat.command)
        assertEquals(ClimateAvailability.NO_COMMAND, heat.reason)
        // Подогрев по-прежнему не подтверждается: ключа адаптера нет.
        assertTrue(ClimatePolicy.parseConfirmed("heat").isEmpty())
        // Забор воздуха теперь живой: ключ и статус проверены на машине.
        assertEquals(setOf(ClimateControl.RECIRC), ClimatePolicy.parseConfirmed("recirc"))
    }

    @Test
    fun powerIsAlwaysAToggle() {
        val off = btn(ClimateCardKey.POWER, fresh.copy(power = false))
        assertTrue("питание должно включать выключенный климат", off.enabled)
        assertFalse(off.active)
        assertEquals("ВЫКЛ", off.value)
        assertEquals("ID_HVAC_POWER_ON", off.command!!.key)

        val on = btn(ClimateCardKey.POWER, fresh.copy(power = true))
        assertTrue(on.active)
        assertTrue("POWER — тумблер, команда всегда", on.enabled)
        assertEquals("ID_HVAC_POWER_ON", on.command!!.key)

        // Даже без известного статуса нажатие допустимо: это тумблер, а не «поставить 1».
        val unknown = btn(ClimateCardKey.POWER, fresh.copy(power = null))
        assertTrue(unknown.enabled)
        assertEquals("—", unknown.value)
        assertEquals("ID_HVAC_POWER_ON", unknown.command!!.key)
    }

    @Test
    fun rearDefrostAndRecircToggleByStatus() {
        val rear = btn(ClimateCardKey.REAR_DEFROST)
        assertFalse(rear.active)
        assertEquals("ВЫКЛ", rear.value)
        assertEquals("ID_HVAC_REAR_DEFROST", rear.command!!.key)
        assertEquals("1", rear.command!!.value)
        val rearOn = btn(ClimateCardKey.REAR_DEFROST, fresh.copy(rearDefrost = true))
        assertTrue(rearOn.active)
        assertEquals("0", rearOn.command!!.value)

        val recirc = btn(ClimateCardKey.RECIRC)
        assertEquals("ID_HVAC_RECIRCLE", recirc.command!!.key)
        assertEquals("1", recirc.command!!.value)
        val recircOn = btn(ClimateCardKey.RECIRC, fresh.copy(recirc = true))
        assertTrue(recircOn.active)
        assertEquals("0", recircOn.command!!.value)

        // Нет статуса: у забора воздуха команды нет («слепой» тумблер запрещён), а обогрев
        // стекла и зеркал — осознанное исключение: кнопка шлёт «включить», подпись «—».
        val rearUnknown = btn(ClimateCardKey.REAR_DEFROST, fresh.copy(rearDefrost = null))
        assertTrue("при неизвестном статусе кнопка активна", rearUnknown.enabled)
        assertEquals("1", rearUnknown.command!!.value)
        assertEquals("неизвестно — не «ВЫКЛ»", "—", rearUnknown.value)
        assertFalse(rearUnknown.active)
        assertEquals(ClimateCardModel.NO_STATE, btn(ClimateCardKey.RECIRC, fresh.copy(recirc = null)).reason)
    }

    @Test
    fun notConfirmedDisablesWithReason() {
        val b = btn(ClimateCardKey.AC, confirmed = emptySet())
        assertFalse(b.enabled)
        assertNull(b.command)
        assertEquals(ClimateAvailability.NO_CONTROL, b.reason)
        assertTrue(b.hint.contains(ClimateAvailability.NO_CONTROL))
    }

    @Test
    fun staleDataDisablesEverything() {
        val stale = fresh.copy(receivedAt = now - ClimateLimits.STALE_MS - 1)
        val buttons = ClimateCardModel.buttons(true, all, stale, now)
        assertTrue(buttons.none { it.enabled })
        val t = ClimateCardModel.temp(22.0, true, all, stale, now)
        assertFalse(t.canDown || t.canUp)
        assertEquals("данные машины устарели", t.reason)
        assertEquals("данные машины устарели", ClimateCardModel.footer(t, ClimateCardModel.visible(buttons, false)))
    }

    @Test
    fun unknownStateGivesNoStateReason() {
        val b = btn(ClimateCardKey.FAN, fresh.copy(fan = null))
        assertFalse(b.enabled)
        assertEquals(ClimateCardModel.NO_STATE, b.reason)
    }

    @Test
    fun tempStepsHalfDegree() {
        val t = ClimateCardModel.temp(22.0, true, all, fresh, now)
        assertEquals(ClimateMath.adapterTemp(21.5), t.down!!.value)
        assertEquals(ClimateMath.adapterTemp(22.5), t.up!!.value)
        assertNull(t.reason)
        assertEquals("22", t.label)
    }

    @Test
    fun tempBoundsLoHi() {
        val lo = ClimateCardModel.temp(ClimateLimits.TEMP_MIN, true, all, fresh, now)
        assertNull(lo.down); assertNotNull(lo.up)
        assertEquals("LO", lo.label)
        assertEquals("минимум (LO)", lo.reason)
        val hi = ClimateCardModel.temp(ClimateLimits.TEMP_MAX, true, all, fresh, now)
        assertNull(hi.up); assertNotNull(hi.down)
        assertEquals("HI", hi.label)
    }

    @Test
    fun tempWithoutTargetDisabled() {
        val t = ClimateCardModel.temp(null, true, all, fresh, now)
        assertFalse(t.canDown || t.canUp)
        assertEquals(ClimateCardModel.NO_TARGET, t.reason)
    }

    @Test
    fun climateOffKeepsPowerAndAuto() {
        val off = fresh.copy(power = false)
        assertTrue(btn(ClimateCardKey.AUTO, off).enabled)
        assertTrue("POWER включает выключенный климат", btn(ClimateCardKey.POWER, off).enabled)
        assertFalse(btn(ClimateCardKey.FAN, off).enabled)
        // 2026-12-19: стекло+зеркала и забор воздуха машина принимает и без питания климата.
        assertTrue(btn(ClimateCardKey.REAR_DEFROST, off).enabled)
        assertTrue(btn(ClimateCardKey.RECIRC, off).enabled)
        assertFalse(btn(ClimateCardKey.AIRFLOW, off).enabled)
        assertEquals("климат выключен", btn(ClimateCardKey.FAN, off).reason)
    }

    @Test
    fun compactShowsPrimaryOnly() {
        val buttons = ClimateCardModel.buttons(true, all, fresh, now)
        assertEquals(
            listOf(
                ClimateCardKey.POWER, ClimateCardKey.AUTO, ClimateCardKey.AIRFLOW,
                ClimateCardKey.FAN, ClimateCardKey.DEFROST
            ),
            ClimateCardModel.visible(buttons, roomy = false).map { it.key }
        )
        assertEquals(ClimateCardKey.entries, ClimateCardModel.visible(buttons, roomy = true).map { it.key })
    }

    @Test
    fun primaryAreOnlyLiveControls() {
        // Подогрев без команды F515 — не на карточке, только в «⋯».
        assertTrue(ClimateCardKey.POWER.primary)
        assertFalse(ClimateCardKey.REAR_DEFROST.primary)
        assertFalse(ClimateCardKey.RECIRC.primary)
        assertFalse(ClimateCardKey.HEAT.primary)
        val buttons = ClimateCardModel.buttons(true, all, fresh, now)
        ClimateCardModel.visible(buttons, roomy = false).forEach {
            assertTrue("${it.key} должен быть рабочим", it.enabled)
        }
    }

    // ------------------------------------------------------------ размеры и раскладка

    @Test
    fun touchTargetsAreLarge() {
        assertTrue(ClimateCardDims.MIN_TOUCH_DP >= 88f)
        assertTrue(ClimateCardDims.TEMP_BUTTON_DP in 96f..104f)
        assertTrue(ClimateCardDims.GAP_DP >= 12f)
        assertTrue(ClimateCardDims.ICON_DP in 28f..32f)
        assertTrue(ClimateCardDims.TEMP_COMPACT_SP >= 40f)
        assertTrue(ClimateCardDims.TEMP_TALL_SP <= 56f)
        assertTrue(ClimateCardDims.TITLE_SP >= 24f)
        assertTrue(ClimateCardDims.SHEET_LABEL_SP >= 24f)
        assertTrue(ClimateCardDims.VALUE_SP >= 18f)
        assertTrue(ClimateCardDims.FOOTER_SP >= 18f)
    }

    @Test
    fun layoutNeverShrinksButtonsBelowMinimum() {
        for (wDp in listOf(300f, 352f, 468f, 600f, 740f, 1000f)) {
            for (hDp in listOf(150f, 188f, 230f, 258f, 380f)) {
                val l = ClimateCardModel.layout(wDp, hDp)
                assertTrue("$wDp×$hDp: ${l.buttonDp}", l.buttonDp >= ClimateCardDims.MIN_TOUCH_DP)
                if (l.perRow > 0) {
                    val rowW = l.perRow * l.buttonDp + (l.perRow - 1) * ClimateCardDims.GAP_DP
                    assertTrue("$wDp×$hDp: ряд $rowW шире карточки", rowW <= wDp + 0.01f)
                }
                val used = ClimateCardDims.TEMP_BUTTON_DP +
                    l.rows * ClimateCardDims.MIN_TOUCH_DP + (l.rows - 1).coerceAtLeast(0) * ClimateCardDims.GAP_DP
                assertTrue("$wDp×$hDp: по высоте $used", used <= hDp + 0.01f)
            }
        }
    }

    @Test
    fun narrowCardShowsTwoPrimaryAndMore() {
        // 3×2: ~352 dp — уставка + 2 главные + «⋯».
        val l = ClimateCardModel.layout(352f, 230f)
        assertEquals(listOf(ClimateCardKey.POWER, ClimateCardKey.AUTO), l.keys)
        assertTrue(l.more)
        assertEquals(1, l.rows)
    }

    @Test
    fun wideTallCardShowsAll() {
        val l = ClimateCardModel.layout(740f, 380f)
        assertEquals(ClimateCardKey.entries, l.keys)
        assertTrue(l.more)
        assertTrue(l.header)
        assertEquals(ClimateCardDims.TEMP_TALL_SP, l.tempSp)
    }

    @Test
    fun tooShortCardShowsTempOnly() {
        val l = ClimateCardModel.layout(600f, 150f)
        assertTrue(l.keys.isEmpty())
        assertFalse(l.more)
        assertEquals(0, l.rows)
    }

    @Test
    fun footerNullWhenSomethingWorks() {
        val buttons = ClimateCardModel.buttons(true, all, fresh, now)
        val t = ClimateCardModel.temp(22.0, true, all, fresh, now)
        assertNull(ClimateCardModel.footer(t, buttons))
    }
}
