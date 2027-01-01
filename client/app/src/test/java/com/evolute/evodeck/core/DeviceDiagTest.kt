package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Дополнительная диагностика в «Логи → Отправить разработчику»: команды, сборка, маскировка. */
class DeviceDiagTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val stamp = "20261223-120000"
    private val vin = "LSJW74U99PZ123456"

    private fun moduleFile(path: String): File =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    @Test
    fun extrasCoverHooksKeysHvacCrashTombstoneAndBuildInfo() {
        val extras = DeviceDiag.extras(stamp)
        assertEquals(
            listOf(
                "device-info-$stamp.txt", "device-mute-$stamp.txt", "device-voice-$stamp.txt",
                "device-avas-$stamp.txt",
                "device-hooks-$stamp.txt", "device-windows-$stamp.txt", "device-backlight-$stamp.txt",
                "device-keys-$stamp.txt", "device-hvac-$stamp.txt",
                "device-crash-$stamp.txt", "device-logcat-$stamp.txt",
                "device-tombstone-$stamp.txt", "device-input-$stamp.txt", "device-compat-$stamp.txt", "device-adas-$stamp.txt",
                "modem-diag-$stamp.txt",
                "device-speech-$stamp.txt", "device-speech-src-$stamp.txt"
            ),
            extras.map { it.name }
        )
        assertTrue(extras.all { it.deadlineMs in 1_000..30_000 && it.cmd.isNotBlank() })

        assertTrue(extras.first { it.name.startsWith("modem-diag-") }.cmd.contains("evo-modem.sh diag"))
        val all = extras.joinToString("\n") { it.cmd }
        listOf(
            "f_avas_mute", "status-avas_mute", "setting_sound_avas_mode|android.car.ADAPTER/avas_mode", "evo-avas-apply.sh check",
            "avas-trace.log", "evo-audio-apply.sh list",
            "cover-apply.log", "coverhook.log", "bardim-apply.log", "bardim-hook.log",
            "/dev/evodeck/cover.alive", "/dev/evodeck/bardim.alive", "barhide.state",
            "/sys/class/backlight", "com.ts.car.power/.PowerService", "ID_(SETTING_LIGHT_IVI|IC_BRIGHTNESS)",
            "dumpsys window windows", "mAttrs=", "evo-coverhook|evo-bardimhook", "hvacd.log", "hvacd.state", "47654",
            "evodeck-keys", "agent.log", "evo-keys.out", "agent.pid",
            "EvoKeys|WheelKey", "logcat -d -b crash", "logcat -d -b main",
            "evo-voice-apply.sh list", "dumpsys audio", "dumpsys media.audio_flinger", "tts_default_synth", "com.seres.voicecontrol",
            "FATAL EXCEPTION", "media\\.listen",
            "/data/tombstones", "grep -v '\\.pb", "head -c 200000",
            "ro.vendor.build.fingerprint", "ro.vendor.build.version.incremental",
            "voice_(target|package)", "voice_interaction_service", "voice 231 route", "=== assistant", "key=231 (SINGLE|LONG|held)",
            "-> Sera|sera: ", "f_wheel_remap f_mute_voice", "f_mute_voice|f_voice_keep_chosen|f_car_voice_mute|car_voice_",
            "cmd appops get \$p PLAY_AUDIO", "ru.yandex.yandexnavi", "ru.yandex.searchplugin",
            "voice_recognition_service", "evo-avmvoice-apply.sh", "[E]vo(Voice|Avm)Mute run", "/proc/\$q/maps", "carvoice.alive",
            "files/mute-voice.log", "files/car-voice.log", "logs/voice-mute.log", "logs/avm-voice.log", "CarAudioService",
            "CarInputService", "CoreSystemServer", "HardKey|CarInput",
            "com.seres.media.listen", "versionCode=", "avc:.*denied' || true"
        ).forEach { assertTrue("нет в командах: $it", all.contains(it)) }
    }

    @Test
    fun collectWritesRedactedFiles() {
        val vin = "LSJW74U99PZ123456"
        val masked = "dev-0123456789abcdef"
        val out = tmp.newFolder("out")
        val files = DeviceDiag.collect(out, stamp, listOf(vin), masked) { cmd, _ ->
            ok(if (cmd.contains("tombstones")) "tombstone vin=$vin" else "hook $vin\n")
        }
        assertEquals("и список, чем кончилась каждая", DeviceDiag.extras(stamp).size + 1, files.size)
        assertTrue(files.all { it.parentFile == out && it.length() > 0 })
        files.forEach { assertFalse(it.readText().contains(vin)) }
        assertTrue(files.dropLast(1).all { it.readText().contains(masked) })
    }

    @Test
    fun logsDialogCollectsDeviceExtrasBeforePacking() {
        val src = moduleFile("src/main/java/com/evolute/evodeck/DashboardActivity.kt").readText()
        assertTrue("сборка логов должна звать DeviceDiag.collect", src.contains("DeviceDiag.collect(dir, stamp, ids, masked)"))
        assertTrue("лишние файлы должны попасть в пакет", src.contains("DiagBundle.prepare(filesDir, dir, ids.orEmpty(), masked, extras)"))
        assertTrue("APK хостов добавляются после упаковки", src.contains("DeviceDiag.collectHostApks(dir, stamp, ids, masked)"))
        assertTrue("предупреждение должно упоминать tombstone", src.contains("свежий tombstone"))
        assertTrue("предупреждение должно упоминать APK", src.contains("APK media.listen/SystemUI"))
        assertTrue("предупреждение должно упоминать стек-трейсы", src.contains("стек-трейсы"))
        assertTrue("dmesg с avc/падениями", src.contains("dmesg: avc/signals"))
    }

    /** «Диагностика (bundle)»: снимок и подсветка попадают в текст, который разбирает [ScreenDiag]. */
    @Test
    fun blackScreenBundleHasShotAndBacklight() {
        val src = moduleFile("src/main/java/com/evolute/evodeck/DashboardActivity.kt").readText()
            .substringAfter("private fun collectDiagFiles").substringBefore("private fun tripUploadDialog")
        assertTrue(src.contains("sec(\"backlight\", com.evolute.evodeck.core.DeviceDiag.backlightCmd())"))
        assertTrue("снимок до текста", src.indexOf("= screenShot(diag)") in 0 until src.indexOf("buildString"))
        assertTrue(src.contains("===== screenshot =====\\n\").append(shot)"))
        assertTrue("снимок удаляется с машины", src.contains("rm -f \${com.evolute.evodeck.core.DeviceDiag.SHOT_FILE}"))
        assertTrue("без снимка причина в тексте", src.contains("ScreenDiag.shotLine(null, if (png == null) how"))
    }

    @Test
    fun shotAnswerIsParsed() {
        assertEquals("QUJD\nREVG" to "png su rc=0 size=6", DeviceDiag.parseShot("png su rc=0 size=6 \n--- base64\nQUJD\nREVG\n"))
        assertEquals(null to "png su rc=1 size=0 fail; png shell rc=137 size=0", DeviceDiag.parseShot("png su rc=1 size=0 fail\npng shell rc=137 size=0 \n--- base64\n"))
        assertEquals("обрыв до метки", null to "png su rc=0 size=6", DeviceDiag.parseShot("png su rc=0 size=6 \n"))
        assertEquals(null to "нет ответа: ", DeviceDiag.parseShot(""))
        val half = "png su rc=0 size=6 \n--- base64\nQUJD"
        assertEquals("недочитанный снимок не берём", null to "png su rc=0 size=6; снимок не дочитан: $eof", DeviceDiag.shotAnswer(DeviceDiag.Answer(half, null, eof)))
        assertEquals("QUJD", DeviceDiag.shotAnswer(ok(half)).first)
    }

    @Test
    fun hostApksCopiedOnlyWithinSizeLimits() {
        val out = tmp.newFolder("host")
        val cmds = ArrayList<String>()
        val files = DeviceDiag.collectHostApks(out, stamp, listOf(vin), "dev-x") { cmd, _ ->
            cmds += cmd
            when {
                cmd.contains("path com.seres.media.listen") -> "/system/app/MediaListen/base.apk\n"
                cmd.contains("path com.android.systemui") -> "/system/priv-app/SystemUI/base.apk\n"
                cmd.startsWith("stat -c %s '/system/app/MediaListen/base.apk'") -> "1024\n"
                cmd.startsWith("stat -c %s '/system/priv-app/SystemUI/base.apk'") ->
                    "${DeviceDiag.HOST_APK_TOTAL_MAX + 1}\n"
                cmd.startsWith("cp '/system/app/MediaListen/base.apk' '") -> {
                    val dst = cmd.substringAfter("cp '/system/app/MediaListen/base.apk' '").substringBefore("'")
                    File(dst).writeBytes(ByteArray(1024))
                    ""
                }
                else -> ""
            }
        }
        assertEquals(
            listOf("host-media-listen-$stamp.apk", "device-host-apks-$stamp.txt"),
            files.map { it.name }
        )
        assertEquals(1024L, files[0].length())
        val report = files[1].readText()
        assertTrue(report.contains("com.seres.media.listen: included"))
        assertTrue(report.contains("com.android.systemui: skip too_big"))
        assertTrue("огромный SystemUI не копируется", cmds.none { it.startsWith("cp '/system/priv-app/SystemUI") })

        val none = tmp.newFolder("host2")
        val only = DeviceDiag.collectHostApks(none, stamp, listOf(vin), "dev-x") { _, _ -> "" }
        assertEquals(listOf("device-host-apks-$stamp.txt"), only.map { it.name })
        assertTrue(only[0].readText().contains("path_missing"))
    }

    @Test
    fun nullIdsDisableExtrasAndHostApksBeforeShell() {
        val out = tmp.newFolder("privacy")
        var calls = 0
        val sh = { _: String, _: Long -> calls++; "log $vin" }
        assertTrue(DeviceDiag.collect(out, stamp, null, "dev-x") { c, ms -> ok(sh(c, ms)) }.isEmpty())
        assertTrue(DeviceDiag.collectHostApks(out, stamp, null, "dev-x", sh).isEmpty())
        assertEquals("без ids shell не вызывается", 0, calls)
        assertTrue(out.list().isNullOrEmpty())
    }

    @Test
    fun hostApkPartialCopyIsDeletedAndBadPathSkipped() {
        val out = tmp.newFolder("partial")
        val files = DeviceDiag.collectHostApks(out, stamp, listOf(vin), "dev-x") { cmd, _ ->
            when {
                cmd.contains("path com.seres.media.listen") -> "/system/app/Odd'Name/base.apk\n"
                cmd.contains("path com.android.systemui") -> "/system/priv-app/SystemUI/base.apk\n"
                cmd.startsWith("stat -c %s '/system/priv-app/SystemUI/base.apk'") -> "1024\n"
                cmd.startsWith("cp '/system/priv-app/SystemUI/base.apk' '") -> {
                    val dst = cmd.substringAfter("cp '/system/priv-app/SystemUI/base.apk' '").substringBefore("'")
                    File(dst).writeBytes(ByteArray(1023))
                    ""
                }
                else -> ""
            }
        }
        assertEquals(listOf("device-host-apks-$stamp.txt"), files.map { it.name })
        val report = files[0].readText()
        assertTrue(report.contains("com.seres.media.listen: skip bad_path"))
        assertTrue(report.contains("com.android.systemui: skip copy_failed"))
        assertTrue("частичный APK удалён", out.listFiles()!!.none { it.name.endsWith(".apk") })
    }

    // ---- сбой одной команды и причина в отчёте ----

    private val eof = "ADB закрыл сеанс до конца команды (EOFException)"
    private fun ok(text: String) = DeviceDiag.Answer(text)
    private fun named(name: String) = DeviceDiag.extras(stamp).first { it.name == "device-$name-$stamp.txt" }.cmd
    private fun List<File>.text(name: String) = first { it.name == "device-$name-$stamp.txt" }.readText()

    /** ADB пропал совсем: проверяем связь дважды и не ждём срока каждой команды. */
    @Test
    fun deadAdbStopsCollectingWithReason() {
        val cmds = ArrayList<String>()
        var paused = 0L
        val files = DeviceDiag.collect(tmp.newFolder("err"), stamp, listOf("id1234"), "dev-x", { paused += it }) { cmd, _ ->
            cmds += cmd
            DeviceDiag.Answer("", null, "нет связи: ConnectException: refused")
        }
        assertEquals(DeviceDiag.extras(stamp).size + 1, files.size)
        assertEquals(listOf(DeviceDiag.extras(stamp)[0].cmd, DeviceDiag.ALIVE_CMD, DeviceDiag.ALIVE_CMD), cmds)
        assertEquals(1_000L, paused)
        assertTrue(files[0].readText(), files[0].readText().startsWith("(ошибка сбора) нет связи: ConnectException: refused"))
        for (f in files.drop(1).dropLast(1)) {
            assertTrue(f.readText().contains(DeviceDiag.SKIPPED))
            assertTrue("причина в каждом файле", f.readText().contains("причина: device-info-$stamp.txt — нет связи: ConnectException"))
        }
    }

    /** Пакет 27.12.2026 10:56: оборвался `device-keys`, и пустыми ушли voice, speech, logcat и input. */
    @Test
    fun oneBrokenSessionDoesNotEmptyTheRest() {
        var calls = 0
        val files = DeviceDiag.collect(tmp.newFolder("keys"), stamp, listOf(vin), "dev-x", {}) { cmd, _ ->
            when (cmd) {
                DeviceDiag.ALIVE_CMD -> ok("evo-ok\n")
                named("keys") -> { calls++; throw java.io.EOFException() }
                else -> ok("данные")
            }
        }
        assertEquals("быстрый обрыв без вывода — вторая попытка", 2, calls)
        assertTrue(files.text("keys"), files.text("keys").startsWith("(ошибка сбора) $eof"))
        for (n in listOf("voice", "speech", "speech-src", "logcat", "input", "mute")) assertTrue(n, "данные" in files.text(n))
        assertTrue(files.none { DeviceDiag.SKIPPED in it.readText() || "null" in it.readText() })
        val log = files.text("collect")
        assertTrue(log, "device-keys-$stamp.txt: 0.0 с из 12, код нет, 0 зн., ОБРЫВ: $eof, со второй попытки; первая: $eof" in log)
        assertTrue(log, "device-voice-$stamp.txt: 0.0 с из 15, код 0, 6 зн.\n" in log)
    }

    @Test
    fun secondTryIsUsedAndNoted() {
        var calls = 0
        val files = DeviceDiag.collect(tmp.newFolder("retry"), stamp, listOf(vin), "dev-x", {}) { cmd, _ ->
            if (cmd == DeviceDiag.ALIVE_CMD) ok("evo-ok")
            else if (cmd == named("speech") && calls++ == 0) DeviceDiag.Answer("", null, eof, 100)
            else ok("данные")
        }
        assertEquals("данные\n", files.text("speech"))
        assertTrue("device-speech-$stamp.txt: 0.0 с из 28, код 0, 6 зн., со второй попытки; первая: $eof" in files.text("collect"))
    }

    /** Оборвалось посередине: что пришло — в файле и в сводке, повтора нет. */
    @Test
    fun partialOutputIsKept() {
        var calls = 0
        val files = DeviceDiag.collect(tmp.newFolder("part"), stamp, listOf(vin), "dev-x", {}) { cmd, _ ->
            when (cmd) {
                DeviceDiag.ALIVE_CMD -> ok("evo-ok")
                named("mute") -> { calls++; DeviceDiag.Answer("=== toggles\n<boolean name=\"f_mute_voice\" value=\"true\" />\n", null, "вышел срок команды", 28_000) }
                else -> ok("x")
            }
        }
        assertEquals(1, calls)
        val t = files.text("mute")
        assertTrue(t, t.startsWith(VoiceDiag.TITLE + "\nВЫВОД: право на звук не прочитано"))
        assertTrue(t, "«Глушить голос штатного ассистента»: ВКЛЮЧЁН" in t && "НЕ СОБРАНО: кнопка голоса" in t)
        assertTrue(t, t.trimEnd().endsWith("(сбор оборван через 28.0 с: вышел срок команды; выше — всё, что успело прийти)"))
    }

    /** ADB жив, а команды падают одна за другой: сбор не растягиваем. */
    @Test
    fun repeatedFailuresStopCollecting() {
        fun failed(ms: Long): Int {
            var n = 0
            DeviceDiag.collect(tmp.newFolder(), stamp, listOf(vin), "dev-x", {}) { cmd, _ ->
                if (cmd == DeviceDiag.ALIVE_CMD) ok("evo-ok") else { n++; DeviceDiag.Answer("часть", null, "вышел срок команды", ms) }
            }
            return n
        }
        assertEquals(DeviceDiag.FAILS_MAX, failed(5_000))
        assertEquals("по времени — раньше", 2, failed(25_000))
    }

    @Test
    fun emptyOutputSaysSoWithExitCode() {
        val files = DeviceDiag.collect(tmp.newFolder("blank"), stamp, listOf(vin), "dev-x", {}) { _, _ -> DeviceDiag.Answer(" \n", 1, null, 200) }
        assertEquals("(пусто: команда отработала за 0.2 с без вывода, код 1)\n", files.text("speech"))
    }

    @Test
    fun errorTextIsRedacted() {
        val files = DeviceDiag.collect(tmp.newFolder("exc"), stamp, listOf(vin), "dev-x", {}) { cmd, _ ->
            if (cmd == DeviceDiag.ALIVE_CMD) ok("evo-ok") else if (cmd == named("keys")) throw IllegalStateException("adb gone $vin") else ok("ok\n")
        }
        assertTrue(files.text("keys").startsWith("(ошибка сбора) IllegalStateException: adb gone "))
        assertTrue("VIN маскируется и в тексте ошибки", files.none { vin in it.readText() })
        assertTrue("сводка экрана — перед выводом", files.text("windows").let { it.startsWith(ScreenDiag.TITLE) && it.endsWith("\nok\n") })
        assertEquals("ok\n", files.text("info"))
    }

    // ---- чтение сеанса ADB ----

    private fun out(s: String) = dadb.AdbShellPacket.StdOut(s.toByteArray())

    @Test
    fun sessionIsReadToExitCode() {
        val q = ArrayDeque(listOf(out("Гол"), dadb.AdbShellPacket.StdError("!".toByteArray()), out("ос"), dadb.AdbShellPacket.Exit(byteArrayOf(-119))))
        val a = DeviceDiag.read(Deadline.after(5_000)) { q.removeFirst() }
        assertEquals("Гол!ос" to 137, a.text to a.code)
        assertEquals(null, a.error)
        // Буква на границе пакетов не бьётся.
        val b = "ю".toByteArray()
        val r = ArrayDeque(listOf(dadb.AdbShellPacket.StdOut(b.copyOfRange(0, 1)), dadb.AdbShellPacket.StdOut(b.copyOfRange(1, 2)), dadb.AdbShellPacket.Exit(byteArrayOf(0))))
        assertEquals("ю", DeviceDiag.read(Deadline.NONE) { r.removeFirst() }.text)
    }

    @Test
    fun brokenSessionKeepsTextAndNamesReason() {
        fun broken(t: Throwable): DeviceDiag.Answer {
            var n = 0
            return DeviceDiag.read(Deadline.NONE) { if (n++ == 0) out("начало") else throw t }
        }
        broken(java.io.EOFException()).let { assertEquals(Triple("начало", null, eof), Triple(it.text, it.code, it.error)) }
        assertEquals("молчание дольше срока ADB (Read timed out)", broken(java.net.SocketTimeoutException("Read timed out")).error)
        assertEquals("без текста — имя класса", "IOException", broken(java.io.IOException()).error)
        assertEquals("начало\n(оборвано: $eof)", broken(java.io.EOFException()).plain())
        assertEquals("err $eof", DeviceDiag.Answer("", null, eof).plain())
    }

    @Test
    fun deadlineCutsEndlessOutput() {
        var now = 0L
        val a = DeviceDiag.read(Deadline.after(3_000, { now }, {})) { now += 1_000; out("x") }
        assertEquals("xxx" to "вышел срок команды", a.text to a.error)
    }

    @Test
    fun keysAgentScanDoesNotMatchDiagShellAndHvacLogsHaveOwnLimits() {
        val keys = DeviceDiag.extras(stamp).first { it.name.startsWith("device-keys-") }.cmd
        assertFalse("pgrep -f ловит сам sh -c диагностики", keys.contains("pgrep -f 'EvoKeys run'"))
        assertTrue("кандидатов отбирает один grep, а не tr на каждый процесс", keys.contains("grep -al EvoKeys /proc/[0-9]*/cmdline"))
        assertTrue(keys.contains("app_process*|*/app_process*"))
        assertTrue(keys.contains("*'EvoKeys run'*"))
        val hvac = DeviceDiag.extras(stamp).first { it.name.startsWith("device-hvac-") }.cmd
        assertTrue(hvac.contains("tail -c ${DeviceDiag.APP_HVAC_LOG_MAX} /data/user/0/com.evolute.evodeck/files/hvac.log 2>&1"))
        assertTrue(hvac.contains("tail -c ${DeviceDiag.HVAC_LOG_MAX} \"\$f\""))
        assertFalse(hvac.contains("tail -c ${DeviceDiag.HOOK_MAX} "))
        val hooks = DeviceDiag.extras(stamp).first { it.name.startsWith("device-hooks-") }.cmd
        assertTrue(hooks.contains("tail -c ${DeviceDiag.HOOK_MAX} \"\$f\""))
    }

    /** Диагностика голоса ничего не меняет ни в настройках, ни в чужих приложениях. */
    @Test
    fun voiceDiagnosticsOnlyRead() {
        for (n in listOf("mute", "voice", "speech", "speech-src")) {
            val c = named(n)
            for (bad in listOf("appops set", "appops reset", "settings put", "settings delete", "setenforce", "chcon", "chmod", "force-stop", " kill ",
                "am start", "sed -i", "setprop", " rm ", " mv ", " cp ", "tee ", "evo-inject", ".sh on", ".sh off")) assertFalse("$n: $bad", bad in c)
            val writes = Regex("(?<![0-9])>+ *(?!/dev/null|&)[\\w\"'\$/][^ ]*|2> *(?!/dev/null|&)")
                .findAll(c.replace(Regex("sed -n \"(?:\\\\.|[^\"\\\\])*\""), "sed").replace(Regex("'[^']*'"), "''")).map { it.value }.toList()
            assertEquals("$n: вывод только в /dev/null", emptyList<String>(), writes)
        }
    }
}
