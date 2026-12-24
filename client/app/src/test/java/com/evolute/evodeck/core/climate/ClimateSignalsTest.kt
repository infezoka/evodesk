package com.evolute.evodeck.core.climate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Чтение климата из сырых значений EvoCar: уставка берётся из **статуса**
 * `0x216004b5`, а не из записываемого `0x21600285`; новые статусы (обогрев
 * заднего стекла, забор воздуха) разбираются и попадают в watch-список.
 */
class ClimateSignalsTest {

    @Test
    fun targetComesFromStatusPropertyNotTheWritableOne() {
        val s = ClimateSignals.fromRaw(
            mapOf(
                ClimateSignals.TARGET_FL to 23.0, // статус 0x216004b5
                "0x21600285" to 24.5 // команда уставки — её читать нельзя
            ),
            1_000L
        )
        assertEquals(23.0, s.targetTemp!!, 1e-9)
    }

    @Test
    fun rearDefrostAndRecircStatusesAreParsed() {
        val on = ClimateSignals.fromRaw(
            mapOf(ClimateSignals.REAR_DEFROST to 1.0, ClimateSignals.RECIRC to 1.0),
            1_000L
        )
        assertEquals(true, on.rearDefrost)
        assertEquals(true, on.recirc)

        val off = ClimateSignals.fromRaw(
            mapOf(ClimateSignals.REAR_DEFROST to 0.0, ClimateSignals.RECIRC to 0.0),
            1_000L
        )
        assertEquals(false, off.rearDefrost)
        assertEquals(false, off.recirc)

        // Сигнала нет — «нет данных», а не «выключено».
        assertNull(ClimateSignals.fromRaw(emptyMap(), 1_000L).rearDefrost)
        assertNull(ClimateSignals.fromRaw(emptyMap(), 1_000L).recirc)
        assertFalse(ClimateSignals.fromRaw(emptyMap(), 1_000L).hasData)
    }

    @Test
    fun watchListContainsEveryStatusWeRead() {
        val ids = ClimateSignals.ALL_IDS
        assertTrue(ClimateSignals.TARGET_FL in ids)
        assertTrue(ClimateSignals.POWER in ids)
        assertTrue(ClimateSignals.REAR_DEFROST in ids)
        assertTrue(ClimateSignals.RECIRC in ids)
        assertEquals(ids.size, ids.distinct().size)
    }

    /**
     * Машина тестера 23.12.2026: CarService не знает уставку и температуру салона («propId is not in
     * config list»), остальное отдаёт. Разрешение есть — кнопки живые, а −/+ нет, и причина названа.
     */
    @Test
    fun carWithoutSetpointKeepsButtonsButNotTemperature() {
        val now = 10_000L
        val raw = mapOf(
            ClimateSignals.POWER to 1.0, ClimateSignals.AUTO to 0.0, ClimateSignals.BLOWER_RAW to 0.0,
            ClimateSignals.AIRFLOW_RAW to 0.0, ClimateSignals.AC_IND to 0.0
        )
        val s = ClimateSignals.fromRaw(raw, now - 100)
        val all = ClimateOwnerConfirm.EXPECTED
        val temp = ClimateCardModel.temp(s.targetTemp, true, all, s, now)
        assertFalse(temp.canUp || temp.canDown)
        assertEquals(ClimateCardModel.NO_TARGET, temp.reason)
        assertTrue(ClimateCardModel.button(ClimateCardKey.FAN, true, all, s, now).enabled)
        assertTrue(ClimateCardModel.button(ClimateCardKey.AC, true, all, s, now).enabled)

        val report = ClimateSignals.report(raw)!!
        assertTrue(report, "питание=1" in report.substringBefore("; нет "))
        assertTrue(report, "уставка(0x216004b5)" in report.substringAfter("; нет "))
        assertTrue(report, "салон(0x216004b0)" in report.substringAfter("; нет "))
        assertNull("потока нет — не «всё пропало»", ClimateSignals.report(emptyMap()))
    }

    private val air = mapOf(
        ClimateSignals.OUTSIDE to 4.0, ClimateSignals.OUTSIDE_VALID to 0.0,
        ClimateSignals.PM25_IN to 6.0, ClimateSignals.PM25_IN_VALID to 0.0,
        ClimateSignals.PM25_OUT to 12.0, ClimateSignals.PM25_OUT_VALID to 0.0,
        ClimateSignals.AIR_QUALITY to 1.0, ClimateSignals.COMPRESSOR to 1.0
    )

    @Test
    fun airIsShownOnlyWithValidFlag() {
        val s = ClimateSignals.fromRaw(air, 1L)
        assertEquals(4.0, s.outsideTemp!!, 0.0)
        assertEquals(6, s.pm25In)
        assertEquals(12, s.pm25Out)
        assertEquals("На улице 4° · PM2.5 в салоне 6 · PM2.5 снаружи 12 · воздух снаружи: уровень 1 (шкала не проверена) · компрессор работает",
            ClimateCardModel.airLine(s))
        for ((id, valid) in listOf(ClimateSignals.OUTSIDE to ClimateSignals.OUTSIDE_VALID,
            ClimateSignals.PM25_IN to ClimateSignals.PM25_IN_VALID, ClimateSignals.PM25_OUT to ClimateSignals.PM25_OUT_VALID)) {
            fun shown(raw: Map<String, Double>) = ClimateSignals.fromRaw(raw, 1L).let {
                when (id) { ClimateSignals.OUTSIDE -> it.outsideTemp; ClimateSignals.PM25_IN -> it.pm25In; else -> it.pm25Out }
            }
            assertNull("$id: флаг 1", shown(air + (valid to 1.0)))
            assertNull("$id: флага нет", shown(air - valid))
            assertNull("$id: значения нет", shown(air - id))
            assertNull("$id: ERR", shown(air + (id to Double.NaN)))
        }
    }

    @Test
    fun airOutOfRangeIsNoData() {
        fun t(v: Double) = ClimateSignals.fromRaw(air + (ClimateSignals.OUTSIDE to v), 1L).outsideTemp
        for (v in listOf(-40.0, -273.0, 87.5, 1023.0)) assertNull("$v", t(v))
        assertEquals(-35.0, t(-35.0)!!, 0.0)
        assertEquals("на улице −4°", ClimateCardModel.outsideBadge(ClimateSignals.fromRaw(air + (ClimateSignals.OUTSIDE to -4.0), 1L)))
        assertEquals("на улице 0°", ClimateCardModel.outsideBadge(ClimateSignals.fromRaw(air + (ClimateSignals.OUTSIDE to -0.3), 1L)))
        assertNull(ClimateSignals.fromRaw(air + (ClimateSignals.PM25_IN to 1023.0), 1L).pm25In)
        assertNull(ClimateSignals.fromRaw(air + (ClimateSignals.PM25_IN to -1.0), 1L).pm25In)
        assertEquals("в салоне 0 бывает", 0, ClimateSignals.fromRaw(air + (ClimateSignals.PM25_IN to 0.0), 1L).pm25In)
        assertNull("0 снаружи — датчика нет", ClimateSignals.fromRaw(air + (ClimateSignals.PM25_OUT to 0.0), 1L).pm25Out)
        assertNull(ClimateSignals.fromRaw(air + (ClimateSignals.AIR_QUALITY to 255.0), 1L).airQuality)
        assertNull(ClimateSignals.fromRaw(air + (ClimateSignals.COMPRESSOR to 3.0), 1L).compressor)
        assertNull(ClimateCardModel.airLine(ClimateSignals.fromRaw(emptyMap(), 1L)))
    }

    /** На 4WD уставка в левой зоне: чужое число не показываем и в неё не пишем. */
    @Test
    fun setpointOutsideRangeIsNoDataAndIsNotWritten() {
        val now = 10_000L
        val all = ClimateOwnerConfirm.EXPECTED
        fun state(right: Double?, left: Double?) = listOfNotNull(
            right?.let { ClimateSignals.TARGET_FL to it }, left?.let { ClimateSignals.LEFT_ZONE to it }, ClimateSignals.POWER to 1.0
        ).toMap()
        for (bad in listOf(0.5, 16.5, 32.5, 0.0, null)) {
            val raw = state(bad, 0.5)
            val s = ClimateSignals.fromRaw(raw, now)
            assertNull("$bad", s.targetTemp)
            assertEquals(ClimateSignals.NO_SETPOINT, ClimateSignals.setpointRefusal(raw))
            assertEquals(ClimateSignals.NO_SETPOINT, ClimatePolicy.availability(ClimateControl.TEMP, true, all, s, now).reason)
            assertTrue("остальное работает", ClimatePolicy.availability(ClimateControl.FAN, true, all, s, now).enabled)
        }
        val awd = state(0.5, 22.0)
        assertEquals(ClimateSignals.OTHER_ZONE, ClimateSignals.setpointRefusal(awd))
        assertTrue(ClimateSignals.fromRaw(awd, now).otherZone)
        assertEquals(ClimateSignals.OTHER_ZONE,
            ClimatePolicy.availability(ClimateControl.TEMP, true, all, ClimateSignals.fromRaw(awd, now), now).reason)
        // Машина тестера 24.12.2026: правая 23, левая 0,5 — обычная одна зона. LO и HI — тоже уставки.
        for (ok in listOf(17.0, 23.0, 32.0)) assertNull(ClimateSignals.setpointRefusal(state(ok, 0.5)))
        assertEquals("потока нет — писать не по чему", ClimateSignals.NO_SETPOINT, ClimateSignals.setpointRefusal(emptyMap()))
        val transport = listOf("src/main/java", "app/src/main/java").map { java.io.File(it, "com/evolute/evodeck/core/climate/CarPropClimateTransport.kt") }
            .first { it.exists() }.readText().substringAfter("private fun temp(value: String)")
        assertTrue("сценарии идут прямо в транспорт", transport.indexOf("ClimateSignals.setpointRefusal(") in 0 until transport.indexOf("d.send(line)"))
    }

    /** PepsPowerModeFun для F515: 1→1, 2→3, 3→2, 4→4, прочее → 0; штатно «запущена» — 2 и 4 после перевода. */
    @Test
    fun powerHintOnlyWhenModeIsKnown() {
        fun s(v: Double?) = ClimateSignals.fromRaw(if (v == null) emptyMap() else mapOf(ClimateSignals.POWER_MODE to v), 1L)
        for (v in listOf(3.0, 4.0)) { assertEquals(true, s(v).ready); assertNull(ClimateCardModel.powerHint(s(v))) }
        for (v in listOf(0.0, 1.0, 2.0)) assertTrue(ClimateCardModel.powerHint(s(v))!!.contains("не запущена"))
        for (v in listOf(null, 7.0)) { assertNull(s(v).ready); assertNull(ClimateCardModel.powerHint(s(v))) }
        assertTrue("подсказка кнопок не запирает", ClimatePolicy.availability(ClimateControl.POWER, true,
            ClimateOwnerConfirm.EXPECTED, s(1.0), 1L).enabled)
        assertEquals(true, ClimateSignals.highVoltage(mapOf(ClimateSignals.HV_STATE to 1.0)))
        assertEquals(false, ClimateSignals.highVoltage(mapOf(ClimateSignals.HV_STATE to 0.0)))
        assertNull(ClimateSignals.highVoltage(emptyMap()))
    }

    @Test
    fun reportRepeatsOnlyWhenSignalSetOrPowerChanges() {
        val a = mapOf(ClimateSignals.POWER to 1.0, ClimateSignals.TARGET_FL to 22.0)
        val key = ClimateSignals.reportKey(a)
        assertEquals(key, ClimateSignals.reportKey(a + (ClimateSignals.TARGET_FL to 23.5)))
        assertFalse(key == ClimateSignals.reportKey(a + (ClimateSignals.POWER to 0.0)))
        assertFalse(key == ClimateSignals.reportKey(a - ClimateSignals.TARGET_FL))
        // Итог каждой команды должен попасть в журнал.
        for (id in listOf(ClimateSignals.AUTO, ClimateSignals.AC_IND, ClimateSignals.AIRFLOW_RAW, ClimateSignals.DEFROST,
            ClimateSignals.REAR_DEFROST, ClimateSignals.RECIRC)) assertFalse(id, key == ClimateSignals.reportKey(a + (id to 77.0)))
        val manual = a + (ClimateSignals.AUTO to 0.0) + (ClimateSignals.BLOWER_RAW to 2.0)
        assertFalse(ClimateSignals.reportKey(manual) == ClimateSignals.reportKey(manual + (ClimateSignals.BLOWER_RAW to 3.0)))
        val auto = manual + (ClimateSignals.AUTO to 1.0)
        assertEquals("в AUTO вентилятор ходит сам", ClimateSignals.reportKey(auto), ClimateSignals.reportKey(auto + (ClimateSignals.BLOWER_RAW to 3.0)))
    }
}
