package com.evolute.evodeck.core.speedup

import com.evolute.evodeck.core.PosixShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * `evo-speedup-keep.sh` настоящим shell в песочнице: `/data` подменён временным каталогом,
 * команды Android — заглушками, которые пишут вызовы в `calls`.
 * Shell — [PosixShell].
 */
class SpeedupKeepScriptTest {

    @get:Rule
    val tmp = PosixShell.tempFolder()

    private val pkg = SpeedupKeep.PKG

    private fun f(path: String) = File(tmp.root, path).also { it.parentFile.mkdirs() }

    private val prefs get() = f("data/user_de/0/$pkg/shared_prefs/maps_speedup.xml")
    private val bak get() = File(prefs.path + ".bak")
    private val watch get() = f("data/local/tmp/f515maps-native/maps-watch.sh")

    private fun xml(active: String?, autostart: Boolean = true) = buildString {
        append("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n")
        append("    <boolean name=\"autostart\" value=\"$autostart\" />\n")
        if (active != null) append("    <int name=\"speedup_active_boot\" value=\"$active\" />\n")
        append("    <boolean name=\"cluster_enabled\" value=\"true\" />\n</map>\n")
    }

    private fun stub(name: String, body: String) {
        f("bin/$name").apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }
    }

    private val launcher = "com.seres.launcher/.Main"
    private val screen = "$pkg/$pkg.MainActivity"

    /** [focus] — чьё окно впереди (null — система не ответила); [services] — команды shell для списка служб. */
    private fun dumpsys(focus: String? = launcher, services: String = "[ -f alive ] && echo \"  * ServiceRecord{1a u0 $pkg/.RuntimeService}\"") =
        stub(
            "dumpsys",
            "case \"\$1\" in\n  window) " + (if (focus == null) ":" else "echo \"  mCurrentFocus=Window{1a2b u0 $focus}\"") +
                " ;;\n  *) echo 'ACTIVITY MANAGER SERVICES (dumpsys activity services)'\n    $services ;;\nesac\nexit 0"
        )

    @Before
    fun setUp() {
        PosixShell.require()
        val src = listOf(File("src/main/assets/evodeck"), File("app/src/main/assets/evodeck"))
            .map { File(it, SpeedupKeep.SCRIPT) }.first { it.isFile }
        f("keep.sh").writeText(
            src.readText().replace("=/data/", "=./data/")
                // Снятие — в файл `kills`; `gone` — процесс ушёл раньше сам.
                .replaceFirst("\nset -u\n", "\nset -u\nkill() { echo \"\$*\" >> kills; [ ! -f gone ]; }\n")
        )
        stub(
            "runcon",
            "echo \"\$*\" >> calls\n" +
                "case \"\$*\" in\n" +
                "  *force-stop*) [ -f stuck ] || rm -f alive ;;\n" +
                "  *'settings get global boot_count'*) cat bootcount 2>/dev/null; exit 0 ;;\n" +
                "  *.RuntimeService*) [ -f nosvc ] || : > alive\n" +
                "    [ -f revert ] && cat revert > ./data/user_de/0/$pkg/shared_prefs/maps_speedup.xml ;;\n" +
                "esac\n" +
                "exit 0"
        )
        // Несуществующий pid: kill -9 из скрипта не заденет чужой процесс.
        stub("pidof", "[ -f alive ] && echo 999991")
        dumpsys()
        stub("sleep", "exit 0")
        stub("chown", "exit 0")
        stub("chcon", "exit 0")
        // Метка SELinux как у app_data_file; nolabel — `ls -Z` её не показал.
        stub("ls", "if [ -f nolabel ]; then echo \"? \$2\"; else echo \"u:object_r:app_data_file:s0:c512,c768 \$2\"; fi")
        f("data/system/users/0/settings_global.xml")
            .writeText("<setting id=\"9\" name=\"boot_count\" value=\"42\" package=\"android\" />\n")
        f("data/local/tmp/f515maps-native/state/status-speedup").writeText("on\n")
        prefs.writeText(xml("41"))
        watch.writeText("exit 0\n")
        f("alive").writeText("")
    }

    private fun run(mode: String): Pair<Int, String> {
        val cmd = f("cmd.sh")
        cmd.writeText(
            "cd \"\$(dirname \"\$0\")\" || exit 99\nPATH=\"\$(pwd)/bin:\$PATH\"; export PATH\n" +
                // Не `. ./keep.sh $mode`: в dash dot-команда не передаёт позиционные параметры,
                // и скрипт молча запускался в режиме ensure вместо check.
                "exec sh ./keep.sh $mode\n"
        )
        return PosixShell.run(cmd).let { it.code to it.out.trim().lines().last() }
    }

    private fun calls() = File(tmp.root, "calls").takeIf { it.isFile }?.readText().orEmpty()

    private fun assertUntouched() {
        assertFalse("force-stop: ${calls()}", calls().contains("force-stop"))
        assertTrue("приложение живо", File(tmp.root, "alive").isFile)
        assertFalse("временный файл убран", File(prefs.path + ".evodeck").exists())
    }

    @Test
    fun successPatchesPrefsAndStartsServices() {
        bak.delete()
        assertEquals(0 to "SPEEDUP_OK boot=42 active=41", run("ensure"))
        assertEquals("меняется только speedup_active_boot", xml("42"), prefs.readText())
        assertTrue(calls().contains("force-stop"))
        assertTrue(calls().contains("START_CLUSTER"))
        assertFalse(File(prefs.path + ".evodeck").exists())
    }

    @Test
    fun checkChangesNothing() {
        assertEquals(0 to "SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1", run("check"))
        assertEquals(xml("41"), prefs.readText())
        assertUntouched()
    }

    /** prefs после ensure: недостающие записи добавлены перед `</map>`, остальное как было. */
    private fun String.plusEntries(vararg entries: String) =
        replace("</map>", entries.joinToString("") { "    $it\n" } + "</map>")

    private val bootEntry = "<int name=\"speedup_active_boot\" value=\"42\" />"
    private val autoEntry = "<boolean name=\"autostart\" value=\"true\" />"

    @Test
    fun missingEntryIsAdded() {
        prefs.writeText(xml(null))
        assertEquals(0 to "SPEEDUP_DRIFT boot=42 active=missing watch=0 app=1", run("check"))
        assertEquals("check ничего не меняет", xml(null), prefs.readText())
        assertUntouched()
        assertEquals(0 to "SPEEDUP_OK boot=42 active=missing", run("ensure"))
        assertEquals(xml(null).plusEntries(bootEntry), prefs.readText())
        assertTrue(calls().contains("force-stop"))
        assertTrue(calls().contains("/.RuntimeService"))
        assertFalse(File(prefs.path + ".evodeck").exists())
        // Запись одна и уже верная: повторный ensure приложение не останавливает.
        File(tmp.root, "calls").delete()
        assertEquals(0, run("ensure").first)
        assertFalse(calls().contains("force-stop"))
        assertEquals(xml(null).plusEntries(bootEntry), prefs.readText())
    }

    @Test
    fun missingEntryAndAutostartOffAreBothRepaired() {
        prefs.writeText(xml(null, autostart = false))
        assertEquals(
            0 to "SPEEDUP_DRIFT boot=42 active=missing watch=0 app=1 autostart=0",
            run("check")
        )
        assertEquals(xml(null, autostart = false), prefs.readText())
        assertUntouched()
        assertEquals(0 to "SPEEDUP_OK boot=42 active=missing", run("ensure"))
        assertEquals(xml(null, autostart = true).plusEntries(bootEntry), prefs.readText())
    }

    /** Нет ни одной из двух записей: добавляются обе. */
    @Test
    fun bothMissingEntriesAreAdded() {
        val bare = xml(null).replace("    $autoEntry\n", "")
        prefs.writeText(bare)
        assertEquals(
            "SPEEDUP_DRIFT boot=42 active=missing watch=0 app=1 autostart=0",
            run("check").second
        )
        assertEquals(0 to "SPEEDUP_OK boot=42 active=missing", run("ensure"))
        assertEquals(bare.plusEntries(autoEntry, bootEntry), prefs.readText())
    }

    /** Приложение на старте выбросило добавленную запись. */
    @Test
    fun revertedMissingEntryIsReported() {
        prefs.writeText(xml(null))
        f("revert").writeText(xml(null))
        assertEquals(1 to "SPEEDUP_FAIL patch-reverted active=missing services=1", run("ensure"))
    }

    @Test
    fun missingEntryIsNotAddedWithoutSelinuxLabel() {
        prefs.writeText(xml(null))
        f("nolabel").writeText("")
        assertEquals(1 to "SPEEDUP_FAIL prefs", run("ensure"))
        assertEquals(xml(null), prefs.readText())
        assertUntouched()
    }

    /** `</map>` не отдельной строкой: вставка попала бы мимо `<map>`, поэтому отказ без остановки. */
    @Test
    fun missingEntryIsNotAddedToUnknownLayout() {
        val oneLine = xml(null).replace("\n", "")
        prefs.writeText(oneLine)
        assertEquals(1 to "SPEEDUP_FAIL prefs", run("ensure"))
        assertEquals(oneLine, prefs.readText())
        assertUntouched()
    }

    @Test
    fun processThatDoesNotStopIsNotPatched() {
        f("stuck").writeText("")
        assertEquals(1 to "SPEEDUP_FAIL stop", run("ensure"))
        assertEquals("prefs под живым процессом не меняем", xml("41"), prefs.readText())
        assertFalse(File(prefs.path + ".evodeck").exists())
        assertFalse("сервисы не поднимали", calls().contains("RuntimeService"))
    }

    @Test
    fun revertedPatchIsReported() {
        // Приложение на старте переписало prefs старым значением.
        f("revert").writeText(xml("41"))
        assertEquals(1 to "SPEEDUP_FAIL patch-reverted active=41 services=1", run("ensure"))
    }

    @Test
    fun userStoppedAppIsNotRestarted() {
        prefs.writeText(xml("42"))
        File(tmp.root, "alive").delete()
        assertEquals(0 to "SPEEDUP_SKIP app stopped boot=42", run("ensure"))
        assertEquals(0 to "SPEEDUP_SKIP app stopped boot=42", run("check"))
        assertEquals("", calls())
    }

    @Test
    fun unknownModeIsRejected() {
        assertEquals(2 to "SPEEDUP_FAIL usage: check|reap|watch|ensure", run("on"))
        assertEquals("", calls())
    }

    @Test
    fun unknownSelinuxLabelDoesNotStopApp() {
        f("nolabel").writeText("")
        assertEquals(1 to "SPEEDUP_FAIL prefs", run("ensure"))
        assertEquals(xml("41"), prefs.readText())
        assertUntouched()
    }

    @Test
    fun negativeNumberIsPatched() {
        prefs.writeText(xml("-1"))
        assertEquals(0 to "SPEEDUP_OK boot=42 active=-1", run("ensure"))
        assertEquals(xml("42"), prefs.readText())
    }

    @Test
    fun backupIsSourceOfTruthAndRemoved() {
        // Процесс погиб посреди записи: основной файл оборван, целый — .bak.
        prefs.writeText("<map>\n")
        bak.writeText(xml("41"))
        assertEquals(0, run("ensure").first)
        assertEquals(xml("42"), prefs.readText())
        assertFalse("иначе SharedPreferences откатит патч", bak.exists())
    }

    @Test
    fun nonNumericActiveDoesNotStopApp() {
        prefs.writeText(xml("abc"))
        val (code, line) = run("ensure")
        assertEquals(1, code)
        assertTrue(line, line.startsWith("SPEEDUP_FAIL active"))
        assertEquals(xml("abc"), prefs.readText())
        assertUntouched()
    }

    @Test
    fun missingWatchDoesNotStopApp() {
        watch.delete()
        assertEquals(1 to "SPEEDUP_FAIL nowatch", run("ensure"))
        assertUntouched()
    }

    @Test
    fun impossiblePatchDoesNotStopApp() {
        // Нет </map> — файл не тот, который мы умеем править.
        prefs.writeText(xml("41").replace("</map>", ""))
        assertEquals(1 to "SPEEDUP_FAIL prefs", run("ensure"))
        assertUntouched()
    }

    @Test
    fun watchFailureStillStartsServices() {
        watch.writeText("exit 1\n")
        assertEquals(1 to "SPEEDUP_FAIL watch services=1", run("ensure"))
        assertTrue("приложение не осталось остановленным", File(tmp.root, "alive").isFile)
        assertTrue(calls().contains("/.RuntimeService"))
        // Повтор: boot_count уже верный — приложение больше не трогаем.
        File(tmp.root, "calls").delete()
        assertEquals(1, run("ensure").first)
        assertEquals("", calls())
    }

    @Test
    fun okOnlyWhenServicesAreReallyUp() {
        f("nosvc").writeText("")
        assertEquals(1 to "SPEEDUP_FAIL services", run("ensure"))
    }

    @Test
    fun disabledSpeedupIsLeftAlone() {
        prefs.writeText(xml("41"))
        f("data/local/tmp/f515maps-native/state/status-speedup").writeText("off\n")
        assertEquals(0 to "SPEEDUP_SKIP status off", run("ensure"))
        assertEquals("", calls())
        assertUntouched()
    }

    @Test
    fun autostartOffIsForcedWithBootRepair() {
        prefs.writeText(xml("41", autostart = false))
        assertEquals(
            "SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 autostart=0",
            run("check").second
        )
        assertEquals(xml("41", autostart = false), prefs.readText())
        assertUntouched()
        assertEquals(0 to "SPEEDUP_OK boot=42 active=41", run("ensure"))
        assertEquals(xml("42", autostart = true), prefs.readText())
        assertTrue(calls().contains("force-stop"))
    }

    /** Ускорение работает: ради одной настройки autostart приложение не останавливаем. */
    @Test
    fun autostartOffAloneDoesNotStopApp() {
        prefs.writeText(xml("42", autostart = false))
        assertEquals("SPEEDUP_DRIFT boot=42 active=42 watch=0 app=1", run("check").second)
        assertEquals(0 to "SPEEDUP_OK boot=42 active=42", run("ensure"))
        assertEquals(xml("42", autostart = false), prefs.readText())
        assertUntouched()
    }

    private fun suspended(boot: String, active: String? = null) =
        xml(active).plusEntries("<int name=\"cluster_suspended_boot\" value=\"$boot\" />")

    /** Кнопка «Выключить» в ускорителе удаляет speedup_active_boot: это не поломка, не включаем обратно. */
    @Test
    fun userOffInThisBootIsRespected() {
        for (boot in listOf("42", "-1")) {
            prefs.writeText(suspended(boot))
            assertEquals(0 to "SPEEDUP_SKIP user off boot=42", run("check"))
            assertEquals(0 to "SPEEDUP_SKIP user off boot=42", run("ensure"))
            assertEquals(suspended(boot), prefs.readText())
        }
        assertEquals("", calls())
        assertUntouched()
    }

    /** «Выключить» действует до перезагрузки: отметка прошлой загрузки починке не мешает. */
    @Test
    fun userOffOfPreviousBootIsIgnored() {
        prefs.writeText(suspended("41", active = "41"))
        assertEquals(0 to "SPEEDUP_OK boot=42 active=41", run("ensure"))
        assertEquals(suspended("41", active = "42"), prefs.readText())
    }

    /** Идёт собственный автозапуск ускорителя: [uptime] — аптайм машины. */
    private fun ownStart(uptime: Int) {
        f("uptime").writeText("$uptime.55 100.00\n")
        f("keep.sh").apply { writeText(readText().replace("/proc/uptime", "./uptime")) }
        f("bootsvc").writeText("")
        dumpsys(
            services = "[ -f alive ] || exit 0\n" +
                "[ -f bootsvc ] && echo \"  * ServiceRecord{2b u0 $pkg/.BootService}\"\n" +
                "[ -f bootsvc ] || echo \"  * ServiceRecord{1a u0 $pkg/.RuntimeService}\""
        )
        watch.writeText("echo \"\$*\" >> watchcalls\nexit 0\n")
    }

    @Test
    fun ownStartIsNotInterrupted() {
        ownStart(150)
        val line = "SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 booting=1"
        assertEquals(0 to line, run("check"))
        assertFalse("check ничего не запускает", File(tmp.root, "watchcalls").exists())
        assertEquals(0 to line, run("ensure"))
        assertEquals("--start\n", File(tmp.root, "watchcalls").readText())
        assertEquals("prefs не тронуты", xml("41"), prefs.readText())
        assertEquals("ни остановки, ни запуска сервисов", "", calls())
        assertUntouched()

        // Автозапуск кончился, запись так и не обновилась — чиним как обычно.
        File(tmp.root, "bootsvc").delete()
        assertEquals("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1", run("check").second)
        assertEquals(0 to "SPEEDUP_OK boot=42 active=41", run("ensure"))
        assertEquals(xml("42"), prefs.readText())
    }

    @Test
    fun hungOwnStartIsNotAwaitedForever() {
        ownStart(360)
        assertEquals("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1", run("check").second)
    }

    /** Остановили мы, сервис не встал: следующие проверки поднимают снова, но не бесконечно. */
    @Test
    fun appStoppedByUsIsRaisedAgainWithLimit() {
        f("nosvc").writeText("")
        assertEquals(1 to "SPEEDUP_FAIL services", run("ensure"))
        assertFalse("приложение остановлено нами", File(tmp.root, "alive").isFile)
        assertEquals("SPEEDUP_DRIFT boot=42 active=42 watch=0 app=0", run("check").second)
        File(tmp.root, "nosvc").delete()
        assertEquals(0 to "SPEEDUP_OK boot=42 active=42", run("ensure"))
        // Дальше его остановил уже пользователь — не поднимаем.
        File(tmp.root, "alive").delete()
        assertEquals("SPEEDUP_SKIP app stopped boot=42", run("ensure").second)

        prefs.writeText(xml("41"))
        f("alive").writeText("")
        f("nosvc").writeText("")
        repeat(4) { assertEquals("SPEEDUP_FAIL services", run("ensure").second) }
        assertEquals(0 to "SPEEDUP_SKIP not raised boot=42 tries=3", run("ensure"))
        assertEquals(0 to "SPEEDUP_SKIP not raised boot=42 tries=3", run("check"))
    }

    /** Отметка прошлой загрузки не действует. */
    @Test
    fun oldPendingMarkIsIgnored() {
        f("data/local/tmp/evodeck/run/speedup-keep.pending").writeText("41 0\n")
        prefs.writeText(xml("42"))
        File(tmp.root, "alive").delete()
        assertEquals("SPEEDUP_SKIP app stopped boot=42", run("ensure").second)
    }

    /** Процесс [pid] в подставном /proc: [ageS] — сколько он уже работает при аптайме 1000 с. */
    private fun proc(pid: Int, cmd: String, ageS: Int, domain: String = "u:r:su:s0") {
        f("uptime").writeText("1000.55 100.00\n")
        f("keep.sh").apply {
            writeText(readText().replace("/proc/uptime", "./uptime").replace("PROC=/proc", "PROC=./proc"))
        }
        f("proc/$pid/stat").writeText("$pid (a (b) c) S 1 " + (5..21).joinToString(" ") { "0" } + " ${(1000 - ageS) * 100} 0 0\n")
        f("proc/$pid/cmdline").writeText(cmd.split(' ').joinToString("\u0000") + "\u0000")
        f("proc/$pid/attr/current").writeText(domain + "\u0000")
    }

    private fun pids(cmd: String = "", sh: String = "") = stub(
        "pidof", "case \"\$1\" in cmd) echo \"$cmd\" ;; sh) echo \"$sh\" ;; *) [ -f alive ] && echo 999991 ;; esac"
    )

    /** Команда ускорителя висит в домене su: снимаем её, а приложение и prefs не трогаем. */
    @Test
    fun hungAcceleratorCommandsAreReaped() {
        proc(999992, "cmd appops get --user 0 $pkg GET_USAGE_STATS", 25)
        proc(999993, "cmd settings get global window_animation_scale", 21)
        pids(cmd = "999992 999993")
        assertEquals(0 to "SPEEDUP_STUCK n=2 cmd=appops,settings", run("check"))
        assertEquals(0 to "SPEEDUP_REAPED n=2 cmd=appops,settings", run("ensure"))
        assertEquals(0 to "SPEEDUP_REAPED n=2 cmd=appops,settings", run("reap"))
        assertEquals(xml("41"), prefs.readText())
        assertEquals("", calls())
        assertUntouched()
        val log = f("data/local/tmp/evodeck/logs/speedup-keep.log").readText()
        assertTrue(log, log.contains("reap pid=999992 cmd appops get --user 0 $pkg GET_USAGE_STATS"))
        assertEquals("только они, check не снимает", "-9 999992\n-9 999993\n".repeat(2), File(tmp.root, "kills").readText())
    }

    /** Команда ответила, пока до неё дошли: «сняли» не пишем и человеку о ней не говорим. */
    @Test
    fun commandGoneBeforeKillIsNotCounted() {
        proc(999992, "cmd appops get --user 0 $pkg GET_USAGE_STATS", 25)
        pids(cmd = "999992")
        f("gone").writeText("")
        for (mode in listOf("reap", "ensure", "watch")) assertEquals(0 to "SPEEDUP_REAPED n=0", run(mode))
        val log = File(tmp.root, "data/local/tmp/evodeck/logs/speedup-keep.log")
        assertFalse(log.isFile && log.readText().contains("reap pid="))
        assertUntouched()
    }

    /** Первое открытие после установки: prefs ещё нет, а вопрос о правах уже висит. */
    @Test
    fun hungCommandIsReapedBeforePrefsExist() {
        prefs.delete()
        dumpsys(focus = screen)
        proc(999992, "cmd appops get --user 0 $pkg GET_USAGE_STATS", 25)
        pids(cmd = "999992")
        assertEquals("SPEEDUP_STUCK n=1 cmd=appops front=1", run("check").second)
        assertEquals("SPEEDUP_REAPED n=1 cmd=appops", run("reap").second)
        pids()
        assertEquals("экран открыт — смотрим чаще", "SPEEDUP_SKIP no prefs front=1", run("check").second)
        assertEquals("SPEEDUP_SKIP no prefs", run("ensure").second)
    }

    /** Нажата кнопка: права уже спрашиваются, скрипт ещё не запущен. Останавливать приложение нельзя. */
    @Test
    fun ownCommandInFlightIsNotInterrupted() {
        watch.writeText("echo \"\$*\" >> watchcalls\nexit 0\n")
        proc(999992, "cmd appops get --user 0 $pkg GET_USAGE_STATS", 2)
        pids(cmd = "999992")
        val line = "SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 op=1"
        assertEquals("$line pending=1", run("check").second)
        assertEquals(line, run("ensure").second)
        assertFalse(File(tmp.root, "watchcalls").exists())
        assertFalse(File(tmp.root, "kills").exists())
        // Кнопку нажали, пока ensure ждал ответа, чей экран впереди.
        stub("pidof", "case \"\$1\" in cmd) [ -f late ] && echo 999992 ;; sh) ;; *) [ -f alive ] && echo 999991 ;; esac")
        stub("dumpsys", "[ \"\$1\" = window ] && : > late && echo \"  mCurrentFocus=Window{1a2b u0 $launcher}\"\nexit 0")
        assertEquals(line, run("ensure").second)
        assertEquals(xml("41"), prefs.readText())
        assertEquals("", calls())
        assertUntouched()
    }

    /** Журнал 26.12 22:05:39–22:06:24: `--prepare` висит на `settings`, снят, ещё раз, и только потом — расхождение. */
    @Test
    fun journalOf26December() {
        val policy = SpeedupKeepPolicy()
        var now = 100_000L
        val seen = ArrayList<String>()
        fun step(): String? {
            val c = SpeedupKeepPolicy.parse(run("check").second)
            seen += c.line
            if (!policy.record(c, now)) return null
            val last = SpeedupKeepPolicy.parse(run(SpeedupKeepPolicy.mode(c).arg).second)
            policy.record(last, now)
            return last.line
        }
        for (cmd in listOf("cmd settings get global window_animation_scale", "cmd settings put global window_animation_scale 0")) {
            proc(999992, cmd, 20)
            pids(cmd = "999992")
            assertEquals("SPEEDUP_REAPED n=1 cmd=settings", step())
            now += SpeedupKeepPolicy.STUCK_MS
        }
        assertTrue("снятие — не расхождение: $seen", seen.none { it.startsWith("SPEEDUP_DRIFT") })
        assertEquals("", calls())
        pids()
        assertEquals("первая находка после снятия", null, step())
        now += SpeedupKeepPolicy.WATCH_MS
        assertEquals("рано", null, step())
        now += SpeedupKeepPolicy.CONFIRM_MS - SpeedupKeepPolicy.WATCH_MS
        assertEquals("SPEEDUP_OK boot=42 active=41", step())
        assertEquals(xml("42"), prefs.readText())
    }

    /** Экран ускорителя впереди — об этом сообщаем вызывающему: он покажет подсказку. */
    @Test
    fun stuckTellsWhetherAcceleratorIsInFront() {
        proc(999992, "cmd appops get --user 0 $pkg GET_USAGE_STATS", 25)
        pids(cmd = "999992")
        dumpsys(focus = screen)
        assertEquals("SPEEDUP_STUCK n=1 cmd=appops front=1", run("check").second)
        stub("dumpsys", "echo \"  mCurrentFocus=Window{1a2b u0 ru.yandex.yandexnavi/.Main}\"; echo \"  mFocusedApp=$pkg/.MainActivity\"")
        assertEquals("SPEEDUP_STUCK n=1 cmd=appops", run("check").second)
    }

    /** Первое «Включить»: status-speedup ещё нет, а права уже спрашиваются. */
    @Test
    fun hungCommandIsReapedBeforeFirstSwitchOn() {
        f("data/local/tmp/f515maps-native/state/status-speedup").delete()
        proc(999992, "cmd appops get --user 0 $pkg GET_USAGE_STATS", 25)
        pids(cmd = "999992")
        assertEquals("SPEEDUP_REAPED n=1 cmd=appops", run("ensure").second)
        pids()
        assertEquals("SPEEDUP_SKIP status off", run("ensure").second)
    }

    /** «Выключить» тоже ждёт права: зависшую команду снимаем и при выключенном ускорителе. */
    @Test
    fun hungCommandIsReapedEvenWhenSwitchedOff() {
        prefs.writeText(suspended("42"))
        proc(999992, "cmd appops get --user 0 ru.yandex.yandexnavi GET_USAGE_STATS", 60)
        pids(cmd = "999992")
        assertEquals("SPEEDUP_STUCK n=1 cmd=appops", run("check").second)
        assertEquals("SPEEDUP_REAPED n=1 cmd=appops", run("ensure").second)
    }

    @Test
    fun foreignFreshAndShellDomainCommandsAreLeftAlone() {
        proc(999992, "cmd appops get --user 0 $pkg GET_USAGE_STATS", 5)
        proc(999993, "cmd settings get global window_animation_scale", 90, domain = "u:r:shell:s0")
        proc(999994, "cmd settings put global adb_enabled 1", 90)
        proc(999995, "cmd appops get --user 0 com.other.app GET_USAGE_STATS", 90)
        pids(cmd = "999992 999993 999994 999995")
        val line = run("check").second
        assertTrue(line, line.startsWith("SPEEDUP_DRIFT boot=42 active=41"))
        assertTrue("свежая команда ещё может зависнуть", line.endsWith(" pending=1"))
        assertEquals("SPEEDUP_REAPED n=0", run("reap").second)
        assertEquals("", calls())
    }

    /** Команда ответила между check и снятием: reap не принимается чинить без подтверждения. */
    @Test
    fun reapNeverRepairs() {
        assertEquals(0 to "SPEEDUP_REAPED n=0", run("reap"))
        assertEquals(xml("41"), prefs.readText())
        assertEquals("", calls())
        assertUntouched()
    }

    /** Все команды, которые он сам и его maps-speedup.sh зовут из su; похожие чужие и долгие по делу — нет. */
    @Test
    fun onlyKnownAcceleratorCommandsAreHung() {
        val nav = "ru.yandex.yandexnavi"
        for ((cmd, kind) in listOf(
            "cmd appops set $pkg REQUEST_INSTALL_PACKAGES allow" to "appops",
            "cmd appops set --user 0 $nav SYSTEM_ALERT_WINDOW allow" to "appops",
            "cmd package grant --user 0 $nav android.permission.RECORD_AUDIO" to "grant",
            "cmd package resolve-activity --brief $nav" to "resolve",
            "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER $nav" to "resolve",
            "cmd settings put global animator_duration_scale 0" to "settings",
            "cmd settings delete global transition_animation_scale" to "settings",
            "cmd activity force-stop $nav" to "force-stop",
            "cmd activity start -W -a android.intent.action.MAIN -n $nav/.SplashScreen" to null,
            "cmd activity force-stop $pkg" to null,
            "cmd activity force-stop com.other.app" to null,
            "cmd package resolve-activity --brief com.other.app" to null,
            "cmd settings delete global adb_enabled" to null,
            "cmd appops set com.other.app REQUEST_INSTALL_PACKAGES allow" to null
        )) {
            proc(999992, cmd, 20)
            pids(cmd = "999992")
            val line = run("check").second
            if (kind == null) assertTrue("$cmd: $line", line.startsWith("SPEEDUP_DRIFT boot="))
            else assertEquals(cmd, "SPEEDUP_STUCK n=1 cmd=$kind", line)
        }
    }

    /** Пользователь нажал «Включить»: пока идёт операция, приложение у него из-под рук не останавливаем. */
    @Test
    fun runningOperationIsNotInterrupted() {
        prefs.writeText(xml(null))
        proc(999992, "sh /data/local/tmp/f515maps-native/releases/1/maps-speedup.sh --on", 30)
        f("keep.sh").apply { writeText(readText().replace("BASE=./data/", "BASE=/data/").replace("STATE=\$BASE/state", "STATE=./data/local/tmp/f515maps-native/state")) }
        f("keep.sh").apply { writeText(readText().replace("\"\$BASE/maps-watch.sh\"", "./data/local/tmp/f515maps-native/maps-watch.sh")) }
        pids(sh = "999992")
        watch.writeText("echo \"\$*\" >> watchcalls\nexit 0\n")
        val line = "SPEEDUP_DRIFT boot=42 active=missing watch=0 app=1 op=1"
        assertEquals(line, run("check").second)
        assertEquals(line, run("ensure").second)
        assertUntouched()
        // «Выключить» при верном boot_count и во время загрузки: watchdog включил бы ускорение обратно.
        proc(999992, "sh /data/local/tmp/f515maps-native/maps-speedup.sh --off", 30)
        prefs.writeText(xml("42"))
        assertEquals("SPEEDUP_DRIFT boot=42 active=42 watch=0 app=1 op=1", run("ensure").second)
        prefs.writeText(xml(null))
        f("uptime").writeText("200.55 100.00\n")
        f("proc/999992/stat").writeText("999992 (sh) S 1 " + (5..21).joinToString(" ") { "0" } + " 17000 0 0\n")
        dumpsys(services = "echo \"  * ServiceRecord{2b u0 $pkg/.BootService}\"")
        assertEquals(line, run("ensure").second)
        assertFalse("watchdog не поднимали", File(tmp.root, "watchcalls").exists())
        // --prepare на загрузке — его собственный запуск: watchdog поднимаем, как раньше.
        f("proc/999992/cmdline").writeText("sh\u0000/data/local/tmp/f515maps-native/maps-speedup.sh\u0000--prepare\u0000")
        assertTrue(run("ensure").second.endsWith("booting=1"))
        assertTrue(File(tmp.root, "watchcalls").exists())
        // Зависшая навсегда операцией уже не считается.
        proc(999992, "sh /data/local/tmp/f515maps-native/releases/1/maps-speedup.sh --on", 400)
        assertEquals("SPEEDUP_DRIFT boot=42 active=missing watch=0 app=1", run("check").second)
    }

    @Test
    fun foregroundAppIsNotClosedForRepair() {
        // active не совпадает с boot, но экран ускорителя открыт: prefs не трогаем и не закрываем его.
        dumpsys(focus = screen)
        prefs.writeText(xml("41"))
        watch.writeText("echo \"\$*\" >> watchcalls\nexit 0\n")
        assertEquals("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 front=1", run("check").second)
        assertFalse("check ничего не запускает", File(tmp.root, "watchcalls").exists())
        assertEquals("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 deferred=1", run("ensure").second)
        assertEquals("ускорение поднимаем, не дожидаясь закрытия экрана", "--start\n", File(tmp.root, "watchcalls").readText())
        assertEquals("сервисы не трогаем", "", calls())
        assertEquals(xml("41"), prefs.readText())
        assertUntouched()
        val log = f("data/local/tmp/evodeck/logs/speedup-keep.log")
        assertTrue("отложенная починка видна в журнале", log.isFile && log.readText().contains("repair deferred"))
        // Экран закрыли — обычный ensure доводит починку до конца.
        dumpsys()
        assertEquals(0 to "SPEEDUP_OK boot=42 active=41", run("ensure"))
        assertTrue(calls().contains("force-stop"))
    }

    /** Экран закрыли между check и подъёмом watchdog: `ensure` здесь остановил бы приложение мимо счёта попыток. */
    @Test
    fun watchModeNeverStopsApp() {
        watch.writeText("echo \"\$*\" >> watchcalls\nexit 0\n")
        assertEquals(0 to "SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 deferred=1", run("watch"))
        assertEquals("--start\n", File(tmp.root, "watchcalls").readText())
        assertEquals(xml("41"), prefs.readText())
        assertEquals("", calls())
        assertUntouched()
        // Его автозапуск ещё идёт.
        ownStart(150)
        assertEquals("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 booting=1", run("watch").second)
        assertEquals("", calls())
        assertUntouched()
    }

    /** Система не ответила, чей экран впереди: раньше это значило «не он», и окно закрывалось из-под рук. */
    @Test
    fun unknownFocusDefersRepair() {
        watch.writeText("echo \"\$*\" >> watchcalls\nexit 0\n")
        dumpsys(focus = null)
        assertEquals("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1", run("check").second)
        assertEquals("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 deferred=1 focus=0", run("ensure").second)
        assertFalse(File(tmp.root, "watchcalls").exists())
        assertEquals(xml("41"), prefs.readText())
        assertEquals("", calls())
        assertUntouched()
        // Приложение не запущено: закрывать нечего, ответ не нужен.
        File(tmp.root, "alive").delete()
        assertEquals("SPEEDUP_OK boot=42 active=41", run("ensure").second)
    }

    /** Окна впереди нет вовсе (`null`) — это ответ, а не молчание. */
    @Test
    fun noFocusedWindowIsAnAnswer() {
        stub(
            "dumpsys", "case \"\$1\" in window) echo '  mCurrentFocus=null' ;; " +
                "*) [ -f alive ] && echo \"  * ServiceRecord{1a u0 $pkg/.RuntimeService}\" ;; esac\nexit 0"
        )
        assertEquals("SPEEDUP_OK boot=42 active=41", run("ensure").second)
    }

    /** Под нагрузкой после загрузки список служб не пришёл: это не конец его автозапуска. */
    @Test
    fun silentServiceListDuringBootIsNotEndOfOwnStart() {
        ownStart(150)
        stub("dumpsys", "exit 0")
        assertEquals("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 booting=1", run("check").second)
        assertEquals("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 booting=1", run("ensure").second)
        assertEquals("", calls())
        assertUntouched()
        f("uptime").writeText("360.10 100.00\n")
        assertEquals("не вечно", "SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1", run("check").second)
    }

    /** Экран открыт, но ускоритель выключен: его выбор важнее, watchdog не поднимаем. */
    @Test
    fun frontAppSwitchedOffIsLeftAlone() {
        dumpsys(focus = screen)
        watch.writeText("echo \"\$*\" >> watchcalls\nexit 0\n")
        prefs.writeText(suspended("42"))
        assertEquals("SPEEDUP_SKIP user off boot=42 front=1", run("check").second)
        assertEquals("SPEEDUP_SKIP user off boot=42", run("ensure").second)
        f("data/local/tmp/f515maps-native/state/status-speedup").writeText("off\n")
        assertEquals("SPEEDUP_SKIP status off", run("ensure").second)
        assertFalse(File(tmp.root, "watchcalls").exists())
        assertUntouched()
    }

    /** Отказ загрузки его библиотеки в Навигатор только сообщаем; удалась позже или было до ребута — молчим. */
    @Test
    fun failedInjectionIsReported() {
        val state = "data/local/tmp/f515maps-native/state"
        val log = f("$state/speedup.log")
        // Машина работает 1000 с.
        f("uptime").writeText("1000.55 100.00\n")
        f("keep.sh").apply { writeText(readText().replace("/proc/uptime", "./uptime")) }
        val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
        fun ago(s: Int) = time.format(java.util.Date(System.currentTimeMillis() - s * 1000L))
        fun ensure() = prefs.writeText(xml("41")).let { run("ensure").second }
        log.writeText("${ago(1500)} native runtime active 1:2\n${ago(1200)} native loader failed\n${ago(1190)} other\n")
        assertEquals("отказ прошлой загрузки", "SPEEDUP_OK boot=42 active=41", ensure())
        log.appendText("${ago(300)} native loader failed\n")
        assertEquals("SPEEDUP_OK boot=42 active=41 inject=failed", ensure())
        f("$state/inject.log").writeText("dlopen: dlopen failed: couldn't map \"x.so\" segment 2: Permission denied\n")
        assertEquals("SPEEDUP_OK boot=42 active=41 inject=denied", ensure())
        log.appendText("${ago(200)} native runtime active 1:2\n")
        assertEquals("SPEEDUP_OK boot=42 active=41", ensure())
        log.appendText("native loader failed\n")
        assertEquals("времени в строке нет — сообщаем", "SPEEDUP_OK boot=42 active=41 inject=denied", ensure())
    }

    /** Свои `cmd` скрипт шлёт только из домена shell и со сроком: сам он зависших команд не добавляет. */
    @Test
    fun ownCommandsNeverHangInSu() {
        val src = listOf("src/main/assets/evodeck", "app/src/main/assets/evodeck")
            .map { File(it, SpeedupKeep.SCRIPT) }.first { it.isFile }.readLines()
        val own = src.filter { !it.trim().startsWith("#") && Regex("(?<!\")\\bcmd (settings|appops|package|activity) ").containsMatchIn(it) }
        assertTrue("$own", own.size >= 4)
        for (l in own) assertTrue(l, Regex("runcon u:r:shell:s0 timeout -s KILL \\d+ cmd ").containsMatchIn(l))
    }

    @Test
    fun clusterServiceOnlyWhenEnabled() {
        prefs.writeText(xml("41").replace("cluster_enabled\" value=\"true", "cluster_enabled\" value=\"false"))
        assertEquals(0, run("ensure").first)
        assertTrue(calls().contains("/.RuntimeService"))
        assertFalse(calls().contains("START_CLUSTER"))
    }

    /** settings_global.xml не прочитан: boot_count — у системы из shell-домена, нет и там — не вмешиваемся. */
    @Test
    fun bootCountFallsBackToSettings() {
        f("data/system/users/0/settings_global.xml").writeText("ABX\u0000")
        assertEquals(0 to "SPEEDUP_SKIP no boot_count", run("ensure"))
        assertUntouched()
        f("bootcount").writeText("null\n")
        assertEquals("SPEEDUP_SKIP no boot_count", run("ensure").second)
        f("bootcount").writeText("42\n")
        assertEquals(0 to "SPEEDUP_OK boot=42 active=41", run("ensure"))
    }

    @Test
    fun missingAppAndMissingPrefsAreDistinguished() {
        prefs.delete()
        assertEquals("SPEEDUP_SKIP no prefs", run("check").second)
        File(tmp.root, "data/user_de").deleteRecursively()
        assertEquals("SPEEDUP_SKIP no app", run("check").second)
    }

    /** Повторный ensure после успешной починки ничего не делает. */
    @Test
    fun secondEnsureIsIdempotent() {
        watch.writeText("mkdir -p ./data/local/tmp/f515maps-native/state; exit 0\n")
        assertEquals("SPEEDUP_OK boot=42 active=41", run("ensure").second)
        val once = prefs.readText()
        File(tmp.root, "calls").delete()
        run("ensure")
        assertEquals(once, prefs.readText())
        assertFalse(calls().contains("force-stop"))
    }
}
