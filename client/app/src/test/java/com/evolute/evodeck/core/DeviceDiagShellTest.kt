package com.evolute.evodeck.core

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

/** Команды проверки прошивки в настоящем sh с подставными `cmd`/`dumpsys`/`dmesg`. */
class DeviceDiagShellTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val sh = System.getenv("EVO_TEST_SH") ?: "/bin/sh"
    private lateinit var bin: File

    @Before
    fun setUp() {
        assumeTrue("нужен POSIX sh", File(sh).canExecute())
        bin = tmp.newFolder("bin")
        stub("id", "echo 2000")
        stub("getprop", "echo '[ro.build.version.incremental]: [291]'; echo '[ro.serialno]: [ABC]'; echo '[persist.vin.version]: [VINVIN]'")
        stub("getenforce", "echo Enforcing")
    }

    private fun stub(name: String, body: String) =
        File(bin, name).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }

    private fun run(name: String): String {
        val cmd = DeviceDiag.extras("s").first { it.name == "device-$name-s.txt" }.cmd
        val p = ProcessBuilder(sh, "-c", cmd).apply {
            environment()["PATH"] = bin.path + ":" + System.getenv("PATH")
            redirectErrorStream(true)
        }.start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(20, TimeUnit.SECONDS))
        return out
    }

    @Test
    fun inputStateSurvivesSilentServices() {
        stub("dumpsys", "case \"\$*\" in power) echo '  mWakefulness=Awake';; *CoreSystemServer*) echo 'scene=525 cb=1'; echo 'other';; *) exit 1;; esac")
        stub("logcat", "echo '12-23 17:13:01.000 1 1 D HardKeyInputService: code 24'; echo 'x'")
        val out = run("input")
        assertTrue(out, out.contains("mWakefulness=Awake"))
        assertTrue(out, out.contains("=== car_service CarInputService"))
        assertTrue(out, out.contains("scene=525 cb=1"))
        assertFalse(out, out.contains("other"))
        assertTrue(out, out.trimEnd().endsWith("HardKeyInputService: code 24"))
    }

    @Test
    fun compatListsVendorPackagesAndGroupsAvc() {
        stub("cmd", "echo 'package:com.seres.hvac versionCode:12'; echo 'package:org.other versionCode:1'")
        val avc = "[1.0] type=1400 audit(1.1:2): avc: denied { call } for comm=x scontext=u:r:su:s0 tcontext=u:r:carservice_app:s0 tclass=binder permissive=0"
        stub("dmesg", "echo '$avc'; echo '$avc'")
        stub("logcat", "echo '12-23 17:04:01.964 1443 3540 D .publicadapter: BaseCanGetFun:getValue ID_TURN_LEFT_LIGHT_STATUS=0,sourceData:CarPropertyValue{mPropertyId=0x21400466, mAreaId=0x0, mValue=0}'; echo 'другая строка ID_X'")
        val out = run("compat")
        assertTrue(out, out.contains("\nID_TURN_LEFT_LIGHT_STATUS 0x21400466\n"))
        assertFalse(out, out.contains("mValue"))
        assertTrue(out, out.contains("package:com.seres.hvac versionCode:12"))
        assertFalse(out, out.contains("org.other"))
        assertTrue(out, out.contains("ro.build.version.incremental"))
        assertFalse(out, out.contains("VINVIN"))
        assertTrue(out, Regex(" 2 +call +u:r:su:s0 -> u:r:carservice_app:s0 binder").containsMatchIn(out))
    }

    /** Чёрный экран: владелец, флаги и место окна доходят до сводки, лишнее из вывода убрано. */
    @Test
    fun windowsKeepWhatSummaryNeeds() {
        val dump = File(tmp.root, "windows").apply {
            writeText(
                "WINDOW MANAGER WINDOWS (dumpsys window windows)\n" +
                    "  Window #0 Window{a1 u0 Night}:\n    mDisplayId=0 rootTaskId=1 mSession=Session{e9 1234:u0a10123} mClient=x\n" +
                    "    mOwnerUid=10123 showForAllUsers=false package=org.night appop=SYSTEM_ALERT_WINDOW\n" +
                    "    mAttrs={(0,0)(fillxfill) gr=TOP ty=APPLICATION_OVERLAY fmt=TRANSLUCENT alpha=0.7\n      fl=NOT_FOCUSABLE NOT_TOUCHABLE\n      pfl=X}\n" +
                    "    mFrame=[0,0][1920,1080] last=[0,0][1920,1080]\n    mConfiguration={ru}\n" +
                    "    mHasSurface=true isReadyForDisplay()=true\n    isOnScreen=true\n" +
                    "  Window #1 Window{a2 u0 com.x/com.x.Main}:\n    mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION}\n    isOnScreen=true\n"
            )
        }
        stub("dumpsys", "case \"\$*\" in 'window windows') cat ${dump.path};; power) echo '  mWakefulness=Awake'; echo '  mScreenBrightnessModeSetting=0'; echo '  mOther=1';; " +
            "display) echo '  mScreenBrightness=0.5'; echo '  mScreenBrightnessDefault=0.4'; echo '  mScreenState=ON';; esac")
        val out = run("windows")
        assertFalse(out, out.contains("mSession") || out.contains("mConfiguration") || out.contains("mOther") || out.contains("BrightnessDefault"))
        val s = ScreenDiag.summary(out)
        assertEquals(s.text, 1, s.warnings.size)
        assertTrue(s.text, "org.night: окно #0 APPLICATION_OVERLAY fillxfill (1920x1080) fmt=TRANSLUCENT alpha=0.7, касания пропускает" in s.text)
        assertTrue(s.text, "подсветка: 0.500" in s.text && "режим ручной" in s.text && "экран: включён, mWakefulness=Awake" in s.text)
    }

    // ---- помощники водителя: приборка QNX только на чтение ----

    private val adasCmd = DeviceDiag.extras("s").first { it.name == "device-adas-s.txt" }.cmd

    @Test
    fun adasSnapshotReadsClusterOnce() {
        stub("getprop", "echo '[seres.platform.config.medium.range.radar]: [1]'; echo '[seres.platform.config.tbox]: [1]'")
        val log = File(tmp.root, "calls")
        stub("app_process", "echo \"\$CLASSPATH \$*\" >> ${log.path}; cat >> ${log.path}; echo '@VehicleAdasWarn'; echo 'McuToSocAdasWarn:json:{\"len\":2,\"value\":\"/wA=\"}'")
        val out = run("adas")
        assertTrue(out, out.contains("medium.range.radar]: [1]") && !out.contains("tbox"))
        assertTrue(out, out.contains("McuToSocAdasWarn:json:"))
        assertFalse("второй вход не нужен", out.contains("домен shell"))
        val calls = log.readText()
        assertTrue(calls, calls.startsWith("/data/local/tmp/evodeck/evo.dex /system/bin QnxCmd   5000\ncat /pps/vehicle/mcu2soc/VehicleAdasWarn\n"))
        assertTrue(calls, calls.endsWith("echo __END__\n"))
        val note = DeviceDiag.extras("s").first { it.name == "device-adas-s.txt" }.explain!!(out)
        assertTrue(note, note.contains("Радар впереди: есть") && note.contains("приборка: предупреждений нет"))
    }

    @Test
    fun adasSnapshotRetriesInShellDomain() {
        stub("app_process", "cat >/dev/null; echo 'QNXCMD_FAIL ConnectException: EACCES' >&2")
        stub("runcon", "cat >/dev/null; echo \"runcon \$*\"")
        val out = run("adas")
        assertTrue(out, out.contains("QNXCMD_FAIL ConnectException"))
        assertTrue(out, out.contains("=== qnx, домен shell\nruncon u:r:shell:s0 app_process /system/bin QnxCmd   5000"))
    }

    @Test
    fun adasSnapshotNeverWritesOrWaits() {
        val script = Regex("printf '([^']*)' \\|").find(adasCmd)!!.groupValues[1].split("\\n").filter { it.isNotEmpty() }
        assertEquals("echo __END__", script.last())
        assertEquals(12, script.size)
        val allowed = Regex("cat /pps/vehicle/mcu2soc/[A-Za-z]+|pidin (info|-p fcwd -f an)|ls -l [\\w/. ]+|openssl dgst -sha256 [\\w/. ]+")
        for (c in script.dropLast(1)) assertTrue(c, allowed.matches(c))
        for (bad in listOf("?wait", "slay", "mount", "/pps/vehicle/soc2mcu", "setenforce", "> /")) assertFalse(bad, adasCmd.contains(bad))
    }
}
