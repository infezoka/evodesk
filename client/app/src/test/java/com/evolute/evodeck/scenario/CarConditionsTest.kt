package com.evolute.evodeck.scenario

import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.compat.CarIds
import com.evolute.evodeck.core.compat.Names260717
import com.evolute.evodeck.core.compat.ReferenceNames
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Состояния машины для условий: только чтение, неизвестный код — «нет данных». */
class CarConditionsTest {

    private val names = mapOf(
        "carReady" to "VCU_DRIVEREADY", "driveModeState" to "VCU_DRIVEMODE", "tractionMode" to "VCU_VEHICLEMODE",
        "regenLevel" to "VCU_REGENMODESTATUS", "hazard" to "BCM_HAZARDLIGHTSTS", "turnLeft" to "BCM_TURNINDICATORLEFT",
        "turnRight" to "BCM_TURNINDICATORRIGHT", "chargeCable" to "BMS_ONCCONST", "acCharging" to "BMS_AC_CHG_DISP",
        "discharging" to "BMS_DISCHG_DISP", "epbApplied" to "EPB_STATES", "dark" to "BCM_RLS_LIGHT_REUQEST",
        "alarmState" to "BCM_VEHICLEANTTSTATUS_0X350", "lowSoc" to "VCU_LOWSOCWARNING",
        "dowLeft" to "SRR_DOW_WARNINGREQLEFT", "dowRight" to "SRR_DOW_WARNINGREQRIGHT"
    )

    @After
    fun reset() = CarIds.resetForTest()

    private fun values(vararg raw: Pair<String, Double>) = ScenarioRuntime.signalValues(VehicleGateway.State(raw = raw.toMap()))
    private fun value(key: String, code: Int) = SignalCatalog.byKey(key)!!.id.let { values(it to code.toDouble()) }.getValue(key)

    @Test
    fun everyConditionIsReadOnlyNamedAndWatched() {
        assertEquals(CarConditions.IDS, names.keys.map { SignalCatalog.byKey(it)!!.id }.toSet())
        for ((key, name) in names) {
            val s = SignalCatalog.byKey(key)!!
            assertEquals(key, name, ReferenceNames.READ_ONLY[s.id])
            assertNotNull(key, Names260717.READ_ONLY[name])
            assertFalse(key, s.writable || SignalCatalog.isWritable(key))
            assertEquals(key, Risk.MEDIUM, s.risk)
            assertTrue(key, s.id in VehicleGateway.watchIds(emptyList()))
            assertFalse(key, ScenarioLabels.title(s) == "Неизвестный сигнал")
        }
        assertTrue("команд к состояниям нет", ScenarioFeatures.ALL.none { it.id in names.keys })
        val titles = SignalCatalog.ALL.map { ScenarioLabels.title(it) }
        assertEquals("подписи различимы", titles.size, titles.toSet().size)
        assertTrue("«идёт сцена» — в отдельной службе", titles.none { it.contains("сцен", ignoreCase = true) })
    }

    @Test
    fun codesBecomeYesAndNo() {
        fun check(key: String, yes: List<Int>, no: List<Int>, unknown: List<Int>) {
            yes.forEach { assertEquals("$key $it", 1.0, value(key, it), 0.0) }
            no.forEach { assertEquals("$key $it", 0.0, value(key, it), 0.0) }
            unknown.forEach { assertTrue("$key $it", value(key, it).isNaN()) }
        }
        check("carReady", listOf(2), listOf(0), listOf(1, 3))
        check("chargeCable", listOf(1, 2, 3, 4), listOf(0), listOf(5, 255))
        check("acCharging", listOf(2), listOf(0, 1, 3, 4), listOf(9))
        check("discharging", listOf(2), listOf(0, 1, 3, 4), listOf(9))
        check("epbApplied", listOf(1), listOf(2, 3, 4), listOf(0, 255))
        for (k in listOf("hazard", "turnLeft", "turnRight", "dark", "lowSoc")) check(k, listOf(1), listOf(0), listOf(2, 255))
        for (c in 0..4) assertEquals(c.toDouble(), value("driveModeState", c), 0.0)
        assertTrue(value("driveModeState", 5).isNaN() && value("tractionMode", 3).isNaN() && value("regenLevel", 3).isNaN())
        assertEquals("код без разбора — как есть", 7.0, value("alarmState", 7), 0.0)
    }

    @Test
    fun missingSignalIsNoData() {
        assertFalse("carReady" in values("0x214028c2" to 0.0))
        assertTrue(values("0x21400148" to 1.5).getValue("carReady").isNaN())
        val rule = Rule("r", "Режим", true, listOf(Trigger.Change("epbApplied", 1.0)),
            listOf(Condition.Not(Condition.Signal("0x21400148", CmpOp.EQ, 1.0))), listOf(Action.Notify("x")), 0L, 0)
        assertEquals(emptyMap<String, List<String>>(), ScenarioEngine().setRules(listOf(rule)))
    }

    @Test
    fun ruleFiresByModeAndReadyState() {
        val rule = Rule("snow", "Снег", true, listOf(Trigger.Change("driveModeState", 3.0)),
            listOf(Condition.Signal("0x21400148", CmpOp.EQ, 1.0)), listOf(Action.Notify("снег")), 0L, 0)
        val e = ScenarioEngine().also { it.setRules(listOf(rule)) }
        assertTrue(e.tick(0, values("0x2140015b" to 0.0, "0x21400148" to 2.0)).isEmpty())
        assertEquals(1, e.tick(1_000, values("0x2140015b" to 3.0, "0x21400148" to 2.0)).size)
        val off = ScenarioEngine().also { it.setRules(listOf(rule)) }
        off.tick(0, values("0x2140015b" to 0.0, "0x21400148" to 0.0))
        assertTrue("машина не готова", off.tick(1_000, values("0x2140015b" to 3.0, "0x21400148" to 0.0)).isEmpty())
    }

    /** Значения тестера в поездке 24.12.2026 под номерами его прошивки. */
    @Test
    fun testerDriveIsReadByName() {
        val car = CarIds.of(Names260717.TABLE)
        val line = car.toReference("EVOCAR_T t=1 0x21400150=2 0x21400163=0 0x21400164=2 0x21400167=2 0x21400472=0 0x2140011d=0 " +
            "0x21400108=0 0x214001cf=2 0x21400495=1 0x21400463=0 0x21400136=0")
        val v = ScenarioRuntime.signalValues(VehicleGateway.parseLine(line))
        fun shown(key: String) = ScenarioLabels.valueText(key, v.getValue(key))
        assertEquals("да", shown("carReady"))
        assertEquals("комфорт", shown("driveModeState"))
        assertEquals("приоритет топлива", shown("tractionMode"))
        assertEquals("слабая", shown("regenLevel"))
        assertEquals("нет", shown("epbApplied"))
        assertEquals("да", shown("dark"))
        for (k in listOf("hazard", "acCharging", "chargeCable", "lowSoc")) assertEquals(k, "нет", shown(k))
        assertFalse("0x214001cf там — ручник, а не радар", "dowRight" in v)
    }

    @Test
    fun hintsNameCodesAndUnknowns() {
        fun hint(key: String) = ScenarioLabels.hint(SignalCatalog.byKey(key)!!)
        assertTrue(hint("tractionMode")!!.contains("2 — приоритет топлива"))
        assertTrue(hint("driveModeState")!!.contains("3 — снег") && hint("driveModeState")!!.contains("4WD"))
        for (k in listOf("alarmState", "dowLeft", "dowRight")) assertTrue(k, hint(k)!!.contains("не проверены"))
        assertNull(hint("speed"))
        assertEquals("—", ScenarioLabels.valueText("carReady", Double.NaN))
        assertEquals("5", ScenarioLabels.valueText("driveModeState", 5.0))
    }
}
