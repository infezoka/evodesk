package com.evolute.evodeck.core.climate

import com.evolute.evodeck.core.learn.CommandStep
import com.evolute.evodeck.core.learn.LearnedSend
import com.evolute.evodeck.core.learn.WriteAllow
import com.evolute.evodeck.core.learn.WriteKind
import com.evolute.evodeck.core.learn.WriteSpec
import com.evolute.evodeck.core.learn.WriteVia
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Socket
import java.net.URLClassLoader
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
 * Настоящий `native/src/EvoHvacDaemon.java` с поддельными CarService и машиной: что демон пропускает по выученному номеру и как
 * возвращает исходное, если проверка оборвалась. JRE без компилятора — пропуск.
 */
class HvacDaemonLearnedTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val native = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "native/src") }.first { it.isDirectory }
    private val source = File(native, "EvoHvacDaemon.java").readText()
    private lateinit var loader: URLClassLoader
    private lateinit var car: Class<*>
    private var port = 0
    private val sockets = ArrayList<Socket>()

    // Номера 260717: подогрев водителя, его статус, AUTO, вентилятор, уставка.
    private val seat = 0x21400298
    private val seatRead = 0x2140024f
    private val auto = 0x21400369
    private val autoRead = 0x214004ca
    private val up = 0x2140036a
    private val down = 0x2140036b
    private val fanRead = 0x214004be
    private val temp = 0x21600532
    private val tempRead = 0x216004c4

    private val stubs = mapOf(
        "android/os/IBinder" to "public interface IBinder { }",
        "android/os/Binder" to "public class Binder implements IBinder { }",
        "android/os/DeadObjectException" to "public class DeadObjectException extends Exception { }",
        "android/os/Process" to "public class Process { public static int myPid() { return 1; } }",
        "android/os/ServiceManager" to "public class ServiceManager { public static IBinder getService(String n) { return new Binder(); } }",
        "android/system/ErrnoException" to "public class ErrnoException extends Exception { public int errno; }",
        "android/system/OsConstants" to "public class OsConstants { public static int EINTR, O_RDWR; }",
        "android/system/Os" to """public class Os { public static java.io.FileDescriptor open(String p, int f, int m) throws ErrnoException { throw new ErrnoException(); }
            public static int read(java.io.FileDescriptor fd, byte[] b, int o, int n) throws ErrnoException { return 0; } public static void mkfifo(String p, int m) throws ErrnoException { }
            public static class Stat { public int st_uid; } public static Stat stat(String p) throws ErrnoException { return new Stat(); } }""",
        "android/car/ICar" to """public interface ICar { android.os.IBinder getCarService(String n);
            class Stub { public static ICar asInterface(android.os.IBinder b) { return new Impl(); } }
            class Impl implements ICar { public android.os.IBinder getCarService(String n) { return new android.os.Binder(); } } }""",
        "android/car/hardware/property/ICarPropertyEventListener" to "public interface ICarPropertyEventListener { }",
        "android/car/hardware/CarPropertyValue" to """public class CarPropertyValue { public int id; public Object v; public CarPropertyValue(int i, int a, Object v) { id = i; this.v = v; }
            public Object getValue() { return v; } }""",
        "android/car/hardware/CarPropertyConfig" to """public class CarPropertyConfig { int id, access; public CarPropertyConfig(int id, int access) { this.id = id; this.access = access; }
            public int getPropertyId() { return id; } public int getAccess() { return access; } }""",
        "android/car/hardware/property/ICarProperty" to """public interface ICarProperty {
            class Stub { public static Object asInterface(android.os.IBinder b) { return new Impl(); } }
            class Impl { final int born = fake.Car.RESTARTS;
                void live() throws android.os.DeadObjectException { if (born != fake.Car.RESTARTS) throw new android.os.DeadObjectException(); }
                public java.util.List<android.car.hardware.CarPropertyConfig> getPropertyList() throws android.os.DeadObjectException { live(); return fake.Car.CONFIGS; }
                public android.car.hardware.CarPropertyValue getCarPropertyValue(int id, int area) throws android.os.DeadObjectException { live();
                    Object v = fake.Car.VALUES.get(id); if (v == null) throw new IllegalStateException("no value"); return new android.car.hardware.CarPropertyValue(id, area, v); }
                public void setProperty(android.car.hardware.CarPropertyValue v, ICarPropertyEventListener l) throws android.os.DeadObjectException { live(); fake.Car.set(v.id, v.v); } } }""",
        "fake/Car" to """public class Car { public static volatile int RESTARTS = 0;
            public static final java.util.List<android.car.hardware.CarPropertyConfig> CONFIGS = new java.util.concurrent.CopyOnWriteArrayList<>();
            public static final java.util.Map<Integer, Object> VALUES = new java.util.concurrent.ConcurrentHashMap<>();
            public static final java.util.List<String> WRITES = new java.util.concurrent.CopyOnWriteArrayList<>();
            static void add(int id, int access, Object v) { CONFIGS.add(new android.car.hardware.CarPropertyConfig(id, access)); if (v != null) VALUES.put(id, v); }
            static { add($seat, 2, null); add($seatRead, 1, 0); add($auto, 2, null); add($autoRead, 1, 0); add($up, 2, null); add($down, 2, null);
                add($fanRead, 1, 0); add($temp, 2, null); add($tempRead, 1, 22f); add(0x2140034e, 2, null); add(0x2140045a, 3, 1); }
            public static synchronized void set(int id, Object v) {
                WRITES.add("0x" + Integer.toHexString(id) + "=" + v);
                if (id == $seat) VALUES.put($seatRead, v);
                if (id == $temp) VALUES.put($tempRead, v);
                if (id == $auto && v.equals(1)) VALUES.put($autoRead, 1 - (Integer) VALUES.get($autoRead));
                if (id == $up && v.equals(1)) VALUES.put($fanRead, (Integer) VALUES.get($fanRead) + 1);
                if (id == $down && v.equals(1)) VALUES.put($fanRead, (Integer) VALUES.get($fanRead) - 1); } }""",
        // Обслуживание соединения — настоящее, меняем только порт и токен.
        "fake/Host" to """public class Host { public static int start(Class<?> d) throws Exception {
            java.lang.reflect.Field t = d.getDeclaredField("token"); t.setAccessible(true); t.set(null, "secret");
            java.lang.reflect.Method serve = d.getDeclaredMethod("serveClient", java.net.Socket.class); serve.setAccessible(true);
            java.net.ServerSocket s = new java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"));
            Thread th = new Thread(() -> { while (true) { try { java.net.Socket c = s.accept(); Thread w = new Thread(() -> { try { serve.invoke(null, c); } catch (Exception e) { } }); w.setDaemon(true); w.start(); }
                catch (Exception e) { return; } } }); th.setDaemon(true); th.start(); return s.getLocalPort(); } }"""
    )

    @Before
    fun start() {
        val javac = runCatching { Class.forName("javax.tools.ToolProvider").getMethod("getSystemJavaCompiler").invoke(null) }.getOrNull()
        assumeTrue("нужен JDK", javac != null)
        val files = stubs.map { (name, body) ->
            File(tmp.root, "src/$name.java").apply {
                parentFile!!.mkdirs()
                writeText("package ${name.substringBeforeLast('/').replace('/', '.')};\n$body\n")
            }
        } + File(native, "EvoHvacDaemon.java") + File(native, "EvoSelinuxHold.java")
        val run = Class.forName("javax.tools.JavaCompiler").methods.first { it.name == "run" && it.parameterCount == 4 && it.parameterTypes[0] == java.io.InputStream::class.java }
        val err = ByteArrayOutputStream()
        val out = File(tmp.root, "out").apply { mkdirs() }
        val args = listOf("-nowarn", "-encoding", "UTF-8", "-cp", out.path, "-d", out.path) + files.map { it.path }
        assertEquals(err.toString(), 0, run.invoke(javac, null, err, err, args.toTypedArray()) as Int)
        loader = URLClassLoader(arrayOf(out.toURI().toURL()), ClassLoader.getSystemClassLoader().parent)
        car = loader.loadClass("fake.Car")
        port = loader.loadClass("fake.Host").getMethod("start", Class::class.java).invoke(null, loader.loadClass("EvoHvacDaemon")) as Int
    }

    @After
    fun stop() {
        sockets.forEach { runCatching { it.close() } }
        if (::loader.isInitialized) loader.close()
    }

    private inner class Client(auth: Boolean = true) {
        val s = Socket("127.0.0.1", port).also { sockets += it; it.soTimeout = 10_000 }
        private val r = s.getInputStream().bufferedReader()
        init { if (auth) assertEquals("OK auth", ask("AUTH secret")) }
        fun ask(line: String): String { s.getOutputStream().run { write((line + "\n").toByteArray()); flush() }; return r.readLine().orEmpty() }
        fun ok(line: String) = ask(line).let { assertTrue("$line → $it", it.startsWith("OK")) }
        /** Сторож прежнего соединения освобождается, когда демон заметит обрыв; ждём этого, а не заданное время. */
        fun okWhenFree(line: String) {
            val end = System.nanoTime() + 10_000_000_000L
            var r = ask(line)
            while ("guard is busy" in r && System.nanoTime() < end) { Thread.sleep(20); r = ask(line) }
            assertTrue("$line → $r", r.startsWith("OK"))
        }
        fun refused(line: String, why: String) = ask(line).let { assertTrue("$line → $it", it.startsWith("ERR") && it.contains(why)) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun writes() = (car.getField("WRITES").get(null) as List<String>).toList()
    @Suppress("UNCHECKED_CAST")
    private fun value(id: Int) = (car.getField("VALUES").get(null) as Map<Int, Any>)[id]
    private fun hex(id: Int) = "0x" + Integer.toHexString(id)
    private fun await(what: String, ms: Long = 15_000, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!ok() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue("$what: ${writes()}", ok())
    }

    /** Без объявления номера, вне таблицы действий, чужим типом, доступом или значением не проходит ничего. */
    @Test
    fun onlyBoundIdsOfListedActionsAreWritten() {
        val c = Client()
        c.refused("l seat.heat.fl ${hex(seat)} 1", "not bound")
        for (a in listOf("body.lock", "body.window.fl", "light.rear_fog", "drive.mode", "custom.1", "climate.fan")) c.refused("b $a ${hex(seat)}", "action not allowed")
        c.refused("b seat.heat.fl ${hex(temp)}", "wrong type")
        c.refused("b climate.temp ${hex(seat)}", "wrong type")
        c.refused("b seat.heat.fl ${hex(seatRead)}", "not a command: access=1")
        c.refused("b seat.heat.fl 0x2140045a", "access=3")
        c.refused("b seat.heat.fl 0x21409999", "no such property")
        c.ok("b seat.heat.fl ${hex(seat)}")
        c.refused("b seat.heat.fr ${hex(seat)}", "is taken by seat.heat.fl")
        c.refused("l seat.heat.fl ${hex(auto)} 1", "not bound")
        c.refused("l seat.heat.fr ${hex(seat)} 1", "not bound")
        for (v in listOf("4", "-1", "press", "1.5", "")) c.ask("l seat.heat.fl ${hex(seat)} $v").let { assertTrue("$v → $it", it.startsWith("ERR")) }
        // Прежние строки со своим списком: выученный номер в него не попал.
        c.refused("s ${hex(seat)} 0 int 1", "not allowed")
        c.refused("p ${hex(auto)} 100", "not allowed")
        assertEquals(emptyList<String>(), writes())
        c.ok("l seat.heat.fl ${hex(seat)} 3")
        assertEquals(listOf("${hex(seat)}=3"), writes())
        // Без AUTH — ни одной новой строки; через FIFO их тоже нет.
        val stranger = Client(auth = false)
        assertEquals("ERR auth", stranger.ask("l seat.heat.fl ${hex(seat)} 1"))
        assertTrue(source.substringAfter("private static void readLoop()").substringBefore("private static void handle(").let { !it.contains("executeLearned") })
        assertEquals(1, writes().size)
    }

    @Test
    fun everyKindWritesItsOwnWay() {
        val c = Client()
        c.ok("b climate.auto ${hex(auto)}")
        c.ok("l climate.auto ${hex(auto)} press")
        assertEquals("нажатие и отпускание", listOf("${hex(auto)}=1", "${hex(auto)}=0"), writes())
        c.ok("b climate.temp ${hex(temp)}")
        c.ok("l climate.temp ${hex(temp)} 22.5")
        assertEquals("${hex(temp)}=22.5", writes().last())
        for (v in listOf("16.5", "32.5", "22.3", "NaN", "Infinity")) c.refused("l climate.temp ${hex(temp)} $v", "value not allowed")
        assertEquals(3, writes().size)
    }

    /** Связь пропала посреди проверки — исходное возвращает сам демон, причём клавишу жмёт, только если она не там. */
    @Test
    fun brokenTestIsPutBack() {
        Client().run {
            ok("b seat.heat.fl ${hex(seat)}")
            ok("w seat.heat.fl ${hex(seat)} ${hex(seatRead)} 0.0 0")
            ok("n")
            refused("l climate.auto ${hex(auto)} press", "not bound")
            ok("l seat.heat.fl ${hex(seat)} 3")
            s.close()
        }
        await("подогрев возвращён") { value(seatRead) == 0 }
        Client().run {
            ok("b climate.auto ${hex(auto)}")
            okWhenFree("w climate.auto ${hex(auto)} ${hex(autoRead)} 0.0 press")
            Client().refused("w climate.auto ${hex(auto)} ${hex(autoRead)} 0.0 press", "guard is busy")
            ok("l climate.auto ${hex(auto)} press")
            s.close()
        }
        await("AUTO возвращён") { writes().count { it == "${hex(auto)}=1" } == 2 && value(autoRead) == 0 }
        Client().run {
            ok("b climate.fan.up ${hex(up)}")
            refused("w climate.fan.up ${hex(up)} ${hex(fanRead)} 0.0 press", "wrong pair")
            ok("b climate.fan.down ${hex(down)}")
            okWhenFree("w climate.fan.up ${hex(up)} ${hex(fanRead)} 0.0 press ${hex(down)}")
            repeat(2) { ok("l climate.fan.up ${hex(up)} press") }
            assertEquals(2, value(fanRead))
            s.close()
        }
        await("вентилятор возвращён", 8_000) { value(fanRead) == 0 }
        assertEquals("ровно столько шагов вниз", 2, writes().count { it == "${hex(down)}=1" })
    }

    @Test
    fun confirmedOrUntouchedTestIsLeftAlone() {
        Client().run {
            ok("b climate.auto ${hex(auto)}")
            okWhenFree("w climate.auto ${hex(auto)} ${hex(autoRead)} 0.0 press")
            s.close()
        }
        Client().run {
            okWhenFree("w climate.auto ${hex(auto)} ${hex(autoRead)} 0.0 press")
            ok("l climate.auto ${hex(auto)} press")
            ok("l climate.auto ${hex(auto)} press")
            ok("w -")
            s.close()
        }
        Thread.sleep(2_500)
        assertEquals("только нажатия проверки", 2, writes().count { it == "${hex(auto)}=1" })
        Client().refused("w climate.auto ${hex(auto)} 0x21409999 0.0 press", "not readable")
    }

    /** CarService перезапустился: демон держит мёртвый binder, и `b` сам его не переоткроет — это делает приложение обычным чтением. */
    @Test
    fun declaringSurvivesCarServiceRestart() {
        fun restart() = car.getField("RESTARTS").run { setInt(null, getInt(null) + 1) }
        fun reply(text: String) = HvacDaemonClient.Reply(HvacWire.ok(text), HvacWire.error(text) ?: text)
        val c = Client()
        val bind = "b climate.auto ${hex(auto)}"
        c.ok(bind)
        restart()
        repeat(2) { c.refused(bind, "DeadObject") }
        var woken = 0
        assertTrue(HvacWire.declare(bind, { reply(c.ask(it)) }, { woken++; c.ask("g") }).ok)
        assertEquals(1, woken)
        assertTrue("чтение ничего не пишет", writes().isEmpty())
        // Объявлено раньше, а CarService перезапустился потом: запись переоткрывает binder сама и уходит один раз.
        restart()
        c.ok("l climate.auto ${hex(auto)} press")
        assertEquals(listOf("${hex(auto)}=1", "${hex(auto)}=0"), writes())
        // Настоящий отказ не повторяем.
        assertFalse(HvacWire.declare("b climate.auto ${hex(autoRead)}", { reply(c.ask(it)) }, { woken++ }).ok)
        assertEquals(1, woken)
    }

    /** Приложение молчит 6 с (зависло, выгружено) — то же самое, что обрыв. */
    @Test
    fun silenceIsABreak() {
        Client().run {
            ok("b seat.heat.fl ${hex(seat)}")
            ok("w seat.heat.fl ${hex(seat)} ${hex(seatRead)} 0.0 0")
            ok("l seat.heat.fl ${hex(seat)} 2")
        }
        await("возвращён сторожем", 20_000) { value(seatRead) == 0 }
    }

    /** Таблица демона и белый список приложения — одно и то же; статический список прежний. */
    @Test
    fun daemonTableMatchesTheAllowList() {
        val rows = Regex("new Learn\\(\"([\\w.]+)\", (\\w+), (\\d+)((?:, \\d+)*)\\)").findAll(source.substringAfter("Learn[] LEARN = {").substringBefore("};"))
            .associate { m -> m.groupValues[1] to Triple(m.groupValues[2], m.groupValues[3].toInt(), m.groupValues[4].split(", ").mapNotNull { it.toIntOrNull() }.toSet()) }
        fun row(s: WriteSpec): Map<String, Triple<String, Int, Set<Int>>> {
            val hold = if (s.action == "climate.ac") 300 else 1000
            return when (s.kind) {
                WriteKind.LEVELS -> mapOf(s.action to Triple("LEVEL", 0, (s.values + s.off).toSet()))
                WriteKind.KEY -> mapOf(s.action to Triple("KEY", hold, emptySet()))
                WriteKind.MODE -> mapOf(s.action to Triple("MODE", CarPropTransport.HOLD_MODE_MS, s.values.toSet()))
                WriteKind.STEPS -> listOf(".up", ".down").associate { s.action + it to Triple("KEY", CarPropTransport.HOLD_STEP_MS, emptySet<Int>()) }
                WriteKind.SETPOINT -> mapOf(s.action to Triple("TEMP", 0, emptySet()))
            }
        }
        val specs = WriteAllow.ALL.filter { it.via == WriteVia.HVAC_DAEMON }
        assertEquals(specs.map(::row).fold(emptyMap<String, Any>()) { a, b -> a + b }, rows)
        for (s in specs) for (less in listOf(false, true)) if (!less || s.downId != null)
            assertTrue(s.action, LearnedSend.of(s, s.refId, s.downId, CommandStep("", 1.0, 1.0), less).action in rows)
        val allowed = Regex("0x[0-9a-f]{8}").findAll(source.substringAfter("int[] ALLOWED = {").substringBefore("};")).map { it.value }.toList()
        assertEquals("статический список не расширен", 27, allowed.size)
        assertFalse(source.substringAfter("private static void requireAllowed(").substringBefore("}\n\n").contains("BOUND"))
    }
}
