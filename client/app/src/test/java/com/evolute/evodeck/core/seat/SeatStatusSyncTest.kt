package com.evolute.evodeck.core.seat

import com.evolute.evodeck.core.VehicleGateway
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Статусы сидений из CarProperty → состояние карточки (внешнее изменение штатным окном). */
class SeatStatusSyncTest {

    private val known0 = SeatChannelState(heat = 0, vent = 0, heatKnown = true, ventKnown = true)

    @Test
    fun statusIdsMatchVerifiedPairs() {
        assertEquals("0x21400244", SeatZone.DRIVER.statusId(SeatChannel.HEAT))
        assertEquals("0x21400245", SeatZone.DRIVER.statusId(SeatChannel.VENT))
        assertEquals("0x21400246", SeatZone.PASSENGER.statusId(SeatChannel.HEAT))
        assertEquals("0x21400247", SeatZone.PASSENGER.statusId(SeatChannel.VENT))
        assertEquals("0x2140024c", SeatZone.REAR_LEFT.statusId(SeatChannel.HEAT))
        assertEquals("0x2140024d", SeatZone.REAR_LEFT.statusId(SeatChannel.VENT))
        assertEquals("0x2140024e", SeatZone.REAR_RIGHT.statusId(SeatChannel.HEAT))
        assertEquals("0x2140024f", SeatZone.REAR_RIGHT.statusId(SeatChannel.VENT))
        // Команды не совпадают со статусами и не пересекаются между зонами.
        val all = SeatZone.entries.flatMap { listOf(it.heatId, it.ventId, it.heatStatusId, it.ventStatusId) }
        assertEquals(all.size, all.distinct().size)
    }

    @Test
    fun externalTurnOffIsShown() {
        // Карточка думает «подогрев 3», штатным окном выключили → статус 0.
        val cur = known0.copy(heat = 3)
        val raw = mapOf("0x21400244" to 0.0, "0x21400245" to 0.0)
        assertEquals(known0, SeatStatusSync.apply(raw, SeatZone.DRIVER, cur))
    }

    @Test
    fun externalTurnOnAndUnknownBecomesKnown() {
        val raw = mapOf("0x21400246" to 0.0, "0x21400247" to 2.0)
        assertEquals(
            SeatChannelState(heat = 0, vent = 2, heatKnown = true, ventKnown = true),
            SeatStatusSync.apply(raw, SeatZone.PASSENGER, SeatChannelState())
        )
    }

    @Test
    fun missingKeysLeaveChannelsAlone() {
        val cur = SeatChannelState(heat = 2, vent = 0, heatKnown = true, ventKnown = false)
        assertEquals(cur, SeatStatusSync.apply(emptyMap(), SeatZone.DRIVER, cur))
        // Статусы другой зоны водителя не трогают.
        assertEquals(cur, SeatStatusSync.apply(mapOf("0x2140024c" to 1.0), SeatZone.DRIVER, cur))
        // Пришёл только вент — подогрев не трогаем.
        assertEquals(
            cur.copy(vent = 1, ventKnown = true),
            SeatStatusSync.apply(mapOf("0x21400245" to 1.0), SeatZone.DRIVER, cur)
        )
    }

    @Test
    fun rearZonesAndClamp() {
        val raw = mapOf(
            "0x2140024c" to 1.0, "0x2140024d" to 0.0,
            "0x2140024e" to 0.0, "0x2140024f" to 9.0
        )
        assertEquals(
            SeatChannelState(heat = 1, vent = 0, heatKnown = true, ventKnown = true),
            SeatStatusSync.apply(raw, SeatZone.REAR_LEFT, SeatChannelState())
        )
        assertEquals(3, SeatStatusSync.apply(raw, SeatZone.REAR_RIGHT, SeatChannelState()).vent)
        assertEquals(0, SeatStatusSync.level(mapOf("0x2140024e" to -2.0), SeatZone.REAR_RIGHT, SeatChannel.HEAT))
        assertEquals(null, SeatStatusSync.level(mapOf("0x2140024e" to Double.NaN), SeatZone.REAR_RIGHT, SeatChannel.HEAT))
    }

    @Test
    fun holdingKeepsOptimisticState() {
        val optimistic = known0.copy(heat = 2)
        val stale = mapOf("0x21400244" to 0.0, "0x21400245" to 0.0)
        assertSame(optimistic, SeatStatusSync.apply(stale, SeatZone.DRIVER, optimistic, holding = true))
    }

    @Test
    fun holdingWindow() {
        assertTrue("команда в работе", SeatStatusSync.holding(busy = 1, lastLocalMs = null, nowMs = 0))
        assertTrue(SeatStatusSync.holding(0, 1_000, 1_000 + SeatStatusSync.HOLD_MS - 1))
        assertFalse(SeatStatusSync.holding(0, 1_000, 1_000 + SeatStatusSync.HOLD_MS))
        assertFalse("записей EvoDeck не было", SeatStatusSync.holding(0, null, 5_000))
    }

    @Test
    fun freshness() {
        assertFalse(SeatStatusSync.fresh(null, 10_000))
        assertTrue(SeatStatusSync.fresh(9_000, 10_000))
        assertFalse(SeatStatusSync.fresh(10_000 - SeatStatusSync.STALE_MS - 1, 10_000))
        assertFalse("метка из будущего (другой процесс/часы)", SeatStatusSync.fresh(11_000, 10_000))
    }

    @Test
    fun gatewayParsesFrontStatusesIntoRaw() {
        val s = VehicleGateway.parseLine(
            "EVOCAR_T t=1 0x21400244=1 0x21400245=0 0x21400246=ERR 0x21400247=2"
        )
        assertEquals(1.0, s.raw["0x21400244"]!!, 0.0)
        assertEquals(2.0, s.raw["0x21400247"]!!, 0.0)
        assertFalse("ERR не попадает в raw", "0x21400246" in s.raw)
        val p = SeatStatusSync.apply(s.raw, SeatZone.PASSENGER, SeatChannelState(heat = 3, heatKnown = true))
        assertEquals("heat без статуса остаётся", 3, p.heat)
        assertEquals(2, p.vent)
        assertTrue(p.ventKnown)
    }

    @Test
    fun runnerHoldsAroundWritesAndReleases() = runBlocking {
        val events = ArrayList<String>()
        val map = HashMap<String, SeatChannelState>()
        val runner = SeatCommandRunner(
            send = { line -> events += "send $line"; SeatReply(true, "ok") },
            read = { map[it] ?: SeatChannelState() },
            write = { k, v -> events += "write"; map[k] = v },
            io = kotlinx.coroutines.Dispatchers.Unconfined,
            hold = { k, on -> events += "hold $k $on" }
        )
        runner.run(SeatCommand.Bar(SeatZone.DRIVER, SeatChannel.HEAT, 2, "x"))
        assertEquals("hold DRIVER true", events.first())
        assertEquals("write", events[1])
        assertEquals("hold DRIVER false", events.last())
        // Пустой план — без удержания.
        events.clear()
        runner.run(SeatCommand.Level(SeatZone.DRIVER, SeatChannel.HEAT, 2, "x"))
        assertTrue(events.isEmpty())
    }
}
