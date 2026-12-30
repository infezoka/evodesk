package com.evolute.evodeck.core.climate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Настройка уставки климата: смещение (bias) уходит только в HVAC, гистерезис
 * решает «подтверждено / показывать фактическое / не дёргать».
 */
class ClimateTuningTest {

    // ---------------------------------------------------------------- bias

    @Test
    fun biasIsAddedToWireCommandOnly() {
        val t = ClimateTuning(biasC = 0.5)
        assertEquals(23.5, t.wire(23.0)!!, 1e-9)
        // Показ — то, что выбрал человек, а не смещённое значение.
        assertEquals(23.0, t.display(23.5), 1e-9)

        val s = ClimateTargetSync(deadbandC = t.deadbandC)
        s.onReadback(22.0, 0)
        s.step(23.0, 0)
        assertEquals(23.0, s.shown!!, 1e-9)
        assertEquals(23.5, t.wire(s.shown!!)!!, 1e-9)
        // В команду уходит именно смещённое значение и оно валидно для адаптера.
        assertNull(ClimateCommands.validate(ClimateCommands.temp(t.wire(23.0)!!)!!))
    }

    @Test
    fun biasIsClampedToHvacRange() {
        assertEquals(32.0, ClimateTuning(biasC = 1.0).wire(32.0)!!, 1e-9)
        assertEquals(17.0, ClimateTuning(biasC = -1.0).wire(17.0)!!, 1e-9)
        assertEquals(23.0, ClimateTuning().wire(23.0)!!, 1e-9)
        // Диапазон смещения ±10 °C, но сама команда остаётся в пределах HVAC 17…32.
        assertEquals(32.0, ClimateTuning(biasC = 10.0).wire(25.0)!!, 1e-9)
        assertEquals(17.0, ClimateTuning(biasC = -10.0).wire(25.0)!!, 1e-9)
        assertEquals(27.5, ClimateTuning(biasC = 4.5).wire(23.0)!!, 1e-9)
        assertNull(ClimateTuning().wire(null))
    }

    @Test
    fun biasStepsByHalfDegreeAndValidates() {
        val t = ClimateTuning()
        assertEquals(0.5, t.stepBias(+1).biasC, 1e-9)
        assertEquals(-1.0, t.stepBias(-1).stepBias(-1).biasC, 1e-9)
        assertEquals(10.0, t.stepBias(+30).biasC, 1e-9)
        assertEquals(-10.0, t.stepBias(-30).biasC, 1e-9)
        assertTrue(t.stepBias(+1).canStepBias(+1))
        assertFalse(t.stepBias(+30).canStepBias(+1))
        assertFalse(t.stepBias(-30).canStepBias(-1))
        // Вне диапазона и вне сетки — приводится к −10…+10 шагом 0,5.
        assertEquals(10.0, ClimateTuning(biasC = 27.0).validated().biasC, 1e-9)
        assertEquals(-10.0, ClimateTuning(biasC = -27.0).validated().biasC, 1e-9)
        assertEquals(0.0, ClimateTuning(biasC = 0.2).validated().biasC, 1e-9)
        assertEquals(0.5, ClimateTuning(biasC = 0.7).validated().biasC, 1e-9)
    }

    // ------------------------------------------------------------ гистерезис

    @Test
    fun deadbandIsOneOfConfiguredValuesWithDefaultHalf() {
        assertEquals(0.5, ClimateTuning().deadbandC, 1e-9)
        assertEquals(listOf(0.2, 0.5, 1.0, 2.0, 5.0, 10.0), ClimateTuning.DEADBANDS_C)
        assertEquals(1.0, ClimateTuning(deadbandC = 0.9).validated().deadbandC, 1e-9)
        assertEquals(0.2, ClimateTuning(deadbandC = 0.1).validated().deadbandC, 1e-9)
        assertEquals(0.5, ClimateTuning(deadbandC = 0.6).validated().deadbandC, 1e-9)
        assertEquals(2.0, ClimateTuning(deadbandC = 1.7).validated().deadbandC, 1e-9)
        assertEquals(5.0, ClimateTuning(deadbandC = 7.0).validated().deadbandC, 1e-9)
        assertEquals(10.0, ClimateTuning(deadbandC = 9.0).validated().deadbandC, 1e-9)
        assertEquals(10.0, ClimateTuning(deadbandC = 99.0).validated().deadbandC, 1e-9)
    }

    @Test
    fun readbackJitterWithinDeadbandDoesNotMoveDisplay() {
        val s = ClimateTargetSync(deadbandC = 0.5)
        s.onReadback(23.0, 0)
        // 0,4 — меньше мёртвой зоны: цифра не двигается.
        s.onReadback(23.4, 100)
        assertEquals(23.0, s.shown!!, 1e-9)
        // 0,6 — больше: показываем фактическое.
        s.onReadback(23.6, 200)
        assertEquals(23.6, s.shown!!, 1e-9)
    }

    @Test
    fun expectationConfirmsOnlyWithinDeadband() {
        val s = ClimateTargetSync(debounceMs = 400, deadbandC = 0.5, confirmTimeoutMs = 5_000, minIntervalMs = 500)
        s.onReadback(22.0, 0)
        s.step(23.0, 0)
        assertEquals(23.0, s.takeDue(400)!!, 1e-9)
        s.onSendResult(true, 400)
        // 0,6 от ожидания — ещё не подтверждение, показ остаётся ожидаемым.
        s.onReadback(22.4, 500)
        assertTrue(s.pending)
        assertEquals(23.0, s.shown!!, 1e-9)
        // 0,4 — ближе к соседней ступени 23,5, чем к 23,0: допуск подтверждения
        // min(мёртвая зона, полшага) = 0,25 — не подтверждает.
        s.onReadback(23.4, 700)
        assertTrue(s.pending)
        // 0,2 (джиттер датчика) — подтверждение: ожидание снято, показ — уставка.
        s.onReadback(23.2, 900)
        assertFalse(s.pending)
        assertEquals(23.0, s.shown!!, 1e-9)
    }

    @Test
    fun unconfirmedExpectationExpiresWithReason() {
        val s = ClimateTargetSync(debounceMs = 400, deadbandC = 0.5, confirmTimeoutMs = 5_000, minIntervalMs = 500)
        s.onReadback(22.0, 0)
        s.step(23.0, 0)
        assertEquals(23.0, s.takeDue(400)!!, 1e-9)
        s.onSendResult(true, 400)
        // Раньше таймаута ожидание не снимается.
        assertFalse(s.expire(5_000))
        assertTrue(s.expire(5_500))
        assertNotNull("причина снятия ожидания должна быть в журнал", s.expiredReason)
        assertFalse(s.pending)
        assertEquals(22.0, s.shown!!, 1e-9)
    }

    @Test
    fun newKeyResetsAndExpectationDoesNotStick() {
        val s = ClimateTargetSync(debounceMs = 400, deadbandC = 0.5, confirmTimeoutMs = 5_000, minIntervalMs = 500)
        s.bind("card-1")
        s.onReadback(22.0, 0)
        s.step(23.0, 0)
        assertTrue(s.pending)
        // Смена профиля/карточки — полный сброс, старое ожидание не «залипает».
        assertTrue(s.bind("card-2"))
        assertNull(s.shown)
        assertFalse(s.pending)
        assertNull(s.expiredReason)
        assertFalse(s.bind("card-2"))
        // Даже отправленное и неподтверждённое ожидание снимается по таймауту.
        s.onReadback(22.0, 1_000)
        s.step(23.0, 1_000)
        assertEquals(23.0, s.takeDue(1_400)!!, 1e-9)
        s.onSendResult(true, 1_400)
        assertTrue(s.expire(7_000))
        assertEquals(22.0, s.shown!!, 1e-9)
    }

    // -------------------------------------------------------------- пресеты

    @Test
    fun presetSendsBiasedTempAndSkipsAlreadyReached() {
        val tuning = ClimateTuning(biasC = 0.5)
        // Машина уже на смещённой уставке (22,5 при выбранных 22) — команду уставки не дублируем.
        val reached = ClimatePreset.commands(
            ClimatePreset.COMFORT,
            ClimateState(targetTemp = 22.5, ac = true, fan = 3),
            tuning
        )
        assertTrue(reached.none { it.control == ClimateControl.TEMP })
        // Машина на 20 — уходит 22 + 0,5.
        val cmds = ClimatePreset.commands(
            ClimatePreset.COMFORT,
            ClimateState(targetTemp = 20.0, ac = true, fan = 3),
            tuning
        )
        val temp = cmds.first { it.control == ClimateControl.TEMP }
        assertEquals(22.5, temp.value.toDouble(), 1e-9)
        // Человек видит целевую уставку пресета, а не смещённую.
        assertEquals(22.0, tuning.display(temp.value.toDouble()), 1e-9)
        // Большая мёртвая зона не мешает пресету дослать уставку, если разница > полшага.
        val wide = ClimateTuning(biasC = 0.5, deadbandC = 10.0)
        val low = ClimatePreset.commands(
            ClimatePreset.COMFORT,
            ClimateState(targetTemp = 18.0, ac = true, fan = 3),
            wide
        )
        assertEquals(22.5, low.first { it.control == ClimateControl.TEMP }.value.toDouble(), 1e-9)
    }

    /** Смещение у границы 17…32: выбранная цифра подтверждается, а не прыгает назад. */
    @Test
    fun clampedWireStillConfirmsTarget() {
        val t = ClimateTuning(biasC = 2.0)
        assertEquals(32.0, t.wire(31.0)!!, 1e-9)
        assertEquals(31.0, t.display(32.0, 31.0), 1e-9)
        val sync = ClimateTargetSync(deadbandC = t.deadbandC)
        sync.onReadback(t.display(30.0, sync.shown), 0L)
        assertEquals(28.0, sync.shown!!, 1e-9)
        // Машину сменили штатной кнопкой — показ идёт за ней.
        assertEquals(20.0, t.display(22.0, 31.0), 1e-9)
        assertEquals(30.0, t.display(32.0, null), 1e-9)
        assertEquals(22.0, ClimateTuning().display(22.0, 21.5), 1e-9)
    }
}
