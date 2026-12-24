package com.evolute.evodeck.core.brakelight

import com.evolute.evodeck.core.brakelight.BrakeLightState.ACTIVE
import com.evolute.evodeck.core.brakelight.BrakeLightState.ARMED
import com.evolute.evodeck.core.brakelight.BrakeLightState.FAULT
import com.evolute.evodeck.core.brakelight.BrakeLightState.HOLD
import com.evolute.evodeck.core.brakelight.BrakeLightState.OFF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Фейковый актуатор: записывает вызовы и строку журнала в момент вызова. В машину не пишет. */
private class FakeActuator(
    override val isAvailable: Boolean = true,
    override val isReal: Boolean = false,
    override val hasFeedback: Boolean = false
) : BrakeLightActuator {
    override val id = "fake"
    val calls = mutableListOf<Boolean>()
    val logAtCall = mutableListOf<String?>()
    var log: DecisionLog? = null
    var result: ActuatorResult = ActuatorResult.Ok
    var throwOnSet = false
    /** Реальная лампа «загорается» по команде (для теста обратной связи). */
    var feedbackFollows = false
    var lamp: Boolean? = null

    override fun set(on: Boolean): ActuatorResult {
        calls += on
        logAtCall += log?.lastOrNull()
        if (throwOnSet) throw IllegalStateException("boom")
        if (feedbackFollows) lamp = on
        return result
    }

    override val feedback: Boolean? get() = lamp
    val lastOn: Boolean get() = calls.lastOrNull() == true
}

/** Простая модель поездки: 10 Гц, скорость меняется с заданным замедлением. */
private class Sim(val c: RegenBrakeLightController, var v: Double = 80.0) {
    var t = 0L

    fun start(brake: Boolean? = false, power: Double? = -10.0) {
        c.onSample(v, power, brake, t)
    }

    /** decel в м/с² (> 0 — торможение). */
    fun run(
        ms: Long,
        decel: Double,
        brake: Boolean? = false,
        power: Double? = -10.0,
        stepMs: Long = 100,
        round: Boolean = false,
        each: () -> Unit = {}
    ) {
        repeat((ms / stepMs).toInt()) {
            t += stepMs
            v = (v - decel * 3.6 * stepMs / 1000.0).coerceAtLeast(0.0)
            c.onSample(if (round) Math.round(v).toDouble() else v, power, brake, t)
            each()
        }
    }

    fun tick(ms: Long) {
        t += ms
        c.onTick(t)
    }

    /** Время первого входа в состояние или null. */
    fun runUntil(state: BrakeLightState, maxMs: Long, decel: Double, brake: Boolean? = false): Long? {
        var at: Long? = null
        run(maxMs, decel, brake) { if (at == null && c.state == state) at = t }
        return at
    }
}

class RegenBrakeLightControllerTest {

    private val on = BrakeLightSettings(master = true, dryRun = true)

    private fun ctl(
        s: BrakeLightSettings = on,
        a: BrakeLightActuator = FakeActuator()
    ): RegenBrakeLightController {
        val log = DecisionLog()
        (a as? FakeActuator)?.log = log
        return RegenBrakeLightController(s, a, log)
    }

    // --- Значения по умолчанию и недоступный актуатор --------------------------------------

    @Test
    fun defaultsAreMasterOffAndUnavailable() {
        val d = BrakeLightSettings()
        assertFalse(d.master)
        assertFalse(d.dryRun)
        assertEquals(MarketPolicy.R13H_STRICT, d.policy)
        assertEquals(1.3, d.decelOn, 0.0)
        assertEquals(0.3, d.hysteresis, 0.0)
        assertEquals(3_000L, d.holdMs)
        assertEquals(10.0, d.minSpeedKmh, 0.0)
        assertEquals(d, BrakeLightSettings.decode(null))
    }

    @Test
    fun masterOffNeverCallsActuator() {
        val a = FakeActuator()
        val c = ctl(BrakeLightSettings(), a)
        val sim = Sim(c).apply { start() }
        sim.run(5_000, decel = 2.0)
        assertEquals(OFF, c.state)
        assertTrue(a.calls.isEmpty())
        assertEquals(AutoStopKind.OFF, BrakeLightStatus.of(c.snapshot()).kind)
        assertNull(BrakeLightStatus.of(c.snapshot()).clusterNote)
    }

    @Test
    fun unavailableActuatorIsFaultWithoutAnyCalls() {
        val a = FakeActuator(isAvailable = false)
        val c = ctl(on, a)
        assertEquals(FAULT, c.state)
        val sim = Sim(c).apply { start() }
        sim.run(5_000, decel = 2.0)
        sim.tick(500)
        assertEquals(FAULT, c.state)
        assertTrue("актуатор не должен вызываться", a.calls.isEmpty())
        assertEquals(0, c.faultCount)
        val st = BrakeLightStatus.of(c.snapshot())
        assertEquals(AutoStopKind.UNAVAILABLE, st.kind)
        assertTrue(st.line.contains("недоступно"))
        assertEquals("автостоп: нет", st.clusterNote)
    }

    @Test
    fun realUnavailableActuatorClassIsSafe() {
        val u = UnavailableActuator()
        val c = RegenBrakeLightController(BrakeLightSettings(master = true), u)
        Sim(c).apply { start(); run(3_000, decel = 2.5) }
        assertEquals(FAULT, c.state)
        assertFalse(c.lampRequested)
        assertTrue(u.set(true) is ActuatorResult.Failed)
        assertNull(u.feedback)
    }

    @Test
    fun realActuatorWithoutFeedbackIsUnavailable() {
        val a = FakeActuator(isReal = true, hasFeedback = false)
        val c = ctl(on, a)
        Sim(c).apply { start(); run(3_000, decel = 2.0) }
        assertEquals(FAULT, c.state)
        assertTrue(a.calls.isEmpty())
    }

    // --- Порог, debounce, гистерезис -------------------------------------------------------

    @Test
    fun activatesAboveThresholdAfterDebounceNotBefore() {
        val a = FakeActuator()
        val c = ctl(on, a)
        val sim = Sim(c).apply { start() }
        sim.run(400, decel = 1.5)
        assertEquals("окно 300 мс + debounce 150 мс ещё не прошли", ARMED, c.state)
        assertTrue(a.calls.isEmpty())
        sim.run(100, decel = 1.5)
        assertEquals(ACTIVE, c.state)
        assertEquals(listOf(true), a.calls)
    }

    @Test
    fun belowThresholdStaysArmed() {
        val a = FakeActuator()
        val c = ctl(on, a)
        Sim(c).apply { start(); run(5_000, decel = 1.2) }
        assertEquals(ARMED, c.state)
        assertTrue(a.calls.isEmpty())
    }

    @Test
    fun hysteresis() {
        val a = FakeActuator()
        val c = ctl(on, a)
        val sim = Sim(c, v = 100.0).apply { start() }
        // 1.1 из ARMED — не включает.
        sim.run(1_000, decel = 1.1)
        assertEquals(ARMED, c.state)
        sim.run(1_000, decel = 1.5)
        assertEquals(ACTIVE, c.state)
        // 1.1 из ACTIVE — остаётся (выход ниже 1.3 − 0.3 = 1.0).
        sim.run(1_000, decel = 1.1)
        assertEquals(ACTIVE, c.state)
        // 0.95 — HOLD.
        sim.run(1_000, decel = 0.95)
        assertEquals(HOLD, c.state)
        assertTrue(a.lastOn)
    }

    // --- Удержание и политика ----------------------------------------------------------------

    @Test
    fun holdKeepsThreeSecondsThenReleases() {
        val a = FakeActuator()
        val c = ctl(on, a)
        val sim = Sim(c, v = 100.0).apply { start() }
        sim.run(1_000, decel = 1.6)
        assertEquals(ACTIVE, c.state)
        val holdAt = sim.runUntil(HOLD, 1_000, decel = 0.9)
        assertNotNull(holdAt)
        // До истечения 3 с — держит.
        sim.run(holdAt!! + 2_900 - sim.t, decel = 0.9)
        assertEquals(HOLD, c.state)
        assertTrue(a.lastOn)
        sim.run(200, decel = 0.9)
        assertEquals(ARMED, c.state)
        assertFalse(a.lastOn)
    }

    @Test
    fun holdReturnsToActiveWithoutDebounce() {
        val a = FakeActuator()
        val c = ctl(on, a)
        val sim = Sim(c, v = 100.0).apply { start() }
        sim.run(1_000, decel = 1.6)
        sim.runUntil(HOLD, 1_000, decel = 0.9)
        assertEquals(HOLD, c.state)
        val callsBefore = a.calls.count { !it }
        val back = sim.runUntil(ACTIVE, 1_500, decel = 1.8)
        assertNotNull(back)
        assertEquals("лампу не отпускали", callsBefore, a.calls.count { !it })
    }

    @Test
    fun strictReleasesBelowPoint7AntiFlickerHolds() {
        for (policy in MarketPolicy.values()) {
            val a = FakeActuator()
            val c = ctl(on.copy(policy = policy), a)
            val sim = Sim(c, v = 100.0).apply { start() }
            sim.run(1_000, decel = 1.6)
            sim.run(1_000, decel = 0.5)
            if (policy == MarketPolicy.R13H_STRICT) {
                assertEquals(ARMED, c.state)
                assertFalse(a.lastOn)
                assertTrue(c.log.lines().any { it.contains("HOLD->ARMED") && it.contains("R13H_STRICT") })
            } else {
                assertEquals(HOLD, c.state)
                assertTrue(a.lastOn)
                sim.run(2_500, decel = 0.5)
                assertEquals(ARMED, c.state)
                assertFalse(a.lastOn)
            }
        }
    }

    @Test
    fun accelerationInHoldReleasesImmediately() {
        val a = FakeActuator()
        val c = ctl(on.copy(policy = MarketPolicy.R13H_ANTI_FLICKER), a)
        val sim = Sim(c, v = 100.0).apply { start() }
        sim.run(1_000, decel = 1.6)
        sim.runUntil(HOLD, 1_000, decel = 0.8)
        assertEquals(HOLD, c.state)
        sim.run(600, decel = -1.0)
        assertEquals(ARMED, c.state)
        assertFalse(a.lastOn)
        assertTrue(c.reason.contains("ускоряется"))
    }

    // --- Немедленный OFF ------------------------------------------------------------------

    @Test
    fun pedalPressedReleasesAndBlocksActivation() {
        val a = FakeActuator()
        val c = ctl(on, a)
        val sim = Sim(c, v = 100.0).apply { start() }
        sim.run(1_000, decel = 1.6)
        assertEquals(ACTIVE, c.state)
        sim.run(100, decel = 1.6, brake = true)
        assertEquals(ARMED, c.state)
        assertFalse(a.lastOn)
        val n = a.calls.size
        sim.run(3_000, decel = 2.5, brake = true)
        assertEquals(ARMED, c.state)
        assertEquals(n, a.calls.size)
    }

    @Test
    fun unknownPedalBlocksActivation() {
        val a = FakeActuator()
        val c = ctl(on, a)
        Sim(c).apply { start(brake = null); run(3_000, decel = 2.0, brake = null) }
        assertEquals(ARMED, c.state)
        assertTrue(a.calls.isEmpty())
    }

    @Test
    fun releasesBelow10KmhAndNeverActivatesAtStop() {
        val a = FakeActuator()
        val c = ctl(on, a)
        val sim = Sim(c, v = 30.0).apply { start() }
        sim.run(1_000, decel = 1.6)
        assertEquals(ACTIVE, c.state)
        // 30 → < 10 км/ч при 1.6 м/с² за ≈3.5 с.
        sim.run(4_000, decel = 1.6)
        assertTrue(sim.v < 10.0)
        assertEquals(ARMED, c.state)
        assertFalse(a.lastOn)
        val n = a.calls.size
        // Стоянка: 0 км/ч, любые прочие входы.
        val stop = Sim(c, v = 0.0).also { it.t = sim.t }
        stop.run(3_000, decel = 0.0)
        assertEquals(n, a.calls.size)
        assertEquals(ARMED, c.state)
    }

    @Test
    fun staleDataReleasesAndLongGapFaults() {
        val a = FakeActuator()
        val c = ctl(on, a)
        val sim = Sim(c, v = 100.0).apply { start() }
        sim.run(1_000, decel = 1.6)
        assertEquals(ACTIVE, c.state)
        sim.tick(200)
        assertEquals(ACTIVE, c.state)
        sim.tick(150) // 350 мс без данных > 300
        assertEquals(ARMED, c.state)
        assertFalse(a.lastOn)
        sim.tick(1_700) // 2050 мс
        assertEquals(FAULT, c.state)
        assertEquals(1, c.faultCount)
        assertEquals(AutoStopKind.FAULT, BrakeLightStatus.of(c.snapshot()).kind)
    }

    @Test
    fun staleWhileArmedIsNotFault() {
        val a = FakeActuator()
        val c = ctl(on, a)
        val sim = Sim(c).apply { start() }
        sim.run(500, decel = 0.0)
        sim.tick(10_000)
        assertEquals(ARMED, c.state)
        assertTrue(c.reason.contains("устарели"))
        assertTrue(a.calls.isEmpty())
    }

    @Test
    fun onePerSecondPollingNeverActivates() {
        // Как сейчас VehicleGateway: 1 Гц. В окно 500 мс попадает одна точка — оценки нет.
        val a = FakeActuator()
        val c = ctl(on, a)
        Sim(c, v = 120.0).apply { start(); run(20_000, decel = 2.0, stepMs = 1_000) }
        assertEquals(ARMED, c.state)
        assertTrue(a.calls.isEmpty())
    }

    @Test
    fun nanOrNullSpeedReleasesImmediately() {
        for (bad in listOf(Double.NaN, null, -5.0, 400.0)) {
            val a = FakeActuator()
            val c = ctl(on, a)
            val sim = Sim(c, v = 100.0).apply { start() }
            sim.run(1_000, decel = 1.6)
            assertEquals(ACTIVE, c.state)
            c.onSample(bad, -10.0, false, sim.t + 100)
            assertEquals("speed=$bad", ARMED, c.state)
            assertFalse(a.lastOn)
        }
    }

    // --- Сбои актуатора ---------------------------------------------------------------------

    @Test
    fun actuatorFailureFaultsAndReleasesSecondFaultTrips() {
        val a = FakeActuator().apply { result = ActuatorResult.Failed("nope") }
        val c = ctl(on, a)
        val sim = Sim(c, v = 120.0).apply { start() }
        sim.run(1_000, decel = 1.6)
        assertEquals(FAULT, c.state)
        assertEquals(listOf(true, false), a.calls.take(2))
        assertEquals(1, c.faultCount)
        // FAULT защёлкнут: при сильной рекуперации больше не запрашивает ON.
        sim.run(1_000, decel = 2.0)
        assertEquals(1, a.calls.count { it })

        a.result = ActuatorResult.Ok
        c.resetFault(sim.t)
        assertEquals(ARMED, c.state)
        a.result = ActuatorResult.Timeout
        sim.run(1_000, decel = 2.0)
        assertEquals(2, c.faultCount)
        assertTrue(c.tripped)
        sim.tick(100)
        assertEquals(OFF, c.state)
        assertEquals(AutoStopKind.TRIPPED, BrakeLightStatus.of(c.snapshot()).kind)
    }

    @Test
    fun actuatorExceptionFaults() {
        val a = FakeActuator().apply { throwOnSet = true }
        val c = ctl(on, a)
        Sim(c, v = 120.0).apply { start(); run(1_000, decel = 1.6) }
        assertEquals(FAULT, c.state)
        assertTrue(c.reason.contains("исключение"))
        assertTrue("release вызван", a.calls.contains(false))
    }

    @Test
    fun realActuatorFeedbackMustConfirm() {
        // Лампа не подтвердилась.
        val a = FakeActuator(isReal = true, hasFeedback = true).apply { lamp = false }
        val c = ctl(on, a)
        val sim = Sim(c, v = 120.0).apply { start() }
        sim.run(500, decel = 1.6)
        assertEquals(ACTIVE, c.state)
        assertEquals(
            AutoStopKind.REQUESTED_UNCONFIRMED, BrakeLightStatus.of(c.snapshot()).kind
        )
        sim.run(300, decel = 1.6)
        assertEquals(FAULT, c.state)
        assertTrue(c.reason.contains("обратная связь"))
        assertFalse(a.lastOn)

        // Лампа подтвердилась — только тогда «горят».
        val b = FakeActuator(isReal = true, hasFeedback = true).apply { feedbackFollows = true; lamp = false }
        val c2 = ctl(on, b)
        Sim(c2, v = 120.0).apply { start(); run(800, decel = 1.6) }
        assertEquals(ACTIVE, c2.state)
        assertEquals(AutoStopKind.LIT_CONFIRMED, BrakeLightStatus.of(c2.snapshot()).kind)
    }

    // --- maxOn, частота, kill, мощность -------------------------------------------------------

    @Test
    fun maxOnReleasesAndRearmsOnlyAfterWeakDecel() {
        val a = FakeActuator()
        val c = ctl(on, a)
        val sim = Sim(c, v = 200.0).apply { start() }
        sim.run(10_600, decel = 1.5)
        assertEquals(ARMED, c.state)
        assertFalse(a.lastOn)
        sim.run(2_000, decel = 1.5)
        assertEquals("без decel < 0.7 повторно не включается", ARMED, c.state)
        sim.run(1_000, decel = 0.3)
        sim.run(1_000, decel = 1.5)
        assertEquals(ACTIVE, c.state)
    }

    @Test
    fun tooManyActivationsPerMinuteFaults() {
        val a = FakeActuator()
        val c = ctl(on, a)
        val sim = Sim(c, v = 240.0).apply { start() }
        var activations = 0
        while (c.state != FAULT && sim.t < 60_000) {
            val before = c.state
            sim.run(100, decel = 1.5)
            if (before != ACTIVE && c.state == ACTIVE) {
                activations++
                sim.run(100, decel = 1.5, brake = true)
            }
        }
        assertEquals(FAULT, c.state)
        assertEquals(20, activations)
        assertTrue(c.reason.contains("включений за минуту"))
    }

    @Test
    fun killReleasesAndBlocksForever() {
        val a = FakeActuator()
        val c = ctl(on, a)
        val sim = Sim(c, v = 100.0).apply { start() }
        sim.run(1_000, decel = 1.6)
        assertEquals(ACTIVE, c.state)
        c.kill(sim.t, "kill-файл")
        assertEquals(OFF, c.state)
        assertFalse(a.lastOn)
        val n = a.calls.size
        sim.run(3_000, decel = 2.0)
        assertEquals(OFF, c.state)
        assertEquals(n, a.calls.size)
    }

    @Test
    fun powerIgnoredByDefaultTractionBlocksWhenEnabled() {
        val a = FakeActuator()
        val c = ctl(on, a)
        Sim(c, v = 100.0).apply { start(power = 30.0); run(1_000, decel = 1.6, power = 30.0) }
        assertEquals("usePower=false: мощность не участвует", ACTIVE, c.state)

        val b = FakeActuator()
        val c2 = ctl(on.copy(usePower = true), b)
        Sim(c2, v = 100.0).apply { start(power = 30.0); run(2_000, decel = 1.6, power = 30.0) }
        assertEquals(ARMED, c2.state)
        assertTrue(b.calls.isEmpty())
    }

    // --- Журнал и статус ---------------------------------------------------------------------

    @Test
    fun everyCommandIsLoggedBeforeActuatorCall() {
        val a = FakeActuator()
        val c = ctl(on, a)
        val sim = Sim(c, v = 100.0).apply { start() }
        sim.run(1_000, decel = 1.6)
        sim.run(100, decel = 1.6, brake = true)
        val firstOn = a.calls.indexOf(true)
        val firstOff = a.calls.indexOf(false)
        assertTrue(a.logAtCall[firstOn]!!.contains("ARMED->ACTIVE"))
        assertTrue(a.logAtCall[firstOff]!!.contains("release"))
    }

    @Test
    fun dryRunNeverClaimsLampsAreOn() {
        val dry = DryRunActuator()
        val c = RegenBrakeLightController(on, dry)
        val sim = Sim(c, v = 100.0).apply { start() }
        assertEquals(AutoStopKind.DRY_RUN, BrakeLightStatus.of(c.snapshot()).kind)
        sim.run(1_000, decel = 1.6)
        assertEquals(ACTIVE, c.state)
        assertTrue(dry.wouldLight)
        val st = BrakeLightStatus.of(c.snapshot())
        assertEquals(AutoStopKind.DRY_RUN_WOULD_LIGHT, st.kind)
        assertTrue(st.line.contains("НЕ горят"))
        assertEquals("автостоп: тест", st.clusterNote)
        sim.run(100, decel = 1.6, brake = true)
        assertFalse(dry.wouldLight)
    }

    @Test
    fun noStatusSaysEnabledWithoutFeedback() {
        val states = listOf(
            BrakeLightSettings() to FakeActuator(),
            on to FakeActuator(isAvailable = false),
            on to FakeActuator(),
            on to FakeActuator(isReal = true, hasFeedback = true)
        )
        for ((s, a) in states) {
            val c = ctl(s, a)
            val sim = Sim(c, v = 100.0).apply { start() }
            sim.run(600, decel = 1.6)
            val st = BrakeLightStatus.of(c.snapshot())
            assertTrue(st.line.startsWith(BrakeLightStatus.PREFIX))
            assertFalse(st.line, st.line.contains("включено"))
            assertFalse(st.line, st.kind == AutoStopKind.LIT_CONFIRMED)
        }
    }

    // --- Настройки -----------------------------------------------------------------------------

    @Test
    fun clamps() {
        val v = BrakeLightSettings(
            minSpeedKmh = 5.0, holdMs = 10_000, decelOn = 1.0, hysteresis = 0.5,
            staleMs = 5_000, windowMs = 50, maxOnMs = 60_000, debounceOnMs = 0
        ).validated()
        assertEquals(10.0, v.minSpeedKmh, 0.0)
        assertEquals(3_000L, v.holdMs)
        assertTrue(v.decelOn - v.hysteresis >= BrakeLightSettings.DECEL_MAY - 1e-9)
        assertEquals(500L, v.staleMs)
        assertEquals(400L, v.windowMs)
        assertEquals(15_000L, v.maxOnMs)
        assertEquals(100L, v.debounceOnMs)
        val nan = BrakeLightSettings(decelOn = Double.NaN).validated()
        assertEquals(1.3, nan.decelOn, 0.0)
    }

    @Test
    fun settingsRoundTrip() {
        val s = BrakeLightSettings(master = true, dryRun = true, policy = MarketPolicy.R13H_ANTI_FLICKER)
        assertEquals(s, BrakeLightSettings.decode(BrakeLightSettings.encode(s)))
        assertEquals(BrakeLightSettings(), BrakeLightSettings.decode("master=yes;policy=XXX"))
    }
}
