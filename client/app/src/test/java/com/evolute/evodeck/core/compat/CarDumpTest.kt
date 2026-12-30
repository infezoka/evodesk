package com.evolute.evodeck.core.compat

import com.evolute.evodeck.core.ShellResult
import com.evolute.evodeck.core.compat.CarDump.Trouble
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Чтение списка свойств: что считать обрывом, что повторять и что писать в журнал (логи 26.12.2026, 21:23–22:06). */
class CarDumpTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    @After
    fun reset() {
        WriteGate.resetForTest()
        CarIds.resetForTest()
    }

    private class Table(version: String) {
        private val rows = CarDumpTest::class.java.getResource("/compat/props-$version.txt")!!.readText().lines()
            .filter { it.startsWith("0x") }.map { it.split(' ') }
        val names = rows.associate { it[0] to it[2] }
        val access = rows.filter { it[1] != "0" }.associate { it[0] to it[1].toInt() }
        val out = access.map { (id, a) -> "EVOCAR_DUMP id=$id type=class java.lang.Integer access=$a change=1 min=0 max=0 areas=[0]\nEVOCAR_VALUE id=$id area=0 value=1\n" }
    }

    private val old = Table("251231")
    private val new = Table("260717")
    private fun full(t: Table) = ShellResult(0, t.out.joinToString("") + "EVOCAR_DUMP_END\n")
    private fun cut(t: Table, n: Int, code: Int = 0) = ShellResult(code, t.out.take(n).joinToString(""))

    /** Ровно то, что было на машине: пустой evo.dex, код 134, ни одной строки. */
    private val aborted = ShellResult(134, "Aborted \n")
    private val binder = ShellResult(0, "EVOCAR_FAIL DeadObjectException: Transaction failed on small parcel; remote process probably died\n")

    private val log = ArrayList<String>()
    private var runs = 0
    private var repairs = 0
    private var windows = 0
    private val slept = ArrayList<Long>()

    private fun read(vararg answers: ShellResult, repaired: Boolean = true, windowed: ShellResult? = null, whole: Boolean = true): Result<String> {
        val queue = ArrayDeque(answers.toList())
        return runCatching {
            CarDump.read(whole, { runs++; queue.removeFirst() }, { repairs++; repaired }, { windows++; windowed ?: error("окно не нужно") }, { log += it }) { slept += it }
        }
    }

    private fun why(r: Result<String>) = r.exceptionOrNull()?.message ?: error("должно не получиться")

    @Test
    fun emptyDexIsRepairedAndNotCalledTruncated() {
        assertEquals(Trouble.DEX, CarDump.trouble(aborted))
        assertEquals(Trouble.DEX, CarDump.trouble(ShellResult(1, "java.lang.ClassNotFoundException: EvoCar")))
        val r = read(aborted, full(new))
        assertEquals(new.access.size, PropDump.parse(r.getOrThrow(), emptySet()).access.size)
        assertEquals(listOf(2, 1, 0), listOf(runs, repairs, windows))
        assertTrue(log.toString(), log[0].contains("код 134") && log[0].contains("evo.dex на устройстве пуст или повреждён"))
        assertTrue(log.none { "оборван" in it })
    }

    @Test
    fun deadDexEndsWithReasonAfterOneRepair() {
        assertTrue(why(read(aborted, repaired = false)).contains("переложить не удалось"))
        assertEquals(1, runs)
        assertTrue(why(read(aborted, aborted)).contains("хотя evo.dex цел"))
        assertEquals("не по кругу", 3, runs)
    }

    @Test
    fun truncatedListIsReadAgainOnce() {
        val half = old.access.size / 2
        assertEquals(full(old).output, read(cut(old, half), full(old)).getOrThrow())
        assertEquals(listOf(CarDump.RETRY_MS), slept)
        assertTrue(log.single(), log.single().contains("оборван на $half"))
        val w = why(read(cut(old, half), cut(old, 10)))
        assertTrue(w, w.contains("оборван на 10"))
        assertEquals(4, runs)
    }

    @Test
    fun everyFailureHasItsOwnWords() {
        val timeout = cut(new, 30, code = 137)
        val none = ShellResult(0, "EVOCAR_DUMP none\nEVOCAR_DUMP_ENDED\n")
        assertTrue(why(read(timeout, timeout)).contains("не уложился в срок и остановлен, успел прочитать свойств: 30"))
        assertTrue(why(read(none, none)).contains("ещё не готов"))
        assertTrue(why(read(ShellResult(0, ""), ShellResult(0, ""))).contains("ничего не вывел (код 0)"))
        assertTrue(why(read(ShellResult(0, "EVOCAR_FAIL no property service"))).contains("no property service"))
        assertEquals("обрыв с кодом 134 после первых строк — не пустой evo.dex", Trouble.CUT, CarDump.trouble(cut(new, 5, code = 134)))
        assertNull("полный список годится при любом коде", CarDump.trouble(full(new).copy(exitCode = 137)))
    }

    /** Каждое окно снимает SELinux для всей системы: одно на чтение, и после него обрыв не повторяем. */
    @Test
    fun binderRefusalTakesOneWindow() {
        assertEquals(full(new).output, read(binder, windowed = full(new)).getOrThrow())
        assertEquals(listOf(1, 1), listOf(runs, windows))
        assertTrue(why(read(binder, windowed = cut(new, 40))).contains("оборван на 40"))
        assertTrue(why(read(binder, windowed = binder)).contains("SELinux не пустил"))
        assertEquals(3, windows)
        assertTrue("обрыв, затем отказ", read(cut(new, 3), binder, windowed = full(new)).isSuccess)
        assertEquals(4, windows)
    }

    /** Одно значение: отказ машины — тоже ответ, разбирает его тот, кто спросил. */
    @Test
    fun singleValueIsReturnedAsIs() {
        val v = ShellResult(0, "EVOCAR_VALUE id=0x21400149 area=0 value=3\n")
        assertEquals(v.output, read(v, whole = false).getOrThrow())
        val f = ShellResult(0, "EVOCAR_FAIL no such property\n")
        assertEquals(f.output, read(f, whole = false).getOrThrow())
        assertEquals("после починки", v.output, read(aborted, v, whole = false).getOrThrow())
    }

    // ---- решение о записи ----

    /** Пакет 22:07: таблица имён есть, `EvoCar` не запускался. Запись закрыта по таблице, а журнал говорит почему и чего не хватает. */
    @Test
    fun journalOf260717WithoutListAndStream() {
        WriteGate.onNames(new.names)
        var d = WriteGate.describe()
        assertTrue(d, d.startsWith("запись в машину по ID: закрыта (имена=OTHER свойства=- поток=-): "))
        assertTrue(d, d.contains("по таблице имён номера другие"))
        assertTrue(d, d.contains("по списку свойств неизвестно, ещё не прочитан") && d.contains("по потоку неизвестно, данных от машины ещё нет"))
        WriteGate.onPropsFailed()
        d = WriteGate.describe()
        assertTrue(d, d.contains("прочитать не удалось"))
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
    }

    private fun apply(t: Table): CompatProfile {
        CarIds.use(t.names, access = t.access.keys)
        val store = CompatStore(tmp.newFolder())
        val (p, _) = store.sync(Firmware("SAI_OS/F515/F515:11/RQ3A.211001.002/291:user/test-keys", emptyMap()), "t") { t.names }
        val known = ReferenceNames.NAMES.keys.let { ours -> ours + ours.mapNotNull(CarIds.current::actual) }
        val next = store.apply(p, PropDump.parse(full(t).output, known), emptySet(), 1L).first
        WriteGate.onProps(next.presentIds, store.access().keys)
        val stream = ReferenceNames.NAMES.keys
        WriteGate.onLive(stream, stream.mapNotNullTo(HashSet(), CarIds.current::actual))
        return next
    }

    /** Перевод по именам делал список и поток 260717 «своими» (`свойства=SAME поток=SAME`): теперь судим по номерам машины. */
    @Test
    fun translated260717IsOtherByEverySource() {
        assertEquals(new.access.size, apply(new).propCount)
        // Даже без таблицы имён эти два признака запись не откроют.
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
        CarIds.resetForTest()
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
        WriteGate.onNames(new.names)
        val d = WriteGate.describe()
        assertTrue(d, d.contains("(имена=OTHER свойства=OTHER поток=OTHER)"))
    }

    @Test
    fun verified251231StaysOpen() {
        assertEquals(old.access.size, apply(old).propCount)
        assertNull("и без таблицы", WriteGate.refusal())
        WriteGate.onNames(old.names)
        val d = WriteGate.describe()
        assertTrue(d, d.contains("разрешена (имена=SAME свойства=SAME поток=SAME)"))
    }

    @Test
    fun machineNumbersCanOnlyClose() {
        val ours = CarLayout.REFERENCE.toSet()
        WriteGate.onProps(emptySet(), ours)
        assertEquals("наших сигналов не нашли — чужим списком не открываем", WriteGate.UNKNOWN, WriteGate.refusal())
        WriteGate.onProps(setOf("0x21400001"), ours)
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
    }

    // ---- пакет логов ----

    @Test
    fun packageTellsAboutEmptyDex() {
        val n = CarDump.note("=== evo.dex\nevo.dex size=0 marker=abc-136\n=== evodeck files\n", "запись закрыта", "код 134")
        assertTrue(n, n.contains("запись закрыта") && n.contains("не удалась: код 134"))
        assertTrue(n, n.contains("evo.dex ПУСТ, хотя отметка версии стоит"))
        assertTrue(CarDump.note("evo.dex size= marker=\n", "", "").contains("evo.dex нет на устройстве:"))
        assertFalse(CarDump.note("evo.dex size=122000 marker=abc-137\n", "g", "").contains("evo.dex"))
    }

    @Test
    fun checkIsRepeatedLongerThanFiveMinutes() {
        assertTrue(CompatRuntime.AUTO_PAUSES_MIN.sum() >= 60 && CompatRuntime.AUTO_PAUSES_MIN.size <= 6)
    }
}
