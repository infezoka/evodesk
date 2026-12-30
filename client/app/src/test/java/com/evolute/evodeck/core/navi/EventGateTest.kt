package com.evolute.evodeck.core.navi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EventGateTest {

    @Test
    fun lastEventIsDelayedNotDropped() {
        val g = EventGate(250)
        assertEquals("первое — сразу", 0L, g.offer(0))
        assertNull("уже в очереди", g.offer(1))
        g.take(5)
        assertEquals("пришло раньше срока — позже, а не никогда", 150L, g.offer(105))
        assertNull(g.offer(200))
        g.take(255)
        assertEquals(0L, g.offer(9_000))
    }

    @Test
    fun strangeClockDoesNotDelayForever() {
        val g = EventGate(250)
        g.take(10_000)
        assertEquals(250L, g.offer(0))
    }
}
