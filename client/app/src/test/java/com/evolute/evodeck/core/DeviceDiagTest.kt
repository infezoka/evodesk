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
                "device-info-$stamp.txt",
                "device-avas-$stamp.txt",
                "device-hooks-$stamp.txt", "device-windows-$stamp.txt", "device-keys-$stamp.txt", "device-hvac-$stamp.txt",
                "device-crash-$stamp.txt", "device-logcat-$stamp.txt",
                "device-tombstone-$stamp.txt", "device-input-$stamp.txt", "device-compat-$stamp.txt", "device-adas-$stamp.txt",
                "device-voice-$stamp.txt", "device-speech-$stamp.txt", "device-speech-src-$stamp.txt"
            ),
            extras.map { it.name }
        )
        assertTrue(extras.all { it.deadlineMs in 1_000..30_000 && it.cmd.isNotBlank() })

        val all = extras.joinToString("\n") { it.cmd }
        listOf(
            "f_avas_mute", "status-avas_mute", "setting_sound_avas_mode|android.car.ADAPTER/avas_mode", "evo-avas-apply.sh check",
            "avas-trace.log", "evo-audio-apply.sh list",
            "cover-apply.log", "coverhook.log", "bardim-apply.log", "bardim-hook.log",
            "/dev/evodeck/cover.alive", "/dev/evodeck/bardim.alive", "barhide.state",
            "dumpsys window windows", "mAttrs=", "evo-coverhook|evo-bardimhook", "hvacd.log", "hvacd.state", "47654",
            "evodeck-keys", "agent.log", "evo-keys.out", "agent.pid",
            "EvoKeys|WheelKey", "logcat -d -b crash", "logcat -d -b main",
            "evo-voice-apply.sh list", "dumpsys audio", "dumpsys media.audio_flinger", "tts_default_synth", "com.seres.voicecontrol",
            "FATAL EXCEPTION", "media\\.listen",
            "/data/tombstones", "grep -v '\\.pb", "head -c 200000",
            "ro.vendor.build.fingerprint", "ro.vendor.build.version.incremental",
            "voice_(target|package)", "voice_interaction_service", "voice 231 route", "key=231|voice ",
            "CarInputService", "CoreSystemServer", "HardKey|CarInput",
            "com.seres.media.listen", "versionCode=", "avc:.*denied' || true"
        ).forEach { assertTrue("нет в командах: $it", all.contains(it)) }
    }

    @Test
    fun collectWritesRedactedFilesAndSkipsEmptyOutput() {
        val vin = "LSJW74U99PZ123456"
        val masked = "dev-0123456789abcdef"
        val out = tmp.newFolder("out")
        val files = DeviceDiag.collect(out, stamp, listOf(vin), masked) { cmd, _ ->
            if (cmd.contains("tombstones")) "tombstone vin=$vin" else "hook $vin\n"
        }
        assertEquals(DeviceDiag.extras(stamp).size, files.size)
        assertTrue(files.all { it.parentFile == out && it.length() > 0 })
        files.forEach { assertFalse(it.readText().contains(vin)) }
        assertTrue(files.all { it.readText().contains(masked) })

        val none = tmp.newFolder("none")
        assertTrue(DeviceDiag.collect(none, stamp, listOf(vin), masked) { _, _ -> " " }.isEmpty())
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
        assertTrue(DeviceDiag.collect(out, stamp, null, "dev-x", sh).isEmpty())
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

    @Test
    fun shellErrorIsReportedNotSilentlyDropped() {
        val out = tmp.newFolder("err")
        val n = DeviceDiag.extras(stamp).size
        var calls = 0
        val files = DeviceDiag.collect(out, stamp, listOf("id1234"), "dev-x") { _, _ ->
            calls++
            "err Adb timeout"
        }
        assertEquals(n, files.size)
        assertEquals("после ошибки ADB остальные команды не запускаются", 1, calls)
        assertTrue(files[0].readText().contains("(ошибка сбора) err Adb timeout"))
        assertTrue(files.drop(1).all { it.readText().contains(DeviceDiag.SKIPPED) })
    }

    @Test
    fun shellExceptionStopsRemainingExtras() {
        val out = tmp.newFolder("exc")
        val n = DeviceDiag.extras(stamp).size
        var calls = 0
        val files = DeviceDiag.collect(out, stamp, listOf(vin), "dev-x") { cmd, _ ->
            calls++
            if (cmd.contains("evodeck-keys")) throw IllegalStateException("adb gone $vin") else "ok\n"
        }
        assertEquals(n, files.size)
        // info, avas, hooks и windows ok, keys — исключение, дальше пропуск.
        assertEquals(5, calls)
        assertEquals("ok\n", files[0].readText())
        assertEquals("ok\n", files[1].readText())
        assertEquals("ok\n", files[2].readText())
        assertTrue("сводка экрана — перед выводом", files[3].readText().let { it.startsWith(ScreenDiag.TITLE) && it.endsWith("\nok\n") })
        assertTrue(files[4].readText().startsWith("(ошибка сбора) err adb gone"))
        assertFalse("VIN маскируется и в тексте ошибки", files[4].readText().contains(vin))
        assertTrue(files.drop(5).all { it.readText().contains(DeviceDiag.SKIPPED) })
    }

    @Test
    fun keysAgentScanDoesNotMatchDiagShellAndHvacLogsHaveOwnLimits() {
        val keys = DeviceDiag.extras(stamp).first { it.name.startsWith("device-keys-") }.cmd
        assertFalse("pgrep -f ловит сам sh -c диагностики", keys.contains("pgrep -f 'EvoKeys run'"))
        assertTrue(keys.contains("/proc/[0-9]*/cmdline"))
        assertTrue(keys.contains("app_process*|*/app_process*"))
        assertTrue(keys.contains("*'EvoKeys run'*"))
        val hvac = DeviceDiag.extras(stamp).first { it.name.startsWith("device-hvac-") }.cmd
        assertTrue(hvac.contains("tail -c ${DeviceDiag.APP_HVAC_LOG_MAX} /data/user/0/com.evolute.evodeck/files/hvac.log 2>&1"))
        assertTrue(hvac.contains("tail -c ${DeviceDiag.HVAC_LOG_MAX} \"\$f\""))
        assertFalse(hvac.contains("tail -c ${DeviceDiag.HOOK_MAX} "))
        val hooks = DeviceDiag.extras(stamp).first { it.name.startsWith("device-hooks-") }.cmd
        assertTrue(hooks.contains("tail -c ${DeviceDiag.HOOK_MAX} \"\$f\""))
    }
}
