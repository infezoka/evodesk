package com.evolute.evodeck.core.climate

import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.compat.CarIds
import com.evolute.evodeck.core.compat.WriteGate
import com.evolute.evodeck.core.wheel.WheelClimate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Прошивка 260717: климат показываем, командами не управляем, и эти две вещи карточка не путает. */
class ClimateGateTest {

    private val names = ClimateGateTest::class.java.getResource("/compat/props-260717.txt")!!.readText().lines()
        .filter { it.startsWith("0x") }.map { it.split(' ') }.associate { it[0] to it[2] }
    private val all = ClimateOwnerConfirm.EXPECTED
    private val closed = ClimateGate(WriteGate.OTHER)
    private val now = 50_000L

    @Before
    @After
    fun reset() {
        WriteGate.resetForTest()
        CarIds.resetForTest()
    }

    /** Строка потока с номерами 260717 → снимок, как его видит карточка. */
    private fun stream(): ClimateState {
        CarIds.use(names)
        WriteGate.onNames(names)
        val ids = CarIds.current
        val values = mapOf(
            ClimateSignals.POWER to "1", ClimateSignals.AUTO to "0", ClimateSignals.BLOWER_RAW to "3",
            ClimateSignals.AIRFLOW_RAW to "0", ClimateSignals.AC_IND to "1", ClimateSignals.TARGET_FL to "22.5"
        )
        val line = "EVOCAR_T t=1" + values.entries.joinToString("") { " ${ids.actual(it.key)}=${it.value}" }
        return ClimateSignals.fromRaw(VehicleGateway.parseLine(ids.toReference(line)).raw, now - 200)
    }

    @Test
    fun everyClimateSignalIsReadByNameOn260717() {
        CarIds.use(names)
        for (id in ClimateSignals.ALL_IDS) {
            val to = CarIds.current.actual(id)
            assertEquals(id, com.evolute.evodeck.core.compat.ReferenceNames.NAMES[id], names[to])
        }
        assertNotEquals("номера действительно сдвинуты", ClimateSignals.POWER, CarIds.current.actual(ClimateSignals.POWER))
    }

    @Test
    fun recoveredStreamFillsTheCardWhileWritingStaysClosed() {
        val s = stream()
        assertEquals(ClimateFeed.LIVE, ClimateFeed.of(s, now))
        assertEquals(true, s.power)
        assertEquals(22.5, s.targetTemp!!, 0.0)
        assertEquals(4, s.fan)
        assertEquals(WriteGate.OTHER, WriteGate.refusal())

        val gate = ClimateGate(WriteGate.refusal())
        val temp = ClimateCardModel.temp(s.targetTemp, true, all, s, now, gate)
        assertFalse(temp.canUp || temp.canDown)
        assertEquals("управление закрыто: другая прошивка", temp.reason)
        assertTrue(ClimateCardModel.buttons(true, all, s, now, gate).none { it.enabled })
        assertEquals("Охлаждение", ClimateCardModel.headerLine(ClimateFeed.LIVE, listOf("Охлаждение")))
    }

    @Test
    fun dataAndControlAreReportedSeparately() {
        val none = ClimateState()
        val stale = ClimateState(power = true, receivedAt = now - ClimateLimits.STALE_MS - 1)
        val empty = ClimateState(receivedAt = now)
        assertEquals(ClimateFeed.NONE, ClimateFeed.of(none, now))
        assertEquals(ClimateFeed.STALE, ClimateFeed.of(stale, now))
        assertEquals(ClimateFeed.NO_CLIMATE, ClimateFeed.of(empty, now))

        // Поток встал, запись открыта — причина в данных; старый режим в шапке за текущий не выдаём.
        assertEquals("нет потока данных машины", ClimatePolicy.availability(ClimateControl.AC, true, all, none, now).reason)
        assertEquals("данные машины устарели", ClimatePolicy.availability(ClimateControl.AC, true, all, stale, now).reason)
        assertEquals("данные машины устарели", ClimateCardModel.headerLine(ClimateFeed.STALE, listOf("Охлаждение")))
        assertEquals("машина не передаёт климат", ClimateCardModel.headerLine(ClimateFeed.NO_CLIMATE, emptyList()))
        // Обе беды сразу, как 26.12.2026: видны обе, каждая на своём месте.
        assertEquals("нет потока данных машины", ClimateCardModel.headerLine(ClimateFeed.of(none, now), emptyList()))
        assertEquals(
            "управление закрыто: другая прошивка",
            ClimateCardModel.controlLine(closed, ClimateOwnerConfirm.UiState.NOT_CONFIRMED)
        )
    }

    /** Поток встал: снимок в памяти прежний, а экран открыли заново. */
    @Test
    fun oldSnapshotDoesNotLookFresh() {
        assertEquals(0L, ClimateSignals.receivedWallAt(null, 9_000L, 100_000L))
        val at = ClimateSignals.receivedWallAt(1_000L, 9_000L, 100_000L)
        assertEquals(92_000L, at)
        assertEquals(ClimateFeed.STALE, ClimateFeed.of(ClimateState(power = true, receivedAt = at), 100_000L))
        assertEquals(100_000L, ClimateSignals.receivedWallAt(9_001L, 9_000L, 100_000L))
    }

    @Test
    fun uncheckedAndOtherFirmwareHaveDifferentLabels() {
        assertNull(ClimateGate.OPEN.label)
        assertTrue(ClimateGate(WriteGate.UNKNOWN).label!!.contains("ещё не проверена"))
        assertNotEquals(ClimateGate(WriteGate.UNKNOWN).label, closed.label)
    }

    @Test
    fun ownerPermissionIsNotAskedWhenItCannotHelpAndNeverOpensTheGate() {
        val open = ClimateGate.OPEN
        val u = ClimateOwnerConfirm.UiState.NOT_CONFIRMED
        assertTrue(ClimateCardModel.controlLine(open, u)!!.contains("нажмите, чтобы разрешить"))
        assertNull(ClimateCardModel.controlLine(open, ClimateOwnerConfirm.UiState.CONFIRMED))
        // Файл ещё не читали: это не «не разрешено» и не «пропало».
        assertEquals(ClimateOwnerConfirm.UiState.UNREAD, ClimateOwnerConfirm.uiState(emptySet(), true, read = false))
        assertEquals(ClimateOwnerConfirm.UiState.CONFIRMED, ClimateOwnerConfirm.uiState(all, true, read = false))

        assertEquals("Управление климатом разрешено", ClimateOwnerConfirm.grantedText(open))
        assertEquals("Разрешение сохранено, но управление закрыто: другая прошивка", ClimateOwnerConfirm.grantedText(closed))
        assertNull(ClimateOwnerConfirm.gateNote(open))
        assertTrue(ClimateOwnerConfirm.gateNote(closed)!!.contains("само их не откроет"))

        stream()
        assertEquals("полное разрешение предохранитель не меняет", WriteGate.OTHER, WriteGate.refusal())
    }

    /** Команда, проверенная обучением, работает и на 260717 — но только она и только с разрешения владельца. */
    @Test
    fun learnedCommandOpensOnlyItself() {
        val s = stream()
        val gate = ClimateGate(WriteGate.OTHER, setOf(ClimateControl.AC))
        assertTrue(ClimatePolicy.availability(ClimateControl.AC, true, all, s, now, gate).enabled)
        assertEquals(gate.label, ClimatePolicy.availability(ClimateControl.FAN, true, all, s, now, gate).reason)
        assertEquals(ClimateAvailability.NO_CONTROL, ClimatePolicy.availability(ClimateControl.AC, true, emptySet(), s, now, gate).reason)
        assertTrue(gate.anyOpen && !closed.anyOpen)
        assertTrue(ClimateOwnerConfirm.gateNote(gate)!!.contains(ClimateControl.AC.label))
    }

    /** Руль, пресеты и авто-режим идут через контроллер: до транспорта закрытая команда не доходит, причина названа. */
    @Test
    fun controllerRejectsBeforeTransport() = runBlocking {
        var sent = 0
        val transport = object : ClimateTransport {
            override val ready = true
            override suspend fun set(key: String, value: String): TransportReply { sent++; return TransportReply(true, "ok") }
        }
        var gate = closed
        val c = ClimateController(transport, clock = { now }, gate = { gate })
        c.confirmed = all
        val s = stream()
        val r = c.execute(ClimateCommands.temp(23.0), s)
        assertTrue("$r", (r as ClimateResult.Rejected).reason.contains("другая прошивка"))
        assertEquals(0, sent)
        gate = ClimateGate.OPEN
        assertTrue(c.execute(ClimateCommands.temp(23.0), s) is ClimateResult.Sent)
        assertEquals(1, sent)
    }

    @Test
    fun wheelSeesStoppedStreamAsStale() {
        val old = WheelClimate.stateOf(VehicleGateway.State(raw = mapOf(ClimateSignals.POWER to 1.0), ts = now - 10_000))
        assertEquals("данные машины устарели", ClimatePolicy.availability(ClimateControl.AC, true, all, old, now).reason)
    }
}
