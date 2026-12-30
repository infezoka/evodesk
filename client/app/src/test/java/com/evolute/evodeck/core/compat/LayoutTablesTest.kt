package com.evolute.evodeck.core.compat

import com.evolute.evodeck.core.EngineSignals
import com.evolute.evodeck.core.RangeSignals
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.compat.CarLayout.Verdict
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Чтение и предохранитель на сокращённых тестовых таблицах двух раскладок и на прошивке, о которой известно не всё. */
class LayoutTablesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class Table(version: String) {
        private val rows = LayoutTablesTest::class.java.getResource("/compat/props-$version.txt")!!.readText().lines()
            .filter { it.startsWith("0x") }.map { it.split(' ') }
        val names = rows.associate { it[0] to it[2] }
        val access = rows.filter { it[1] != "0" }.associate { it[0] to it[1].toInt() }
    }

    private val old = Table("251231")
    private val new = Table("260717")
    private val ours = ReferenceNames.NAMES

    @Before
    @After
    fun reset() {
        WriteGate.resetForTest()
        CarIds.resetForTest()
    }

    /** 16 команд, которые «Проверка прошивки» на 260717 называет переехавшими: наш номер, имя, новый номер, кто теперь под нашим. */
    private val commands = listOf(
        listOf("0x21600285", "IVI_VOICESETRIGHTZONETEMP", "0x21600290", "IC_FUELCONSUMCRNTTRIP"),
        listOf("0x21600284", "IVI_VOICESETLEFTZONETEMP", "0x2160028f", "IC_FUELCONSUMTRIP"),
        listOf("0x21400364", "IVI_OFFKEY", "0x21400372", "IVI_RANGEEXTENDERDISENABLE"),
        listOf("0x2140035b", "IVI_AUTOKEY", "0x21400369", "IVI_ALCTHEMEMODESET"),
        listOf("0x21400359", "IVI_ACKEY", "0x21400367", "IVI_GEQ_GAIN_BAND_7"),
        listOf("0x21400362", "IVI_AIRDISMODEKEY", "0x21400370", "IVI_CAMPMODESTS"),
        listOf("0x21400366", "IVI_DEFROSTKEY", "0x21400374", "IVI_ENGSUMEQUMIL"),
        listOf("0x21400363", "IVI_REARDEFROSTKEY", "0x21400371", "IVI_AUTORAINWIPERREQ"),
        listOf("0x21400367", "IVI_AIRLETKEY", "0x21400375", "IVI_ACKEY"),
        listOf("0x2140035c", "IVI_BLOWERUPKEY", "0x2140036a", "IVI_COLORSETR"),
        listOf("0x2140035d", "IVI_BLOWERDOWNKEY", "0x2140036b", "IVI_COLORSETG"),
        listOf("0x2140028d", "IVI_VOICECTRLDRIVERSEATHEAT", "0x21400298", "IC_REMAININGMILMODESTS"),
        listOf("0x214002c1", "IVI_STERRINGWHEELHEATSW", "0x214002cd", "IVI_VOICECTRLRRSEATHEAT"),
        listOf("0x214002e1", "IVI_REARFOGLAMPSET", "0x214002ed", "IVI_KEYCTRLPASSSEATVENT"),
        listOf("0x21400340", "IVI_UNLOCK_SW", "0x2140034d", "IVI_CH10_CH15_MUTE"),
        listOf("0x21400341", "IVI_LOCK_SW", "0x2140034e", "IVI_CH8_VOL_STEP")
    )

    @Test
    fun sixteenCommandsAreFoundByNameAndNeverSent() {
        assertEquals(CompatCatalog.SIGNALS.filter { it.write }.map { it.id }.toSet(), commands.map { it[0] }.toSet())
        val ids = CarIds.of(new.names)
        for ((id, name, moved, now) in commands) {
            assertEquals(name, old.names[id])
            assertEquals(name, new.names[moved])
            assertEquals("под старым номером чужая команда", now, new.names[id])
            assertEquals(2, old.access[id])
            assertEquals(2, new.access[moved])
            assertEquals(moved, ids.actual(id))
        }
        assertEquals("16 разных номеров", 16, commands.map { it[2] }.toSet().size)
        // Питание и обдув стоят рядом: сдвиг на два дал бы одно вместо другого.
        assertEquals("0x21400372", ids.actual("0x21400364"))
        assertEquals("0x21400370", ids.actual("0x21400362"))
        assertEquals("IVI_AIRDISMODEKEY", new.names["0x21400370"])

        val res = SignalCheck.all(PropDump(new.access, emptyMap(), emptyMap()), emptySet(), emptyMap(), new.names).associateBy { it.need.id }
        for ((id, name, moved) in commands) {
            assertEquals(SignalState.MOVED, res.getValue(id).state)
            assertEquals("$name = $moved", res.getValue(id).detail)
        }
        assertEquals("остальные 134 на месте", 16, res.values.count { it.state == SignalState.MOVED })
        assertTrue(res.values.none { it.state in setOf(SignalState.REUSED, SignalState.ABSENT, SignalState.UNSURE) })
        CarIds.use(new.names)
        WriteGate.onNames(new.names)
        WriteGate.onProps(ours.keys)
        WriteGate.onLive(ours.keys)
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
    }

    /** Машина отдаёт все свойства сразу, у каждого своё число: под нашим номером — только значение нашего имени. */
    @Test
    fun everySignalGetsItsOwnValueOnBothFirmwares() {
        for (t in listOf(old, new)) {
            val ids = CarIds.of(t.names)
            assertTrue("все имена есть", ids.gone.isEmpty() && ids.kept.isEmpty())
            val value = t.names.keys.withIndex().associate { (i, id) -> id to 1000 + i }
            val byName = PropTables.ids(t.names).mapValues { value.getValue(it.value) }
            val raw = VehicleGateway.parseLine(ids.toReference("EVOCAR_T t=1" + value.entries.joinToString("") { " ${it.key}=${it.value}" })).raw
            for ((id, name) in ours) {
                assertEquals("$name $id", byName.getValue(name).toDouble(), raw.getValue(id), 0.0)
                assertEquals("доступ у $name", old.access[id], t.access[ids.actual(id)])
            }
            val asked = VehicleGateway.streamIds(ids, emptyList())
            assertEquals("два сигнала — один номер", VehicleGateway.watchIds(emptyList()).size, asked.size)
            assertTrue("спрашиваем только наши имена", asked.all { t.names[it] in ours.values })
        }
        assertTrue(CarIds.of(old.names).same)
        assertEquals("0x2140017f", CarIds.of(new.names).actual(EngineSignals.DEFAULT_COOLANT))
        WriteGate.onNames(old.names)
        assertNull("251231 открыта", WriteGate.refusal())
        assertEquals(Verdict.OTHER, CarLayout.byNames(new.names))
        assertEquals(Verdict.OTHER, CarLayout.byPresence(new.access.keys))
        assertEquals(Verdict.SAME, CarLayout.byPresence(old.access.keys))
    }

    @Test
    fun stableBlocksAreExactlyWhatBothTablesShare() {
        for ((id, name) in old.names) if (id.startsWith("0x2140") || id.startsWith("0x2160"))
            assertEquals("$name $id", new.names[id] == name, CarLayout.stable(id))
        assertFalse(CarLayout.stable("мусор"))
    }

    /** Таблицы нет, свойства — чужая раскладка: раньше EvoDeck молча читал бы 0x2140016c (режим прицепа) как обороты. */
    @Test
    fun withoutTableForeignLayoutIsNotShownAsOurs() {
        val ids = CarIds.of(emptyMap(), new.access.keys)
        for ((id, name) in ours) {
            if (CarLayout.stable(id)) assertEquals("$name на том же месте", name, new.names[ids.actual(id)])
            else assertNull("$name", ids.actual(id))
        }
        val s = VehicleGateway.parseLine(ids.toReference("EVOCAR_T t=1 0x214028c2=40 0x2140016c=2 0x21400174=20 0x21600102=41.4"))
        assertEquals(40, s.speedKmh)
        assertEquals(41.4, s.soc!!, 0.0)
        assertNull(s.engineRpm)
        assertNull("это VCU_AUTOMODESTARTSOC, а не ОЖ", s.coolant)
        assertTrue(CarIds.describe(ids, 0).contains("раскладка другая: не читаем ${ids.unsure.size} номеров"))

        CarIds.use(emptyMap(), access = new.access.keys)
        WriteGate.onLive(ours.keys)
        assertEquals("поток выглядит как наш, но запись закрыта", WriteGate.OTHER, WriteGate.refusal())
        // Обучение подтвердило номер на этой машине — он читается.
        val taught = ids.withLearned(mapOf("0x21400440" to "0x21400451"))
        assertEquals("0x21400451", taught.actual("0x21400440"))
        assertFalse("0x21400440" in taught.unsure)
    }

    @Test
    fun withoutTableOurLayoutIsReadButNotCalledConfirmed() {
        for (access in listOf(emptySet(), old.access.keys)) {
            val ids = CarIds.of(emptyMap(), access)
            assertTrue(ids.same)
            assertTrue(CarIds.describe(ids, 0).contains("не подтверждены"))
        }
        assertTrue("двух сигналов нет — комплектация", CarIds.of(emptyMap(), old.access.keys - "0x2140019c" - "0x21600142").same)
    }

    /** Имена в прошивке другие: раньше такая таблица целиком считалась «неполной», и чужие номера шли как наши. */
    @Test
    fun tableWithOtherVocabularyIsBelieved() {
        val foreign = new.names.mapValues { (id, n) -> if (CarLayout.stable(id) || n == "EMS_ENGSPEED") n else "X_$n" }
        val ids = CarIds.of(foreign)
        assertEquals("нашлось по имени", "0x21400177", ids.actual(VehicleGateway.ENGINE_RPM_ID))
        for ((id, name) in ours) ids.actual(id)?.let { car ->
            assertTrue("$name: ${foreign[car]}", foreign[car] == name || car !in foreign)
        }
        assertNull(ids.actual("0x21400149"))
        assertFalse(ids.sameForWrite)
        WriteGate.onNames(foreign)
        WriteGate.onProps(ours.keys)
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
    }

    @Test
    fun oneLostNameDoesNotTakeAnotherSignal() {
        val power = "0x214004ba"
        val ids = CarIds.of(new.names.filterValues { it != "AC_ONOFFSTATE" })
        assertNull("под этим номером AC_AC_SPEEDST", ids.actual(power))
        assertFalse(VehicleGateway.parseLine(ids.toReference("EVOCAR_T t=1 $power=1 0x214004cb=1")).raw.containsKey(power))
        val fragment = CarIds.of(mapOf(power to "AC_AC_SPEEDST"))
        assertNull("и в обрывке таблицы чужое имя — это чужое имя", fragment.actual(power))
        assertEquals("0x214004b9", fragment.actual("0x214004b9"))

        val free = new.names.filterValues { it != "BCM_TYREPRESSURE_LF" }
        val r = SignalCheck.all(PropDump(new.access, emptyMap(), emptyMap()), emptySet(), emptyMap(), free).first { it.need.id == "0x21600486" }
        assertEquals(SignalState.ABSENT, r.state)
        assertEquals("имени BCM_TYREPRESSURE_LF в таблице нет", r.detail)
    }

    /** Первый запуск на прошивке без таблицы: до списка свойств — как раньше, после него чужие номера пропадают. */
    @Test
    fun propertyListOfUnknownFirmwareTurnsForeignIdsOff() {
        val dir = tmp.newFolder("first")
        val store = CompatStore(dir)
        val (p, _) = store.sync(Firmware("first", emptyMap()), "a") { emptyMap() }
        CarIds.load(dir)
        assertTrue(CarIds.current.same)
        val values = new.access.keys.associateWith { 1.0 }
        val (done, _) = store.apply(p, PropDump(new.access, values.filterKeys { it in ours }, emptyMap(), values), ours.keys, 5L)
        assertTrue("поток надо переподключить", CarIds.load(dir))
        assertNull(CarIds.current.actual("0x21400149"))
        assertEquals(SignalState.UNSURE, done.states.getValue("0x21400149").first)
        assertEquals(SignalState.OK, done.states.getValue(RangeSignals.FUEL_ID).first)
        assertEquals("в «есть в машине» неподтверждённые не входят", Verdict.OTHER, CarLayout.byPresence(done.presentIds))
        val gear = done.explained.first { it.need.title == "передача" }
        assertTrue(gear.text, gear.text.contains("номер в этой прошивке неизвестен"))
        assertTrue(done.explained.first { it.need.title == "климат: команды" }.text.contains("номера команд в этой прошивке неизвестны"))
        assertEquals(done.states, CompatStore(dir).profile()!!.states)
    }

    @Test
    fun tableOfAnotherCarIsReported() {
        fun log(names: Map<String, String>, access: Map<String, Int>): List<String> {
            val store = CompatStore(tmp.newFolder())
            val (p, _) = store.sync(Firmware("f${names.size}", emptyMap()), "a") { names }
            return store.apply(p, PropDump(access, emptyMap(), emptyMap()), emptySet(), 5L).second
        }
        for (t in listOf(old, new)) assertTrue(log(t.names, t.access).none { it.contains("не сходится") })
        assertTrue(log(old.names, new.access.filterKeys { it !in old.names || CarLayout.stable(it) }).any { it.contains("не сходится") })
        assertNotEquals(old.names, new.names)
    }
}
