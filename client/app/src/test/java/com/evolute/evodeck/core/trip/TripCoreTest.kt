package com.evolute.evodeck.core.trip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TripCoreTest {

    private fun sample(
        ts: Long,
        v: Double? = 60.0,
        raw: Double? = -10.0,
        u: Double? = 355.0,
        charge: Double? = 0.0,
        rpm: Double? = 0.0,
        fuel: Double? = 80.0,
        soc: Double? = 70.0
    ) = TripSample(ts, v, raw, u, charge, rpm, fuel, 100, soc)

    @Test
    fun `amp power uses voltage and falls back to last good`() {
        assertEquals(3.55, BattPower.kw(10.0, 355.0, PowerUnit.AMP)!!, 1e-6)
        assertEquals(3.55, BattPower.kw(10.0, null, PowerUnit.AMP, 355.0)!!, 1e-6)
        assertNull(BattPower.kw(10.0, 12.0, PowerUnit.AMP, null))
        assertEquals(10.0, BattPower.kw(10.0, null, PowerUnit.KW)!!, 1e-6)
    }

    @Test
    fun `engine starts are counted only on off to on`() {
        val d = EngineDetector()
        assertEquals(EngineState.OFF, d.feed(1_000, 0.0))
        assertEquals(EngineState.OFF, d.feed(1_100, 0.0))
        d.feed(2_000, 900.0)
        assertEquals(EngineState.OFF, d.feed(2_500, 900.0))
        assertEquals(EngineState.ON, d.feed(3_200, 900.0))
        assertEquals(1, d.starts)
        d.feed(4_000, 100.0)
        assertTrue(d.feed(6_100, 100.0) == EngineState.OFF)
        d.feed(7_000, 900.0)
        d.feed(8_100, 900.0)
        assertEquals(2, d.starts)
    }

    @Test
    fun `engine starting already on is not a start`() {
        val d = EngineDetector()
        assertEquals(EngineState.ON, d.feed(1_000, 900.0))
        assertEquals(0, d.starts)
        assertTrue(d.startedRunning)
    }

    @Test
    fun `gap resets engine to unknown`() {
        val d = EngineDetector()
        d.feed(1_000, 900.0)
        assertEquals(EngineState.UNKNOWN, d.feed(10_000, 900.0))
    }

    @Test
    fun `engine start after gap is still counted`() {
        val d = EngineDetector()
        assertEquals(EngineState.OFF, d.feed(1_000, 0.0))
        assertEquals(EngineState.UNKNOWN, d.feed(7_000, 900.0))
        assertEquals(EngineState.UNKNOWN, d.feed(7_500, 900.0))
        assertEquals(EngineState.ON, d.feed(8_600, 900.0))
        assertEquals(1, d.starts)
    }

    @Test
    fun `engine start after null rpm is still counted`() {
        val d = EngineDetector()
        assertEquals(EngineState.OFF, d.feed(1_000, 0.0))
        assertEquals(EngineState.UNKNOWN, d.feed(1_100, null))
        assertEquals(EngineState.UNKNOWN, d.feed(1_200, 900.0))
        assertEquals(EngineState.ON, d.feed(2_300, 900.0))
        assertEquals(1, d.starts)
    }

    @Test
    fun `fuel tracker does not double count a dip and rise`() {
        val f = FuelTracker()
        var t = 0L
        fun hold(pct: Double, sec: Int) = repeat(sec) { f.feed(t, pct); t += 1_000 }
        hold(80.0, 70)
        hold(79.0, 70)
        assertEquals(1.0, f.usedPct, 1e-9)
        hold(80.0, 70)
        assertEquals(0.0, f.usedPct, 1e-9)
        hold(79.0, 70)
        assertEquals(1.0, f.usedPct, 1e-9)
    }

    @Test
    fun `energy source has no double count`() {
        assertEquals(ChargeSource.GRID, EnergySplit.source(0.0, EngineState.OFF, 5.0))
        assertEquals(ChargeSource.GENERATOR, EnergySplit.source(50.0, EngineState.ON, 0.0))
        assertEquals(ChargeSource.REGEN, EnergySplit.source(50.0, EngineState.OFF, 0.0))
        assertEquals(ChargeSource.OTHER, EnergySplit.source(0.0, EngineState.OFF, 0.0))
    }

    @Test
    fun `sixty seconds at sixty kmh is one kilometre`() {
        val acc = TripAccumulator()
        for (i in 0..60) acc.feed(sample(1_000L + i * 1_000L, v = 60.0, raw = 0.0))
        val s = acc.stats()
        assertEquals(1.0, s.distanceKm, 0.02)
        assertTrue(s.durationMs >= 60_000)
        assertEquals(0.0, s.battInKwh, 1e-9)
    }

    @Test
    fun `energy invariant holds on charged frames`() {
        val acc = TripAccumulator()
        acc.feed(sample(1_000, v = 40.0, raw = -20.0, rpm = 900.0))
        acc.feed(sample(2_000, v = 40.0, raw = -20.0, rpm = 900.0))
        acc.feed(sample(3_000, v = 40.0, raw = -20.0, rpm = 0.0))
        acc.feed(sample(4_000, v = 40.0, raw = -20.0, rpm = 0.0))
        val s = acc.stats()
        assertEquals(
            s.battInKwh,
            s.regenKwh + s.generatorKwh + s.gridKwh + s.otherInKwh,
            1e-9
        )
    }

    @Test
    fun `time back and long gap do not integrate`() {
        val acc = TripAccumulator()
        acc.feed(sample(10_000, v = 60.0, raw = 0.0))
        acc.feed(sample(9_000, v = 60.0, raw = 0.0))
        assertEquals(0.0, acc.stats().distanceKm, 1e-9)
        acc.feed(sample(50_000, v = 60.0, raw = 0.0))
        assertEquals(0.0, acc.stats().distanceKm, 1e-9)
        assertTrue(acc.stats().gapMs > 0)
    }

    @Test
    fun `restore continues stats`() {
        val acc = TripAccumulator()
        for (i in 0..10) acc.feed(sample(1_000L + i * 1_000L, v = 60.0, raw = 0.0))
        val mid = acc.stats()
        val rest = TripAccumulator.restore(mid)
        for (i in 0..10) rest.feed(sample(20_000L + i * 1_000L, v = 60.0, raw = 0.0))
        assertTrue(rest.stats().distanceKm > mid.distanceKm)
        assertEquals(mid.startWall, rest.stats().startWall)
    }

    @Test
    fun `battery used excludes regen and grid charging`() {
        val s = TripStats(
            distanceKm = 10.0,
            battOutKwh = 3.0, battInKwh = 4.0,
            regenKwh = 0.5, gridKwh = 3.5,
            battOutMovingKwh = 2.5, battInMovingKwh = 0.4,
            // В движении принято 0,4: 0,3 рекуперации и 0,1 генератора (не вычитается).
            regenMovingKwh = 0.3
        )
        assertEquals(2.5, s.battUsedKwh, 1e-9)
        assertEquals(2.2, s.battUsedMovingKwh, 1e-9)
        // Зарядка на стоянке не делает расход отрицательным.
        assertTrue(s.netKwh < 0)
        assertEquals(25.0, TripMetrics.per100(s.battUsedKwh, s.distanceKm)!!, 1e-9)
    }

    @Test
    fun `picker shows last moved trip instead of parked session`() {
        val parked = TripStats(startWall = 100, endWall = 200, durationMs = 600_000, gridKwh = 0.9)
        val trip = TripStats(startWall = 10, endWall = 90, distanceKm = 11.5, battOutKwh = 4.0)
        val p = TripPicker.pick(current = parked, lastMoved = trip, lastAny = parked)
        assertEquals(TripPicker.Kind.LAST, p.kind)
        assertSame(trip, p.stats)
        assertSame(parked, p.current)
    }

    @Test
    fun `picker keeps live trip and parked session`() {
        val live = TripStats(startWall = 10, endWall = 20, distanceKm = 2.0)
        assertEquals(TripPicker.Kind.LIVE, TripPicker.pick(live, live, live).kind)
        assertEquals(live, TripPicker.pick(live, live, live).stats)

        val parked = TripStats(startWall = 100, endWall = 200, durationMs = 60_000)
        val p = TripPicker.pick(parked, null, null)
        assertEquals(TripPicker.Kind.PARKED, p.kind)
        assertEquals(parked, p.stats)

        // Первые метры новой поездки: пробег < 0.5 км, но движение уже идёт.
        val rolling = TripStats(startWall = 300, endWall = 310, distanceKm = 0.1, movingMs = 6_000)
        assertEquals(TripPicker.Kind.LIVE, TripPicker.pick(rolling, parked, parked).kind)

        // Перестановка на 5–10 м — не поездка и не повод скрывать прошлую.
        val shuffle = TripStats(startWall = 400, endWall = 410, distanceKm = 0.01, movingMs = 8_000)
        val past = TripStats(startWall = 10, endWall = 90, distanceKm = 11.5)
        assertFalse(TripPicker.isMoved(shuffle))
        assertFalse(TripPicker.isTrip(shuffle))
        assertEquals(TripPicker.Kind.LAST, TripPicker.pick(shuffle, past, past).kind)

        assertEquals(TripPicker.Kind.NONE, TripPicker.pick(null, null, null).kind)
    }

    @Test
    fun `same trip is not shown twice as last`() {
        val parked = TripStats(startWall = 100, endWall = 200, durationMs = 60_000)
        val p = TripPicker.pick(parked, parked, parked)
        assertEquals(TripPicker.Kind.PARKED, p.kind)
        assertNull(p.current)
    }

    @Test
    fun `metrics avoid division by zero and shares sum to 100`() {
        assertNull(TripMetrics.per100(1.0, 0.2))
        assertEquals(20.0, TripMetrics.per100(2.0, 10.0)!!, 1e-9)
        assertNull(TripMetrics.avgKmh(1.0, 30_000))
        assertNull(TripMetrics.regenPct(TripStats()))
        assertEquals(listOf(81, 19, 0), TripMetrics.shares(18.2, 4.4, 0.0).toList())
        assertEquals(100, TripMetrics.shares(1.0, 1.0, 1.0).sum())
    }

    @Test
    fun `regen when engine is off and moving`() {
        val acc = TripAccumulator()
        acc.feed(sample(1_000, v = 60.0, raw = -10.0, rpm = 0.0))
        acc.feed(sample(2_000, v = 60.0, raw = -10.0, rpm = 0.0))
        val s = acc.stats()
        assertTrue("stats=$s", s.regenKwh > 0.0)
        assertEquals("stats=$s", 0.0, s.generatorKwh, 1e-9)
    }

    @Test
    fun `v1 csv is parsed by header names`() {
        val v1 = "wall_time,uptime_ts,speed,power,soc,voltage,current,hv_voltage,battery_current," +
            "motor_current,engine_rpm,engine_load,motor_kw,generator_kw,gear,gear_selector,reverse," +
            "brake,fuel,range_total,range_ev,range_fuel,rpm,coolant,climate,battery_temp,raw"
        val rows = sequenceOf(
            v1,
            "x,1000,60,-10,70,12,1,355,2,0,0,0,0,0,1,15,0,0,80,300,200,100,0,0,22,20,\"0x21600100=355\"",
            "x,2000,60,-10,70,12,1,355,2,0,0,0,0,0,1,15,0,0,80,300,200,100,0,0,22,20,\"0x21600100=355\""
        )
        val s = TripCsv.replay(rows)
        val first = TripCsv.sample(
            TripCsv.split(
                "x,1000,60,-10,70,12,1,355,2,0,0,0,0,0,1,15,0,0,80,300,200,100,0,0,22,20,\"0x21600100=355\""
            ),
            TripCsv.header(v1)
        )!!
        assertEquals("rpm from column", 0.0, first.rpm!!, 1e-9)
        val manual = TripAccumulator()
        manual.feed(first)
        manual.feed(first.copy(tsMs = 2_000))
        assertTrue("manual=${manual.stats()}", manual.stats().regenKwh > 0.0)
        assertEquals("manual=${manual.stats()}", 0.0, manual.stats().generatorKwh, 1e-9)
        assertTrue("stats=$s", s.regenKwh > 0.0)
        assertTrue("gen=${s.generatorKwh} regen=${s.regenKwh} stats=$s", s.generatorKwh == 0.0)
        assertTrue(s.distanceKm > 0.01)
    }

    @Test
    fun `codec roundtrip`() {
        val s = TripStats(
            distanceKm = 12.3, battInKwh = 1.2, regenKwh = 0.7, generatorKwh = 0.5,
            engineStarts = 3, socStart = 80.0, socEnd = 70.0, fuelUsedPct = 1.5
        )
        val back = TripStatsCodec.decode(TripStatsCodec.encode(s))
        assertEquals(s.distanceKm, back!!.distanceKm, 1e-9)
        assertEquals(s.engineStarts, back.engineStarts)
        assertEquals(s.socStart!!, back.socStart!!, 1e-9)
        assertNull(TripStatsCodec.decode("v=1\ndist=1"))
        assertNull(TripStatsCodec.decode(null))
        assertFalse(TripStatsCodec.encode(s).contains("\r\r"))
    }

    // ---------------------------------------------- расход в движении = та же формула

    @Test
    fun `moving usage uses same formula as total for a pure moving trip`() {
        val acc = TripAccumulator()
        // Едем: разгон (отдаём), потом рекуперация (ДВС выкл) — всё в движении.
        for (i in 0..10) acc.feed(sample(1_000L + i * 1_000L, v = 60.0, raw = 30.0, rpm = 0.0))
        for (i in 11..20) acc.feed(sample(1_000L + i * 1_000L, v = 60.0, raw = -10.0, rpm = 0.0))
        val s = acc.stats()
        assertTrue("stats=$s", s.regenKwh > 0.0)
        assertEquals(s.regenKwh, s.regenMovingKwh, 1e-9)
        // Вся поездка в движении — значит обе формулы дают одно и то же.
        assertEquals(s.battUsedKwh, s.battUsedMovingKwh, 1e-9)
    }

    @Test
    fun `parked charging does not change moving usage`() {
        val acc = TripAccumulator()
        for (i in 0..10) acc.feed(sample(1_000L + i * 1_000L, v = 60.0, raw = 30.0, rpm = 0.0))
        // Остановка без тока: кадр-переход (средняя скорость 30) ничего не интегрирует.
        acc.feed(sample(12_000L, v = 0.0, raw = 0.0))
        val moving = acc.stats().battUsedMovingKwh
        // Стоянка, зарядка от сети: принятое на стоянке в «движение» не попадает.
        for (i in 12..30) acc.feed(sample(1_000L + i * 1_000L, v = 0.0, raw = -20.0, charge = 5.0))
        val s = acc.stats()
        assertTrue("stats=$s", s.gridKwh > 0.0)
        assertEquals(moving, s.battUsedMovingKwh, 1e-9)
        assertTrue(s.battUsedMovingKwh <= s.battOutMovingKwh)
    }

    @Test
    fun `codec keeps moving regen and estimates it for old files`() {
        val s = TripStats(
            battOutMovingKwh = 3.0, battInMovingKwh = 0.8, regenKwh = 0.6,
            regenMovingKwh = 0.5, otherInKwh = 0.2, otherInMovingKwh = 0.1
        )
        val back = TripStatsCodec.decode(TripStatsCodec.encode(s))!!
        assertEquals(0.5, back.regenMovingKwh, 1e-9)
        assertEquals(0.1, back.otherInMovingKwh, 1e-9)
        assertEquals(s.battUsedMovingKwh, back.battUsedMovingKwh, 1e-9)

        // Старый sidecar без regen_mov/other_mov: OTHER — только стоянка, рекуперация — движение.
        val old = "v=${TripStats.VERSION}\nout_mov=3.0\nin_mov=0.4\nregen=0.6\nother=0.2\n"
        val o = TripStatsCodec.decode(old)!!
        assertEquals(0.6, o.regenMovingKwh, 1e-9)
        assertEquals(0.0, o.otherInMovingKwh, 1e-9)
        assertEquals(2.4, o.battUsedMovingKwh, 1e-9)
    }

    // ------------------------------------------------------------------ TripFeed

    @Test
    fun `day totals count today only and do not double the live session`() {
        val from = 1_000_000L
        val yesterday = TripStats(startWall = 10, endWall = from - 1, distanceKm = 50.0, battOutKwh = 9.0)
        val morning = TripStats(
            startWall = from + 10, endWall = from + 100, distanceKm = 10.0,
            battOutKwh = 2.5, regenKwh = 0.5, durationMs = 600_000
        )
        // Sidecar текущей поездки в истории устарел; живая версия свежее.
        val liveOld = TripStats(startWall = from + 200, endWall = from + 300, distanceKm = 1.0, battOutKwh = 0.2)
        val live = liveOld.copy(endWall = from + 400, distanceKm = 3.0, battOutKwh = 0.6, durationMs = 300_000)
        val d = TripFeed.dayTotals(from, listOf(liveOld, morning, yesterday), live)
        assertEquals(2, d.trips)
        assertEquals(13.0, d.km, 1e-9)
        assertEquals(morning.battUsedKwh + live.battUsedKwh, d.battUsedKwh, 1e-9)
        assertEquals(2.6, d.battUsedKwh, 1e-9)
        assertEquals(900_000L, d.durationMs)

        assertEquals(DayTotals(), TripFeed.dayTotals(from, emptyList(), null))
        // Дубль в истории (тот же startWall) не считается дважды.
        assertEquals(1, TripFeed.dayTotals(from, listOf(morning, morning), null).trips)
    }

    @Test
    fun `empty history is cached for ttl instead of rescanned every second`() {
        assertTrue("первое чтение", TripFeed.historyDue(now = 5_000, loadedAt = 0))
        // Прочитали (пусто) в 5 000 — следующие 10 с каталог не сканируем.
        assertFalse(TripFeed.historyDue(now = 6_000, loadedAt = 5_000))
        assertFalse(TripFeed.historyDue(now = 14_999, loadedAt = 5_000))
        assertTrue(TripFeed.historyDue(now = 15_000, loadedAt = 5_000))
        // Часы ушли назад — перечитываем, а не ждём «отрицательный» TTL.
        assertTrue(TripFeed.historyDue(now = 1_000, loadedAt = 5_000))
    }

    @Test
    fun `rotate request is taken exactly once`() {
        val dir = java.nio.file.Files.createTempDirectory("trips").toFile()
        try {
            assertFalse(TripStore.rotatePending(dir))
            assertFalse(TripStore.takeRotateRequest(dir))
            assertTrue(TripStore.requestRotate(dir))
            assertTrue(TripStore.rotatePending(dir))
            assertTrue(TripStore.takeRotateRequest(dir))
            assertFalse("второй ротатор не получает запрос", TripStore.takeRotateRequest(dir))
            assertFalse(TripStore.rotatePending(dir))
            // Неотвеченный запрос UI убирает сам.
            assertTrue(TripStore.requestRotate(dir))
            TripStore.clearRotateRequest(dir)
            assertFalse(TripStore.rotatePending(dir))
            // Каталога нет — запрос не записан, UI скажет об этом.
            assertFalse(TripStore.requestRotate(java.io.File(dir, "нет/такого")))
        } finally {
            dir.deleteRecursively()
        }
    }
}
