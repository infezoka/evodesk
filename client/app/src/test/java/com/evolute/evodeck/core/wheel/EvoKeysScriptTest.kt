package com.evolute.evodeck.core.wheel

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Настоящий evo-keys-apply.sh с настоящими процессами; помощника изображает заглушка app_process: читает
 * `enabled`/`agent.pid` и пишет `agent.log`, как EvoKeys. Только Linux: скрипт ищет помощника через `pgrep`, а в Git для Windows его нет, и
 * процессы Git Bash не видны ни Java, ни `/proc` системы. Подмена `pgrep` заглушкой проверяла бы саму заглушку.
 */
class EvoKeysScriptTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val sh = System.getenv("EVODECK_SH") ?: "/bin/sh"
    private fun f(n: String) = File(tmp.root, n)

    @Before
    fun setUp() {
        assumeTrue("нужен Linux с pgrep: в Git Bash его нет (docs/TESTING.md)", File("/proc/self/cmdline").exists() && File("/usr/bin/pgrep").exists() && File(sh).exists())
        val assets = listOf(File("src/main/assets/evodeck"), File("client/app/src/main/assets/evodeck")).first { it.isDirectory }
        listOf("apply", "bin", "keys", "base", "pids", "holds").forEach { f(it).mkdirs() }
        val root = tmp.root.path
        f("apply/evo-common.sh").writeText(
            File(assets, "evo-common.sh").readText().replace("BASE=/data/local/tmp/evodeck", "BASE=$root/base")
                .replace("PIDS=/dev/evodeck\n", "PIDS=$root/pids\n").replace("HOLDS=/dev/evodeck-hold", "HOLDS=$root/holds")
        )
        f("apply/evo-keys-apply.sh").writeText(
            File(assets, "evo-keys-apply.sh").readText().replace("/system/bin/sh -c", "/bin/sh -c")
        )
        f("apply/evo.dex").writeText("x")
        fun bin(n: String, t: String) = f("bin/$n").apply { writeText("#!/bin/sh\n$t\n"); setExecutable(true) }
        bin("runcon", "shift; exec \"\$@\"")
        bin("setsid", "exec \"\$@\"")
    }

    /** [marker] = false — помощник не смог записать agent.pid (EACCES). */
    private fun agent(body: String, marker: Boolean = true) = f("bin/app_process").apply {
        writeText(
            "#!/bin/sh\nK=${f("keys").path}\n$body\necho ${WheelAgentSync.AGENT_VERSION} > \$K/agent.version\n" +
                (if (marker) "echo \$\$ > \$K/agent.pid; " else "echo '1 write error agent.pid: EACCES' >> \$K/agent.log; ") + "echo \"1 start pid=\$\$\" >> \$K/agent.log\n" +
                "[ \"\$(cat \$K/enabled)\" = on ] || { echo '2 enabled != on, exit' >> \$K/agent.log; exit 0; }\n" +
                "echo \"2 installed pid=\$\$ V\" >> \$K/agent.log\n" +
                "while [ \"\$(cat \$K/enabled)\" = on ]; do sleep 0.2; done\n"
        )
        setExecutable(true)
    }

    private fun start(cmd: String): Process = ProcessBuilder(sh, f("apply/evo-keys-apply.sh").path, cmd).apply {
        environment()["PATH"] = f("bin").path + ":" + System.getenv("PATH")
        environment()["EVO_KEYS_DIR"] = f("keys").path
        redirectErrorStream(true)
        redirectOutput(File.createTempFile("out", ".txt", tmp.root))
    }.start()

    private fun run(vararg cmd: String): Pair<Int, String> {
        val out = File.createTempFile("run", ".txt", tmp.root)
        val p = ProcessBuilder(sh, f("apply/evo-keys-apply.sh").path, *cmd).apply {
            environment()["PATH"] = f("bin").path + ":" + System.getenv("PATH")
            environment()["EVO_KEYS_DIR"] = f("keys").path
            redirectErrorStream(true)
            redirectOutput(out)
        }.start()
        assertTrue("скрипт завис", p.waitFor(60, TimeUnit.SECONDS))
        return p.exitValue() to out.readText().trim()
    }

    private fun log() = f("keys/agent.log").readText()
    private fun enabled() = f("keys/enabled").readText().trim()
    private fun alive(): List<String> =
        ProcessBuilder("pgrep", "-f", f("bin/app_process").path).start().inputStream.bufferedReader().readLines()

    @After
    fun tearDown() {
        if (f("apply/evo-keys-apply.sh").exists()) run("off")
    }

    /** 23.12.2026: старый скрипт ждал 8 с, писал enabled=off, и медленно стартовавший помощник выходил. */
    @Test
    fun slowHelperIsWaitedForAndStaleMarkerIsSilent() {
        agent("sleep 9")
        f("keys/agent.pid").writeText("999999\n")
        val (code, out) = run("on")
        assertEquals(out, 0, code)
        assertTrue(out, out.startsWith("APPLY_OK evo-keys on pid="))
        assertEquals("ни строки кроме итога", 1, out.lines().size)
        assertEquals("on", enabled())
        assertEquals(1, alive().size)
        assertEquals("on", f("apply/status-evo_keys").readText().trim())
        assertTrue(log(), log().contains("agent.pid=999999 is stale"))
        assertTrue("лок снят", f("holds").list()!!.isEmpty())
    }

    @Test
    fun crashIsRetriedOnceAndReasonIsReported() {
        agent("echo 'input service missing'; exit 1")
        val (code, out) = run("on")
        assertEquals(1, code)
        assertTrue(out, out.startsWith("APPLY_FAIL evo-keys not started after 2 tries") && out.contains("input service missing"))
        assertTrue(log(), log().contains("launch try=2") && log().contains("FAILED"))
        assertFalse(f("apply/status-evo_keys").exists())
    }

    @Test
    fun secondCallerDoesNotRestartFreshHelper() {
        agent("sleep 2")
        val first = start("on")
        // Первый уже запускает помощника, но ещё не дождался его: ровно тот момент, который проверяем.
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!f("keys/agent.log").isFile || "launch try=" !in log()) {
            assertTrue("первый запуск не начался", System.nanoTime() < until && first.isAlive)
            Thread.sleep(20)
        }
        val (code, out) = run("on")
        assertTrue(first.waitFor(60, TimeUnit.SECONDS))
        assertEquals(0, first.exitValue())
        assertEquals(0, code)
        assertTrue(out, out.contains("уже запущен"))
        assertEquals(1, log().lines().count { "launch try=" in it })
        assertEquals(1, alive().size)
        assertFalse(log(), log().contains("enabled != on"))
    }

    @Test
    fun deadHolderDoesNotBlock() {
        agent("")
        f("holds/evo-keys.lock").mkdirs()
        f("holds/evo-keys.lock/pid").writeText("999999\n")
        assertEquals(0, run("on").first)
        val (code, out) = run("off")
        assertEquals(0, code)
        assertEquals("APPLY_OK evo-keys off", out)
        assertTrue(alive().isEmpty())
        assertEquals("off", enabled())
    }

    @Test
    fun oldInstalledLineWithSamePidIsNotTrusted() {
        // После ребута pid тот же, что в прошлый раз, а в журнале — прошлая загрузка.
        agent("echo \"0 installed pid=\$\$ OLD\" > \$K/old; sleep 1")
        f("keys/agent.log").writeText((1..200_00 step 1).take(3000).joinToString("\n") { "0 installed pid=$it OLD" } + "\n")
        val (_, out) = run("on")
        assertFalse(out, out.contains("OLD"))
    }

    private fun probe(): WheelApply.Probe {
        val p = ProcessBuilder(sh, "-c", WheelApply.PROBE_CMD).apply { environment()["EVO_KEYS_DIR"] = f("keys").path }.start()
        return WheelApply.parse(p.inputStream.bufferedReader().readText())
    }

    @Test
    fun repeatedOnKeepsLiveHelper() {
        agent("")
        assertEquals(0, run("on", "guard-ensure").first)
        val pid = alive().single()
        val (code, out) = run("on", "ui")
        assertEquals(0, code)
        assertEquals("APPLY_OK evo-keys on pid=$pid уже запущен", out)
        assertEquals(listOf(pid), alive())
        assertEquals(1, log().lines().count { "launch try=" in it })
        assertEquals(pid, f("keys/agent.pid").readText().trim())
    }

    /** 23.12.2026 15:02:10: EACCES на agent.pid, запуск признавался неудачным. */
    @Test
    fun markerIsWrittenByScriptWhenHelperCannot() {
        agent("", marker = false)
        val (code, out) = run("on")
        assertEquals(out, 0, code)
        val pid = alive().single()
        assertEquals(pid, f("keys/agent.pid").readText().trim())
        assertEquals(WheelApply.Probe(WheelApply.State.ALIVE, pid), probe())
    }

    @Test
    fun lostMarkerIsRestoredWithoutRestart() {
        agent("")
        run("on")
        val pid = alive().single()
        f("keys/agent.pid").writeText("")
        assertEquals("жив и без маркера", WheelApply.Probe(WheelApply.State.ALIVE, pid), probe())
        assertEquals(0, run("on").first)
        assertEquals(listOf(pid), alive())
        assertEquals(pid, f("keys/agent.pid").readText().trim())
        assertTrue(log(), log().contains("marker restored pid=$pid"))
    }

    /** Маршрут 231 в dump input_policy: [on] — сцена 517 на кнопке. */
    private fun route(on: Boolean) =
        "Dump HardKeyService:\n    binder b\n        mCallbackList index: 0, list.sceneType: 517\n" +
            "    mKeycodeMap.keycode: 164\n        mKeycodeMap index: 0,listKey.sceneType: 517,getPriority: 1\n" +
            "    mKeycodeMap.keycode: 231\n        mKeycodeMap index: 1,listKey.sceneType: 508,getPriority: 12,getPolicy: 2\n" +
            (if (on) "        mKeycodeMap index: 0,listKey.sceneType: 517,getPriority: 12,getPolicy: 2\n" else "") +
            "    mKeyLongPressMap.keycode: 231\n        mKeyLongPressMap index: 0,listKey.sceneType: 517,getPriority: 12\n"

    /** [detached] — помощник снял Sera; её процесс изображает sleep, новый запуск «возвращает» сцену. */
    private fun sera(detached: Boolean): Process {
        val p = ProcessBuilder("/bin/sh", "-c", "echo \$\$ > '${f("sera.pid").path}'; exec sleep 60").start()
        while (f("sera.pid").takeIf { it.isFile }?.readText()?.trim().isNullOrEmpty()) Thread.sleep(20)
        val pid = f("sera.pid").readText().trim()
        f("dump").writeText(route(on = !detached))
        f("dump.on").writeText(route(on = true))
        fun bin(n: String, t: String) = f("bin/$n").apply { writeText("#!/bin/sh\n$t\n"); setExecutable(true) }
        val d = f("dump").path
        bin("dumpsys", "kill -0 $pid 2>/dev/null && cat $d || cat $d.on")
        bin("pidof", "kill -0 $pid 2>/dev/null && echo $pid || echo 1")
        return p
    }

    @Test
    fun offReturnsVoiceKeyToSera() {
        agent("")
        val p = sera(detached = true)
        try {
            assertEquals(0, run("on").first)
            f("keys/voice").writeText("sera=off want=off pid=1 by=dump\n")
            assertTrue("on Sera не трогает", p.isAlive)
            assertEquals(0 to "APPLY_OK evo-keys off; Sera перезапущена, кнопка голоса снова её", run("off"))
            assertTrue("процесс Sera перезапущен", p.waitFor(5, TimeUnit.SECONDS))
            val until = System.currentTimeMillis() + 15_000
            while ("voice key state=on" !in log() && System.currentTimeMillis() < until) Thread.sleep(200)
            assertTrue(log(), "voice key state=on" in log())
        } finally {
            p.destroyForcibly()
        }
    }

    @Test
    fun offLeavesSeraAloneWhenItIsOnTheKey() {
        agent("")
        val p = sera(detached = false)
        try {
            run("on")
            assertEquals(0 to "APPLY_OK evo-keys off", run("off"))
            assertTrue(p.isAlive)
            // Маршрут не прочитать, а помощник Sera снимал: честно говорим про перезагрузку.
            f("bin/dumpsys").writeText("#!/bin/sh\nexit 1\n")
            f("keys/voice").writeText("sera=off want=off\n")
            assertTrue(run("off").second.contains("после перезагрузки ГУ"))
            assertTrue(p.isAlive)
        } finally {
            p.destroyForcibly()
        }
    }

    /** Смена получателя и повторные `on` штатного помощника не касаются: ни процесса, ни прав, ни системных настроек. */
    @Test
    fun onNeverTouchesAssistant() {
        agent("")
        val p = sera(detached = true)
        try {
            val calls = f("calls")
            for (n in listOf("cmd", "am", "pm", "appops", "settings", "service")) f("bin/$n").apply {
                writeText("#!/bin/sh\necho \"$n \$*\" >> '${calls.path}'\n"); setExecutable(true)
            }
            for (active in listOf("231 nosera bcast", "231:S bcast")) {
                f("keys/active").writeText("$active\n")
                assertEquals(0, run("on", "ui").first)
                assertEquals(0, run("apply", "boot").first)
                assertEquals("скрипт список кнопок не переписывает", "$active\n", f("keys/active").readText())
            }
            assertTrue(p.isAlive)
            assertFalse(calls.exists())
        } finally {
            p.destroyForcibly()
        }
    }

    @Test
    fun outdatedHelperIsStillRestarted() {
        agent("")
        run("on")
        val old = alive().single()
        f("keys/agent.version").writeText("EVO_KEYS_AGENT_VERSION=j5\n")
        assertEquals(0, run("on").first)
        assertFalse(alive().single() == old)
    }

    @Test
    fun callerIsLogged() {
        agent("")
        run("on", "guard-ensure")
        run("on", "ui")
        run("off", "rollback-ui; rm")
        val l = log().lines()
        assertTrue(log(), l.any { "launch try=1 by=" in it && "from=guard-ensure" in it })
        assertTrue(log(), l.any { "already running" in it && "from=ui" in it })
        assertTrue(log(), l.any { "[apply] off from=rollback-uirm by=" in it })
        assertEquals(WheelApply.State.DEAD, probe().state)
    }
}

/** Проверки текста того же скрипта: shell и Linux не нужны. */
class EvoKeysScriptTextTest {

    @Test
    fun lockIsNotSelinuxHold() {
        val s = listOf(File("src/main/assets/evodeck"), File("client/app/src/main/assets/evodeck")).first { it.isDirectory }
            .let { File(it, "evo-keys-apply.sh").readText() }
        assertFalse(s.contains("setenforce") || s.contains("evo_se_open"))
        assertTrue(s.contains("LOCK=\$HOLDS/evo-keys.lock"))
        // EvoKeys (uid 1000) пишет agent.pid после : > — файл должен быть 666.
        assertTrue(s.contains("chmod 666 \"\$KEYS/agent.pid\""))
    }

    /** Ни скрипт, ни EvoKeys не отключают помощника, не глушат его и не меняют системный голосовой обработчик. */
    @Test
    fun assistantIsNotDisabledOrReplaced() {
        fun file(vararg p: String) = p.map(::File).first { it.isFile }
        val sh = file("src/main/assets/evodeck/evo-keys-apply.sh", "client/app/src/main/assets/evodeck/evo-keys-apply.sh").readLines()
            .filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        val java = file("../../native/src/EvoKeys.java", "../native/src/EvoKeys.java", "native/src/EvoKeys.java").readText()
            .replace(Regex("(?s)/\\*.*?\\*/"), "").replace(Regex("//.*"), "")
        for (w in listOf("voice_interaction_service", "voice_recognition_service", "assist_", "pm disable", "force-stop", "appops", "PLAY_AUDIO", "disable-user", "settings put")) {
            assertFalse("скрипт: $w", w in sh)
            assertFalse("EvoKeys: $w", w in java)
        }
    }
}
