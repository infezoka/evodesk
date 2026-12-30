package com.evolute.evodeck.core.learn

import com.evolute.evodeck.core.compat.CarIds
import com.evolute.evodeck.core.compat.Firmware
import com.evolute.evodeck.core.compat.ReferenceNames
import com.evolute.evodeck.core.compat.WriteGate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Отбор команд по сокращённым тестовым таблицам двух раскладок (имена и доступ свойств), передний и полный привод. */
class LearnedFullTablesTest {

    private class Fw(version: String) {
        private val rows = LearnedFullTablesTest::class.java.getResource("/compat/props-$version.txt")!!.readText().lines()
            .filter { it.startsWith("0x") }.map { it.split(' ') }
        val names = rows.associate { it[0] to it[2] }
        val access = rows.filter { it[1] != "0" }.associate { it[0] to it[1].toInt() }
        val firmware = Firmware("SAI_OS/F515/F515:11/$version:user/test-keys", mapOf("com.seres.hvac" to version))

        fun env(model: String) = DynamicWritePolicy.Env(firmware, firmware, names, access, model, WriteGate.refusal(), "dev-1")
    }

    private val old = Fw("251231")
    private val new = Fw("260717")

    @Before
    @After
    fun reset() {
        WriteGate.resetForTest()
        CarIds.resetForTest()
    }

    private fun use(f: Fw) {
        WriteGate.resetForTest()
        WriteGate.onNames(f.names)
        CarIds.use(f.names)
    }

    /** Проверенное чтение; [readName] — если машина показывает функцию не тем сигналом, что в каталоге. */
    private fun taught(s: WriteSpec, f: Fw, readName: String? = null): LearnedBinding {
        val a = LearnCatalog.byId(s.action)!!
        val key = readName?.let { n -> f.names.entries.single { it.value == n }.key } ?: LearnNames.resolve(a.readId!!, f.names)!!
        val from = when { s.action == "steering.heat" -> 4.0; s.kind == WriteKind.SETPOINT -> 22.0; else -> 0.0 }
        val on = when (s.kind) {
            WriteKind.LEVELS -> s.values.map { it.toDouble() }
            WriteKind.KEY -> listOf(1.0)
            WriteKind.MODE -> listOf(0.0, 1.0, 2.0)
            WriteKind.STEPS -> listOf(2.0, 4.0)
            WriteKind.SETPOINT -> listOf(24.0)
        }
        return LearnedBinding(
            s.action, a.title, key, f.names[key], a.readId, from, on.mapIndexed { i, v -> LearnPosition(a.label(i), v) }, from, Evidence.TOGGLED, 3L, 5L, 6L, "x"
        )
    }

    private fun LearnedBinding.with(p: CommandPlan) = copy(
        command = LearnedCommand(p.key, p.name, p.type, p.access, p.walk.steps, p.walk.back, p.readKey, p.source == CommandSource.STATIC, "dev-1", 900L, "x", p.down)
    )

    private fun plans(s: WriteSpec, f: Fw, model: String, b: LearnedBinding = taught(s, f)) = WriteRules.plans(s, f.env(model), mapOf(s.action to b))

    private val setpoints = setOf("IVI_DRIVERTEMPCSET", "IVI_PASSENGERTEMPCSET")

    /** Из всех команд прошивки каждому действию подходит своя; у уставок ещё две штатные. Других имён не проходит ни одно. */
    @Test
    fun onlyOwnNamesPassOutOfTheWholeTable() {
        for (f in listOf(old, new)) {
            assertTrue("в таблице есть команды на запись", f.access.count { it.value == 2 } >= WriteAllow.ALL.size)
            for (s in WriteAllow.ALL) {
                val own = ReferenceNames.ALL.getValue(s.refId)
                val fit = f.access.keys.filter { WriteRules.commandRefusal(s, it, f.access[it], f.names, emptyList()) == null }.map(f.names::getValue).toSet()
                assertEquals(s.action, if (s.kind == WriteKind.SETPOINT) setpoints + own else setOf(own), fit)
            }
        }
    }

    /** 16 номеров, которые на 260717 сменились: 14 находятся по имени, замки дверей не проходят никуда. */
    @Test
    fun conflictingNumbersOn260717() {
        val moved = mapOf(
            "0x21600285" to "0x21600290", "0x21600284" to "0x2160028f", "0x21400364" to "0x21400372", "0x2140035b" to "0x21400369", "0x21400359" to "0x21400367",
            "0x21400362" to "0x21400370", "0x21400366" to "0x21400374", "0x21400363" to "0x21400371", "0x21400367" to "0x21400375", "0x2140035c" to "0x2140036a",
            "0x2140035d" to "0x2140036b", "0x2140028d" to "0x21400298", "0x214002c1" to "0x214002cd", "0x214002e1" to "0x214002ed"
        )
        use(new)
        for ((ref, now) in moved) {
            val s = WriteAllow.byRef(ref)!!
            val p = plans(s, new, "F515").first()
            assertEquals(s.action, CommandSource.NAME, p.source)
            assertEquals("$ref ${s.action}", now, if (ref == s.downId) p.down else p.key)
        }
        for (lock in listOf("0x2140034d" to "IVI_UNLOCK_SW", "0x2140034e" to "IVI_LOCK_SW", "0x21400340" to null, "0x21400341" to null)) {
            lock.second?.let { assertEquals(it, new.names[lock.first]) }
            for (s in WriteAllow.ALL) assertNotNull("${s.action} ← ${lock.first}", WriteRules.commandRefusal(s, lock.first, 2, new.names, emptyList()))
        }
    }

    /** Предохранитель закрыт, а проверенная команда действует — и только она: ни соседние функции, ни номера из кода не открылись. */
    @Test
    fun oneVerifiedCommandOpensOnlyItself() {
        use(new)
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
        for (model in listOf("F515", "F5154WD")) for (s in WriteAllow.ALL) {
            val e = new.env(model)
            val p = plans(s, new, model).first()
            val own = mapOf(s.action to taught(s, new).with(p))
            val works = model == "F515" || s.other4wd == null
            for (other in WriteAllow.ALL) {
                val ref = CommandResolver.resolve(other, e, own)
                assertEquals("$model ${s.action} → ${other.action}", works && other == s, ref.learned)
                if (!ref.learned) assertEquals("номер из кода, его держит предохранитель", other.refId, ref.key)
            }
        }
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
    }

    /** Чтение по именам и выученная команда не занимают номера друг у друга. */
    @Test
    fun readingByNameAndLearnedWritingDoNotMeet() {
        use(new)
        val before = CarIds.current.moved
        for (s in WriteAllow.ALL) {
            val b = taught(s, new)
            assertEquals("${s.action}: обучение читает тот же номер, что и поток", b.readKey, CarIds.current.actual(b.referenceId!!))
            for (p in plans(s, new, "F515", b)) {
                assertNotEquals(p.readKey, p.key)
                assertEquals("${s.action}: команда — не сигнал чтения", 2, new.access[p.key])
                val reads = LearnedReads.overrides(listOf(b.with(p)), new.names)
                assertFalse(p.key in reads.values || p.down in reads.values)
            }
        }
        assertEquals(before, CarIds.current.moved)
    }

    /** 251231: на переднем приводе работает номер из кода; на полном — только проверенная команда, иначе всё как до обучения. */
    @Test
    fun firstFirmwareStaysOnTheStaticPath() {
        use(old)
        assertNull(WriteGate.refusal())
        for (s in WriteAllow.ALL) {
            val b = taught(s, old)
            val p = plans(s, old, "F515").single()
            assertEquals(s.action, CommandSource.STATIC to s.refId, p.source to p.key)
            assertFalse(s.action, CommandResolver.resolve(s, old.env("F515"), mapOf(s.action to b.with(p))).learned)
            assertFalse("полный привод без проверки", CommandResolver.resolve(s, old.env("F5154WD"), mapOf(s.action to b)).learned)
        }
    }

    /** Полный привод: рециркуляцией, обдувом и вентилятором штатная система управляет другими командами — их не предлагаем и сохранённые не берём. */
    @Test
    fun fourWheelDriveRefusesCommandsThatWorkDifferentlyThere() {
        assertEquals(setOf("climate.recirc", "climate.airflow", "climate.fan"), WriteAllow.ALL.filter { it.other4wd != null }.map { it.action }.toSet())
        for (f in listOf(old, new)) {
            use(f)
            for (s in WriteAllow.ALL) {
                val why = DynamicWritePolicy.refusal(f.env("F5154WD"), s.action)
                assertEquals(s.action, s.other4wd != null, why != null)
                if (why != null) assertTrue(why, why.contains("на полном приводе") && why.contains(Regex("IVI_\\w+")))
                assertNull("передний привод — без изменений", DynamicWritePolicy.refusal(f.env("F515"), s.action))
            }
        }
    }

    /** Полный привод читает уставку водителя слева и обогрев стекла другим сигналом. */
    @Test
    fun fourWheelDriveReadsOtherSignals() {
        val temp = WriteAllow.of("climate.temp")!!
        for ((f, key) in listOf(old to "0x21600518", new to "0x21600532")) {
            use(f)
            val b = taught(temp, f, "AC_LEFTZONETEMP")
            val p = plans(temp, f, "F5154WD", b).single { it.name == "IVI_DRIVERTEMPCSET" }
            assertEquals(key, p.key)
            assertTrue(CommandResolver.resolve(temp, f.env("F5154WD"), mapOf(temp.action to b.with(p))).learned)

            val glass = WriteAllow.of("glass.rear_heat")!!
            val g = plans(glass, f, "F5154WD", taught(glass, f, "AC_REARDEFROSTSTS")).single()
            val req = f.names.entries.single { it.value == "AC_REARDEFROSTREQ" }.key
            val lock = f.names.entries.single { it.value == "BCM_DRIVERDOORLOCKSTATUS" }.key
            fun snap(q: Double, l: Double) = LearnSnapshot(1L, mapOf(req to q, lock to l), emptyMap())
            assertTrue("та же функция", Sensitive.changed(snap(0.0, 1.0), snap(1.0, 1.0), f.names, g).isEmpty())
            assertEquals("замок — постороннее", 1, Sensitive.changed(snap(0.0, 1.0), snap(1.0, 2.0), f.names, g).size)
        }
    }
}
