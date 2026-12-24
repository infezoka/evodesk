package com.evolute.evodeck.core.seat

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** Очередь команд сидений: план от свежего состояния, порядок строк, откат по каналу. */
class SeatCommandsTest {

    private val known0 = SeatChannelState(heat = 0, vent = 0, heatKnown = true, ventKnown = true)

    /** Состояние зон в тесте — , не общий SeatLevelsRuntime. */
    private class Store {
        private val map = HashMap<String, SeatChannelState>()
        @Synchronized fun get(k: String): SeatChannelState = map[k] ?: SeatChannelState()
        @Synchronized fun set(k: String, v: SeatChannelState) { map[k] = v }
    }

    private fun runner(store: Store, send: (String) -> SeatReply) =
        SeatCommandRunner(send = send, read = store::get, write = store::set)

    // ---------------------------------------------------------------- зоны

    @Test
    fun zonesMapScenarioFeaturesAndLines() {
        assertEquals(SeatZone.DRIVER to SeatChannel.HEAT, SeatZone.ofFeature("seat.heat.fl"))
        assertEquals(SeatZone.REAR_RIGHT to SeatChannel.VENT, SeatZone.ofFeature("seat.vent.rr"))
        assertNull(SeatZone.ofFeature("climate.temp"))
        assertNull(SeatZone.ofFeature("seat.cool.fl"))
        assertNull(SeatZone.ofFeature("seat.heat.xx"))
        assertEquals("s 0x2140028f 0 int 3", SeatZone.DRIVER.line(SeatChannel.VENT, 9))
        assertEquals("s 0x214002b5 0 int 0", SeatZone.REAR_RIGHT.line(SeatChannel.HEAT, -1))
        assertTrue(SeatZone.PASSENGER.verified)
        assertTrue(SeatZone.REAR_LEFT.verified)
        assertTrue(SeatZone.REAR_RIGHT.verified)
    }

    // ---------------------------------------------------------------- план

    @Test
    fun barPlanTurnsOppositeOffFirst() {
        val s = known0.copy(vent = 2)
        assertEquals(
            listOf(SeatWrite(SeatChannel.VENT, 0), SeatWrite(SeatChannel.HEAT, 3)),
            SeatPlanner.writes(s, SeatCommand.Bar(SeatZone.DRIVER, SeatChannel.HEAT, 3, "x"))
        )
        // Повторный тап по верхней активной палочке — выключить, считается от состояния.
        assertEquals(
            listOf(SeatWrite(SeatChannel.VENT, 0)),
            SeatPlanner.writes(s, SeatCommand.Bar(SeatZone.DRIVER, SeatChannel.VENT, 2, "x"))
        )
        // Неизвестные уровни: и встречный 0, и цель уходят.
        assertEquals(
            listOf(SeatWrite(SeatChannel.HEAT, 0), SeatWrite(SeatChannel.VENT, 1)),
            SeatPlanner.writes(SeatChannelState(), SeatCommand.Bar(SeatZone.DRIVER, SeatChannel.VENT, 1, "x"))
        )
    }

    @Test
    fun scenarioLevelForcesBothWritesAndZeroHasNoOpposite() {
        // Локально уже heat 2 / vent 0, но сценарий шлёт всё: панель могла поменять без нас.
        val s = known0.copy(heat = 2)
        assertEquals(
            listOf(SeatWrite(SeatChannel.VENT, 0), SeatWrite(SeatChannel.HEAT, 2)),
            SeatPlanner.writes(s, SeatCommand.Level(SeatZone.DRIVER, SeatChannel.HEAT, 2, "x", force = true))
        )
        assertEquals(
            listOf(SeatWrite(SeatChannel.HEAT, 0)),
            SeatPlanner.writes(s, SeatCommand.Level(SeatZone.DRIVER, SeatChannel.HEAT, 0, "x", force = true))
        )
        assertTrue(SeatPlanner.writes(s, SeatCommand.Level(SeatZone.DRIVER, SeatChannel.HEAT, 2, "x")).isEmpty())
    }

    @Test
    fun presetIsExclusiveAndOrdered() {
        assertEquals(
            listOf(SeatWrite(SeatChannel.VENT, 0), SeatWrite(SeatChannel.HEAT, 2)),
            SeatPlanner.writes(known0, SeatCommand.Preset(SeatZone.DRIVER, 2, 2, "x"))
        )
        assertEquals(
            listOf(SeatWrite(SeatChannel.HEAT, 0), SeatWrite(SeatChannel.VENT, 3)),
            SeatPlanner.writes(known0, SeatCommand.Preset(SeatZone.DRIVER, 0, 3, "x"))
        )
    }

    // ------------------------------------------------------- итог по каналам

    private val ventOffHeat3 = listOf(SeatWrite(SeatChannel.VENT, 0), SeatWrite(SeatChannel.HEAT, 3))
    private val before = known0.copy(vent = 2)
    private val optimistic = SeatPlanner.optimistic(before, ventOffHeat3)

    @Test
    fun applyResultFullSuccess() {
        val r = SeatPlanner.applyResult(
            optimistic, before, optimistic,
            ventOffHeat3.map { it to SeatWriteStatus.OK }
        )
        assertEquals(SeatChannelState(heat = 3, vent = 0, heatKnown = true, ventKnown = true), r)
    }

    @Test
    fun applyResultPartialSuccessMarksOnlyFailedChannelUnknown() {
        // vent 0 прошла, heat 3 упала: вентиляция точно 0, подогрев — неизвестно.
        val r = SeatPlanner.applyResult(
            optimistic, before, optimistic,
            listOf(ventOffHeat3[0] to SeatWriteStatus.OK, ventOffHeat3[1] to SeatWriteStatus.FAILED)
        )
        assertEquals(0, r.vent)
        assertTrue(r.ventKnown)
        assertFalse("упавший канал не утверждаем", r.heatKnown)
    }

    @Test
    fun applyResultFirstFailedSecondSkippedRestoresSkipped() {
        // Встречный 0 упал — цель не слали: подогрев остаётся как был, вентиляция неизвестна.
        val r = SeatPlanner.applyResult(
            optimistic, before, optimistic,
            listOf(ventOffHeat3[0] to SeatWriteStatus.FAILED, ventOffHeat3[1] to SeatWriteStatus.SKIPPED)
        )
        assertFalse(r.ventKnown)
        assertEquals(before.heat, r.heat)
        assertEquals(before.heatKnown, r.heatKnown)
    }

    @Test
    fun applyResultBothFailedAreUnknown() {
        val r = SeatPlanner.applyResult(
            optimistic, before, optimistic,
            ventOffHeat3.map { it to SeatWriteStatus.FAILED }
        )
        assertFalse(r.heatKnown)
        assertFalse(r.ventKnown)
    }

    @Test
    fun applyResultDoesNotOverwriteNewerTap() {
        // Пока шла отправка, канал подогрева уже поменяла новая команда.
        val newer = optimistic.copy(heat = 1)
        val r = SeatPlanner.applyResult(
            newer, before, optimistic,
            ventOffHeat3.map { it to SeatWriteStatus.FAILED }
        )
        assertEquals(1, r.heat)
        assertTrue(r.heatKnown)
        assertFalse("вентиляцию никто не трогал — к ней итог применяется", r.ventKnown)
    }

    // ---------------------------------------------------------- исполнитель

    @Test
    fun runnerStopsAfterFailedOppositeOff() = runBlocking {
        val store = Store().apply { set("DRIVER", known0.copy(vent = 2)) }
        val sent = ArrayList<String>()
        val r = runner(store) { line ->
            sent += line
            SeatReply(false, "нет связи")
        }.run(SeatCommand.Bar(SeatZone.DRIVER, SeatChannel.HEAT, 3, "Подогрев"))
        assertFalse(r.ok)
        assertEquals("после ошибки встречного 0 цель не шлётся", listOf("s 0x2140028f 0 int 0"), sent)
        val s = store.get("DRIVER")
        assertFalse(s.ventKnown)
        assertEquals(0, s.heat)
        assertTrue(s.heatKnown)
        assertEquals("Подогрев: нет связи", r.message)
    }

    @Test
    fun runnerPartialMessage() = runBlocking {
        val store = Store().apply { set("DRIVER", known0.copy(vent = 2)) }
        val r = runner(store) { line ->
            SeatReply(!line.startsWith("s 0x2140028d"), "ошибка")
        }.run(SeatCommand.Bar(SeatZone.DRIVER, SeatChannel.HEAT, 3, "Подогрев"))
        assertEquals("Подогрев: частично (ошибка)", r.message)
        val s = store.get("DRIVER")
        assertEquals(0, s.vent)
        assertTrue(s.ventKnown)
        assertFalse(s.heatKnown)
    }

    @Test
    fun runnerNoWritesIsSilentSuccess() = runBlocking {
        val store = Store().apply { set("DRIVER", known0.copy(heat = 2)) }
        val r = runner(store) { error("не должно слаться") }
            .run(SeatCommand.Level(SeatZone.DRIVER, SeatChannel.HEAT, 2, "x"))
        assertTrue(r.ok)
        assertNull(r.message)
    }

    /** Две быстрые команды подряд (тап heat 3, сразу vent 2): строки не перемешаны. */
    @Test
    fun queuedCommandsKeepOrderAndPlanFromFreshState() = runBlocking {
        val store = Store()
        val sent = Collections.synchronizedList(ArrayList<String>())
        val r = runner(store) { line ->
            Thread.sleep(20)
            sent += line
            SeatReply(true, "ok")
        }
        val a = launch(start = CoroutineStart.UNDISPATCHED) {
            r.run(SeatCommand.Bar(SeatZone.DRIVER, SeatChannel.HEAT, 3, "a"))
        }
        val b = launch(start = CoroutineStart.UNDISPATCHED) {
            r.run(SeatCommand.Bar(SeatZone.DRIVER, SeatChannel.VENT, 2, "b"))
        }
        joinAll(a, b)
        assertEquals(
            listOf(
                "s 0x2140028f 0 int 0", "s 0x2140028d 0 int 3",
                // Вторая команда считает план от уже записанного heat 3.
                "s 0x2140028d 0 int 0", "s 0x2140028f 0 int 2"
            ),
            sent
        )
        assertEquals(SeatChannelState(heat = 0, vent = 2, heatKnown = true, ventKnown = true), store.get("DRIVER"))
    }

    /** Двойной тап по той же палочке: второй — «выключить», цель от свежего состояния. */
    @Test
    fun doubleTapTogglesOffFromFreshState() = runBlocking {
        val store = Store().apply { set("DRIVER", known0) }
        val sent = Collections.synchronizedList(ArrayList<String>())
        val r = runner(store) { line -> sent += line; SeatReply(true, "ok") }
        val jobs = List(2) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                r.run(SeatCommand.Bar(SeatZone.DRIVER, SeatChannel.HEAT, 2, "x"))
            }
        }
        joinAll(*jobs.toTypedArray())
        assertEquals(listOf("s 0x2140028d 0 int 2", "s 0x2140028d 0 int 0"), sent)
        assertEquals(0, store.get("DRIVER").heat)
    }

    /**
     * Много конкурирующих команд из разных потоков: «машина» в тесте ни в какой момент
     * не получает одновременно подогрев и вентиляцию (перемешивание строк дало бы оба).
     */
    @Test
    fun concurrentCommandsNeverLeaveBothChannelsOn() = runBlocking(Dispatchers.Default) {
        val store = Store()
        val machine = HashMap<String, Int>()
        val violations = Collections.synchronizedList(ArrayList<String>())
        val r = runner(store) { line ->
            val p = line.split(' ')
            synchronized(machine) {
                machine[p[1]] = p[4].toInt()
                val heat = machine[SeatZone.DRIVER.heatId] ?: 0
                val vent = machine[SeatZone.DRIVER.ventId] ?: 0
                if (heat > 0 && vent > 0) violations += "после «$line»: heat=$heat vent=$vent"
            }
            Thread.sleep(1)
            SeatReply(true, "ok")
        }
        (1..40).map { i ->
            async {
                val ch = if (i % 2 == 0) SeatChannel.HEAT else SeatChannel.VENT
                r.run(SeatCommand.Bar(SeatZone.DRIVER, ch, 1 + i % 3, "x$i"))
            }
        }.awaitAll()
        assertEquals(emptyList<String>(), violations)
        val s = store.get("DRIVER")
        assertFalse("в состоянии оба канала не включены", s.heat > 0 && s.vent > 0)
        assertEquals(machine[SeatZone.DRIVER.heatId] ?: 0, s.heat)
        assertEquals(machine[SeatZone.DRIVER.ventId] ?: 0, s.vent)
    }
}
