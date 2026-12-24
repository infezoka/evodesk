package com.evolute.evodeck.core.climate

import com.evolute.evodeck.core.climate.EvoClimateAuto.Input
import com.evolute.evodeck.core.climate.EvoClimateAuto.Phase
import com.evolute.evodeck.core.climate.EvoClimateAuto.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EvoClimateAutoTest {

    private val on = ClimateState(
        targetTemp = 22.0, fan = 3, airflow = Airflow.FACE_FOOT, ac = true, auto = false, defrost = false, power = true
    )
    private val min = 60_000L

    private fun input(state: ClimateState = on, cabin: Double? = 22.0, setpoint: Double? = 22.0) =
        Input(enabled = true, allowed = true, fresh = true, state = state, setpointC = setpoint, cabinC = cabin)

    private fun decide(i: Input, now: Long = 100 * min) = EvoClimateAuto.decide(i, now)

    // --- решение по одному снимку

    @Test
    fun coldFeetWarmFaceComfortBoth() {
        assertEquals(Airflow.FOOT, decide(input(cabin = 15.0)).target)
        assertEquals(Airflow.FACE, decide(input(cabin = 28.0)).target)
        assertEquals(Airflow.FACE_FOOT, decide(input(on.copy(airflow = Airflow.FOOT), cabin = 22.5)).target)
    }

    @Test
    fun hysteresisKeepsPhaseBetweenThresholds() {
        fun p(cabin: Double, prev: Phase?) = EvoClimateAuto.phase(cabin, 22.0, prev, null).first
        assertEquals(Phase.STEADY, p(19.5, null))
        assertEquals(Phase.WARMUP, p(19.0, null))
        assertEquals(Phase.WARMUP, p(20.5, Phase.WARMUP))
        assertEquals(Phase.STEADY, p(21.0, Phase.WARMUP))
        assertEquals(Phase.STEADY, p(20.5, Phase.STEADY))
        assertEquals(Phase.COOLDOWN, p(25.0, null))
        assertEquals(Phase.COOLDOWN, p(23.5, Phase.COOLDOWN))
        assertEquals(Phase.STEADY, p(23.0, Phase.COOLDOWN))
        assertEquals("из прогрева сразу в охлаждение", Phase.COOLDOWN, p(26.0, Phase.WARMUP))
    }

    @Test
    fun unknownTemperatureUsesSetpointAndTimeOnly() {
        fun p(set: Double, since: Long?) = EvoClimateAuto.phase(null, set, null, since).first
        assertEquals(Phase.WARMUP, p(24.0, 1 * min))
        assertEquals(Phase.COOLDOWN, p(20.0, 1 * min))
        assertEquals(Phase.STEADY, p(22.0, 1 * min))
        assertEquals("фаза кончилась", Phase.STEADY, p(26.0, 10 * min))
        assertEquals("включения не видели", Phase.STEADY, p(26.0, null))
        assertTrue(EvoClimateAuto.phase(null, 24.0, null, 0).second.contains("температура салона неизвестна"))
    }

    @Test
    fun rawSensorIsNeverTrusted() {
        fun d(s: DisplayCorrection.Source, approx: Boolean = false) = DisplayCorrection(s, 5.0, approximate = approx)
        val f = EvoClimateAutoRuntime::trustedCabin
        assertEquals(20.0, f(25.0, d(DisplayCorrection.Source.MEASURED))!!, 1e-9)
        assertEquals(20.0, f(25.0, d(DisplayCorrection.Source.MANUAL))!!, 1e-9)
        assertNull(f(25.0, d(DisplayCorrection.Source.MEASURED, approx = true)))
        assertNull(f(25.0, d(DisplayCorrection.Source.NONE)))
        assertNull(f(25.0, d(DisplayCorrection.Source.STALE)))
        assertNull(f(25.0, d(DisplayCorrection.Source.OTHER_MODE)))
        assertNull(f(null, d(DisplayCorrection.Source.MEASURED)))
    }

    @Test
    fun staysWhenItMustNotTouch() {
        fun st(i: Input) = decide(i).also { assertNull(it.target) }.status
        val cold = input(cabin = 10.0)
        assertEquals(Status.OFF, st(cold.copy(enabled = false)))
        assertEquals(Status.NO_DATA, st(cold.copy(fresh = false)))
        assertEquals(Status.NOT_ALLOWED, st(cold.copy(allowed = false)))
        assertEquals(Status.NO_DATA, st(cold.copy(setpointC = null)))
        assertEquals(Status.NO_DATA, st(cold.copy(state = on.copy(power = null))))
        assertEquals(Status.NO_DATA, st(cold.copy(state = on.copy(auto = null))))
        assertEquals(Status.NO_DATA, st(cold.copy(state = on.copy(defrost = null))))
        assertEquals(Status.NO_DATA, st(cold.copy(state = on.copy(airflow = null))))
        assertEquals(Status.CLIMATE_OFF, st(cold.copy(state = on.copy(power = false))))
        assertEquals(Status.NATIVE_AUTO, st(cold.copy(state = on.copy(auto = true))))
        assertEquals(Status.WINDOW, st(cold.copy(state = on.copy(defrost = true))))
        assertEquals(Status.WINDOW, st(cold.copy(state = on.copy(airflow = Airflow.FOOT_WINDOW))))
        assertEquals(Status.SETTLING, st(cold.copy(settled = false)))
        assertEquals(Status.PAUSED, st(cold.copy(pausedUntil = 101 * min)))
        assertEquals("уже нужный", Status.KEEP, st(cold.copy(state = on.copy(airflow = Airflow.FOOT))))
    }

    @Test
    fun holdAndHourlyLimit() {
        val cold = input(cabin = 10.0)
        assertEquals(Status.HOLD, decide(cold.copy(switches = listOf(96 * min))).status)
        assertEquals(Status.SWITCH, decide(cold.copy(switches = listOf(95 * min))).status)
        val four = listOf(45, 60, 75, 90).map { it * min }
        assertEquals(Status.LIMIT, decide(cold.copy(switches = four)).status)
        assertEquals("самое старое вышло из часа", Status.SWITCH, decide(cold.copy(switches = four), 105 * min).status)
    }

    // --- сеанс

    /** Машина: снимок раз в секунду; команду выполняет через секунду (если [obeys]). */
    private class Car(var state: ClimateState, var cabin: Double? = 22.0, var allowed: Boolean = true) {
        val session = EvoClimateAutoSession().apply { setEnabled(true) }
        var now = 1_000_000L
        var obeys = true
        val sent = ArrayList<Pair<Long, Airflow>>()
        val log = ArrayList<String>()
        lateinit var last: EvoClimateAuto.Decision

        fun run(ms: Long, fresh: Boolean = true) {
            val end = now + ms
            while (now < end) {
                now += 1_000
                val s = session.step(state, fresh, allowed, state.targetTemp, cabin, now)
                log += s.events
                last = s.decision
                s.decision.target?.let {
                    session.onSend(it, now)
                    sent += now to it
                    if (obeys) state = state.copy(airflow = it)
                }
            }
        }
    }

    @Test
    fun switchesOnceAndThenKeeps() {
        val c = Car(on, cabin = 12.0)
        c.run(30 * min)
        assertEquals(listOf(Airflow.FOOT), c.sent.map { it.second })
        assertEquals(Status.KEEP, c.last.status)
        assertTrue("без строк на каждом тике: ${c.log}", c.log.size <= 2)
    }

    @Test
    fun warmupGoesToSteadyWithoutOverrideFromOwnCommand() {
        val c = Car(on, cabin = 12.0)
        c.run(10 * min)
        c.cabin = 21.5
        c.run(10 * min)
        assertEquals(listOf(Airflow.FOOT, Airflow.FACE_FOOT), c.sent.map { it.second })
        assertFalse(c.log.any { it.contains("пауза") })
    }

    @Test
    fun wildSensorCannotShakeFlaps() {
        val c = Car(on)
        repeat(6 * 60) { i ->
            c.cabin = if (i % 2 == 0) 12.0 else 32.0
            c.run(1 * min)
        }
        c.sent.zipWithNext { a, b -> assertTrue(b.first - a.first >= EvoClimateAuto.HOLD_MS) }
        for ((t, _) in c.sent) {
            assertTrue(c.sent.count { it.first in t until t + 60 * min } <= EvoClimateAuto.MAX_SWITCHES)
        }
        assertTrue(c.sent.size > 4)
    }

    @Test
    fun everyManualChangePauses() {
        val changes = listOf<Pair<String, (ClimateState) -> ClimateState>>(
            "обдув" to { it.copy(airflow = Airflow.FACE) },
            "вентилятор" to { it.copy(fan = 5) },
            "уставка" to { it.copy(targetTemp = 24.0) }
        )
        for ((what, change) in changes) {
            val c = Car(on, cabin = 12.0)
            c.run(6 * min)
            c.state = change(c.state)
            c.run(14 * min)
            assertEquals(what, 1, c.sent.size)
            assertEquals(what, Status.PAUSED, c.last.status)
            assertTrue(c.log.toString(), c.log.any { it.contains("пауза 15 мин — изменено вручную: $what") })
            c.run(2 * min)
            assertTrue(c.log.contains("пауза закончилась"))
        }
    }

    @Test
    fun nothingIsSentWhileUserIsStillPressing() {
        val c = Car(on)
        c.run(10_000)
        c.cabin = 12.0
        c.state = c.state.copy(fan = 4)
        c.run(3_000)
        c.state = c.state.copy(fan = 5)
        c.run(4_000)
        assertTrue(c.sent.isEmpty())
        c.run(10_000)
        assertTrue(c.sent.isEmpty())
        assertEquals(Status.PAUSED, c.last.status)
    }

    @Test
    fun nativeAutoIsNeverFought() {
        val c = Car(on.copy(auto = true, airflow = Airflow.FOOT), cabin = 30.0)
        c.run(20 * min)
        c.state = c.state.copy(airflow = Airflow.FACE_FOOT, fan = 6)
        c.run(20 * min)
        assertTrue(c.sent.isEmpty())
        assertEquals(1, c.log.count { it.contains("включён штатный AUTO") })
        // Вентилятором вышли из AUTO — начинаем работать.
        c.state = c.state.copy(auto = false, fan = 5)
        c.run(10_000)
        assertEquals(listOf(Airflow.FACE), c.sent.map { it.second })
        // Человек снова включил AUTO — отошли, паузы нет.
        c.state = c.state.copy(auto = true, airflow = Airflow.FOOT)
        c.run(20 * min)
        assertEquals(1, c.sent.size)
        assertEquals(Status.NATIVE_AUTO, c.last.status)
    }

    @Test
    fun leavingAutoByAirflowIsManualChoice() {
        val c = Car(on.copy(auto = true, airflow = Airflow.FOOT), cabin = 12.0)
        c.run(1 * min)
        // Обдув и AUTO приходят разными снимками.
        c.state = c.state.copy(airflow = Airflow.FACE)
        c.run(2_000)
        c.state = c.state.copy(auto = false)
        c.run(1 * min)
        assertTrue(c.sent.isEmpty())
        assertEquals(Status.PAUSED, c.last.status)
    }

    @Test
    fun powerStartsNewSession() {
        val c = Car(on.copy(targetTemp = 25.0), cabin = null)
        c.run(1 * min)
        assertEquals("включения не видели — ровно", Phase.STEADY, c.last.phase)
        c.state = c.state.copy(fan = 6)
        c.run(1 * min)
        assertEquals(Status.PAUSED, c.last.status)
        c.state = c.state.copy(power = false)
        c.run(1 * min)
        assertEquals(Status.CLIMATE_OFF, c.last.status)
        c.state = c.state.copy(power = true)
        c.run(1 * min)
        assertEquals(listOf(Airflow.FOOT), c.sent.map { it.second })
        c.run(15 * min)
        assertEquals("через 10 минут — ровно", listOf(Airflow.FOOT, Airflow.FACE_FOOT), c.sent.map { it.second })
    }

    @Test
    fun defrostIsLeftAlone() {
        val c = Car(on, cabin = 12.0)
        c.run(6 * min)
        c.state = c.state.copy(defrost = true, airflow = Airflow.WINDOW, fan = 5)
        c.run(10 * min)
        assertEquals(1, c.sent.size)
        assertEquals(Status.WINDOW, c.last.status)
        c.state = c.state.copy(defrost = false, airflow = Airflow.FOOT)
        c.run(1 * min)
        assertEquals("возврат после стекла — не ручная правка", Status.KEEP, c.last.status)
    }

    @Test
    fun deafCarIsNotHammered() {
        val c = Car(on, cabin = 12.0).apply { obeys = false }
        c.run(60 * min)
        assertTrue(c.sent.toString(), c.sent.size in 2..EvoClimateAuto.MAX_SWITCHES)
        assertTrue(c.log.any { it.contains("не подтвердила обдув «ноги»") })
        assertTrue(c.log.any { it.contains("дважды подряд") })
        val failed = Car(on, cabin = 12.0)
        failed.run(4_000)
        assertNotNull(failed.session.onSendFailed(failed.now).single())
    }

    @Test
    fun dataGapStartsOver() {
        val c = Car(on, cabin = 12.0)
        c.run(6 * min)
        c.run(5 * min, fresh = false)
        assertEquals(Status.NO_DATA, c.last.status)
        c.state = c.state.copy(fan = 7, airflow = Airflow.FACE)
        c.run(4_000)
        assertEquals(1, c.sent.size)
        c.run(10_000)
        assertFalse("пока нас не было — это не «сейчас вручную»", c.log.any { it.contains("вручную") })
    }

    @Test
    fun switchedOffDoesNothingAndToggleDoesNotResetLimit() {
        val c = Car(on, cabin = 12.0)
        c.run(10_000)
        assertEquals(1, c.sent.size)
        c.session.setEnabled(false)
        c.cabin = 32.0
        c.run(30 * min)
        assertEquals(1, c.sent.size)
        assertEquals(Status.OFF, c.last.status)

        val d = Car(on, cabin = 12.0)
        d.run(10_000)
        d.session.setEnabled(false)
        d.session.setEnabled(true)
        d.cabin = 32.0
        d.run(1 * min)
        assertEquals("удержание действует и после тумблера", Status.HOLD, d.last.status)
        assertEquals(1, d.sent.size)
    }

    @Test
    fun onlySettableAirflowsAreEverRequested() {
        for (p in Phase.entries) {
            val cmd = ClimateCommands.airflow(p.airflow)!!
            assertEquals(ClimateControl.AIRFLOW, cmd.control)
            assertNull(ClimateCommands.validate(cmd))
        }
    }

    // --- карточка

    @Test
    fun cardTexts() {
        val m = ClimateCardModel
        assertEquals("выкл", m.evoAutoShort(EvoAutoView()))
        val keep = EvoAutoView(true, Status.KEEP, Phase.WARMUP, "в салоне 15.0, уставка 22.0")
        assertEquals("ноги", m.evoAutoShort(keep))
        assertEquals("Авто EvoDeck: прогрев, ноги — в салоне 15.0, уставка 22.0", m.evoAutoLine(keep))
        val auto = keep.copy(status = Status.NATIVE_AUTO)
        assertEquals("ждёт", m.evoAutoShort(auto))
        assertTrue(m.evoAutoLine(auto).contains("включён штатный AUTO"))
        val pause = keep.copy(status = Status.PAUSED, reason = "изменено вручную: обдув", pauseMin = 12)
        assertEquals("пауза", m.evoAutoShort(pause))
        assertEquals("Авто EvoDeck: пауза 12 мин — изменено вручную: обдув", m.evoAutoLine(pause))
        assertEquals("Авто EvoDeck ждёт: климат выключен",
            m.evoAutoLine(EvoAutoView(true, Status.CLIMATE_OFF, null, "климат выключен")))
    }

    @Test
    fun buttonTakesOnlyFreeCell() {
        assertFalse("3×2: питание, AUTO, «⋯»", ClimateCardModel.evoAutoOnCard(3, 2))
        assertFalse("4×2", ClimateCardModel.evoAutoOnCard(4, 3))
        assertTrue("8 ячеек, 5 главных", ClimateCardModel.evoAutoOnCard(8, 5))
        assertFalse("все 9 и «⋯» ровно в 10", ClimateCardModel.evoAutoOnCard(10, 9))
    }
}
