package com.evolute.evodeck.core.charge

import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.compat.CarIds
import com.evolute.evodeck.core.compat.CompatCatalog
import com.evolute.evodeck.core.compat.Names260717
import com.evolute.evodeck.core.compat.ReferenceNames
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Зарядка: значения из снимков и журналов машин 06–25.12.2026, коды — из штатного адаптера F515. */
class ChargeStateTest {

    @After
    fun reset() = CarIds.resetForTest()

    /** 251231, 25.12.2026 00:02, зарядка от розетки. */
    private val charging = "0x21400105=2 0x21400106=0 0x21400108=2 0x21400109=100 0x2140010a=8 0x2140010b=4 0x21400116=3 0x21400117=5 " +
        "0x2140011b=0 0x2140011d=2 0x2140011f=0 0x21400121=0 0x21400124=211 0x21400139=0 0x21400152=2 " +
        "0x21600100=366.70 0x21600101=-3.40 0x21600102=55.70 0x2160010d=3.80 0x21600122=13.80 0x21600123=23.60"

    private fun state(line: String) = ChargeState.of(VehicleGateway.parseLine("EVOCAR_T t=1 $line").raw)

    /** Тот же снимок с заменёнными значениями. */
    private fun with(vararg v: Pair<String, Any>) = state(v.fold(charging) { s, (id, x) -> s.replace(Regex("$id=\\S+"), "$id=$x") })

    private fun ChargeState.row(title: String) = rows().firstOrNull { it.first == title }?.second

    @Test
    fun snapshotOfChargingCar() {
        val s = state(charging)
        assertEquals(Cable.CHARGER, s.cable)
        assertEquals(ChargePhase.CHARGING, s.phase)
        assertEquals(185, s.remainMin)
        assertEquals(
            listOf(
                "Кабель" to "зарядный",
                "Состояние" to "заряжается",
                "До полной" to "3 ч 5 мин",
                "Из розетки" to "5.0 кВт · 211 В · 23.6 А",
                "В батарею" to "1.2 кВт · 366.7 В · 3.4 А",
                "Принято за сеанс" to "3.8 кВт·ч",
                "Заряд" to "55.7 % · 13.8 кВт·ч",
                "Ячейки" to "4…8 °C",
                "Состояние батареи (SOH)" to "100 %"
            ),
            s.rows()
        )
    }

    /** 06.12: по окончании BMS_AC_CHG_DISP 1 → 3 при воткнутом кабеле, после отключения всё в 0, режим 2 → 1. */
    @Test
    fun endOfChargeAndUnplug() {
        val done = with("0x2140011d" to 3, "0x21600123" to 0, "0x21400124" to 0, "0x21400116" to 0, "0x21400117" to 0, "0x21600101" to 0)
        assertEquals(ChargePhase.DONE, done.phase)
        assertNull("остатка времени уже нет", done.row("До полной"))
        assertNull(done.row("Из розетки"))
        val off = with("0x2140011d" to 0, "0x21400108" to 0, "0x21400105" to 1, "0x21600123" to 0, "0x21400124" to 0, "0x21600101" to 0.5)
        assertEquals(ChargePhase.OFF, off.phase)
        assertEquals("не подключён", off.row("Кабель"))
        assertNull(off.row("Принято за сеанс"))
        assertEquals("0.2 кВт · 366.7 В · 0.5 А", off.row("Из батареи"))
    }

    /** 22.12 08:05: из розетки 4,9 кВт, но обогрев брал больше — заряд падал 96,8 → 96,5 %. */
    @Test
    fun heaterCanEatMoreThanTheSocketGives() {
        val s = with("0x21600101" to 2.8, "0x21600100" to 366.3, "0x21600123" to 22.9, "0x21400124" to 214)
        assertEquals(ChargePhase.CHARGING, s.phase)
        assertEquals(-1.03, s.packKw!!, 0.01)
        assertEquals("1.0 кВт · 366.3 В · 2.8 А", s.row("Из батареи"))
        assertNull(s.row("В батарею"))
    }

    @Test
    fun phasesFollowTheFactoryAdapter() {
        assertEquals(ChargePhase.PREPARING, with("0x2140011d" to 1).phase)
        assertEquals(ChargePhase.SCHEDULED, with("0x2140011d" to 1, "0x21400152" to 1).phase)
        assertEquals(ChargePhase.HEATING, with("0x21400121" to 2).phase)
        assertEquals(ChargePhase.ERROR, with("0x2140011d" to 4).phase)
        assertEquals(ChargePhase.NEED_PARK, with("0x2140011d" to 1, "0x21400139" to 1).phase)
        assertEquals(ChargePhase.SUPPLYING, with("0x2140011d" to 0, "0x21400108" to 3, "0x2140011f" to 2).phase)
        assertEquals(ChargePhase.SUPPLY_ERROR, with("0x2140011f" to 4).phase)
        assertEquals(Cable.LOAD, with("0x21400108" to 3).cable)
        for (code in listOf(1, 4)) assertEquals(Cable.FAULT, with("0x21400108" to code).cable)
        assertEquals("не закрылся", with("0x2140011b" to 1).row("Замок разъёма"))
        val dc = mapOf(0 to ChargePhase.OFF, 1 to ChargePhase.PREPARING, 3 to ChargePhase.CHARGING, 4 to ChargePhase.DONE, 5 to ChargePhase.HEATING, 2 to null, 6 to null)
        for ((code, phase) in dc) assertEquals("DC $code", phase, with("0x21400105" to 4, "0x21400106" to code).phase)
        val fast = with("0x21400105" to 4, "0x21400106" to 3)
        assertEquals("заряжается, быстрая (DC)", fast.row("Состояние"))
        assertNull("ток бортового зарядника к быстрой зарядке не относится", fast.row("Из розетки"))
    }

    @Test
    fun silenceIsNotZero() {
        val s = state("0x21400108=ERR 0x2140011d=NaN 0x21600102=ERR")
        assertEquals(ChargeState(), s)
        assertEquals(setOf("нет данных"), s.rows().map { it.second }.toSet())
        assertNull("0:00 посреди зарядки — ещё не посчитано", with("0x21400116" to 0, "0x21400117" to 0).remainMin)
        assertEquals("нет данных", with("0x21400117" to "ERR").row("До полной"))
    }

    @Test
    fun impossibleValuesAreNoData() {
        assertNull(with("0x21400124" to 65535).gridV)
        assertNull(with("0x21600123" to 65535).gridA)
        assertNull(with("0x21600100" to 0).packKw)
        assertNull(with("0x21600102" to 255).soc)
        assertNull(with("0x21400116" to 31).remainMin)
        assertNull(with("0x21400117" to 63).remainMin)
        assertNull(with("0x2160010d" to 102.3).addedKwh)
        assertNull(with("0x2140011d" to 7).phase)
        assertEquals("45 мин", with("0x21400116" to 0, "0x21400117" to 45).row("До полной"))
        assertEquals("2 ч", with("0x21400116" to 2, "0x21400117" to 0).row("До полной"))
    }

    @Test
    fun signalsAreFoundByNameOnOtherFirmware() {
        for ((id, name) in ChargeState.NAMES) assertEquals(name, ReferenceNames.READ_ONLY[id])
        val used = ChargeState.NAMES.keys + setOf(
            ChargeState.CABLE_ID, ChargeState.AC_PHASE_ID, ChargeState.SUPPLY_ID, ChargeState.CELL_MAX_ID,
            ChargeState.PACK_A_ID, ChargeState.SOC_ID, VehicleGateway.VOLTAGE_ID, VehicleGateway.MOTOR_CURRENT_ID
        )
        assertTrue(VehicleGateway.watchIds(emptyList()).containsAll(used))
        assertTrue(ReferenceNames.NAMES.keys.containsAll(used))
        // Пакет 24.12.2026: кабеля нет; 0x21400139 и 0x21400152 здесь — чужие номера, SOH = 0 и ячейки 60 °C — пустой кадр.
        val line = "EVOCAR_T t=1 0x21400105=1 0x21400106=0 0x21400108=0 0x21400109=0 0x2140010a=60 0x2140010b=60 0x21400116=0 " +
            "0x21400117=0 0x2140011b=0 0x2140011d=0 0x2140011f=0 0x21400121=0 0x21400124=0 0x21400141=0 0x2140015a=2 " +
            "0x21600100=366.70 0x21600101=1.10 0x21600102=69.40 0x2160010d=0 0x21600122=17.20 0x21600123=0 0x21400139=1 0x21400152=1"
        val s = ChargeState.of(CarIds.of(Names260717.TABLE).toReference(line).let { VehicleGateway.parseLine(it).raw })
        assertEquals(ChargePhase.OFF, s.phase)
        assertEquals(Cable.NONE, s.cable)
        assertEquals("69.4 % · 17.2 кВт·ч", s.row("Заряд"))
        assertEquals("нет данных", s.row("Ячейки"))
        assertEquals("нет данных", s.row("Состояние батареи (SOH)"))
    }

    /** Только чтение: номера не якоря записи и не команды, а сам код машине ничего не посылает. */
    @Test
    fun nothingIsWritten() {
        assertTrue(ChargeState.NAMES.keys.none { it in ReferenceNames.ALL })
        assertTrue(CompatCatalog.SIGNALS.filter { it.write }.none { it.id in ChargeState.NAMES })
        assertTrue(ChargeState.NAMES.values.none { it.startsWith("IVI_") })
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        for (f in listOf("core/charge/ChargeState.kt", "ui/diagnostics/ChargeBlock.kt")) {
            val src = File(root, "com/evolute/evodeck/$f").readText()
            for (w in listOf("SetSignal", "Adapter(", "Adb", "WriteGate", "HvacDaemon", "SelinuxWindow", ".set(")) assertFalse("$f: $w", src.contains(w))
        }
    }
}
