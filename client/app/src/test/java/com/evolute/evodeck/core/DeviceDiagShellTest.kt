package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Команды проверки прошивки в настоящем sh с подставными `cmd`/`dumpsys`/`dmesg`. */
class DeviceDiagShellTest {

    @get:Rule
    val tmp = PosixShell.tempFolder()

    private lateinit var bin: File

    @Before
    fun setUp() {
        PosixShell.require()
        bin = tmp.newFolder("bin")
        stub("id", "echo 2000")
        stub("getprop", "echo '[ro.build.version.incremental]: [291]'; echo '[ro.serialno]: [ABC]'; echo '[persist.vin.version]: [VINVIN]'")
        stub("getenforce", "echo Enforcing")
    }

    private fun stub(name: String, body: String) =
        File(bin, name).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }

    private fun run(name: String): String {
        val cmd = DeviceDiag.extras("s").first { it.name == "device-$name-s.txt" }.cmd
        return PosixShell.eval(tmp.root, "PATH=${PosixShell.path(bin)}:\$PATH; export PATH\n$cmd").out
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
        stub("dumpsys", "case \"\$*\" in 'window windows') cat ${PosixShell.path(dump)};; power) echo '  mWakefulness=Awake'; echo '  mScreenBrightnessModeSetting=0'; echo '  mOther=1';; " +
            "display) echo '  mScreenBrightness=0.5'; echo '  mScreenBrightnessDefault=0.4'; echo '  mScreenState=ON';; esac")
        val out = run("windows")
        assertFalse(out, out.contains("mSession") || out.contains("mConfiguration") || out.contains("mOther") || out.contains("BrightnessDefault"))
        val s = ScreenDiag.summary(out)
        assertEquals(s.text, 1, s.warnings.size)
        assertTrue(s.text, "org.night: окно #0 APPLICATION_OVERLAY fillxfill (1920x1080) fmt=TRANSLUCENT alpha=0.7, касания пропускает" in s.text)
        assertTrue(s.text, "управляет): 0.500" in s.text && "режим ручной" in s.text && "экран: включён, mWakefulness=Awake" in s.text)
    }

    /** Строки службы питания не подменяют поля Android, посторонний logcat отброшен, отсутствие файлов — не ошибка. */
    @Test
    fun backlightKeepsVendorStateApart() {
        stub("dumpsys", "case \"\$*\" in *com.ts.car.power/.PowerService) echo '  mScreenState=OFF'; echo '  screenLight ivi=0'; echo 'other';; esac")
        // Строки сборки 291 (26.12 22:06) и закрытие подсветки в том же виде.
        val log = File(tmp.root, "log").apply {
            writeText(
                "12-26 22:06:44.444  1425  2399 D .publicadapter: BaseGetFun:getValue ID_IC_BRIGHTNESS=5,sourceData:5\n" +
                    "12-26 22:06:44.444  1425  2399 I PlantformPowerManager: getBackLightBrightness type:2\n" +
                    "12-26 22:06:44.444  1735  2599 I PowerServiceBinder: Pid:1425 info:getScreenLightBrightness type:2\n" +
                    "12-26 22:06:44.685  3583  4001 I PlantformPowerManager: getPowerMode\n" +
                    "12-26 22:06:44.686  1735  2599 I PowerServiceBinder: Pid:3583 info:getPowerMode is 1\n" +
                    "12-26 22:06:44.690  1425  2399 D .publicadapter: BaseCanGetFun:getValue ID_TURN_LEFT_LIGHT_STATUS=0,sourceData:0\n" +
                    "12-26 22:06:45.000  1735  2599 I PowerServiceBinder: Pid:1 info:closeScreenLight type:1\n"
            )
        }
        stub("logcat", "cat ${PosixShell.path(log)}")
        val out = run("backlight")
        assertTrue(out, "| mScreenState=OFF\n| screenLight ivi=0\n" in out && "other" !in out)
        assertTrue(out, "closeScreenLight type:1\n=== evodeck brightness" in out)
        assertTrue(out, "getValue ID_IC_BRIGHTNESS=5" in out && "getBackLightBrightness type:2" in out && "info:getScreenLightBrightness" in out)
        assertFalse("чужое в раздел не попало", "getPowerMode" in out || "TURN_LEFT" in out)
        assertTrue(out, out.trimEnd().endsWith("=== evodeck screen on/off"))
        assertEquals(null, ScreenDiag.light(out).on)
    }

    // ---- помощник кнопок руля ----

    /** Кандидатов отбирает один grep; находится только сам помощник, а не диагностика, в тексте которой есть его имя. */
    @Test
    fun keysAgentIsFoundWithoutScanningEveryProcess() {
        org.junit.Assume.assumeTrue("нужен Linux: /proc и exec -a", File("/proc/self/cmdline").exists() && File("/bin/bash").exists())
        val p = ProcessBuilder("/bin/bash", "-c", "echo \$\$; exec -a app_process /bin/bash -c 'sleep 30; :' EvoKeys run").start()
        try {
            val pid = p.inputStream.bufferedReader().readLine()
            Thread.sleep(300)
            val cmd = DeviceDiag.extras("s").first { it.name == "device-keys-s.txt" }.cmd
            val o = PosixShell.eval(tmp.root, "PATH=${PosixShell.path(bin)}:\$PATH; export PATH\n$cmd").out
            val part = o.substringAfter("=== agent proc\n").substringBefore("=== dmesg")
            assertTrue(part, "pid=$pid ctx=" in part && "Uid:" in part)
            assertTrue(part, part.lines().count { it.startsWith("cmdline=") } == 1 && "EvoKeys run" in part)
        } finally {
            p.destroyForcibly()
        }
    }

    // ---- штатный помощник ----

    @Test
    fun assistantStateReachesExplanation() {
        val keys = tmp.newFolder("keys")
        File(keys, "active").writeText("231 nosera bcast\n")
        File(keys, "voice").writeText("sera=off want=off pid=2669 by=dump\n")
        File(keys, "agent.log").writeText(
            "1 ev scene=507 key=231 act=0 rep=0\n2 key=231 SINGLE held=165ms cap -> bcast\n3 voice sera=off want=off pid=2669 by=dump\n4 active [231 nosera bcast]\n"
        )
        val prefs = File(tmp.root, "features.xml").apply { writeText("<map>\n    <boolean name=\"f_mute_voice\" value=\"true\" />\n    <boolean name=\"f_wheel_remap\" value=\"true\" />\n</map>\n") }
        val ops = File(tmp.root, "appops.xml")
        val e = DeviceDiag.extras("s").first { it.name == "device-voice-s.txt" }
        val cmd = e.cmd.replace("/data/local/tmp/evodeck-keys", PosixShell.path(keys)).replace("/data/system/appops.xml", PosixShell.path(ops))
            .replace("/data/user/0/com.evolute.evodeck/shared_prefs/features.xml", PosixShell.path(prefs))
        fun out(xml: String): String {
            ops.writeText(xml)
            return PosixShell.eval(tmp.root, "PATH=${PosixShell.path(bin)}:\$PATH; export PATH\n$cmd").out
        }
        val pkg = MuteVoicePlan.TARGET
        val o = out("<app-ops>\n<pkg n=\"$pkg\">\n<uid n=\"10028\">\n<op n=\"27\" m=\"0\" />\n<op n=\"28\" m=\"1\" />\n</uid>\n</pkg>\n<pkg n=\"a.b\">\n<op n=\"28\" m=\"3\" />\n</pkg>\n</app-ops>\n")
        for (l in listOf("active=231 nosera bcast", "voice=sera=off want=off pid=2669 by=dump", "f_wheel_remap=true", "f_mute_voice=true", "play_audio=1",
            "3 voice sera=off want=off pid=2669 by=dump", "4 active [231 nosera bcast]", "2 key=231 SINGLE held=165ms cap -> bcast"))
            assertTrue("$l\n---\n$o", l in o.lines())
        assertFalse(o, "ev scene" in o)
        assertTrue(e.explain!!(o).contains("ЗАГЛУШЁН тумблером"))
        assertTrue("нет записи — штатно", "play_audio=3" in out("<pkg n=\"$pkg\">\n<op n=\"28\" />\n</pkg>\n").lines())
        assertTrue("нет пакета — неизвестно", "play_audio=?" in out("<app-ops />\n").lines())
    }

    // ---- что глушит ассистента ----

    private fun file(path: String, text: String) = File(tmp.root, path).apply { parentFile.mkdirs(); writeText(text) }

    /** Настоящая команда в песочнице: `/data`, `/proc` и `/dev/evodeck` — во временной папке. */
    private fun runMute(): String {
        val root = PosixShell.path(tmp.root)
        val cmd = DeviceDiag.muteCmd().replace("/data/", "$root/data/").replace("/proc/", "$root/proc/").replace("/dev/evodeck", "$root/dev/evodeck")
        return PosixShell.eval(tmp.root, "PATH=${PosixShell.path(bin)}:\$PATH; export PATH\n$cmd").out.replace(root, "")
    }

    private fun muteCar() {
        val prefs = "data/user/0/com.evolute.evodeck/shared_prefs"
        file("$prefs/features.xml", "<map>\n    <boolean name=\"f_mute_voice\" value=\"true\" />\n    <boolean name=\"f_car_voice_mute\" value=\"true\" />\n" +
            "    <string name=\"car_voice_items\">4110 light</string>\n    <boolean name=\"f_other\" value=\"true\" />\n</map>\n")
        file("$prefs/evodeck_wheel.xml", "<map>\n    <string name=\"voice_target\">custom</string>\n    <string name=\"voice_package\">org.my.assistant</string>\n</map>\n")
        file("data/system/users/0/settings_secure.xml", "<setting id=\"1\" name=\"assistant\" value=\"\" package=\"x\" /><setting id=\"2\" name=\"android_id\" value=\"SECRET\" />" +
            "<setting id=\"3\" name=\"voice_interaction_service\" value=\"com.x/.V\" />\n")
        file("data/system/packages.list", "com.huawei.voice.car 10028 0 /data/user/0/x\ncom.seres.settings 1000 0 /x\nru.yandex.yandexnavi 10041 0 /x\norg.my.assistant 10077 0 /x\n")
        file("data/system/appops.xml", "<app-ops v=\"1\">\n<uid n=\"10077\">\n<op n=\"28\" m=\"1\" />\n</uid>\n<pkg n=\"com.huawei.voice.car\">\n<uid n=\"10028\" p=\"false\">\n" +
            "<op n=\"27\" m=\"0\" />\n<op n=\"28\" m=\"1\" />\n</uid>\n</pkg>\n</app-ops>\n")
        file("data/local/tmp/evodeck/apply/evo-voice-apply.sh", "echo wait; echo \"APPLY_OK evo-voice alive pid=6976 cmd=\$1\"\n")
        file("data/local/tmp/evodeck/run/car-voice.on", "1 4110 light\n")
        file("data/user/0/com.evolute.evodeck/files/car-voice.log", "12-27 10:11:02.100 4109 ADS_SPEAK_BEWARE_BEHIND — подавлено\n12-27 10:12:00.000 4106 ADS_X — прозвучало\n")
        file("dev/evodeck/carvoice.alive", "1000 ver=3 voices=17 bad=0 miss=- set=1 4110 light   \n")
        file("proc/uptime", "1002.10 2000.00\n")
        file("data/local/tmp/evodeck/logs/car-voice.log", "rs stop1 status=57f\nremote_syscall nr=222\nup=110 MUTE light x\n")
        file("data/user/0/com.evolute.evodeck/files/mute-voice.log", "1798146041855 on: ok com.huawei.voice.car PLAY_AUDIO=ignore\n")
        val so = "${PosixShell.path(tmp.root)}/data/local/tmp/evodeck/bin/evo-carvoicehook64.so"
        file("proc/3244/maps", "7f00-7f01 r--p 0 fc:09 1 $so\n7f01-7f02 r-xp 0 fc:09 1 $so\n7f03-7f04 r-xp 0 fc:09 2 /system/lib64/libc.so\n")
        file("proc/2669/maps", "7f03-7f04 r-xp 0 fc:09 2 /system/lib64/libc.so\n")
        file("proc/6976/cmdline", "app_process\u0000/system/bin\u0000EvoVoiceMute\u0000run\u0000")
        file("proc/6976/attr/current", "u:r:shell:s0\u0000")
        stub("pidof", "case \"\$1\" in com.huawei.voice.car) echo 2669;; com.seres.settings) echo 3244;; *) exit 1;; esac")
        stub("pgrep", "echo 6976")
        stub("cmd", "case \"\$3\" in com.huawei.voice.car) echo 'PLAY_AUDIO: ignore; time=+2d10h ago';; *) echo 'No operations.'; echo 'Default mode: allow';; esac")
        val audio = file("audio", "MediaFocusControl dump time: 10:40:20\n\nAudio Focus stack entries (last is top of stack):\n" +
            "  source:android.os.BinderProxy@e2 -- pack: YandexMusicLite.KorenskoyR -- client: c -- gain: GAIN -- flags: DELAY_OK -- loss: none -- notified: true -- uid: 10050\n" +
            "12-27 10:39:06:855 requestAudioFocus() from uid/pid 10028/2669 clientId=x callingPack=com.huawei.voice.car req=3 flags=0x0 sdk=29\n" +
            "12-27 10:39:07:000 requestAudioFocus() from uid/pid 1000/1481 clientId=y callingPack=com.android.car req=2 flags=0x0 sdk=30\n" +
            "Stream volumes (device: index)\n- STREAM_MUSIC:\n   Muted: false\n   Min: 0\n   Max: 30\n   Current: 1000000 (bus): 14\n   Devices: bus\n" +
            "- STREAM_ASSISTANT:\n   Muted: true\n   Current: 40000000 (default): 0\n- mute affected streams = 0x2e\n- ringer mode muted streams = 0x0\nVolume Groups\n- VOLUME GROUP x\n   Muted: true\n   Current: 1\n" +
            "  AudioPlaybackConfiguration piid:15 type:android.media.SoundPool u/pid:1000/852 state:idle attr:AudioAttributes: usage=USAGE_ASSISTANCE_SONIFICATION tags= bundle=null\n" +
            "  AudioPlaybackConfiguration piid:79 type:android.media.SoundPool u/pid:10028/2669 state:idle attr:AudioAttributes: usage=USAGE_ASSISTANT content=CONTENT_TYPE_SPEECH flags=0x800 tags= bundle=null\n" +
            "  AudioPlaybackConfiguration piid:1087 type:android.media.AudioTrack u/pid:10050/22164 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0xA00 tags= bundle=null\n" +
            "\n  ducked players piids:\n\n  muted player piids:\n" +
            "12-27 10:39:06:879 new player piid:1095 uid/pid:10028/2669 type:android.media.AudioTrack attr:AudioAttributes: usage=USAGE_ASSISTANT content=CONTENT_TYPE_SPEECH flags=0x800 tags= bundle=null\n" +
            "12-27 10:39:06:880 new player piid:1096 uid/pid:110028/2669 type:x\n")
        stub("dumpsys", "case \"\$1\" in audio) cat ${PosixShell.path(audio)};; car_service) echo 'CarVolumeGroup(3) mute=false gain=20'; echo other;; esac")
    }

    @Test
    fun muteSnapshotAnswersWhatSilencesAssistant() {
        muteCar()
        val out = runMute()
        for ((name, _) in VoiceDiag.SECTIONS) assertTrue("нет раздела $name\n$out", "\n=== $name\n" in "\n$out")
        for (l in listOf(
            "com.huawei.voice.car uid=10028 pid=2669 saved=[op n=\"28\" m=\"1\" ] saved_uid=[] rc=0 live=[PLAY_AUDIO: ignore; time=+2d10h ago ]",
            "com.seres.settings uid=1000 pid=3244 saved=[] saved_uid=[] rc=0 live=[No operations. Default mode: allow ]",
            "org.my.assistant uid=10077 pid= saved=[] saved_uid=[op n=\"28\" m=\"1\" ] rc=0",
            "evo-voice-apply.sh: APPLY_OK evo-voice alive pid=6976 cmd=check", "car-voice.on=1 4110 light",
            "pid=6976 ctx=u:r:shell:s0 app_process /system/bin EvoVoiceMute run",
            "com.seres.settings pid=3244  2 /data/local/tmp/evodeck/bin/evo-carvoicehook64.so;", "\ndumpsys audio rc=",
            "piid:79 type:android.media.SoundPool u/pid:10028/2669 state:idle attr:AudioAttributes: usage=USAGE_ASSISTANT", "STREAM_ASSISTANT muted=true Current: 40000000 (default): 0",
            "CarVolumeGroup(3) mute=false", "1798146041855 on: ok com.huawei.voice.car", "up=110 MUTE light x"
        )) assertTrue("$l\n$out", l in out)
        for (l in listOf("f_other", "SECRET", "piid:15 ", "piid:1096", "uid/pid 1000/1481", "remote_syscall", "ru.yandex.searchplugin", " muted=true Current: 1\n")) assertFalse("$l\n$out", l in out)
        val s = VoiceDiag.summary(out)
        assertTrue(s.text, s.verdict.startsWith("заглушил EvoDeck — включён тумблер"))
        assertTrue(s.text, "кроме того: заглушены потоки STREAM_ASSISTANT" in s.lines)
        assertTrue(s.text, "кнопка голоса (231): приложение org.my.assistant" in s.lines)
        // Список в настройках — прежний, без подтверждения; на машине 4110 ещё молчит: сводка говорит и то, и другое.
        assertTrue(s.text, s.lines.any { it.endsWith("велено молчать: 1, из них предупреждений безопасности 0; отмечены без подтверждения и звучат: 4110") })
        assertTrue(s.text, s.lines.any { it.startsWith("фразы машины молчат на самом деле: фраз 2, из них предупреждений безопасности 1 [4110 light] — БЕЗОПАСНОСТЬ: 4110 «Не открывайте левую дверь»") })
        assertTrue(s.text, "не прозвучало из-за глушения, последнее: 12-27 10:11:02 4109 «Машина приближается сзади»" in s.lines)
        assertTrue(s.text, s.lines.any { it.startsWith("ассистент начинал говорить: 1 раз, последний — 12-27 10:39:06:879") })
        assertFalse(s.text, "НЕ СОБРАНО" in s.text)
    }

    /** `appops get` завис: один раз ждём 3 с, остальных не спрашиваем; `dumpsys audio` молчит — остальные разделы на месте. */
    @Test
    fun hungServicesDoNotEmptyTheSnapshot() {
        muteCar()
        stub("cmd", "echo x >> ${PosixShell.path(tmp.root)}/asked; exec sleep 20")
        stub("dumpsys", "exit 7")
        val out = runMute()
        assertEquals("спросили один раз", 1, File(tmp.root, "asked").readLines().size)
        // toybox timeout отдаёт 137, GNU/uutils timeout без --preserve-status — 124.
        assertTrue(out, Regex("rc=(124|137) live=\\[").containsMatchIn(out) && "rc=- live=[не спрашивали: предыдущий запрос завис ]" in out)
        // Код: 7, а у toybox `timeout` на мгновенной команде бывает 127.
        assertTrue(out, Regex("\ndumpsys audio rc=(7|127) size=0\n").containsMatchIn(out) && "=== logs/voice-mute.log" in out)
        val s = VoiceDiag.summary(out)
        assertTrue("ответ — из файла\n${s.text}", s.verdict.startsWith("заглушил EvoDeck"))
        assertTrue(s.text, s.lines.any { it.startsWith("НЕ СОБРАНО: dumpsys audio rc=") })
    }

    /** Чистая машина: ни файлов EvoDeck, ни ассистента. Каждый раздел всё равно подписан. */
    @Test
    fun muteSnapshotWithoutAnything() {
        stub("dumpsys", "exit 0")
        stub("pidof", "exit 1")
        stub("pgrep", "exit 1")
        val out = runMute()
        for ((name, _) in VoiceDiag.SECTIONS) assertTrue("нет раздела $name\n$out", "\n=== $name\n" in "\n$out")
        assertTrue(out, "packages.list не прочитан" in out)
        assertEquals("право на звук не прочитано, причина не ясна", VoiceDiag.summary(out).verdict)
    }

    @Test
    fun voiceAndSpeechKeepTheirSections() {
        stub("dumpsys", "exit 1")
        stub("logcat", "exit 1")
        val voice = run("voice")
        for (n in listOf("voice target", "voice 231 route", "voice settings", "voice a11y", "voice packages", "voice presses")) assertTrue("$n\n$voice", "=== $n\n" in voice)
        val speech = run("speech")
        for (n in listOf("helper", "voice toggles", "car voice hook", "car voice events", "avm voice", "players now", "packages", "appops PLAY_AUDIO", "tts engine", "dumpsys audio"))
            assertTrue("$n\n$speech", "=== $n\n" in speech)
    }

    // ---- снимок экрана ----

    private fun shot(): Pair<String?, String> {
        val f = File(tmp.root, "evo-screen.png")
        val cmd = DeviceDiag.shotCmd().replace(DeviceDiag.SHOT_FILE, PosixShell.path(f))
        return DeviceDiag.parseShot(PosixShell.eval(tmp.root, "PATH=${PosixShell.path(bin)}:\$PATH; export PATH\n$cmd").out)
    }

    @Test
    fun shotFromRootDomainIsEnough() {
        stub("id", "echo 0")
        stub("runcon", "echo лишний >&2; exit 1")
        stub("screencap", "printf PNGDATA > \"\$2\"")
        assertEquals("UE5HREFUQQ==" to "png su rc=0 size=7", shot())
    }

    /** Пакеты 26.12 22:42 и 22:45: снимка нет и причины тоже. Теперь — вторая попытка и обе причины в тексте. */
    @Test
    fun failedShotIsRetriedInShellDomain() {
        stub("id", "echo 0")
        stub("runcon", "shift; VIA=shell exec \"\$@\"")
        stub("screencap", "[ \"\$VIA\" = shell ] && { printf PNGDATA; exit 0; }; echo 'capture failed: -22' >&2; echo line2 >&2; exit 1")
        assertEquals("UE5HREFUQQ==" to "png su rc=1 size=0 capture failed: -22 line2; png shell rc=0 size=7", shot())

        // rc=0 и пустой файл — тоже не снимок.
        stub("screencap", "[ \"\$VIA\" = shell ] && exit 3; : > \"\$2\"")
        assertEquals(null to "png su rc=0 size=0; png shell rc=3 size=0", shot())
    }

    @Test
    fun failedShotWithoutRunconNamesReason() {
        stub("screencap", "echo 'not permitted' >&2; exit 1")
        val (png, how) = shot()
        assertEquals(null to "png su rc=1 size=0 not permitted", png to how)
        val s = ScreenDiag.summary("\n===== screenshot =====\n${ScreenDiag.shotLine(null, how)}\n").text
        assertTrue(s, "снимок экрана: НЕ СНЯТ — png su rc=1 size=0 not permitted" in s.lines())
    }

    // ---- помощники водителя: приборка QNX только на чтение ----

    private val adasCmd = DeviceDiag.extras("s").first { it.name == "device-adas-s.txt" }.cmd
    private val dexDir by lazy { tmp.newFolder("evodeck") }

    private fun runAdas(dex: String = "dex", marker: String? = null): String {
        File(dexDir, "evo.dex").writeText(dex)
        File(dexDir, "evo.dex.version").writeText((marker ?: "${EvoDex.sha256(dex.toByteArray())}-138") + "\n")
        return PosixShell.eval(tmp.root, "PATH=${PosixShell.path(bin)}:\$PATH; export PATH\n" + adasCmd.replace(EvoDex.DIR, PosixShell.path(dexDir))).out
    }

    /** Сбор логов идёт и при отказе раскладки: `app_process` с таким файлом не запускаем ни в одном домене. */
    @Test
    fun adasSnapshotIsSkippedWithoutWholeDex() {
        val log = File(tmp.root, "calls")
        for (s in listOf("app_process", "runcon")) stub(s, "echo $s >> ${PosixShell.path(log)}")
        for (out in listOf(runAdas(dex = ""), runAdas(marker = "0".repeat(64) + "-138"))) {
            assertTrue(out, out.contains("evo.dex пуст или повреждён, QnxCmd не запускаю"))
        }
        assertFalse(log.exists())
    }

    @Test
    fun adasSnapshotReadsClusterOnce() {
        stub("getprop", "echo '[seres.platform.config.medium.range.radar]: [1]'; echo '[seres.platform.config.tbox]: [1]'")
        val log = File(tmp.root, "calls")
        stub("app_process", "echo \"\$CLASSPATH \$*\" >> ${PosixShell.path(log)}; cat >> ${PosixShell.path(log)}; echo '@VehicleAdasWarn'; echo 'McuToSocAdasWarn:json:{\"len\":2,\"value\":\"/wA=\"}'")
        val out = runAdas()
        assertTrue(out, out.contains("medium.range.radar]: [1]") && !out.contains("tbox"))
        assertTrue(out, out.contains("McuToSocAdasWarn:json:"))
        assertFalse("второй вход не нужен", out.contains("домен shell"))
        val calls = log.readText()
        assertTrue(calls, calls.startsWith("${PosixShell.path(dexDir)}/evo.dex /system/bin QnxCmd   5000\ncat /pps/vehicle/mcu2soc/VehicleAdasWarn\n"))
        assertTrue(calls, calls.endsWith("echo __END__\n"))
        val note = DeviceDiag.extras("s").first { it.name == "device-adas-s.txt" }.explain!!(out)
        assertTrue(note, note.contains("Радар впереди: есть") && note.contains("приборка: предупреждений нет"))
    }

    @Test
    fun adasSnapshotRetriesInShellDomain() {
        stub("app_process", "cat >/dev/null; echo 'QNXCMD_FAIL ConnectException: EACCES' >&2")
        stub("runcon", "cat >/dev/null; echo \"runcon \$*\"")
        val out = runAdas()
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
