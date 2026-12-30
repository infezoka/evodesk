package com.evolute.evodeck.core.learn

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Настоящий `native/src/EvoCar.java` отдельным процессом: вместо Android и CarService — заглушки, разговор ведёт
 * настоящий [LearnLink]. Поведение CarService задают файлы в рабочем каталоге. JRE без компилятора — пропуск.
 */
class EvoCarServeLearnTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val source = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "native/src/EvoCar.java") }.first { it.isFile }
    private val processes = ArrayList<Process>()

    private val stubs = mapOf(
        "android/os/IBinder" to "public interface IBinder { boolean isBinderAlive(); }",
        "android/os/IInterface" to "public interface IInterface { IBinder asBinder(); }",
        "android/os/Binder" to "public class Binder implements IBinder { public boolean isBinderAlive() { return !new java.io.File(\"dead\").exists(); } }",
        "android/os/DeadObjectException" to "public class DeadObjectException extends Exception { public DeadObjectException(String s) { super(s); } }",
        "android/os/SystemClock" to "public class SystemClock { public static long elapsedRealtime() { return System.nanoTime() / 1000000; } public static long uptimeMillis() { return elapsedRealtime(); } }",
        "android/os/Process" to "public class Process { public static int myPid() { return (int) ProcessHandle.current().pid(); } }",
        "android/os/ServiceManager" to "public class ServiceManager { public static IBinder getService(String n) { return new Binder(); } }",
        "android/car/ICar" to """public interface ICar { android.os.IBinder getCarService(String n) throws Exception;
            class Stub { public static ICar asInterface(android.os.IBinder b) { return new Impl(); } }
            class Impl implements ICar { public android.os.IBinder getCarService(String n) throws Exception {
                if (new java.io.File("denied").exists()) throw new android.os.DeadObjectException("Transaction failed on small parcel; remote process probably died");
                return new android.os.Binder(); } } }""",
        "android/car/hardware/property/ICarPropertyEventListener" to "public interface ICarPropertyEventListener { }",
        "android/car/hardware/CarPropertyValue" to "public class CarPropertyValue { Object v; public CarPropertyValue(int i, int a, Object v) { this.v = v; } public Object getValue() { return v; } }",
        "android/car/hardware/CarPropertyConfig" to """public class CarPropertyConfig { int id; public CarPropertyConfig(int id) { this.id = id; }
            public int getPropertyId() { return id; } public int getAccess() { return 1; } public int getChangeMode() { return 1; }
            public int[] getAreaIds() { return id % 2 == 0 ? new int[0] : new int[]{1, 4}; } }""",
        "android/car/hardware/property/ICarProperty" to """public interface ICarProperty {
            class Stub { public static Object asInterface(android.os.IBinder b) { return new Impl(b); } }
            class Impl implements android.os.IInterface { final android.os.IBinder b; public Impl(android.os.IBinder b) { this.b = b; }
                public android.os.IBinder asBinder() { return b; }
                public java.util.List<android.car.hardware.CarPropertyConfig> getPropertyList() throws Exception {
                    new java.io.File("lists").createNewFile(); java.nio.file.Files.write(java.nio.file.Paths.get("lists"), new byte[]{1}, java.nio.file.StandardOpenOption.APPEND);
                    java.util.ArrayList<android.car.hardware.CarPropertyConfig> l = new java.util.ArrayList<>();
                    for (int i = 0; i < 400; i++) l.add(new android.car.hardware.CarPropertyConfig(0x21400000 + i)); return l; }
                public android.car.hardware.CarPropertyValue getCarPropertyValue(int id, int area) throws Exception {
                    while (new java.io.File("hang").exists()) Thread.sleep(20);
                    if (id == 0x21400007) throw new IllegalStateException("no value");
                    return new android.car.hardware.CarPropertyValue(id, area, id % 3 == 0 ? (Object) (id * 0.5f) : (Object) (id + area)); }
                public void setProperty(android.car.hardware.CarPropertyValue v, android.car.hardware.property.ICarPropertyEventListener l) throws Exception {
                    new java.io.File("written").createNewFile(); } } }"""
    )

    @Before
    fun compile() {
        // javax.tools нет в android boot classpath компиляции тестов — только через reflection.
        val javac = runCatching { Class.forName("javax.tools.ToolProvider").getMethod("getSystemJavaCompiler").invoke(null) }.getOrNull()
        assumeTrue("нужен JDK", javac != null)
        val files = stubs.map { (name, body) ->
            File(tmp.root, "src/$name.java").apply {
                parentFile!!.mkdirs()
                writeText("package ${name.substringBeforeLast('/').replace('/', '.')};\n$body\n")
            }
        } + source
        val run = Class.forName("javax.tools.JavaCompiler").methods.first {
            it.name == "run" && it.parameterCount == 4 && it.parameterTypes[0] == java.io.InputStream::class.java
        }
        val err = ByteArrayOutputStream()
        val out = File(tmp.root, "out").apply { mkdirs() }
        // Пустой classpath: рядом не должно оказаться android.jar с методами-заглушками.
        val args = listOf("-nowarn", "-encoding", "UTF-8", "-cp", out.path, "-d", out.path) + files.map { it.path }
        assertEquals(err.toString(), 0, run.invoke(javac, null, err, err, args.toTypedArray()) as Int)
    }

    @After
    fun stop() = processes.forEach {
        // Дождаться: пока процесс жив, Windows не даст удалить его каталог.
        it.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
    }

    private fun flag(name: String) = File(tmp.root, name)

    private fun evoCar(vararg args: String): Process {
        val java = File(System.getProperty("java.home"), "bin/java").path
        return ProcessBuilder(listOf(java, "-Dfile.encoding=UTF-8", "-cp", File(tmp.root, "out").path, "EvoCar") + args)
            .directory(tmp.root).start().also { processes += it }
    }

    private fun pipe(p: Process) = object : LearnPipe {
        private val buf = ByteArray(700)
        override fun write(text: String) = p.outputStream.run { write(text.toByteArray()); flush() }
        override fun read(): LearnPipe.Chunk? = p.inputStream.read(buf).let { if (it < 0) null else LearnPipe.Chunk(false, buf.copyOf(it)) }
        override fun kill(pid: Int) { p.destroyForcibly() }
        override fun close() = p.outputStream.close()
    }

    private fun Process.ends(sec: Long = 20) = waitFor(sec, TimeUnit.SECONDS)

    /**
     * Причина обрыва. Процесс уже завершился, но записывает её поток чтения, когда дойдёт до конца вывода: проверка сразу
     * после `waitFor` иногда успевала раньше него.
     */
    private fun LearnLink.endReason(): String {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (end == null && System.nanoTime() < until) Thread.sleep(5)
        return end ?: throw AssertionError("связь не заметила конца процесса")
    }

    @Test
    fun sessionSnapshotsAreTheSameAsSingleDump() = runBlocking {
        val single = evoCar("dump").inputStream.bufferedReader().readText()
        assertTrue(single, single.contains("EVOCAR_VALUE_ERROR id=0x21400007") && single.trimEnd().endsWith("EVOCAR_DUMP_END"))
        flag("lists").delete()

        val p = evoCar("serve", "learn")
        val l = LearnLink(pipe(p), pingMs = 5L).also { it.start() }
        l.awaitReady(READY_MS)
        repeat(3) { assertEquals("снимок $it", single.replace("\r\n", "\n"), l.ask("dump", 10_000)) }
        assertEquals("EVOCAR_VALUE id=0x21400001 area=4 value=${0x21400001 + 4}\n", l.ask("get 0x21400001 4", 5_000))
        assertEquals("список свойств взят один раз, пока открыто окно", 1L, flag("lists").length())
        LearnSnapshot.parse(l.ask("dump", 10_000), 1L).run { assertTrue("$values", values.size > 400) }
        l.close()
        assertTrue("после закрытия процесса нет", p.ends())
        assertTrue(l.end!!, l.end!!.contains("закрыт"))
    }

    /** Режим обучения писать не умеет: ни прямой командой, ни чужим синтаксисом. */
    @Test
    fun learnModeCannotWrite() = runBlocking {
        val p = evoCar("serve", "learn")
        val l = LearnLink(pipe(p)).also { it.start() }
        l.awaitReady(READY_MS)
        for (cmd in listOf("set 0x214002e1 0 int 1", "set", "watchdog 1000", "get", "dump now"))
            assertTrue(cmd, failure { l.ask(cmd, 5_000) }.contains("usage"))
        l.close()
        assertTrue(p.ends())
        assertFalse(flag("written").exists())
        val body = source.readText().substringAfter("private static void serveLearn(").substringBefore("private static long seconds(")
        for (w in listOf("setProp", "parseValue", "setPropLive")) assertFalse(w, body.contains(w))
        // Прежний serve не изменился: он пишет по команде и гасит за собой ПТФ.
        val old = evoCar("serve")
        old.outputStream.run { write("set 0x214002e1 0 int 1\nquit\n".toByteArray()); flush() }
        val out = old.inputStream.bufferedReader().readText()
        assertTrue(out, out.startsWith("EVOCAR_READY") && out.contains("EVOCAR_SET") && out.contains("EVOCAR_OFF_ON_EXIT"))
        assertTrue(flag("written").exists())
    }

    /** Мост с выученным номером: пишет только его, только 1/2, и гасит при обрыве именно его. */
    @Test
    fun serveWithLearnedNumberWritesNothingElse() {
        fun run(vararg args: String, text: String): String {
            val p = evoCar(*args)
            p.outputStream.run { write(text.toByteArray()); flush() }
            p.outputStream.close()
            return p.inputStream.bufferedReader().readText()
        }
        val out = run("serve", "0x21400600", text = "set 0x214002e1 0 int 1\nset 0x21400600 0 int 3\nset 0x21400600 4 int 1\nset 0x21400600 0 float 1\n")
        assertTrue(out, out.startsWith("EVOCAR_READY fog=0x21400600"))
        assertEquals(out, 4, out.split("EVOCAR_FAIL").size - 1)
        assertFalse(flag("written").exists())
        assertFalse("ничего не включали — нечего гасить", out.contains("EVOCAR_OFF_ON_EXIT"))
        val lit = run("serve", "0x21400600", text = "set 0x21400600 0 int 1\n")
        assertTrue(lit, lit.contains("EVOCAR_SET id=0x21400600 area=0 value=1") && lit.contains("EVOCAR_OFF_ON_EXIT"))
        assertTrue(flag("written").exists())
        assertTrue("номер другого типа", run("serve", "0x21600600", text = "").contains("EVOCAR_USAGE"))
    }

    /** Клиент пропал: закрытый stdin и молчание завершают процесс, даже застрявший в binder. */
    @Test
    fun processDoesNotOutliveTheClient() = runBlocking {
        flag("hang").createNewFile()
        val eof = evoCar("serve", "learn")
        val a = LearnLink(pipe(eof)).also { it.start() }
        a.awaitReady(READY_MS)
        assertTrue(failure { a.ask("dump", 300) }.contains("не ответила"))
        eof.outputStream.close()
        assertTrue("закрытый stdin", eof.ends())

        val idle = evoCar("serve", "learn", "100", "1")
        val b = LearnLink(pipe(idle)).also { it.start() }
        // Секунда идёт от запуска: на занятой машине процесс может выйти и до READY, и до команды. Причина та же.
        failure { b.awaitReady(READY_MS); b.ask("dump", 20_000) }
        assertTrue("молчание клиента", idle.ends())
        assertTrue(b.endReason(), b.endReason().contains("EVOCAR_BYE idle"))

        val limit = evoCar("serve", "learn", "2", "60")
        val c = LearnLink(pipe(limit), pingMs = 100L).also { it.start() }
        failure { c.awaitReady(READY_MS); c.ask("dump", 20_000) }
        assertTrue("срок сеанса, хотя клиент жив", limit.ends())
        assertTrue(c.endReason(), c.endReason().contains("EVOCAR_BYE limit"))
    }

    @Test
    fun unreadOutputDoesNotKeepTheProcess() {
        val p = evoCar("serve", "learn")
        // Никто не читает: запись снимков упрётся в полный канал и будет держать System.out.
        p.outputStream.run { write((1..20).joinToString("") { "$it dump\n" }.toByteArray()); flush() }
        Thread.sleep(1_500)
        assertTrue(p.isAlive)
        p.outputStream.close()
        assertTrue(p.ends())
    }

    @Test
    fun restartedCarServiceIsNotASnapshot() = runBlocking {
        val p = evoCar("serve", "learn")
        val l = LearnLink(pipe(p)).also { it.start() }
        l.awaitReady(READY_MS)
        flag("dead").createNewFile()
        assertTrue(failure { l.ask("dump", 10_000) }.contains("car_service restarted"))
        flag("dead").delete()
        assertTrue("binder взят заново", l.ask("dump", 10_000).contains("EVOCAR_DUMP_END"))
        flag("dead").createNewFile()
        flag("denied").createNewFile()
        failure { l.ask("dump", 10_000) }
        assertTrue("новый binder не дали — выход, а не пустые снимки", p.ends())
        assertTrue(l.endReason().isNotEmpty())
    }

    @Test
    fun deniedBinderIsReportedAndExits() = runBlocking {
        flag("denied").createNewFile()
        val p = evoCar("serve", "learn")
        val why = failure { LearnLink(pipe(p)).also { it.start() }.awaitReady(READY_MS) }
        assertTrue(why, com.evolute.evodeck.core.SelinuxWindowPolicy.binderFail(why))
        assertTrue(p.ends())
    }

    private companion object {
        /** Запуск JVM под нагрузкой: только предел ожидания, в обычном прогоне — доли секунды. */
        const val READY_MS = 30_000L
    }
}
