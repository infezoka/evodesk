package com.evolute.evodeck.core

import com.evolute.evodeck.feature.FeatureCatalog
import com.evolute.evodeck.feature.Kind
import com.evolute.evodeck.core.MuteVoicePlan.Want
import com.evolute.evodeck.core.wheel.WheelAction
import com.evolute.evodeck.core.wheel.WheelBinding
import com.evolute.evodeck.core.wheel.WheelDefaults
import com.evolute.evodeck.core.wheel.WheelGesture
import com.evolute.evodeck.core.wheel.WheelKeys
import com.evolute.evodeck.core.wheel.WheelMapping
import com.evolute.evodeck.core.wheel.WheelVoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MuteVoicePlanTest {

    private val pkg = MuteVoicePlan.TARGET

    @Test
    fun catalogToggleWithoutScript() {
        val f = FeatureCatalog.byId(MuteVoiceBridge.FEATURE_ID)!!
        assertEquals("mute_voice", f.id)
        assertEquals(Kind.TOGGLE, f.kind)
        assertEquals(FeatureCatalog.S_SOUND, f.section)
        assertEquals("Глушить голос штатного ассистента", f.title)
        assertTrue(f.script.isBlank())
        assertTrue(f.requires.contains("root ADB"))
        assertEquals("f_mute_voice", MuteVoiceBridge.PREF_KEY)
    }

    @Test
    fun targetIsOwnUidPackageNotSettings() {
        assertEquals("com.huawei.voice.car", pkg)
        assertEquals(28, MuteVoicePlan.OP_NUM)
    }

    @Test
    fun setCommandUsesTimeoutAndFileNoPipe() {
        val c = MuteVoicePlan.setCommand(pkg, "ignore")
        assertTrue(c.contains("timeout -s KILL 8 \$_b cmd appops set $pkg PLAY_AUDIO ignore </dev/null >/dev/null 2>&1"))
        assertTrue(c.contains("timeout -s KILL 8 \$_b cmd appops get $pkg PLAY_AUDIO </dev/null >"))
        assertFalse("не --uid: глушить весь uid нельзя", c.contains("--uid"))
        assertTrue(MuteVoicePlan.setCommand(pkg, "default").contains("PLAY_AUDIO default"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun setCommandRejectsUnsafeMode() {
        MuteVoicePlan.setCommand(pkg, "ignore; reboot")
    }

    @Test(expected = IllegalArgumentException::class)
    fun probeRejectsUnsafePackage() {
        MuteVoicePlan.probeCommand("a'b")
    }

    @Test
    fun probeCommandReadsFilesOnly() {
        val c = MuteVoicePlan.probeCommand(pkg)
        assertTrue(c.contains("/data/system/packages.list"))
        assertTrue(c.contains("/data/system/appops.xml"))
        assertFalse(c.contains("appops get"))
        assertFalse(c.contains("pm "))
    }

    private val xml = """
        <app-ops v="1">
        <pkg n="com.seres.settings">
        <uid n="1000">
        <op n="28" m="1" />
        </uid>
        </pkg>
        <pkg n="com.huawei.voice.car">
        <uid n="10028">
        <op n="4">
        <st n="858993459208" t="1793200342964" />
        </op>
        <op n="24" m="0" />
        </uid>
        </pkg>
        </app-ops>
    """.trimIndent()

    @Test
    fun modeFromXml() {
        assertEquals("default", MuteVoicePlan.modeFromXml(xml, pkg))
        assertEquals("ignore", MuteVoicePlan.modeFromXml(xml, "com.seres.settings"))
        assertNull(MuteVoicePlan.modeFromXml(xml, "com.other"))
        val allow = xml.replace("<op n=\"24\" m=\"0\" />", "<op n=\"28\" m=\"0\" />")
        assertEquals("allow", MuteVoicePlan.modeFromXml(allow, pkg))
        val noM = xml.replace("<op n=\"24\" m=\"0\" />", "<op n=\"28\">")
        assertEquals("default", MuteVoicePlan.modeFromXml(noM, pkg))
    }

    @Test
    fun parseProbe() {
        val out = "MV_UID=10028\nMV_SHARED=1\nMV_XML_BEGIN\n" +
            xml.lines().dropWhile { !it.contains("huawei") }.joinToString("\n") + "\nMV_XML_END\n"
        val p = MuteVoicePlan.parseProbe(out, pkg)
        assertEquals(10028, p.uid)
        assertEquals(1, p.sharedCount)
        assertEquals("default", p.mode)
        assertNull(MuteVoicePlan.targetProblem(p))
    }

    @Test
    fun targetProblems() {
        assertNotNull(MuteVoicePlan.targetProblem(MuteVoicePlan.Probe(null, 0, null)))
        assertTrue(MuteVoicePlan.targetProblem(MuteVoicePlan.Probe(1000, 55, null))!!.contains("системный uid"))
        assertTrue(MuteVoicePlan.targetProblem(MuteVoicePlan.Probe(10050, 2, null))!!.contains("общий"))
        assertNull(MuteVoicePlan.targetProblem(MuteVoicePlan.Probe(10028, 1, "allow")))
        // uid другого пользователя: appId 1000 — всё равно системный.
        assertNotNull(MuteVoicePlan.targetProblem(MuteVoicePlan.Probe(1001000, 1, null)))
    }

    @Test
    fun parseProbeMissingPackage() {
        val p = MuteVoicePlan.parseProbe("MV_UID=\nMV_XML_BEGIN\nMV_XML_END\n", pkg)
        assertNull(p.uid)
        assertNull(p.mode)
    }

    @Test
    fun prevAndRestore() {
        assertEquals("default", MuteVoicePlan.prevToStore(null))
        assertEquals("default", MuteVoicePlan.prevToStore("ignore"))
        assertEquals("allow", MuteVoicePlan.prevToStore("allow"))
        assertEquals("foreground", MuteVoicePlan.prevToStore("foreground"))
        assertEquals("default", MuteVoicePlan.prevToStore("junk"))
        assertEquals("default", MuteVoicePlan.restoreMode(null))
        assertEquals("allow", MuteVoicePlan.restoreMode("allow"))
    }

    @Test
    fun parseGetModeRealOutputs() {
        // Выводы с машины 21.12.2026.
        assertEquals("ignore", MuteVoicePlan.parseGetMode("MV_SET_RC=137\nMV_GET_RC=137\nPLAY_AUDIO: ignore\n"))
        assertEquals("default", MuteVoicePlan.parseGetMode("PLAY_AUDIO: default\n"))
        assertEquals("default", MuteVoicePlan.parseGetMode("No operations.\nDefault mode: allow\n"))
        assertEquals("allow", MuteVoicePlan.parseGetMode("PLAY_AUDIO: allow; time=+1m ago\n"))
        assertNull(MuteVoicePlan.parseGetMode("MV_SET_RC=137\nMV_GET_RC=137\n"))
    }

    @Test
    fun confirmed() {
        assertTrue(MuteVoicePlan.confirmed("ignore", "ignore"))
        assertFalse(MuteVoicePlan.confirmed("ignore", "default"))
        assertFalse(MuteVoicePlan.confirmed("ignore", null))
        assertTrue(MuteVoicePlan.confirmed("default", "default"))
        assertTrue(MuteVoicePlan.confirmed("default", "allow"))
        assertFalse(MuteVoicePlan.confirmed("default", null))
        assertTrue(MuteVoicePlan.confirmed("allow", "allow"))
    }

    @Test
    fun helperReplyIsLastApplyLine() {
        val ok = MuteVoicePlan.parseHelper("шум\nAPPLY_OK evo-voice on pid=812\n")
        assertTrue(ok.ok)
        assertEquals("evo-voice on pid=812", ok.detail)
        val bad = MuteVoicePlan.parseHelper("APPLY_OK x\nAPPLY_FAIL evo-voice rc=0 VOICE_FAIL java.lang.SecurityException")
        assertFalse(bad.ok)
        assertTrue(MuteVoicePlan.helperNote(true, bad).contains("журнал речи не ведётся (evo-voice rc=0"))
        assertFalse("аварийный выключатель — не «заглушено»", MuteVoicePlan.parseHelper("APPLY_SKIP killed").ok)
        assertFalse(MuteVoicePlan.parseHelper("sh: can't open").ok)
        assertEquals("нет ответа", MuteVoicePlan.parseHelper("").detail)
        assertEquals("журнал речи остановлен", MuteVoicePlan.helperNote(false, ok))
    }

    // ------------------------------------------------------------ «не глушить выбранный ассистент»

    @Test
    fun threeSeparateToggles() {
        val t = listOf(MuteVoiceBridge.FEATURE_ID, MuteVoiceBridge.KEEP_ID, CarVoiceBridge.FEATURE_ID).map { FeatureCatalog.byId(it)!! }
        assertEquals(
            listOf("Глушить голос штатного ассистента", "Не глушить выбранный ассистент", "Глушить только подсказки машины (ADAS, AVM)"),
            t.map { it.title }
        )
        assertTrue(t.all { it.section == FeatureCatalog.S_SOUND && it.kind == Kind.TOGGLE })
        assertEquals("рядом друг с другом", 2, FeatureCatalog.features.indexOf(t[2]) - FeatureCatalog.features.indexOf(t[0]))
        val bridge = repo("client/app/src/main/java/com/evolute/evodeck/core/MuteVoiceBridge.kt")
        assertTrue("без настройки — не глушим выбранного", bridge.contains("getBoolean(KEEP_KEY, true)"))
        assertTrue("само глушение — выкл", bridge.contains("getBoolean(PREF_KEY, false)"))
    }

    /** 27.12.2026, 10:38: глушение включено, на кнопку голоса выбран штатный ассистент — он «говорил» без звука. */
    @Test
    fun chosenAssistantIsNotMuted() {
        fun now(target: String?, keep: Boolean = true) = MuteVoicePlan.want(true, keep, MuteVoicePlan.chosen(target, null))
        assertEquals("Навигатор", Want.MUTE, now(WheelVoice.TARGET_NAVI))
        assertEquals("выбрали штатного", Want.CHOSEN, now(WheelVoice.TARGET_SYSTEM))
        assertEquals("другое приложение", Want.MUTE, now(WheelVoice.TARGET_CUSTOM))
        assertEquals(Want.MUTE, now(WheelVoice.TARGET_ALICE))
        assertEquals("получателя не выбирали — тумблер работает как обычно", Want.MUTE, now(null))
        assertEquals("«не глушить выбранный» выключено", Want.MUTE, now(WheelVoice.TARGET_SYSTEM, keep = false))
        assertEquals(Want.OFF, MuteVoicePlan.want(false, true, true))
        assertEquals("разные состояния — разные слова", 3, Want.entries.map(MuteVoicePlan::describe).toSet().size)
    }

    @Test
    fun wheelButtonAlsoCounts() {
        val navi = WheelVoice.TARGET_NAVI
        val key = WheelKeys.KEY_VOICE
        assertFalse("умолчания", MuteVoicePlan.chosen(navi, WheelMapping()))
        val seeded = WheelDefaults.seedVoice(WheelMapping(), navi)!!
        assertEquals(WheelAction.ASSISTANT, seeded.binding(key, WheelGesture.LONG).action)
        assertFalse("долгое назначил сам EvoDeck", MuteVoicePlan.chosen(navi, seeded))
        assertTrue(MuteVoicePlan.chosen(navi, seeded.withBinding(key, WheelGesture.DOUBLE, WheelBinding(WheelAction.ASSISTANT))))
        assertTrue(MuteVoicePlan.chosen(navi, WheelMapping().withBinding(87, WheelGesture.SINGLE, WheelBinding(WheelAction.VOICE, WheelVoice.TARGET_SYSTEM))))
        assertFalse(MuteVoicePlan.chosen(navi, WheelMapping().withBinding(87, WheelGesture.SINGLE, WheelBinding(WheelAction.VOICE, navi))))
    }

    /** Смена получателя, кнопок и хранитель приводят звук к выбору; вызов заглушённого ассистента говорит об этом. */
    @Test
    fun choiceIsWired() {
        fun code(p: String) = repo("client/app/src/main/java/com/evolute/evodeck/$p")
        val target = code("core/wheel/WheelKeyService.kt").substringAfter("fun setVoiceTarget(").substringBefore("\n        }\n")
        assertTrue(target.indexOf("WheelVoice.setTarget(ctx, target)") in 0 until target.indexOf("voiceMuteFollows(ctx)"))
        assertEquals(2, Regex("MuteVoiceBridge\\.refreshAsync\\(app\\)").findAll(code("core/wheel/WheelMappingStore.kt")).count())
        assertTrue(code("core/keep/FeatureKeeper.kt").contains("VoiceMutes.keep(app)"))
        assertTrue(code("core/assist/AssistLaunch.kt").contains("MuteVoiceBridge.want(ctx)"))
        assertTrue(code("EvoApplication.kt").contains("MuteVoiceBridge.init(this)"))
        assertTrue(code("core/Applier.kt").contains("MuteVoiceBridge.KEEP_ID"))
    }

    @Test
    fun helperRetriesSlowDown() {
        assertEquals(listOf(0L, 5L, 10L, 20L, 40L, 60L, 60L), listOf(0, 1, 2, 3, 4, 5, 90).map { MuteVoicePlan.retryMs(it) / 60_000L })
    }

    @Test(expected = IllegalArgumentException::class)
    fun helperCommandIsFixed() {
        MuteVoicePlan.helperCommand("on; reboot")
    }

    private fun repo(path: String) = generateSequence(java.io.File("").absoluteFile) { it.parentFile }
        .map { java.io.File(it, path) }.first { it.exists() }.readText()

    private val helperSh by lazy { repo("client/app/src/main/assets/evodeck/${MuteVoicePlan.HELPER}") }
    private val helperJava by lazy { repo("native/voice/EvoVoiceMute.java") }

    /**
     * Предупреждение «не открывайте дверь» заглушить нечем: ни в исходнике, ни в собранном dex нет вызовов, меняющих
     * чужой звук. Понадобятся — сначала доказать на машине, что предупреждения отличаются (docs/MUTE-VOICE.md).
     */
    @Test
    fun observerCannotMuteAnything() {
        val dex = generateSequence(java.io.File("").absoluteFile) { it.parentFile }
            .map { java.io.File(it, "client/app/src/main/assets/evodeck/evo-voice.dex") }.first { it.exists() }
            .readBytes().toString(Charsets.ISO_8859_1)
        assertTrue("это тот самый dex", dex.contains("EvoVoiceMute") && dex.contains("onPlaybackConfigChanged"))
        for (w in listOf("setVolume", "getPlayerProxy", "setStreamVolume", "adjustStreamVolume", "setStreamMute", "requestAudioFocus", "setMode", "appops")) {
            assertFalse("исходник: $w", helperJava.contains(w))
            assertFalse("dex: $w", dex.contains(w))
        }
        val sh = helperSh.lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        listOf("setenforce", "evo_se_", "evo-inject", "appops", "pm ", "am ", "settings ").forEach { assertFalse(it, sh.contains(it)) }
        assertTrue(sh.contains("runcon u:r:shell:s0"))
        val v = Regex("VERSION = \"(v\\d+)\"").find(helperJava)!!.groupValues[1]
        assertTrue("версии скрипта и dex", sh.contains("VERSION=$v\n") && dex.contains(v))
    }

    /** AppOps ставится одному ассистенту: пакетам, которые могут предупреждать, — никогда. */
    @Test
    fun appOpsNeverTouchesCarProcesses() {
        val bridge = repo("client/app/src/main/java/com/evolute/evodeck/core/MuteVoiceBridge.kt")
        assertEquals(1, Regex("MuteVoicePlan\\.setCommand\\(").findAll(bridge).count())
        assertTrue(bridge.contains("val pkg = MuteVoicePlan.TARGET"))
        assertTrue(FeatureCatalog.byId(MuteVoiceBridge.FEATURE_ID)!!.subtitle.contains("предупреждения машины остаются"))
    }

    /** Разряды журнала — настоящим кодом помощника. JRE без компилятора — пропуск. */
    @Test
    fun observerClassifiesPlayers() {
        // javax.tools нет в android boot classpath компиляции тестов — только через reflection.
        val javac = runCatching {
            Class.forName("javax.tools.ToolProvider").getMethod("getSystemJavaCompiler").invoke(null)
        }.getOrNull()
        org.junit.Assume.assumeTrue("нужен JDK", javac != null)
        val iface = Class.forName("javax.tools.JavaCompiler")
        val run = iface.methods.first {
            it.name == "run" && it.parameterCount == 4 && it.parameterTypes[0] == java.io.InputStream::class.java
        }
        val dir = java.nio.file.Files.createTempDirectory("evo-voice").toFile()
        try {
            val src = java.io.File(dir, "EvoVoiceMute.java").apply { writeText(helperJava) }
            val err = java.io.ByteArrayOutputStream()
            val rc = run.invoke(
                javac, null, err, err,
                arrayOf("-nowarn", "-encoding", "UTF-8", "-cp", System.getProperty("java.class.path"), "-d", dir.path, src.path)
            ) as Int
            assertEquals(err.toString(), 0, rc)
            java.net.URLClassLoader(arrayOf(dir.toURI().toURL()), javaClass.classLoader).use { cl ->
                val m = cl.loadClass("EvoVoiceMute").getDeclaredMethod("decide", String::class.java, String::class.java).apply { isAccessible = true }
                fun d(proc: String, usage: String, content: String) =
                    m.invoke(null, proc, "AudioAttributes: usage=USAGE_$usage content=CONTENT_TYPE_$content flags=0x0 tags= bundle=null")
                val s = "com.seres.settings"
                listOf("SAFETY", "VEHICLE_STATUS", "EMERGENCY", "ALARM", "NOTIFICATION_EVENT", "ANNOUNCEMENT").forEach { assertEquals(it, "WARN", d(s, it, "SPEECH")) }
                assertEquals("клип Настроек неотличим от предупреждения", "CAR", d(s, "MEDIA_AUDITION", "UNKNOWN"))
                assertEquals("CAR", d("$s:ui", "ASSISTANT", "SPEECH"))
                assertEquals("PLAIN", d(s, "MEDIA", "MUSIC"))
                assertEquals("SEEN", d("com.huawei.voice.car", "ASSISTANT", "SPEECH"))
                assertEquals("SEEN", d("com.seres.settingsx", "MEDIA_AUDITION", "UNKNOWN"))
                assertEquals("SKIP", d("ru.yandex.music", "MEDIA", "MUSIC"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
