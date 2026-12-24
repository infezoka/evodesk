package com.evolute.evodeck.core.tires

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

/** Шины: значения из снимков машин 24–25.12.2026, коды и единица — из штатных «Настроек». */
class TireStateTest {

    @After
    fun reset() = CarIds.resetForTest()

    private val car = "EVOCAR_T t=1 0x21400485=1 0x21600486=2.3 0x21400487=5 0x21400488=1 0x21600489=2.2 0x2140048a=4 " +
        "0x2140048b=1 0x2160048c=2.3 0x2140048d=3 0x2140048e=1 0x2160048f=2.2 0x21400490=4"

    private fun tires(line: String) = TireState.of(VehicleGateway.parseLine(line).raw)
    private fun lf(vararg v: Pair<String, Double>) = TireState.of(v.toMap())[Wheel.LF]
    private fun text(pressure: Double?, status: Int? = 1) = Tire(pressure, 5, status).pressureText

    @Test
    fun snapshotOfTheCarIsShownAsIs() {
        val t = tires(car)
        assertEquals(listOf("2.3 бар", "2.2 бар", "2.3 бар", "2.2 бар"), Wheel.entries.map { t[it].pressureText })
        assertEquals(listOf("+5 °C", "+4 °C", "+3 °C", "+4 °C"), Wheel.entries.map { t[it].tempText })
        assertEquals("код 1 не выдаём за «норма»", listOf("статус 1"), Wheel.entries.map { t[it].statusText }.distinct())
        assertEquals(Tire(2.2, 4, 1), t[Wheel.RF])
    }

    @Test
    fun silenceIsNotZero() {
        val t = tires("EVOCAR_T t=1 0x21600486=ERR 0x21400487=NaN 0x21400485=ERR")
        for (w in Wheel.entries) assertEquals(w.name, Tire(null, null, null), t[w])
        assertEquals("—", t[Wheel.LF].pressureText)
        assertEquals("—", t[Wheel.LF].tempText)
        assertEquals("статус: нет данных", t[Wheel.LF].statusText)
    }

    @Test
    fun impossibleValuesAreNoData() {
        for (bad in listOf(-0.1, 8.0, 220.0, Double.NaN, Double.POSITIVE_INFINITY)) assertNull("$bad", lf(Wheel.LF.pressureId to bad).pressure)
        for (bad in listOf(-41.0, 126.0, 65535.0, 4.5, Double.NaN)) assertNull("$bad", lf(Wheel.LF.tempId to bad).tempC)
        for (bad in listOf(-1.0, 10.0, 254.0, 1.5)) assertNull("$bad", lf(Wheel.LF.statusId to bad).status)
        assertEquals(-12, lf(Wheel.LF.tempId to -12.0).tempC)
        assertEquals("-12 °C", Tire(2.2, -12, 1).tempText)
        assertEquals("0 °C", Tire(2.2, 0, 1).tempText)
    }

    @Test
    fun roundingKeepsHundredths() {
        assertEquals("2.25 бар", text(2.25))
        assertEquals("2.2 бар", text(2.2))
        assertEquals("float машины", "2.3 бар", text(2.299999952316284))
        assertEquals("2.0 бар", text(2.0))
        assertEquals("спущено — это ноль, а не прочерк", "0.0 бар", text(0.0))
        assertEquals("7.9 бар", text(7.9))
    }

    /** Без статуса число остаётся, а молчащий или неисправный датчик число прячет — как на штатном экране. */
    @Test
    fun statusDecidesWhetherNumbersAreAlive() {
        assertEquals("2.2 бар", text(2.2, status = null))
        for (dead in listOf(0, 2)) {
            assertEquals("—", text(2.2, dead))
            assertEquals("—", Tire(2.2, 5, dead).tempText)
        }
        assertEquals("—", text(0.9))
        assertEquals("—", text(0.8999999761581421))
        assertEquals("0.95 бар", text(0.95))
        assertEquals("1.7 бар", text(1.7, status = 7))
        assertEquals("статус 7: низкое давление", Tire(1.7, 5, 7).statusText)
        assertEquals("статус 2: неисправность датчика", Tire(2.2, 5, 2).statusText)
    }

    @Test
    fun signalsAreFoundByNameOnOtherFirmware() {
        for ((id, name) in TireState.NAMES) assertEquals(name, ReferenceNames.READ_ONLY[id])
        assertTrue(VehicleGateway.watchIds(emptyList()).containsAll(TireState.NAMES.keys))
        assertEquals(12, TireState.NAMES.size)
        val tester = CarIds.of(Names260717.TABLE)
        // Пакет 24.12.2026; 0x21600486 и 0x21400487 здесь — чужие номера.
        val line = "EVOCAR_T t=1 0x21600497=2.3 0x21400498=5 0x21400496=1 0x2160049a=2.4 0x2140049b=5 0x21400499=1 " +
            "0x2160049d=2.4 0x2140049e=4 0x2140049c=1 0x216004a0=2.4 0x214004a1=3 0x2140049f=1 0x21600486=7.0 0x21400487=99"
        val t = tires(tester.toReference(line))
        assertEquals(listOf(2.3, 2.4, 2.4, 2.4), Wheel.entries.map { t[it].pressure })
        assertEquals(listOf(5, 5, 4, 3), Wheel.entries.map { t[it].tempC })
        assertEquals(listOf(1, 1, 1, 1), Wheel.entries.map { t[it].status })
    }

    /** Только чтение: номера не якоря записи, не команды, а сам код машине ничего не посылает. */
    @Test
    fun nothingIsWritten() {
        assertTrue(TireState.NAMES.keys.none { it in ReferenceNames.ALL })
        assertTrue(CompatCatalog.SIGNALS.filter { it.write }.none { it.id in TireState.NAMES })
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val src = File(root, "com/evolute/evodeck/core/tires/TireState.kt").readText()
        for (w in listOf("SetSignal", "Adapter", "Adb", "WriteGate", "HvacDaemon", "SelinuxWindow", ".set(")) assertFalse(w, src.contains(w))
    }
}
