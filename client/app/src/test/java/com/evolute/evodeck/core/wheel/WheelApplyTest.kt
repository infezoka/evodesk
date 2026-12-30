package com.evolute.evodeck.core.wheel

import com.evolute.evodeck.core.wheel.WheelApply.Probe
import com.evolute.evodeck.core.wheel.WheelApply.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WheelApplyTest {

    private val calls = ArrayList<Pair<Boolean, String>>()
    private val log = ArrayList<String>()

    private fun execute(
        on: Boolean = true,
        script: () -> String,
        vararg probes: Probe
    ): String {
        val queue = ArrayDeque(probes.toList())
        return WheelApply.execute(
            on, "ui",
            run = { state, from ->
                calls.add(state to from)
                if (state == on) script() else "APPLY_OK evo-keys off"
            },
            probe = { if (queue.size > 1) queue.removeFirst() else queue.first() },
            pause = {},
            log = { log.add(it) }
        )
    }

    /** 23.12.2026: таймаут сокета 8 с при живом помощнике гасил кнопки. */
    @Test
    fun timeoutWithLiveHelperIsNotRolledBack() {
        val out = execute(script = { throw java.io.IOException("Read timed out") }, probes = arrayOf(Probe(State.ALIVE, "7360")))
        assertEquals(listOf(true to "ui"), calls)
        assertTrue(out, out.startsWith("APPLY_OK") && out.contains("7360"))
        assertTrue(log.toString(), log.any { "Read timed out" in it && "отката нет" in it })
    }

    @Test
    fun runningScriptIsWaitedFor() {
        execute(script = { throw java.io.IOException("timeout") }, probes = arrayOf(Probe(State.BUSY), Probe(State.BUSY), Probe(State.ALIVE, "5")))
        assertEquals(1, calls.size)
    }

    @Test
    fun silentMachineIsNotRolledBack() {
        val out = execute(script = { throw java.io.IOException("timeout") }, probes = arrayOf(Probe(State.UNKNOWN)))
        assertEquals(1, calls.size)
        assertTrue(out, out.startsWith("не подтверждено"))
    }

    @Test
    fun deadHelperIsRolledBackWithReasonAndSource() {
        val e = assertThrows(WheelApply.Failure::class.java) {
            execute(script = { throw java.io.IOException("APPLY_FAIL evo-keys not started") }, probes = arrayOf(Probe(State.DEAD)))
        }
        assertEquals(listOf(true to "ui", false to "rollback-ui"), calls)
        assertTrue(e.message!!, "APPLY_FAIL" in e.message!!)
        assertTrue(log.first(), "источник ui" in log.first())
        assertTrue(log.toString(), log.any { it.startsWith("rollback off (ui)") && "APPLY_FAIL" in it })
    }

    /** 28.12.2026: скрипт на машине был пуст, а в журнале стояло «скрипт ответил „OK“». */
    @Test
    fun emptyScriptIsNamedAsTheReason() {
        val e = assertThrows(WheelApply.Failure::class.java) {
            execute(script = { com.evolute.evodeck.core.ApplyReply.result("evo-keys-apply.sh", "") }, probes = arrayOf(Probe(State.DEAD)))
        }
        assertTrue(e.message!!, "evo-keys-apply.sh: скрипт ничего не ответил" in e.message!!)
        assertTrue(log.toString(), log.none { "«OK»" in it })
    }

    @Test
    fun offIsNeverRolledBack() {
        assertThrows(WheelApply.Failure::class.java) {
            execute(on = false, script = { throw java.io.IOException("нет связи") }, probes = arrayOf(Probe(State.ALIVE, "1")))
        }
        assertEquals(listOf(false to "ui"), calls)
        assertTrue(log.any { "нет связи" in it })
    }

    /** Что стало с кнопкой голоса после выключения, говорит скрипт: ответ доходит целиком, помощника не проверяем. */
    @Test
    fun offPassesWhatHappenedToSera() {
        val said = "APPLY_OK evo-keys off; Sera перезапущена, кнопка голоса снова её"
        val out = WheelApply.execute(false, "ui", run = { _, _ -> said }, probe = { error("не нужна") }, pause = {}, log = { log.add(it) })
        assertEquals(said, out)
        assertEquals(listOf("apply off: источник ui"), log)
    }

    @Test
    fun parseProbe() {
        assertEquals(Probe(State.ALIVE, "77"), WheelApply.parse("wheel pid=77 enabled=on busy=1 end\n"))
        assertEquals(State.DEAD, WheelApply.parse("wheel pid=77 enabled=off busy=0 end").state)
        assertEquals(State.DEAD, WheelApply.parse("wheel pid= enabled=on busy=0 end").state)
        assertEquals(State.BUSY, WheelApply.parse("wheel pid= enabled=on busy=2 end").state)
        assertEquals(State.UNKNOWN, WheelApply.parse("").state)
        assertEquals("обрезанный ответ", State.UNKNOWN, WheelApply.parse("wheel pid=77 enab").state)
    }
}
