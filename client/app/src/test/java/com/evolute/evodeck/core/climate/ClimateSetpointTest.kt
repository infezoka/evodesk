package com.evolute.evodeck.core.climate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Два независимых слоя: поправка показа и компенсация уставки. Замеры те же, но цепочкой слои не связаны,
 * и E одного режима климата в другом не применяется.
 */
class ClimateSetpointTest {

    private val min = 60_000L
    private val now = System.currentTimeMillis()
    private val off = ClimateCondition(power = false, fan = 1, ac = false)
    private fun run(fan: Int = 5, ac: Boolean = true) = ClimateCondition(power = true, fan = fan, ac = ac)

    private fun ClimateCalibration.at(c: ClimateCondition) = copy(live = live.copy(condition = c))
    private fun ClimateCalibration.add(raw: Double, real: Double, agoMin: Long, c: ClimateCondition) =
        withPoint(raw, real, now - agoMin * min, c)!!

    /** Три ровных замера при работающем климате: E = +6,5. */
    private val steady = ClimateCalibration(loopEnabled = true)
        .add(24.0, 17.5, 55, run(4)).add(24.0, 17.5, 30, run(5)).add(24.0, 18.0, 10, run(5))

    /** Замеры владельца 22–23.12.2026 (вентилятор = сырое + 1); последний, 00:58, — только что. */
    private val owner = ClimateCalibration(loopEnabled = true)
        .add(15.0, 12.5, 75, off).add(23.0, 18.3, 50, run(5)).add(23.0, 18.0, 50, run(5))
        .add(24.0, 17.5, 41, run(4)).add(28.0, 19.5, 0, run(4))

    private fun tuned(c: ClimateCalibration, bias: Double = 0.0) = ClimateSetpoint.tuning(ClimateTuning(bias), c, now)
    private fun state(target: Double?) =
        ClimateState(targetTemp = target, fan = 5, ac = true, auto = false, power = true, receivedAt = now)
    private fun grid() = generateSequence(17.0) { it + 0.5 }.takeWhile { it <= 32.0 }

    // ---- Слой уставки

    @Test
    fun compensationOffNeverTouchesWire() {
        listOf(steady, owner, ClimateCalibration(offsetC = -9.0), steady.withOffset(4.0)).forEach { c ->
            val t = tuned(c.copy(loopEnabled = false).at(run()), bias = 1.5)
            grid().forEach {
                assertEquals(ClimateMath.snap((it + 1.5).coerceIn(17.0, 32.0)), t.wire(it)!!, 1e-9)
                assertEquals(ClimateTuning(1.5).display(it), t.display(it), 1e-9)
            }
            assertEquals(LoopCompensation.Reason.OFF, t.loopReason)
        }
    }

    @Test
    fun displayCorrectionDoesNotTouchWireOrReadback() {
        val before = tuned(steady.at(run()))
        listOf(-10.0, -3.0, 0.0, 5.0).forEach { manual ->
            val changed = steady.at(run()).withOffset(manual)
            assertEquals(24.0 + manual, changed.apply(24.0)!!, 1e-9)
            val after = tuned(changed)
            grid().forEach {
                assertEquals(before.wire(it)!!, after.wire(it)!!, 1e-9)
                assertEquals(before.display(it), after.display(it), 1e-9)
            }
        }
    }

    @Test
    fun compensationDoesNotTouchDisplay() {
        listOf(run(), run(9), off, ClimateCondition()).forEach {
            assertEquals(steady.at(it).copy(loopEnabled = false).apply(24.0), steady.at(it).apply(24.0))
        }
    }

    @Test
    fun errorAndBiasEnterWireExactlyOnce() {
        val c = steady.at(run())
        assertEquals(LoopCompensation.Reason.APPLIED, c.loop(nowMs = now).reason)
        assertEquals(29.0, tuned(c).wire(22.5)!!, 1e-9)
        assertEquals(30.0, tuned(c, bias = 1.0).wire(22.5)!!, 1e-9)
        // Слои независимы: показ — по свежему замеру (+6,0), уставка — по медиане серии (+6,5).
        assertEquals(18.0, c.apply(24.0)!!, 1e-9)
        // Повторная подстановка и сохранение настройки прибавку не удваивают.
        assertEquals(6.5, ClimateSetpoint.tuning(tuned(c), c, now).loopC, 1e-9)
        ClimateTuningRuntime.set(tuned(c, 1.0).stepBias(+1))
        assertEquals(1.5, ClimateTuningRuntime.tuning.value.shiftC, 1e-9)
        ClimateTuningRuntime.set(ClimateTuning())
    }

    @Test
    fun wireStaysOnGridAndInRange() {
        listOf(steady, ClimateCalibration(loopEnabled = true)
            .add(15.0, 20.2, 55, run()).add(15.0, 20.0, 25, run()).add(15.0, 20.0, 10, run())).forEach { c ->
            listOf(-10.0, 0.0, 0.5, 10.0).forEach { bias ->
                grid().forEach { t ->
                    val w = tuned(c.at(run()), bias).wire(t)!!
                    assertTrue(ClimateMath.inRange(w) && ClimateMath.onGrid(w))
                }
            }
        }
        assertNotNull(ClimateSetpoint.limitWarning(26.0, tuned(steady.at(run()))))
        assertNull(ClimateSetpoint.limitWarning(25.5, tuned(steady.at(run()))))
        assertNull(tuned(steady.at(run())).wire(Double.NaN))
    }

    @Test
    fun errorOfOneModeIsNotUsedInAnother() {
        assertEquals(LoopCompensation.Reason.CLIMATE_OFF, steady.at(off).loop(nowMs = now).reason)
        assertEquals(LoopCompensation.Reason.NO_DATA, steady.at(ClimateCondition()).loop(nowMs = now).reason)
        val cold = ClimateCalibration(loopEnabled = true)
            .add(15.0, 12.5, 60, off).add(15.0, 12.5, 40, off).add(15.0, 12.5, 20, off)
        assertEquals(LoopCompensation.Reason.NO_POINTS, cold.at(run()).loop(nowMs = now).reason)
        assertEquals(LoopCompensation.Reason.CLIMATE_OFF, cold.at(off).loop(nowMs = now).reason)
        listOf(cold.at(run()), cold.at(off), steady.at(off)).forEach { assertEquals(22.0, tuned(it).wire(22.0)!!, 1e-9) }
    }

    @Test
    fun otherFanOrAcBlocksCompensation() {
        listOf(run(3), run(6), run(5, ac = false), ClimateCondition(true, null, true), ClimateCondition(true, 5, null)).forEach {
            assertEquals(it.label, LoopCompensation.Reason.OTHER_CONDITIONS, steady.at(it).loop(nowMs = now).reason)
        }
        listOf(run(4), run(5)).forEach { assertTrue(steady.at(it).loop(nowMs = now).applied) }
    }

    @Test
    fun ownerMeasurementsAreNotGoodEnough() {
        listOf(run(4), run(5)).forEach {
            assertEquals(LoopCompensation.Reason.SPREAD, owner.at(it).loop(nowMs = now).reason)
            assertEquals(22.5, tuned(owner.at(it)).wire(22.5)!!, 1e-9)
        }
        assertEquals(LoopCompensation.Reason.CLIMATE_OFF, owner.at(off).loop(nowMs = now).reason)
    }

    /** Прежнее правило «разброс ≤ 3 °C по всем замерам» смесь +2,5 / +4,7 / +5,0 пропускало. */
    @Test
    fun mixOfModesIsBlockedEvenWithSmallSpread() {
        val mix = ClimateCalibration(loopEnabled = true)
            .add(15.0, 12.5, 30, off).add(23.0, 18.3, 15, run()).add(23.0, 18.0, 0, run())
        val e = mix.points.map { it.errorC }
        assertTrue(e.max() - e.min() <= 3.0)
        assertEquals(LoopCompensation.Reason.FEW_POINTS, mix.at(run()).loop(nowMs = now).reason)
    }

    @Test
    fun spreadThreshold() {
        fun with(last: Double) = ClimateCalibration(loopEnabled = true)
            .add(24.0, 18.0, 50, run()).add(24.0, 18.0, 20, run()).add(24.0, last, 5, run()).at(run()).loop(nowMs = now)
        assertTrue(with(16.5).applied)
        assertEquals(LoopCompensation.Reason.SPREAD, with(16.4).reason)
    }

    @Test
    fun pointsMustBeSpacedAndFresh() {
        fun three(vararg ago: Long) = ago.fold(ClimateCalibration(loopEnabled = true)) { c, a -> c.add(24.0, 18.0, a, run()) }
            .at(run()).loop(nowMs = now).reason
        assertEquals(LoopCompensation.Reason.SHORT_SPAN, three(2, 1, 0))
        assertEquals(LoopCompensation.Reason.SHORT_SPAN, three(39, 20, 0))
        assertEquals(LoopCompensation.Reason.APPLIED, three(40, 20, 0))
        assertEquals(LoopCompensation.Reason.APPLIED, three(54, 34, 14))
        assertEquals("замер прогретой машины на холодный старт не переносится", LoopCompensation.Reason.STALE, three(70, 50, 16))
        val day = 24 * 60L
        assertEquals(LoopCompensation.Reason.FEW_POINTS, three(32 * day, 10, 0))
        assertFalse("часы сбились", three(-5 * day, -4 * day, -3 * day) == LoopCompensation.Reason.APPLIED)
    }

    /** +6,5 → +8,5 за 41 минуту в одном режиме: прежнее окно 10 минут такой дрейф не замечало. */
    @Test
    fun slowDriftInOneModeIsCaught() {
        fun series(vararg p: Pair<Long, Double>) = p.fold(ClimateCalibration(loopEnabled = true)) { c, (ago, e) ->
            c.add(28.0, 28.0 - e, ago, run(4))
        }.at(run(4)).loop(nowMs = now).reason
        assertEquals(LoopCompensation.Reason.SHORT_SPAN, series(10L to 8.0, 5L to 8.25, 0L to 8.5))
        assertEquals(LoopCompensation.Reason.SPREAD, series(41L to 6.5, 20L to 7.5, 0L to 8.5))
    }

    @Test
    fun zeroErrorKeepsOldBehaviour() {
        val zero = listOf(50L, 20L, 5L).fold(ClimateCalibration(loopEnabled = true)) { c, a -> c.add(22.0, 21.5, a, run()) }
        assertEquals(LoopCompensation.Reason.ZERO, zero.at(run()).loop(nowMs = now).reason)
        listOf(zero.at(run()), ClimateCalibration(), ClimateCalibration(loopEnabled = true).at(run())).forEach { c ->
            grid().forEach { assertEquals(it, tuned(c).wire(it)!!, 1e-9) }
            assertNull(ClimateSetpoint.limitWarning(32.0, tuned(c)))
        }
    }

    // ---- Слой показа

    @Test
    fun displayUsesErrorOfCurrentMode() {
        val both = ClimateCalibration().add(15.0, 12.5, 12, off).add(23.0, 18.0, 3, run())
        assertEquals(12.5, both.at(off).apply(15.0)!!, 1e-9)
        assertEquals(18.0, both.at(run()).apply(23.0)!!, 1e-9)
        val onlyOff = ClimateCalibration().add(15.0, 12.5, 5, off)
        val d = onlyOff.at(run()).display()
        assertEquals(DisplayCorrection.Source.OTHER_MODE, d.source)
        assertFalse(d.applied)
        assertEquals(24.0, onlyOff.at(run()).apply(24.0)!!, 1e-9)
        assertEquals(0.0, onlyOff.at(run()).displayOffsetC, 0.0)
    }

    @Test
    fun staleMeasurementDoesNotCorrectDisplay() {
        val at0017 = ClimateCalibration().add(24.0, 17.5, 41, run(4)).at(run(4))
        val d = at0017.display(nowMs = now)
        assertEquals(DisplayCorrection.Source.STALE, d.source)
        assertEquals(6.5, d.errorC, 1e-9)
        // С поправкой от 00:17 экран показал бы 21,5 при настоящих 19,5.
        assertEquals(28.0, at0017.apply(28.0)!!, 1e-9)
        assertEquals(19.5, owner.at(run(4)).apply(28.0)!!, 1e-9)
        // Граница срока; время из будущего свежим не считается.
        fun source(ago: Long) = ClimateCalibration().add(24.0, 18.0, ago, run()).at(run()).display(nowMs = now).source
        assertEquals(DisplayCorrection.Source.MEASURED, source(15))
        assertEquals(DisplayCorrection.Source.STALE, source(16))
        assertEquals(DisplayCorrection.Source.STALE, source(-60))
    }

    @Test
    fun freshMeasurementsCorrectDisplay() {
        val even = ClimateCalibration().add(28.0, 19.5, 12, run()).add(28.0, 20.0, 6, run()).add(28.0, 20.0, 1, run()).at(run())
        val d = even.display(nowMs = now)
        assertEquals(8.0, d.errorC, 1e-9)
        assertFalse(d.approximate)
        // Ошибка плывёт — берётся последний замер и цифра помечена.
        val drift = ClimateCalibration().add(23.0, 18.3, 10, run()).add(23.0, 18.0, 9, run()).add(24.0, 17.5, 0, run()).at(run())
        assertEquals(6.5, drift.display(nowMs = now).errorC, 1e-9)
        assertTrue(drift.display(nowMs = now).approximate)
        // Сменился вентилятор — поправка остаётся, но приблизительная.
        assertTrue(even.at(run(8)).display(nowMs = now).approximate)
        assertEquals(20.0, even.at(run(8)).apply(28.0)!!, 1e-9)
        assertFalse("тумблер компенсации тут ни при чём", even.loop(nowMs = now).applied)
    }

    @Test
    fun manualCorrectionDoesNotExpire() {
        val m = ClimateCalibration().add(24.0, 18.0, 600, run()).withOffset(-4.0).at(run())
        assertEquals(DisplayCorrection.Source.MANUAL, m.display(nowMs = now).source)
        assertEquals(20.0, m.apply(24.0)!!, 1e-9)
    }

    @Test
    fun runtimeNoticesExpiryWithoutNewData() {
        ClimateCalibrationRuntime.set(ClimateCalibration().add(28.0, 19.5, 0, run()))
        ClimateCalibrationRuntime.onCondition(run())
        val r = ClimateCalibrationRuntime.calibration.value.live.revision
        ClimateCalibrationRuntime.refresh(now + 5 * min)
        assertEquals(r, ClimateCalibrationRuntime.calibration.value.live.revision)
        ClimateCalibrationRuntime.refresh(now + 16 * min)
        assertEquals(r + 1, ClimateCalibrationRuntime.calibration.value.live.revision)
        ClimateCalibrationRuntime.set(ClimateCalibration())
        ClimateCalibrationRuntime.onCondition(ClimateCondition())
    }

    @Test
    fun pointsOfOneModeDoNotEvictOther() {
        var c = ClimateCalibration().add(15.0, 12.5, 14, off)
        repeat(9) { c = c.add(24.0, 18.0, 10L - it, run()) }
        assertEquals(1 + ClimateCalibration.MAX_POINTS, c.points.size)
        assertEquals(2.5, c.at(off).errorC, 1e-9)
    }

    // ---- Файл

    @Test
    fun oldFilesAreDisplayOnly() {
        val v0 = ClimateCalibration.decode("offset=-2.0\n")
        assertEquals(23.0, v0.at(run()).apply(25.0)!!, 1e-9)
        assertEquals("offset=-2.0", ClimateCalibration.encode(v0))
        // 1.105: замеры без условий и включённый тумблер — показ прежний, уставка не меняется.
        val v1 = ClimateCalibration.decode("offset=-9.0;loop=1;points=27.0:18.0:$now,27.0:18.0:$now,27.0:18.0:$now").at(run())
        assertEquals(18.0, v1.apply(27.0)!!, 1e-9)
        assertEquals(DisplayCorrection.Source.MANUAL, v1.display().source)
        assertEquals(LoopCompensation.Reason.NO_POINTS, v1.loop(nowMs = now).reason)
        assertEquals(22.0, tuned(v1).wire(22.0)!!, 1e-9)
        assertEquals(1, v1.add(24.0, 18.0, 0, run()).points.size)
    }

    @Test
    fun newFileRoundTripsWithoutLiveState() {
        listOf(owner, steady, steady.withOffset(-3.0), ClimateCalibration()).forEach {
            assertEquals(it, ClimateCalibration.decode(ClimateCalibration.encode(it.at(run())))
            )
        }
    }

    @Test
    fun badDataGivesNoCorrection() {
        val c = ClimateCalibration()
        assertNull(c.withPoint(null, 18.0, 1L))
        assertNull(c.withPoint(Double.NaN, 18.0, 1L))
        assertNull(c.withPoint(27.0, Double.POSITIVE_INFINITY, 1L))
        assertNull(c.withPoint(27.0, 16.5, 1L))
        assertNull(ClimateCalibration.cabinError(200.0, 195.0))
        assertEquals(9.0, ClimateCalibration.cabinError(27.0, 18.0)!!, 1e-9)
        listOf("offset=NaN;loop=1", "offset=Infinity;loop=1", "loop=1;points=a:b,1:,::", "мусор").forEach {
            val d = ClimateCalibration.decode(it).at(run())
            assertEquals(it, 22.0, tuned(d).wire(22.0)!!, 1e-9)
            assertEquals(it, 25.0, d.apply(25.0)!!, 1e-9)
        }
        assertNull(c.apply(Double.NaN))
    }

    // ---- Readback и смена режима

    @Test
    fun readbackReturnsToChosenTarget() {
        val t = tuned(steady.at(run()))
        val sync = ClimateTargetSync()
        sync.onReadback(22.5, 0L)
        sync.step(sync.shown!!, 1_000L)
        assertEquals(29.0, t.wire(sync.takeDue(1_500L))!!, 1e-9)
        sync.onSendResult(true, 1_600L)
        sync.onReadback(t.display(29.0, sync.shown), 1_700L)
        assertFalse(sync.pending)
        assertEquals(22.5, sync.shown!!, 1e-9)
    }

    @Test
    fun modeChangeKeepsChosenTargetOnCard() {
        val sent = steady.copy(live = ClimateLive(run(5), sentWireC = 29.0, sentLoopC = 6.5))
        listOf(run(5), run(8), off).forEach { assertEquals(it.label, 22.5, tuned(sent.at(it)).display(29.0), 1e-9) }
        // Следующая отправка при чужом вентиляторе — уже без компенсации.
        assertEquals(23.0, tuned(sent.at(run(8))).wire(23.0)!!, 1e-9)
        // Тумблер выключили, а в машине осталось 29 — карточка этого не скрывает.
        assertEquals(29.0, tuned(sent.copy(loopEnabled = false)).display(29.0), 1e-9)
    }

    @Test
    fun runtimeTracksConditionAndSentWire() {
        ClimateCalibrationRuntime.set(steady)
        ClimateCalibrationRuntime.onCondition(run(5))
        val now5 = ClimateCalibrationRuntime.calibration.value
        assertEquals(6.5, now5.loopCompensationC, 1e-9)
        ClimateCalibrationRuntime.onSent(29.0, 6.5)
        ClimateCalibrationRuntime.onCondition(run(8))
        val now8 = ClimateCalibrationRuntime.calibration.value
        assertEquals(0.0, now8.loopCompensationC, 0.0)
        assertEquals(29.0, now8.live.sentWireC!!, 0.0)
        assertEquals("правка показа не сбрасывает режим", run(8), now8.live.condition)
        ClimateCalibrationRuntime.set(ClimateCalibration())
        ClimateCalibrationRuntime.onCondition(ClimateCondition())
    }

    // ---- Пути отправки

    @Test
    fun presetsUseSameShift() {
        val t = tuned(steady.at(run()))
        fun temp(l: List<ClimateCommand>) = l.firstOrNull { it.control == ClimateControl.TEMP }?.value
        val my = UserClimatePreset(id = "p1", name = "Мой", temp = 22.0, fan = 6)
        fun mine(target: Double) = state(target).let { ClimateSetpoint.shifted(UserClimatePresets.commands(my, it), it, t) }
        assertEquals(ClimateMath.adapterTemp(28.5), temp(ClimatePreset.commands(ClimatePreset.COMFORT, state(22.0), t)))
        assertNull(temp(ClimatePreset.commands(ClimatePreset.COMFORT, state(28.5), t)))
        assertEquals(ClimateMath.adapterTemp(28.5), temp(mine(22.0)))
        assertNull(temp(mine(28.5)))
        assertEquals("6", mine(22.0).first { it.control == ClimateControl.FAN }.value)
    }

    // ---- Подписи и журнал

    @Test
    fun linesNameEachLayerSeparately() {
        val c = steady.at(run())
        assertEquals(
            "Салон: датчик 24.0 → 18.0 °C (поправка −6.0, замер 10 мин назад; климат включён, вентилятор 5, A/C вкл, замеров 1)",
            ClimateCardModel.displayLine(24.0, c)
        )
        assertEquals("в салоне 18°", ClimateCardModel.cabinBadge(18.0, c))
        assertEquals("в салоне ≈18°", ClimateCardModel.cabinBadge(18.0, steady.at(run(9))))
        val stale = ClimateCalibration().add(24.0, 17.5, 41, run()).at(run())
        assertEquals(
            "Салон: датчик 28.0 °C, без поправки: замер устарел (41 мин назад, ошибка была +6.5). Измерьте снова",
            ClimateCardModel.displayLine(28.0, stale)
        )
        assertEquals("датчик 28°", ClimateCardModel.cabinBadge(28.0, stale))
        assertEquals("в салоне 28°", ClimateCardModel.cabinBadge(28.0, ClimateCalibration()))
        assertNull(ClimateCardModel.cabinBadge(null, stale))
        assertTrue(
            ClimateCardModel.loopLine(22.5, 22.5, tuned(owner.at(run(4))), owner.at(run(4)))
                .startsWith("Уставка 22.5 → в машину 22.5 (компенсация не применяется: ошибка датчика плывёт")
        )
        assertEquals(
            "Уставка 22.5 → в машину 29.0 (компенсация +6.5, вкл; климат включён, вентилятор 4–5, A/C вкл, замеров 3).",
            ClimateCardModel.loopLine(22.5, 29.0, tuned(c), c)
        )
        val no = c.copy(loopEnabled = false)
        assertEquals("Уставка 22.5 → в машину 22.5 (компенсация выкл).", ClimateCardModel.loopLine(22.5, 22.5, tuned(no), no))
        assertTrue(ClimateCardModel.loopLine(22.5, 29.0, tuned(no), no).endsWith("Сейчас в машине 29.0."))
        assertTrue(ClimateCardModel.displayLine(24.0, ClimateCalibration().add(15.0, 12.5, 5, off).at(run())).contains("без поправки"))
        assertNull(ClimateCardModel.loopBadge(no))
        assertEquals("уставка +6.5", ClimateCardModel.loopBadge(c))
        assertEquals("уставка без компенсации", ClimateCardModel.loopBadge(steady.at(run(9))))
    }

    @Test
    fun journalLineNamesReason() {
        assertEquals(
            "уставка 22 → 23.5 (смещение +1.5 °C); wire=23.5 loop=+0.0 (выкл)",
            ClimateSetpoint.describe(22.0, ClimateTuning(1.5))
        )
        assertEquals(
            "уставка 22.5 → 29 (смещение +0.0 °C); wire=29.0 loop=+6.5 (вкл)",
            ClimateSetpoint.describe(22.5, tuned(steady.at(run())))
        )
        assertTrue(ClimateSetpoint.describe(22.5, tuned(owner.at(run()))).endsWith("(${LoopCompensation.Reason.SPREAD.text})"))
    }

    @Test
    fun autoHintOnlyWhenAutoIsOn() {
        assertNotNull(ClimateCardModel.autoHint(state(22.0).copy(auto = true)))
        assertNull(ClimateCardModel.autoHint(state(22.0)))
        assertNull(ClimateCardModel.autoHint(state(22.0).copy(auto = null)))
    }
}
