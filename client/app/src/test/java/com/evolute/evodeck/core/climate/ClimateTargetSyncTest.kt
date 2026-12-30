package com.evolute.evodeck.core.climate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Уставка карточки климата: гистерезис, optimistic, debounce/coalesce. */
class ClimateTargetSyncTest {

    private fun sync() = ClimateTargetSync(debounceMs = 400, deadbandC = 0.2, confirmTimeoutMs = 5_000, minIntervalMs = 500)

    /** Прогнать «воркер» по времени: сколько и каких значений ушло. */
    private fun drain(s: ClimateTargetSync, from: Long, to: Long, ok: Boolean = true): List<Double> {
        val sent = ArrayList<Double>()
        var t = from
        while (t <= to) {
            s.takeDue(t)?.let { v -> sent += v; s.onSendResult(ok, t) }
            t += 10
        }
        return sent
    }

    @Test
    fun jitterBelowDeadbandDoesNotMoveDisplay() {
        val s = sync()
        s.onReadback(22.0, 0)
        assertEquals(22.0, s.shown!!, 1e-9)
        s.onReadback(22.1, 100)
        assertEquals(22.0, s.shown!!, 1e-9)
        s.onReadback(21.9, 200)
        assertEquals(22.0, s.shown!!, 1e-9)
    }

    @Test
    fun changeAboveDeadbandMovesDisplay() {
        val s = sync()
        s.onReadback(22.0, 0)
        s.onReadback(22.5, 100)
        assertEquals(22.5, s.shown!!, 1e-9)
    }

    @Test
    fun hysteresisOnCabinTemp() {
        val h = TempHysteresis()
        assertEquals(23.0, h.update(23.0)!!, 1e-9)
        assertEquals(23.0, h.update(23.1)!!, 1e-9)
        assertEquals(23.5, h.update(23.5)!!, 1e-9)
    }

    @Test
    fun threeQuickStepsSendOnceWithFinalValue() {
        val s = sync()
        s.onReadback(22.0, 0)
        s.step(22.5, 1_000)
        s.step(23.0, 1_150)
        s.step(23.5, 1_300)
        // Показ — сразу последнее ожидание.
        assertEquals(23.5, s.shown!!, 1e-9)
        assertTrue(s.pending)
        // До паузы ничего не уходит.
        assertNull(s.takeDue(1_650))
        assertEquals(listOf(23.5), drain(s, 1_650, 5_000))
    }

    @Test
    fun stepsDuringFlightCoalesceIntoNextCommand() {
        val s = sync()
        s.onReadback(22.0, 0)
        s.step(22.5, 0)
        assertEquals(22.5, s.takeDue(400)!!, 1e-9)
        assertTrue(s.inFlight)
        // Пока команда в пути, шаги копятся и не отправляются.
        s.step(23.0, 600)
        s.step(23.5, 700)
        assertNull(s.takeDue(1_200))
        s.onSendResult(true, 2_500)
        // Следующая — одна, с последним значением, после паузы.
        assertEquals(listOf(23.5), drain(s, 2_500, 6_000))
    }

    @Test
    fun readbackWithinDeadbandDoesNotOverrideExpectation() {
        val s = sync()
        s.onReadback(22.0, 0)
        s.step(23.0, 0)
        s.onReadback(22.9, 100)
        assertEquals(23.0, s.shown!!, 1e-9)
        assertTrue(s.pending)
    }

    @Test
    fun oldReadbackDuringSendKeepsExpectationThenConfirms() {
        val s = sync()
        s.onReadback(22.0, 0)
        s.step(23.0, 0)
        drain(s, 0, 500)
        s.onReadback(22.0, 600) // машина ещё не применила
        assertEquals(23.0, s.shown!!, 1e-9)
        s.onReadback(23.1, 1_500) // подтвердила с джиттером
        assertFalse(s.pending)
        assertEquals(23.0, s.shown!!, 1e-9)
        s.onReadback(22.9, 2_000)
        assertEquals(23.0, s.shown!!, 1e-9)
    }

    @Test
    fun unconfirmedExpectationExpires() {
        val s = sync()
        s.onReadback(22.0, 0)
        s.step(23.0, 0)
        drain(s, 0, 500)
        assertFalse(s.expire(3_000))
        assertTrue(s.expire(6_000))
        assertEquals(22.0, s.shown!!, 1e-9)
    }

    @Test
    fun failedSendDropsExpectation() {
        val s = sync()
        s.onReadback(22.0, 0)
        s.step(23.0, 0)
        drain(s, 0, 500, ok = false)
        assertFalse(s.pending)
        assertEquals(22.0, s.shown!!, 1e-9)
    }

    @Test
    fun resetClearsEverything() {
        val s = sync()
        s.onReadback(22.0, 0)
        s.step(23.0, 0)
        s.reset()
        assertNull(s.shown)
        assertNull(s.waitMs(1_000))
        // После сброса гистерезис меряет от нового значения, не «залипает» на старом.
        s.onReadback(22.1, 1_000)
        assertEquals(22.1, s.shown!!, 1e-9)
    }

    // ------------------------------------------------- смещение и реальная машина

    /**
     * Реальный порядок с машины: поток EvoCar отдаёт новую уставку **раньше**, чем
     * демон ответит на нажатие (он держит клавишу 1 с). Ожидание в этом случае
     * должно закрыться подтверждением, а не «не подтверждена за 5 с».
     */
    @Test
    fun readbackArrivingBeforeSendResultConfirmsInsteadOfExpiring() {
        val tuning = ClimateTuning(biasC = 0.5, deadbandC = 0.5)
        val s = ClimateTargetSync(
            debounceMs = 400, deadbandC = tuning.deadbandC,
            confirmTimeoutMs = 5_000, minIntervalMs = 500
        )
        s.onReadback(tuning.display(22.5), 0) // машина на 22,5 = выбранные 22,0
        s.step(23.0, 0)
        assertEquals(23.0, s.takeDue(400)!!, 1e-9)
        // Демон ещё держит клавишу, а поток уже отдал новую уставку 23,5.
        s.onReadback(tuning.display(23.5), 900)
        assertTrue("команда ещё в пути", s.inFlight)
        s.onSendResult(true, 1_000)
        assertFalse("ожидание должно быть подтверждено readback'ом", s.pending)
        assertEquals(23.0, s.shown!!, 1e-9)
        assertFalse("ложного снятия по таймауту быть не должно", s.expire(20_000))
        assertNull(s.expiredReason)
    }

    // ------------------------------------------------- шаг во время отправки

    /**
     * Шаг, сделанный пока команда в пути, не теряется: успех первой команды при
     * readback, уже совпавшем с новым ожиданием, раньше снимал `expected`, и
     * `takeDue` сбрасывал `unsent` — вторая команда не уходила.
     */
    @Test
    fun stepDuringSendSurvivesSuccessfulResult() {
        val s = ClimateTargetSync(debounceMs = 400, deadbandC = 0.5, confirmTimeoutMs = 5_000, minIntervalMs = 500)
        s.onReadback(22.0, 0)
        s.step(22.5, 0)
        assertEquals(22.5, s.takeDue(400)!!, 1e-9)
        // Пока первая в пути — ещё шаг вниз, обратно к 22,0 (= текущее машины).
        s.step(22.0, 600)
        // Машина успела применить первую команду и вернуть 22,5, потом 22,0 из потока.
        s.onReadback(22.0, 900)
        s.onSendResult(true, 1_000)
        assertTrue("ожидание второго шага не должно сняться", s.pending)
        assertEquals(22.0, s.shown!!, 1e-9)
        assertEquals("второй шаг обязан уйти", listOf(22.0), drain(s, 1_000, 3_000))
    }

    @Test
    fun stepDuringFailedSendStillGoes() {
        val s = sync()
        s.onReadback(22.0, 0)
        s.step(22.5, 0)
        assertEquals(22.5, s.takeDue(400)!!, 1e-9)
        s.step(23.0, 600)
        s.onSendResult(false, 1_000)
        assertTrue(s.pending)
        assertEquals(listOf(23.0), drain(s, 1_000, 3_000))
    }

    /**
     * Мёртвая зона 1,0 °C при шаге 0,5: старая уставка машины (22,0) не должна
     * «подтверждать» ожидание 22,5 ни до отправки, ни после.
     */
    @Test
    fun wideDeadbandDoesNotConfirmNeighbourStep() {
        val s = ClimateTargetSync(debounceMs = 400, deadbandC = 1.0, confirmTimeoutMs = 5_000, minIntervalMs = 500)
        assertEquals(0.25, s.confirmToleranceC, 1e-9)
        s.onReadback(22.0, 0)
        s.step(22.5, 100)
        // Readback до takeDue — состояние до нажатия: ничего не подтверждает.
        s.onReadback(22.0, 200)
        assertTrue(s.pending)
        assertEquals(22.5, s.takeDue(500)!!, 1e-9)
        s.onReadback(22.0, 700) // машина ещё не применила
        s.onSendResult(true, 1_500)
        assertTrue("22,0 не подтверждает 22,5", s.pending)
        assertEquals(22.5, s.shown!!, 1e-9)
        // А настоящий readback 22,5 — подтверждает.
        s.onReadback(22.5, 2_000)
        assertFalse(s.pending)
        assertEquals(22.5, s.shown!!, 1e-9)
    }

    @Test
    fun stepDuringPresetSendRequestsWorkerWakeup() {
        val s = sync()
        s.onReadback(22.0, 0)
        // Пресет отправил уставку путём (applyCommands -> markSending).
        s.markSending(23.0)
        assertNull("воркер спит, пока команда в пути", s.waitMs(100))
        s.step(23.5, 100)
        assertTrue("шаг во время отправки пресета обязан разбудить воркер", s.onSendResult(true, 200))
        assertEquals(500L, s.waitMs(200))
        assertEquals(listOf(23.5), drain(s, 200, 2_000))
    }

    @Test
    fun sendResultWithoutQueuedStepDoesNotWakeWorker() {
        val s = sync()
        s.onReadback(22.0, 0)
        s.step(22.5, 0)
        assertEquals(22.5, s.takeDue(400)!!, 1e-9)
        assertFalse(s.onSendResult(true, 500))
    }

    @Test
    fun readbackBeforeTakeDueDoesNotSeedDisplay() {
        val s = ClimateTargetSync(debounceMs = 400, deadbandC = 1.0, confirmTimeoutMs = 5_000, minIntervalMs = 500)
        s.onReadback(22.0, 0)
        s.step(22.5, 100)
        s.onReadback(22.0, 200)
        // Отправка не удалась: показ возвращается к машине (22,0), а не к «засеянной» 22,5.
        assertEquals(22.5, s.takeDue(500)!!, 1e-9)
        s.onSendResult(false, 600)
        assertFalse(s.pending)
        assertEquals(22.0, s.shown!!, 1e-9)
    }

    /**
     * Уставка 23,0, смещение +0,5 → в HVAC уходит 23,5. Readback 23,5/23,4/23,6
     * после обратного смещения — те же 23,0 (сетка 0,5), подтверждение есть.
     */
    @Test
    fun biasedReadbackConfirmsTarget() {
        val tuning = ClimateTuning(biasC = 0.5, deadbandC = 0.5)
        for (wire in listOf(23.5, 23.4, 23.6)) {
            val s = ClimateTargetSync(
                debounceMs = 400, deadbandC = tuning.deadbandC,
                confirmTimeoutMs = 5_000, minIntervalMs = 500
            )
            s.onReadback(tuning.display(22.5), 0)
            s.step(23.0, 0)
            assertEquals("wire $wire", 23.0, s.takeDue(400)!!, 1e-9)
            s.onSendResult(true, 500)
            s.onReadback(tuning.display(wire), 900)
            assertFalse("readback $wire должен подтвердить 23,0", s.pending)
            assertEquals("readback $wire", 23.0, s.shown!!, 1e-9)
        }
    }
}
