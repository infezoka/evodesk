package com.evolute.evodeck.core.brakelight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FAULT защёлкивается до resetFault (docs/BRAKE-LIGHTS.md, 4.2). Пропажа и возврат
 * актуатора не должны снимать уже засчитанный сбой.
 */
class BrakeLightFaultLatchTest {

    /** Актуатор, у которого «мерцает» доступность (разъём, перезапуск адаптера). */
    private class FlappingActuator : BrakeLightActuator {
        override val id = "flap"
        override var isAvailable = true
        override val isReal = false
        override val hasFeedback = false
        override val feedback: Boolean? get() = null
        var onResult: ActuatorResult = ActuatorResult.Ok
        val calls = mutableListOf<Boolean>()

        override fun set(on: Boolean): ActuatorResult {
            calls += on
            return if (on) onResult else ActuatorResult.Ok
        }
    }

    private var t = 0L
    private var v = 120.0

    /** 10 Гц, замедление [decel] м/с², педаль отпущена. */
    private fun drive(c: RegenBrakeLightController, ms: Long, decel: Double) {
        repeat((ms / 100).toInt()) {
            t += 100
            v -= decel * 3.6 * 0.1
            c.onSample(v, -10.0, false, t)
        }
    }

    @Test
    fun countedFaultSurvivesActuatorDropout() {
        val a = FlappingActuator().apply { onResult = ActuatorResult.Failed("nope") }
        val c = RegenBrakeLightController(BrakeLightSettings(master = true, dryRun = true), a)
        c.onSample(v, -10.0, false, t)
        drive(c, 1_000, decel = 1.6)
        assertEquals(BrakeLightState.FAULT, c.state)
        assertEquals(1, c.faultCount)
        val reason = c.reason

        // Актуатор пропал и вернулся.
        a.onResult = ActuatorResult.Ok
        a.isAvailable = false
        t += 100
        c.onTick(t)
        assertEquals(BrakeLightState.FAULT, c.state)
        a.isAvailable = true
        drive(c, 1_000, decel = 2.0)

        assertEquals("засчитанный сбой снимает только resetFault", BrakeLightState.FAULT, c.state)
        assertEquals(reason, c.reason)
        assertEquals("лампу больше не запрашивали", 1, a.calls.count { it })

        c.resetFault(t)
        assertEquals(BrakeLightState.ARMED, c.state)
    }

    @Test
    fun uncountedUnavailableFaultClearsWhenActuatorReturns() {
        val a = FlappingActuator().apply { isAvailable = false }
        val c = RegenBrakeLightController(BrakeLightSettings(master = true, dryRun = true), a)
        assertEquals(BrakeLightState.FAULT, c.state)
        a.isAvailable = true
        c.onSample(v, -10.0, false, t)
        assertEquals(BrakeLightState.ARMED, c.state)
        assertEquals(0, c.faultCount)
        assertTrue(a.calls.isEmpty())
    }
}
