package com.evolute.evodeck.core.trip

/**
 * Интегратор поездки: один и тот же для живой записи (5 Гц) и пересчёта CSV (1 Гц).
 *
 * Правила времени:
 *  - `ts <= lastTs` — кадр пропускаем (время может идти назад на этой прошивке);
 *  - `dt <= 2 с` — обычный шаг;
 *  - `2…30 с` — трапеция (среднее соседних кадров), время учитывается как [interpMs];
 *  - `> 30 с` — разрыв: интеграл не считаем, [gapMs] растёт, ДВС → UNKNOWN.
 */
class TripAccumulator(
    private val cfg: TripConfig = TripConfig()
) {
    data class TripConfig(
        val powerUnit: PowerUnit = PowerUnit.AMP,
        val maxDtMs: Long = 2_000L,
        val gapMaxMs: Long = 30_000L,
        val movingKmh: Double = 1.0,
        val sourceRateHz: Int = 5
    )

    private val engine = EngineDetector()
    private val fuel = FuelTracker()

    private var lastTs = 0L
    private var prev: TripSample? = null
    private var lastVolt: Double? = null

    private var startWall = 0L
    private var endWall = 0L
    private var durationMs = 0L
    private var movingMs = 0L
    private var gapMs = 0L
    private var interpMs = 0L
    private var noPowerMs = 0L

    private var distanceKm = 0.0
    private var distanceEvKm = 0.0
    private var distanceIceKm = 0.0
    private var distanceUnknownKm = 0.0

    private var battOut = 0.0
    private var battIn = 0.0
    private var battOutMoving = 0.0
    private var battInMoving = 0.0
    private var regen = 0.0
    private var generator = 0.0
    private var grid = 0.0
    private var otherIn = 0.0
    private var regenMoving = 0.0
    private var otherInMoving = 0.0
    private var regenAssumed = false

    private var engineMs = 0L
    private var engineMovingMs = 0L
    private var engineParkedMs = 0L
    private var engineKnownMs = 0L

    private var socStart: Double? = null
    private var socEnd: Double? = null
    private var fuelStart: Double? = null
    private var fuelEnd: Double? = null
    private var rangeFuelStart: Int? = null
    private var rangeFuelEnd: Int? = null

    fun feed(x: TripSample) {
        if (x.tsMs <= 0L) return
        BattPower.validVolt(x.hvVolt)?.let { lastVolt = it }
        if (lastTs == 0L) {
            lastTs = x.tsMs
            startWall = x.tsMs
            endWall = x.tsMs
            prev = x
            socStart = x.soc
            socEnd = x.soc
            fuelStart = x.fuelPct
            fuelEnd = x.fuelPct
            rangeFuelStart = x.rangeFuelKm
            rangeFuelEnd = x.rangeFuelKm
            engine.feed(x.tsMs, x.rpm)
            fuel.feed(x.tsMs, x.fuelPct)
            return
        }
        val dt = x.tsMs - lastTs
        if (dt <= 0L) {
            // Часы ГУ могут уйти назад (синхронизация после загрузки). Малый откат —
            // пропускаем кадр; большой — заново ставим точку отсчёта, иначе счёт
            // «замерзает» на минуты/часы.
            if (dt < -CLOCK_BACK_MS) {
                lastTs = x.tsMs
                prev = x
            }
            return
        }
        val before = prev
        val kw = BattPower.kw(x.battRaw, x.hvVolt, cfg.powerUnit, lastVolt)
        val prevKw = before?.let { BattPower.kw(it.battRaw, it.hvVolt, cfg.powerUnit, lastVolt) }
        val state = engine.feed(x.tsMs, x.rpm)
        fuel.feed(x.tsMs, x.fuelPct)
        lastTs = x.tsMs
        endWall = x.tsMs
        x.soc?.let { socEnd = it; if (socStart == null) socStart = it }
        x.fuelPct?.let { fuelEnd = it; if (fuelStart == null) fuelStart = it }
        x.rangeFuelKm?.let { rangeFuelEnd = it; if (rangeFuelStart == null) rangeFuelStart = it }

        if (dt > cfg.gapMaxMs) {
            gapMs += dt
            prev = x
            return
        }
        durationMs += dt
        if (dt > cfg.maxDtMs) interpMs += dt

        val v = avg(before?.speedKmh, x.speedKmh) ?: x.speedKmh ?: 0.0
        if (v >= cfg.movingKmh) movingMs += dt
        val hours = dt / 3_600_000.0
        val km = (v.coerceAtLeast(0.0)) * hours
        distanceKm += km
        when (state) {
            EngineState.ON -> distanceIceKm += km
            EngineState.OFF -> distanceEvKm += km
            EngineState.UNKNOWN -> distanceUnknownKm += km
        }

        val p = if (dt > cfg.maxDtMs && prevKw != null && kw != null) (prevKw + kw) / 2.0 else kw
        if (p == null || p.isNaN()) {
            noPowerMs += dt
        } else if (p > 0) {
            val e = p * hours
            battOut += e
            if (v >= cfg.movingKmh) battOutMoving += e
        } else if (p < 0) {
            val e = -p * hours
            battIn += e
            val moving = v >= cfg.movingKmh
            if (moving) battInMoving += e
            when (EnergySplit.source(v, state, x.chargeA)) {
                ChargeSource.REGEN -> {
                    regen += e
                    if (moving) regenMoving += e
                    if (state == EngineState.UNKNOWN) regenAssumed = true
                }
                ChargeSource.GENERATOR -> generator += e
                ChargeSource.GRID -> grid += e
                ChargeSource.OTHER -> {
                    otherIn += e
                    if (moving) otherInMoving += e
                }
            }
        }

        if (state != EngineState.UNKNOWN) engineKnownMs += dt
        if (state == EngineState.ON) {
            engineMs += dt
            if (v >= cfg.movingKmh) engineMovingMs += dt else engineParkedMs += dt
        }
        prev = x
    }

    /** Текущее состояние ДВС по детектору (для колонки CSV). */
    val engineState: EngineState get() = engine.state

    fun stats(): TripStats = TripStats(        startWall = startWall,
        endWall = endWall,
        durationMs = durationMs,
        movingMs = movingMs,
        gapMs = gapMs,
        interpMs = interpMs,
        noPowerMs = noPowerMs,
        distanceKm = distanceKm,
        distanceEvKm = distanceEvKm,
        distanceIceKm = distanceIceKm,
        distanceUnknownKm = distanceUnknownKm,
        battOutKwh = battOut,
        battInKwh = battIn,
        battOutMovingKwh = battOutMoving,
        battInMovingKwh = battInMoving,
        regenKwh = regen,
        generatorKwh = generator,
        gridKwh = grid,
        otherInKwh = otherIn,
        regenMovingKwh = regenMoving,
        otherInMovingKwh = otherInMoving,
        regenAssumed = regenAssumed,
        engineMs = engineMs,
        engineMovingMs = engineMovingMs,
        engineParkedMs = engineParkedMs,
        engineStarts = engine.starts,
        engineKnownMs = engineKnownMs,
        startedRunning = engine.startedRunning,
        socStart = socStart,
        socEnd = socEnd,
        fuelStartPct = fuelStart,
        fuelEndPct = fuelEnd,
        fuelUsedPct = fuel.usedPct,
        refuels = fuel.refuels,
        rangeFuelStartKm = rangeFuelStart,
        rangeFuelEndKm = rangeFuelEnd,
        powerUnit = cfg.powerUnit,
        sourceRateHz = cfg.sourceRateHz
    )

    private fun avg(a: Double?, b: Double?): Double? = when {
        a == null -> b
        b == null -> a
        else -> (a + b) / 2.0
    }

    companion object {
        /** Откат часов больше этого — новая точка отсчёта, а не пропуск кадра. */
        private const val CLOCK_BACK_MS = 5_000L

        /** Продолжить счёт с сохранённого итога (после сна/перезапуска). */
        fun restore(s: TripStats, cfg: TripConfig = TripConfig(s.powerUnit)): TripAccumulator =
            TripAccumulator(cfg).apply {
                startWall = s.startWall
                endWall = s.endWall
                durationMs = s.durationMs
                movingMs = s.movingMs
                gapMs = s.gapMs
                interpMs = s.interpMs
                noPowerMs = s.noPowerMs
                distanceKm = s.distanceKm
                distanceEvKm = s.distanceEvKm
                distanceIceKm = s.distanceIceKm
                distanceUnknownKm = s.distanceUnknownKm
                battOut = s.battOutKwh
                battIn = s.battInKwh
                battOutMoving = s.battOutMovingKwh
                battInMoving = s.battInMovingKwh
                regen = s.regenKwh
                generator = s.generatorKwh
                grid = s.gridKwh
                otherIn = s.otherInKwh
                regenMoving = s.regenMovingKwh
                otherInMoving = s.otherInMovingKwh
                regenAssumed = s.regenAssumed
                engineMs = s.engineMs
                engineMovingMs = s.engineMovingMs
                engineParkedMs = s.engineParkedMs
                engineKnownMs = s.engineKnownMs
                socStart = s.socStart
                socEnd = s.socEnd
                fuelStart = s.fuelStartPct
                fuelEnd = s.fuelEndPct
                fuel.restore(s.fuelUsedPct, s.refuels)
                rangeFuelStart = s.rangeFuelStartKm
                rangeFuelEnd = s.rangeFuelEndKm
                engine.restore(s.engineStarts, s.startedRunning)
                lastTs = s.endWall
            }
    }
}
