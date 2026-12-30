package com.evolute.evodeck.core.learn

import com.evolute.evodeck.core.compat.ReferenceNames
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Проверка команды записью: засчитывается только полное совпадение, исходное возвращается при любом исходе. */
class CommandTestTest {

    private val spec = WriteAllow.of("light.rear_fog")!!
    private val key = "0x21400600"
    private val status = "0x21400440"
    private val names = ReferenceNames.NAMES - spec.refId + (key to "IVI_REARFOGLAMPREQ") + ("0x21400468" to "BCM_366_ROLLINGCOUNTER")
    private val plan = CommandPlan(
        spec, key, "IVI_REARFOGLAMPREQ", "INT32", 2, CommandSource.SEEN, status, "BCM_REARFOGLAMPSTATUS",
        CommandWalk(listOf(CommandStep("включено", 1.0, 1.0)), CommandStep(WriteRules.BACK, 2.0, 0.0))
    )

    /** Машина: лампа слушается команды, посторонние узлы стоят. */
    private open inner class Car : CommandPort {
        val sent = ArrayList<Boolean>()
        val logs = ArrayList<String>()
        var lamp = 0.0
        val other = mutableMapOf("0x21400443" to 0.0, "0x2140045a" to 1.0, "0x2140042a" to 3.0, "0x21400468" to 0.0, "0x21402842" to 0.0, "0x21400529" to 0.0, "0x2140043c" to 1.0)
        var block: String? = null
        var bridge: String? = null
        var access = 2
        open fun apply(on: Boolean) {
            lamp = if (on) 1.0 else 0.0
            other["0x21402842"] = lamp
        }

        override fun blocked() = block
        override suspend fun snapshot(): LearnSnapshot {
            // Счётчик сообщений бежит всегда: это не постороннее изменение.
            other["0x21400468"] = other.getValue("0x21400468") + 1
            return LearnSnapshot(1L, other + (status to lamp) + (key to 0.0), mapOf(key to access))
        }

        override suspend fun read(key: String): Double? = lamp.also { check(key == status) }
        override suspend fun connect() = bridge
        final override suspend fun send(step: CommandStep, less: Boolean): String? = send(step.send == 1.0)
        open suspend fun send(on: Boolean): String? {
            sent += on
            apply(on)
            return null
        }

        override fun log(text: String) { logs += text }
    }

    private fun run(c: CommandPort) = runBlocking { CommandTest(plan, names, c, confirmMs = 60L, pollMs = 5L).run() }

    @Test
    fun fullCycleConfirmsTheCommand() {
        val c = Car()
        val r = run(c)
        assertNull(r.reason, r.reason)
        assertTrue(r.ok)
        assertEquals("одна команда и один возврат", listOf(true, false), c.sent)
        assertEquals(0.0, c.lamp, 0.0)
    }

    @Test
    fun nothingIsSentWhenItMustNotBe() {
        val cases = mapOf<String, Car.() -> Unit>(
            "едем" to { block = "машина должна стоять" }, "уже включено" to { lamp = 1.0 }, "мост" to { bridge = "нет ответа" },
            "не команда" to { access = 3 }, "нет ближнего света" to { other["0x2140043c"] = 0.0 }, "свет неизвестен" to { other.remove("0x2140043c") }
        )
        for ((why, set) in cases) {
            val c = Car().apply(set)
            val r = run(c)
            assertFalse(why, r.ok)
            assertNull("$why: возвращать нечего", r.restored)
            assertTrue(why, c.sent.isEmpty())
        }
        val door = object : Car() {
            override suspend fun snapshot() = super.snapshot().also { other["0x21400443"] = 1.0 - other.getValue("0x21400443") }
        }
        assertTrue(run(door).reason!!.contains("ещё до команды изменилось постороннее: BCM_DRIVERDOORSTATUS"))
        assertTrue(door.sent.isEmpty())
        val dead = object : Car() { override suspend fun snapshot(): LearnSnapshot = throw IOException("процесс чтения завершился") }
        assertTrue(run(dead).reason!!.contains("процесс чтения"))
        assertTrue(dead.sent.isEmpty())
    }

    @Test
    fun wrongReadingFailsAndIsReturned() {
        val deaf = object : Car() { override fun apply(on: Boolean) = Unit }
        val r = run(deaf)
        assertTrue(r.reason!!, r.reason!!.contains("ждали 1"))
        assertEquals("«выключить» ушло всё равно", listOf(true, false), deaf.sent)
        assertEquals(true, r.restored)
        val other = object : Car() { override fun apply(on: Boolean) { lamp = if (on) 2.0 else 0.0 } }
        assertTrue(run(other).reason!!.contains("= 2, ждали 1"))
        val blind = object : Car() { override suspend fun read(key: String): Double? = null }
        val b = run(blind)
        assertTrue(b.reason!!.contains("нет значения"))
        assertEquals("возврат не подтверждён", false, b.restored)
        assertEquals("повторили один раз", listOf(true, false, false), blind.sent)
        val short = object : Car() { override suspend fun snapshot() = super.snapshot().also { if (sent == listOf(true)) lamp = 0.0 }.let { if (sent == listOf(true)) super.snapshot() else it } }
        assertTrue(run(short).reason!!.contains("не удержался"))
    }

    /** Команда включила лампу, но заодно тронула дверь, замок или питание — это не та команда. */
    @Test
    fun foreignChangeFails() {
        for ((id, name) in mapOf("0x21400443" to "BCM_DRIVERDOORSTATUS", "0x2140045a" to "BCM_DRIVERDOORLOCKSTATUS", "0x2140042a" to "PEPS_POWERMODE")) {
            val c = object : Car() {
                override fun apply(on: Boolean) {
                    super.apply(on)
                    if (on) other[id] = 9.0
                }
            }
            val r = run(c)
            assertTrue(r.reason!!, r.reason!!.contains("после «включено» изменилось постороннее: $name"))
            assertEquals(true, r.restored)
            assertEquals(0.0, c.lamp, 0.0)
        }
        val late = object : Car() { override fun apply(on: Boolean) { super.apply(on); if (!on) other["0x2140045a"] = 2.0 } }
        assertTrue(run(late).reason!!.contains("после возврата изменилось постороннее"))
        val gone = object : Car() { override fun apply(on: Boolean) { super.apply(on); if (on) other.remove("0x2140045a") } }
        assertTrue("пропавшее — тоже изменение", run(gone).reason!!.contains("→ нет"))
    }

    @Test
    fun failuresAfterSendingAlwaysReturnTheState() {
        val refused = object : Car() { override suspend fun send(on: Boolean): String? { super.send(on); return if (on) "EVOCAR_FAIL" else null } }
        run(refused).let { assertTrue(it.reason!!.contains("не принята: EVOCAR_FAIL")); assertEquals(true, it.restored) }
        assertEquals(0.0, refused.lamp, 0.0)
        val torn = object : Car() { override suspend fun read(key: String): Double? = if (sent == listOf(true)) throw IOException("socket closed") else super.read(key) }
        run(torn).let { assertTrue(it.reason!!.contains("оборвалась")); assertEquals(true, it.restored) }
        val stuck = object : Car() { override fun apply(on: Boolean) { if (on) super.apply(true) } }
        run(stuck).let { assertTrue(it.reason!!.contains("не стал исходным")); assertEquals(false, it.restored); assertFalse(it.ok) }
        // Мост погиб, лампу погасил сторож: эха нет, но сигнал вернулся.
        val dead = object : Car() { override suspend fun send(on: Boolean): String? { if (on) return super.send(true); sent += false; lamp = 0.0; return "мост закрыт" } }
        assertEquals(true, run(dead).restored)
    }

    /** Машина тронулась или экран закрыли, пока лампа горит: не ждём конца снимка. */
    @Test
    fun movingDuringTheTestStopsIt() {
        val c = object : Car() {
            override suspend fun snapshot(): LearnSnapshot {
                if (sent == listOf(true)) {
                    block = "машина должна стоять: скорость 3"
                    awaitCancellation()
                }
                return super.snapshot()
            }
        }
        val r = run(c)
        assertEquals("машина должна стоять: скорость 3", r.reason)
        assertEquals(true, r.restored)
        assertEquals(listOf(true, false), c.sent)
    }

    @Test
    fun humanCancelReturnsTheState() = runBlocking {
        val lit = CompletableDeferred<Unit>()
        val c = object : Car() {
            override suspend fun snapshot(): LearnSnapshot {
                if (sent == listOf(true)) {
                    lit.complete(Unit)
                    awaitCancellation()
                }
                return super.snapshot()
            }
        }
        val job = async(Dispatchers.Default) { CommandTest(plan, names, c, 60L, 5L).run() }
        lit.await()
        job.cancel()
        job.join()
        assertEquals(listOf(true, false), c.sent)
        assertEquals(0.0, c.lamp, 0.0)
        assertTrue(c.logs.last(), c.logs.last().contains("прервана, исходное состояние возвращено"))
    }

    /** Дверь или замок тронули посреди проверки: видно по потоку сразу, не дожидаясь снимка. */
    @Test
    fun openedDoorIsSeenAtOnce() {
        val w = DoorWatch()
        val raw = mapOf("0x21400443" to 0.0, "0x2140045a" to 1.0, "0x214028c2" to 0.0)
        assertNull(w.moved(raw))
        assertNull("прочее не двери", w.moved(raw + ("0x214028c2" to 5.0)))
        assertNull("сигнал пропал на миг", w.moved(raw - "0x21400443"))
        assertTrue(w.moved(raw + ("0x21400443" to 1.0))!!.contains("водительская"))
        assertTrue(w.moved(raw + ("0x2140045a" to 2.0))!!.contains("замок дверей"))
        assertNull("появился позже — это исходное", w.moved(raw + ("0x21400445" to 0.0)))
        assertTrue(w.moved(raw + ("0x21400445" to 1.0))!!.contains("багажник"))
        // Открыто с самого начала — не начинаем; 65535 и отсутствие сигнала открытой дверью не считаются, замок здесь не дверь.
        for ((id, part) in mapOf("0x21400444" to "задняя правая", "0x21400445" to "багажник", "0x2140044b" to "капот"))
            assertTrue(part, DoorWatch().moved(raw + (id to 1.0))!!.let { it.startsWith("закройте") && it.contains(part) })
        assertNull(DoorWatch().moved(raw + ("0x21400444" to 65535.0)))
        assertNull(DoorWatch().moved(emptyMap()))
        val src = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        assertTrue(File(src, "com/evolute/evodeck/core/learn/CommandCheck.kt").readText().contains("doors.moved(VehicleGateway.state.value.raw)"))
    }

    /** Отметку о проверке ставит одно место и только после полного успеха. */
    @Test
    fun onlyFullSuccessIsSaved() {
        val dir = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val src = File(dir, "com/evolute/evodeck/core/learn/CommandCheck.kt").readText()
        assertTrue(src.contains("if (r.ok && late == null) {\n            store.save(") || src.contains("if (r.ok && late == null) {\r\n            store.save("))
        val makers = dir.walkTopDown().filter { it.extension == "kt" && Regex("(?<!class )LearnedCommand\\(").containsMatchIn(it.readText()) }.map { it.name }.toSet()
        assertEquals("кроме разбора файла", setOf("CommandCheck.kt", "LearnedActions.kt"), makers)
        assertTrue("запись — через мост ПТФ и демон", src.contains("CarServeLink(app") && src.contains("HvacDaemonClient(app)") && !src.contains("openShell") && !src.contains("setenforce") && !src.contains("SelinuxWindow"))
    }

    // ── Ступени, клавиши, коды, уставка ─────────────────────────────────────────────────

    /** Машина с одной функцией [action]: [feel] — как команда меняет состояние. */
    private open inner class Unit1(val action: String, names: Map<String, String> = ReferenceNames.NAMES, before: Double, positions: List<Double>) : CommandPort {
        val s = WriteAllow.of(action)!!
        val a = LearnCatalog.byId(action)!!
        val names = names
        var state = before
        val sent = ArrayList<Pair<Double, Boolean>>()
        var block: String? = null
        val other = LinkedHashMap<String, Double>().apply {
            put("0x21400443", 0.0); put("0x2140045a", 1.0); put("0x21400149", 15.0); put("0x214004b8", 0.0); put("0x214004a5", 0.0); put("0x2140042a", 3.0)
            s.needs.forEach { put(it.id, it.value ?: 1.0) }
        }
        val binding = LearnedBinding(
            action, a.title, a.readId!!, null, a.readId, before, positions.mapIndexed { i, v -> LearnPosition(a.label(i), v) }, before, Evidence.TOGGLED, 1L, 2L, 3L, "x"
        )
        val p = CommandPlan(s, s.refId, "x", s.type, 2, CommandSource.NAME, a.readId!!, null, WriteRules.walks(s, binding).first(), s.downId)

        open fun apply(step: CommandStep, less: Boolean) {
            when (s.kind) {
                WriteKind.LEVELS -> state = step.send
                WriteKind.KEY -> state = 1.0 - state
                WriteKind.MODE -> state = (step.send - 1.0) / 2.0
                WriteKind.STEPS -> state += if (less) -1.0 else 1.0
                WriteKind.SETPOINT -> state = step.send
            }
        }

        override fun blocked() = block
        override suspend fun snapshot() = LearnSnapshot(1L, other + (a.readId!! to state), listOfNotNull(s.refId, s.downId).associateWith { 2 })
        override suspend fun read(key: String): Double? = state
        override suspend fun connect(): String? = null
        override suspend fun send(step: CommandStep, less: Boolean): String? { sent += step.send to less; apply(step, less); return null }
        override fun log(text: String) = Unit
        fun go() = runBlocking { CommandTest(p, names, this@Unit1, confirmMs = 60L, pollMs = 5L, settleMs = 5L).run() }
    }

    @Test
    fun everyPositionIsWalkedAndReturned() {
        fun sent(u: Unit1, before: Double): List<Double> {
            val r = u.go()
            assertNull("${u.action}: ${r.reason}", r.reason)
            assertTrue(u.action, r.ok)
            assertEquals("${u.action}: исходное", before, u.state, 0.0)
            return u.sent.map { it.first }
        }
        assertEquals(listOf(1.0, 2.0, 3.0, 0.0), sent(Unit1("seat.heat.fl", before = 0.0, positions = listOf(1.0, 2.0, 3.0)), 0.0))
        assertEquals(listOf(1.0, 2.0, 3.0, 4.0), sent(Unit1("steering.heat", before = 4.0, positions = listOf(1.0, 2.0, 3.0)), 4.0))
        assertEquals("нажали и отжали", 2, sent(Unit1("climate.ac", before = 0.0, positions = listOf(1.0)), 0.0).size)
        assertEquals("режим, где стоим, проверяет возврат", listOf(1.0, 5.0, 3.0), sent(Unit1("climate.airflow", before = 1.0, positions = listOf(0.0, 1.0, 2.0)), 1.0))
        assertEquals(listOf(24.5, 22.0), sent(Unit1("climate.temp", before = 22.0, positions = listOf(24.5)), 22.0))
        val fan = Unit1("climate.fan", before = 0.0, positions = listOf(2.0, 4.0))
        sent(fan, 0.0)
        assertEquals(listOf(false, false, false, false, true, true, true, true), fan.sent.map { it.second })
        // Руль выключился в «0», а был «4»: это одно и то же.
        val zero = object : Unit1("steering.heat", before = 0.0, positions = listOf(1.0, 2.0, 3.0)) {}
        assertTrue(zero.go().ok)
        // Уставка пришла как float: допуск есть, но чужое значение не пройдёт.
        fun near(add: Double) = object : Unit1("climate.temp", before = 22.0, positions = listOf(24.5)) {
            override fun apply(step: CommandStep, less: Boolean) { state = step.send + if (step.send == 24.5) add else 0.0 }
        }.go()
        assertTrue(near(0.04).ok)
        assertFalse(near(0.5).ok)
    }

    @Test
    fun oneWrongLevelFailsTheWhole() {
        val u = object : Unit1("seat.heat.fl", before = 0.0, positions = listOf(1.0, 2.0, 3.0)) {
            override fun apply(step: CommandStep, less: Boolean) { state = if (step.send == 3.0) 2.0 else step.send }
        }
        val r = u.go()
        assertTrue(r.reason!!, r.reason!!.contains("после «3» сигнал") && r.reason!!.contains("ждали 3"))
        assertEquals("возвращено", true, r.restored)
        assertEquals(0.0, u.state, 0.0)
        // Поднялся не тот вентилятор: «меньше» не слушается — исходное не вернулось, и это видно.
        val stuck = object : Unit1("climate.fan", before = 0.0, positions = listOf(2.0, 4.0)) {
            override fun apply(step: CommandStep, less: Boolean) { if (!less) super.apply(step, false) }
        }
        stuck.go().let { assertEquals(false, it.restored); assertFalse(it.ok) }
        assertEquals("вниз нажали один раз и остановились", 1, stuck.sent.count { it.second })
    }

    /** Лишнее нажатие клавиши включило бы функцию снова: жмём для возврата, только прочитав, что она не в исходном. */
    @Test
    fun keyIsNotPressedBlindly() {
        val deaf = object : Unit1("climate.auto", before = 0.0, positions = listOf(1.0)) { override fun apply(step: CommandStep, less: Boolean) = Unit }
        assertEquals(true, deaf.go().restored)
        assertEquals("не сработала — второго нажатия нет", 1, deaf.sent.size)
        val blind = object : Unit1("climate.auto", before = 0.0, positions = listOf(1.0)) {
            override suspend fun read(key: String): Double? = null
        }
        assertEquals(false, blind.go().restored)
        assertEquals("не видим состояния — не жмём", 1, blind.sent.size)
        val foreign = object : Unit1("climate.recirc", before = 0.0, positions = listOf(1.0)) {
            override fun apply(step: CommandStep, less: Boolean) { super.apply(step, less); other["0x214004a5"] = state }
        }
        foreign.go().let { assertTrue(it.reason!!, it.reason!!.contains("постороннее: AC_REARDEFROSTREQ")); assertEquals(true, it.restored) }
    }

    /** Клавиша оказалась чужой: свой сигнал стоит, а соседний переключился — возвращаем его вторым нажатием. */
    @Test
    fun wrongKeyIsPutBackToo() {
        val u = object : Unit1("climate.recirc", before = 0.0, positions = listOf(1.0)) {
            override fun apply(step: CommandStep, less: Boolean) { other["0x214004a5"] = 1.0 - other.getValue("0x214004a5") }
        }
        val r = u.go()
        assertFalse(r.ok)
        assertTrue(r.reason!!, r.reason!!.contains("ждали 1"))
        assertEquals("нажали и отжали", 2, u.sent.size)
        assertEquals(0.0, u.other.getValue("0x214004a5"), 0.0)
        val door = object : Unit1("seat.heat.fl", before = 0.0, positions = listOf(1.0, 2.0, 3.0)) {
            override fun apply(step: CommandStep, less: Boolean) { other["0x2140045a"] = 2.0 }
        }
        door.go().let { assertTrue(it.reason!!, it.reason!!.contains("ждали 1") && it.reason!!.contains("после возврата изменилось постороннее: BCM_DRIVERDOORLOCKSTATUS")) }
    }

    @Test
    fun zonesMustBeEqualBeforeTheSetpointTest() {
        val u = Unit1("climate.temp", before = 22.0, positions = listOf(24.0)).apply { other["0x216004b3"] = 20.0 }
        assertTrue(u.go().reason!!.contains("одинаковую уставку"))
        assertTrue(u.sent.isEmpty())
        assertTrue("нет второй зоны — не мешает", Unit1("climate.temp", before = 22.0, positions = listOf(24.0)).apply { other["0x216004b3"] = 0.0 }.go().ok)
        // Команда соседней зоны: своя уставка не сдвинулась — отказ, а соседняя возвращена тем же числом.
        val alien = object : Unit1("climate.temp", before = 22.0, positions = listOf(24.0)) {
            override fun apply(step: CommandStep, less: Boolean) { other["0x216004b3"] = step.send }
        }.apply { other["0x216004b3"] = 22.0 }
        assertFalse(alien.go().ok)
        assertEquals(22.0, alien.other.getValue("0x216004b3"), 0.0)
    }

    @Test
    fun missingConditionsOrNeighbourSeatStopIt() {
        val cold = Unit1("seat.heat.fl", before = 0.0, positions = listOf(1.0, 2.0, 3.0)).apply { other[com.evolute.evodeck.core.climate.ClimateSignals.HV_STATE] = 0.0 }
        assertTrue(cold.go().reason!!.contains("заведите"))
        val vent = Unit1("seat.heat.fl", before = 0.0, positions = listOf(1.0, 2.0, 3.0)).apply { other["0x21400245"] = 2.0 }
        assertTrue(vent.go().reason!!.contains("выключите вентиляцию"))
        val auto = Unit1("climate.fan", before = 0.0, positions = listOf(2.0, 4.0)).apply { other.remove("0x214004b9") }
        assertTrue("AUTO неизвестен — тоже отказ", auto.go().reason!!.contains("AUTO"))
        for (u in listOf(cold, vent, auto)) assertTrue(u.sent.isEmpty())
        val wrong = object : Unit1("seat.heat.fl", before = 0.0, positions = listOf(1.0, 2.0, 3.0)) {
            override fun apply(step: CommandStep, less: Boolean) { super.apply(step, less); other["0x21400245"] = step.send }
        }
        wrong.go().let { assertTrue(it.reason!!, it.reason!!.contains("постороннее: DSM_LEFTVENTFUNCSTS")); assertEquals(true, it.restored) }
        // Тронулись между ступенями: дальше не идём, исходное вернули.
        val moving = object : Unit1("seat.heat.fl", before = 0.0, positions = listOf(1.0, 2.0, 3.0)) {
            override fun apply(step: CommandStep, less: Boolean) { super.apply(step, less); if (step.send == 2.0) block = "машина должна стоять: скорость 4" }
        }
        val r = moving.go()
        assertEquals("машина должна стоять: скорость 4", r.reason)
        assertEquals(true, r.restored)
        assertEquals(listOf(1.0, 2.0, 0.0), moving.sent.map { it.first })
    }
}
