package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** При старте без ADB рутину зовут несколько потоков: к ECU должна идти одна сессия. */
class DoipFlightTest {

    /** Первый поток держит рутину, второй приходит во время неё; возвращает итог второго и число запусков. */
    private fun second(first: DoipFlight.Result, deadline: Deadline = Deadline.NONE): Pair<DoipFlight.Result, Int> {
        val flight = DoipFlight()
        val runs = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val a = thread {
            flight.run(Deadline.NONE) { runs.incrementAndGet(); started.countDown(); release.await(); first }
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        var res: DoipFlight.Result? = null
        val b = thread { res = flight.run(deadline) { runs.incrementAndGet(); DoipFlight.Result(true, "своя") } }
        val until = System.nanoTime() + 5_000_000_000L
        while (b.state != Thread.State.TIMED_WAITING && b.isAlive && System.nanoTime() < until) Thread.sleep(5)
        if (deadline.unlimited) release.countDown() else b.join(5_000)
        release.countDown()
        a.join(5_000)
        b.join(5_000)
        return res!! to runs.get()
    }

    @Test
    fun waiterTakesTheSameResult() {
        val fail = DoipFlight.Result(false, "нет ответа")
        assertEquals(fail to 1, second(fail))
    }

    @Test
    fun routineCutByBootDeadlineIsNotReused() {
        val (r, runs) = second(DoipFlight.Result(false, "срок вышел", cut = true))
        assertEquals("своя", r.summary)
        assertEquals(2, runs)
    }

    @Test
    fun waiterNeverOutlivesItsDeadline() {
        val (r, runs) = second(DoipFlight.Result(true, "поздно"), Deadline.after(100))
        assertFalse(r.ok)
        assertEquals(1, runs)
    }

    @Test
    fun laterCallRunsAgainAndExceptionReleasesLock() {
        val flight = DoipFlight()
        assertTrue(runCatching { flight.run(Deadline.NONE) { error("сеть") } }.isFailure)
        assertFalse(flight.run(Deadline.NONE) { DoipFlight.Result(false, "1") }.ok)
        assertEquals("новый вызов — новая попытка", "2", flight.run(Deadline.NONE) { DoipFlight.Result(true, "2") }.summary)
    }
}
