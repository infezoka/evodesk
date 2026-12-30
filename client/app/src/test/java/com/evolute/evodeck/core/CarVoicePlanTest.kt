package com.evolute.evodeck.core

import com.evolute.evodeck.feature.FeatureCatalog
import com.evolute.evodeck.feature.Risk
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Глушить только подсказки машины (ADAS, AVM)» (docs/MUTE-VOICE.md, «Фразы Настроек»). */
class CarVoicePlanTest {

    private fun file(path: String): File =
        generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, path) }.first { it.exists() }

    private val assets = "client/app/src/main/assets/evodeck"

    private fun row(t: String, tag: String, msg: String) = "12-24 21:00:$t W/Settings-$tag( 2345): $msg\n"

    private fun reply(ok: Boolean, detail: String) = MuteVoicePlan.HelperReply(ok, detail)

    @Test
    fun oneAdvancedToggleOffByDefault() {
        val f = FeatureCatalog.byId(CarVoiceBridge.FEATURE_ID)!!
        assertEquals("id прежнего тумблера: включённый остаётся включённым", "car_voice_mute", f.id)
        assertEquals(Risk.ADVANCED, f.risk)
        assertTrue("предупреждение видно до включения", f.subtitle.contains("возьмите управление"))
        assertEquals("конкурирующих тумблеров нет", 1, FeatureCatalog.features.count { it.title.contains("подсказк") })
        assertFalse("включение ассистента это не трогает", file("client/app/src/main/java/com/evolute/evodeck/core/MuteVoiceBridge.kt").readText().contains("CarVoicePlan"))
        val bridge = file("client/app/src/main/java/com/evolute/evodeck/core/CarVoiceBridge.kt").readText()
        assertTrue("без настройки — выкл", bridge.contains("getBoolean(PREF_KEY, false)"))
    }

    /** Хук живёт только в Настройках, помощник глушит только камеру: ассистент, Навигатор, Алиса и TTS — другие процессы. */
    @Test
    fun onlySettingsAndParkingAreMuted() {
        fun script(n: String) = file("$assets/$n").readText().lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        assertEquals(listOf("com.seres.settings"), Regex("(?m)^HOST=(\\S+)").findAll(script(CarVoicePlan.SCRIPT)).map { it.groupValues[1] }.toList())
        val avm = file("native/voice/EvoAvmMute.java").readText()
        val all = CarVoicePlan.command("on", CarVoicePlan.ALL - CarVoicePlan.AVM) + CarVoicePlan.command("off") + CarVoicePlan.avmCommand("on") +
            script(CarVoicePlan.SCRIPT) + script(CarVoicePlan.AVM_SCRIPT)
        for (other in listOf("com.huawei", "yandex", "appops", "PLAY_AUDIO")) {
            assertFalse(other, all.contains(other, ignoreCase = true))
            assertFalse("EvoAvmMute: $other", avm.contains(other, ignoreCase = true))
        }
        assertTrue(avm.contains("com.seres.avm"))
        assertFalse("ассистент не глушится заодно", file("client/app/src/main/java/com/evolute/evodeck/core/CarVoiceBridge.kt").readText().contains("MuteVoiceBridge.set("))
    }

    /** Выключение возвращает и хук, и автопарковку, даже если выбор пуст или в нём был только один из них. */
    @Test
    fun offRestoresBoth() {
        val bridge = file("client/app/src/main/java/com/evolute/evodeck/core/CarVoiceBridge.kt").readText()
        assertTrue(bridge.contains("apply(app, if (on) selected(app) else emptySet(), shell)"))
        assertTrue(CarVoicePlan.command("off").endsWith("${CarVoicePlan.SCRIPT} off 2>&1"))
        assertTrue(CarVoicePlan.avmCommand("off").endsWith("${CarVoicePlan.AVM_SCRIPT} off 2>&1"))
        assertFalse("хук не ответил на «off» — это отказ", CarVoicePlan.outcome(emptySet(), reply(false, "off: hook silent"), reply(true, "off")).first)
        assertFalse(CarVoicePlan.outcome(emptySet(), reply(true, "off"), reply(false, "busy")).first)
    }

    @Test
    fun listIsCompleteAndSafetyIsMarked() {
        assertEquals((4100..4116).map { "$it" }.toSet() + setOf("light", "phone", "other", "avm"), CarVoicePlan.ALL)
        assertEquals("без повторов", CarVoicePlan.ITEMS.size, CarVoicePlan.ALL.size)
        assertEquals(setOf("4106", "4107", "4108", "4113", "4114", "light", "phone"), CarVoicePlan.COMFORT)
        val screen = file("client/app/src/main/java/com/evolute/evodeck/ui/sound/CarVoiceActivity.kt").readText()
        for (w in listOf("БЕЗОПАСНОСТЬ", "Вернуть все подсказки", "Только комфорт", "недоступно в этой прошивке")) assertTrue(w, screen.contains(w))
        assertFalse("кнопки «выбрать всё» больше нет", screen.contains("Выбрать все"))
        assertTrue(file("client/app/src/main/AndroidManifest.xml").readText().contains(".ui.sound.CarVoiceActivity"))
        assertTrue("экран открывается", file("client/app/src/main/java/com/evolute/evodeck/ui/sound/SystemSoundsDialog.kt").readText().contains("CarVoiceActivity::class"))
    }

    @Test
    fun selectionIsSavedAndMigrated() {
        assertEquals("старый тумблер теперь глушит только свет (DOW не трогаем)", setOf("light"), CarVoicePlan.migrate(true))
        assertEquals("безопасность сама не глушится", CarVoicePlan.COMFORT, CarVoicePlan.migrate(false))
        assertEquals(CarVoicePlan.COMFORT, CarVoicePlan.selection(null))
        assertEquals("пустой выбор — не «выбора не было»", emptySet<String>(), CarVoicePlan.selection(""))
        assertEquals("неизвестное отбрасывается, известное сохраняется", setOf("4106", "4110", "avm"), CarVoicePlan.selection("avm 9999 4106 4110 4110; x"))
        for (s in listOf(CarVoicePlan.ALL, CarVoicePlan.COMFORT, setOf("4116"), emptySet())) {
            assertEquals(s, CarVoicePlan.selection(CarVoicePlan.format(s)))
        }
    }

    @Test
    fun safetyPhrasesCanBeSelectedManually() {
        val safetyIds = CarVoicePlan.ITEMS.filter { it.safety }.map { it.id }.toSet()
        assertTrue("по умолчанию safety не отмечены", CarVoicePlan.selection(null).none { it in safetyIds })
        assertEquals(setOf("4110", "4111", "4100"), CarVoicePlan.selection("4110 4111 4100"))
        assertTrue(CarVoicePlan.command("on", setOf("4110")).endsWith("evo-carvoice-apply.sh on safety:4110 2>&1"))
        assertTrue(CarVoicePlan.command("check", setOf("4111")).endsWith("evo-carvoice-apply.sh check safety:4111 2>&1"))
        assertTrue(runCatching { CarVoicePlan.command("on", setOf("avm")) }.isFailure)
        val screen = file("client/app/src/main/java/com/evolute/evodeck/ui/sound/CarVoiceActivity.kt").readText()
        assertTrue("строки safety кликабельны вручную", !screen.contains("clickable(enabled = !item.safety)"))
        assertTrue("предупреждение о риске осталось", "Заглушено предупреждений безопасности" in screen)
    }

    private val safety = CarVoicePlan.ITEMS.filter { it.safety }.map { it.id }.toSet()

    /** Ни пресет, ни кнопка группы предупреждение не глушат; вернуть звук можно одним касанием. */
    @Test
    fun presetsAndGroupsNeverMuteSafety() {
        assertEquals(14, safety.size)
        assertEquals(safety, CarVoicePlan.ALL.filter { CarVoicePlan.isSafety(it) }.toSet())
        assertTrue("незнакомый номер — безопасность", CarVoicePlan.isSafety("4117"))
        for (g in CarVoicePlan.ITEMS.groupBy { it.group }.values.map { l -> l.map { it.id }.toSet() }) {
            val tap = CarVoicePlan.groupTap(g, emptySet())
            if (g.any { it in CarVoicePlan.COMFORT }) assertEquals("Глушить комфорт" to (g intersect CarVoicePlan.COMFORT), tap) else assertEquals(null, tap)
            for (id in g) assertEquals("Вернуть группу" to emptySet<String>(), CarVoicePlan.groupTap(g, setOf(id)))
            assertEquals("чужие группы не тронуты", CarVoicePlan.ALL - g, CarVoicePlan.groupTap(g, CarVoicePlan.ALL)!!.second)
        }
    }

    @Test
    fun safetyNeedsItsOwnConfirmation() {
        assertEquals(CarVoicePlan.COMFORT, CarVoicePlan.allowed(CarVoicePlan.ALL, emptySet()))
        assertEquals(CarVoicePlan.COMFORT + "4109", CarVoicePlan.allowed(CarVoicePlan.ALL, setOf("4109")))
        assertEquals("подтверждение само не глушит", setOf("light"), CarVoicePlan.allowed(setOf("light"), setOf("4109")))
    }

    /** Экран: предупреждение глушит только диалог, а его кнопка ждёт галочку. */
    @Test
    fun screenAsksBeforeMutingSafety() {
        val screen = file("client/app/src/main/java/com/evolute/evodeck/ui/sound/CarVoiceActivity.kt").readText()
        assertTrue(screen.contains("if (on) choose(chosen - item.id) else if (item.safety) ask(item) else choose(chosen + item.id)"))
        assertEquals("одно место, где глушат предупреждение", 1, Regex("CarVoiceBridge\\.muteSafety\\(").findAll(screen).count())
        assertTrue(screen.substringAfter("SafetyDialog(item, master").substringBefore("Column(").contains("CarVoiceBridge.muteSafety("))
        assertTrue(screen.contains("var agreed by remember(item.id) { mutableStateOf(false) }") && screen.contains("TextButton(enabled = agreed, onClick = onMute)"))
        for (w in listOf("Заглушить предупреждение безопасности?", "Оставить звук", "снова звучат")) assertTrue(w, screen.contains(w))
        val others = File(file("client/app/src/main/AndroidManifest.xml").parentFile, "java").walkTopDown().filter { it.extension == "kt" && "muteSafety(" in it.readText() }.map { it.name }.toSet()
        assertEquals(setOf("CarVoiceActivity.kt", "CarVoiceBridge.kt"), others)
        val dash = file("client/app/src/main/java/com/evolute/evodeck/DashboardActivity.kt").readText().substringAfter("private fun onToggle(").substringBefore("private fun toggle(")
        assertTrue("включение тумблера с подтверждёнными предупреждениями переспрашивает", dash.contains("Замолчат предупреждения безопасности") && dash.contains("confirm("))
    }

    @Test
    fun journalNamesPhrases() {
        assertEquals("БЕЗОПАСНОСТЬ: 4109 «Машина приближается сзади»; комфорт: light «Включите фары»", CarVoicePlan.names(setOf("light", "4109")))
        assertTrue(CarVoicePlan.name("avm").startsWith("avm «Парковка начата»"))
        val m = CarVoicePlan.mechanism(setOf("light", "phone"), reply(true, "evo-carvoice on pid=1 miss=phone"), reply(true, "off"))
        assertTrue("чего нет в прошивке, то не заглушено: $m", m.contains("заглушено фраз 1, из них предупреждений безопасности 0 [light]"))
        val events = CarVoicePlan.parseEvents(
            row("01.000", "AdasTts", "doDispatch: action = ADS_SPEAK_BEWARE_BEHIND data = 4109") +
                row("05.000", "AdasTts", "doDispatch: action = ADS_SPEAK_LANE_CHANGE_RIGHT data = 4114") +
                row("09.000", "AdasTts", "doDispatch: action = ADS_SPEAK_NEW data = 4117") + "12-24 21:00:20.000 I/Settings-Now( 0): now\n"
        )
        val avm = listOf("12-24 21:00:06.000 MUTE com.seres.avm piid=5", "up=5 SUPPRESSED phone X=1 — подавлено")
        assertEquals(listOf("12-24 21:00:01.000 4109 «Машина приближается сзади»", "12-24 21:00:09.000 4117 ADS_SPEAK_NEW", "12-24 21:00:06.000 MUTE com.seres.avm piid=5 (автопарковка)"),
            CarVoicePlan.silenced(setOf("4109", "4114", "other", "avm"), events, avm))
        assertTrue("не нами заглушённое — не наше", CarVoicePlan.silenced(CarVoicePlan.COMFORT, events, emptyList()).isEmpty())
    }

    /** Иначе хранитель успел бы применить «комфорт» тому, у кого был включён «о двери». */
    @Test
    fun migrationRunsBeforeKeeper() {
        val app = file("client/app/src/main/java/com/evolute/evodeck/EvoApplication.kt").readText().substringAfter("super.onCreate()")
        assertTrue(app.indexOf("CarVoiceBridge.init") in 0 until app.indexOf("FeatureKeeper.start("))
    }

    /** В машину уходит ровно выбранное, автопарковка — отдельному помощнику. */
    @Test
    fun onlyChosenItemsAreSent() {
        val door = setOf("4111", "4110")
        assertTrue(CarVoicePlan.command("on", door).endsWith("evo-carvoice-apply.sh on safety:4110 safety:4111 2>&1"))
        assertTrue(CarVoicePlan.command("on", setOf("4106", "4107", "4108")).endsWith(" on 4106 4107 4108 2>&1"))
        assertTrue("порядок списка", CarVoicePlan.command("on", setOf("other", "light", "4110")).endsWith(" on safety:4110 light safety:other 2>&1"))
        assertTrue(CarVoicePlan.command("off").endsWith(" off 2>&1"))
        assertEquals(listOf(CarVoicePlan.command("check", door)), CarVoicePlan.checkCommands(door))
        assertEquals(listOf(CarVoicePlan.avmCommand("check")), CarVoicePlan.checkCommands(setOf("avm")))
        assertTrue(CarVoicePlan.checkCommands(emptySet()).isEmpty())
        assertTrue(runCatching { CarVoicePlan.command("on", setOf("avm")) }.isFailure)
        assertTrue(runCatching { CarVoicePlan.command("on", setOf("4110; reboot")) }.isFailure)
        assertTrue(runCatching { CarVoicePlan.avmCommand("on; reboot") }.isFailure)
    }

    @Test
    fun outcomes() {
        val ok = reply(true, "evo-carvoice on pid=1 miss=-")
        val bad = reply(false, "evo-carvoice inject rc=1")
        val off = reply(true, "evo-avmvoice off")
        assertEquals(true to "заглушено пунктов: 2 из 2", CarVoicePlan.outcome(setOf("4110", "4111"), ok, off))
        assertEquals(true to "заглушено пунктов: 1 из 2; нет в этой прошивке: phone",
            CarVoicePlan.outcome(setOf("4110", "phone"), reply(true, "evo-carvoice on pid=1 miss=phone"), off))
        assertFalse(CarVoicePlan.outcome(setOf("4110", "avm"), bad, ok).first)
        assertTrue("отказ автопарковки остальному не мешает", CarVoicePlan.outcome(setOf("4110", "avm"), ok, bad).let { it.first && "автопарковка звучит" in it.second })
        assertFalse(CarVoicePlan.outcome(setOf("avm"), off, bad).first)
        assertTrue(CarVoicePlan.outcome(emptySet(), off, off).first)
        assertFalse(CarVoicePlan.outcome(emptySet(), bad, off).first)
        assertEquals("о непроверенном — прежнее", setOf("4113", "phone"), CarVoicePlan.missAfter(setOf("4113", "4110"), setOf("4110", "phone"), "x miss=phone"))
        assertEquals("все нашлись позже", emptySet<String>(), CarVoicePlan.missAfter(setOf("phone"), setOf("phone"), "x miss=-"))
        for (s in listOf("x miss=?", "evo-carvoice hook not loaded")) assertEquals(s, setOf("phone"), CarVoicePlan.missAfter(setOf("phone"), setOf("phone"), s))
        val d = CarVoicePlan.describe(true, setOf("4110"), setOf("phone"))
        assertTrue(d, d.startsWith("master=on selected=[4110] unselected=[4111 light") && d.endsWith("missing=[phone]"))
    }

    /** Отказ загрузчика: этап словами, исходная строка — рядом для диагностики. */
    @Test
    fun injectFailureIsExplained() {
        val d = "evo-carvoice inject rc=6 pid=3052 stage=path errno=5"
        val (ok, note) = CarVoicePlan.outcome(setOf("4110"), reply(false, d), reply(true, "x"))
        assertFalse(ok)
        assertEquals("фразы звучат: не удалось записать в память Настроек ($d)", note)
        val again = CarVoicePlan.explain("evo-carvoice already tried pid=3052 rc=8 stage=call dlopen signal=11")
        assertTrue(again, again.startsWith("в этот запуск машины уже не получилось: вызов внутри Настроек не выполнился; повтор сработает после перезагрузки ГУ ("))
        assertTrue(CarVoicePlan.explain("evo-carvoice already tried pid=1").startsWith("в этот запуск машины уже не получилось; повтор"))
        assertTrue(CarVoicePlan.explain("evo-carvoice host is starting pid=1").contains("через полминуты"))
        for (s in listOf("evo-carvoice no host pid", "evo-carvoice inject rc=6 pid=1", "x stage=new")) assertEquals(s, CarVoicePlan.explain(s))
        // Каждый этап исходника и скрипта переведён.
        val src = file("native/inject/EvoInject.c").readText()
        val stages = Regex("""fail\([^"\n]*"(\w+)",""").findAll(src).map { it.groupValues[1] }.toSet() +
            Regex("""\? "(\w+)" : stage""").findAll(src).map { it.groupValues[1] } +
            Regex("""WHY="stage=(\w+)"""").findAll(file("$assets/${CarVoicePlan.SCRIPT}").readText()).map { it.groupValues[1] }
        assertTrue(stages.toString(), stages.containsAll(setOf("lib", "attach", "regs", "path", "call", "dlopen", "died", "timeout", "check", "unknown")))
        for (s in stages - "usage") assertFalse(s, CarVoicePlan.explain("x stage=$s") == "x stage=$s")
    }

    /** rc=6 25–26.12.2026: взяли неисполняемую копию libc. Собранный загрузчик — из исправленного исходника. */
    @Test
    fun injectorPicksExecutableLibrary() {
        val src = file("native/inject/EvoInject.c").readText()
        assertTrue(src.contains("evo_find_lib(maps, needle)") && src.contains("evo_is_exec(maps, "))
        assertTrue("адреса — до attach", src.indexOf("resolve(own, maps, EVO_LIBC") < src.indexOf("PTRACE_ATTACH, g_pid"))
        assertTrue(file("native/inject/EvoMaps.h").readText().contains("strchr(m.perms, 'x')"))
        val bin = file("$assets/evo-inject64").readBytes().toString(Charsets.ISO_8859_1)
        assertTrue("arm64 ELF", bin.startsWith("\u007fELF\u0002") && bin[18].code == 0xB7)
        for (w in listOf("INJECT_FAIL stage=%s", "INJECT_OK", "is not executable")) assertTrue(w, bin.contains(w))
    }

    /** Экран, хук и собранный .so знают одни и те же фразы. */
    @Test
    fun hookKnowsTheSamePhrases() {
        val src = file("native/inject/EvoCarVoiceHook.c").readText()
        val code = src.lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n")
        val known = Regex("""\{ "(\d+)", "(ADS_\w+)" }""").findAll(code).associate { it.groupValues[1] to it.groupValues[2] }
        assertEquals(CarVoicePlan.ALL - setOf("light", "phone", "other", "avm"), known.keys)
        assertEquals("ADS_SPEAK_BEWARE_DOOR_LEFT", known["4110"])
        assertEquals("ADS_SPEAK_LANE_CHANGE_LEFT", known["4113"])
        for (w in listOf("light", "phone", "other")) assertTrue(w, code.contains("\"$w\""))
        val so = file("$assets/evo-carvoicehook64.so").readBytes().toString(Charsets.ISO_8859_1)
        assertEquals(known.values.toSet(), Regex("ADS_SPEAK_\\w+").findAll(so).map { it.value }.toSet())
        val ver = Regex("#define HOOK_VER (\\d+)").find(code)!!.groupValues[1]
        assertTrue("версия хука в скрипте", file("$assets/${CarVoicePlan.SCRIPT}").readText().contains("\nVERSION=$ver\n"))
        assertTrue("arm64 ELF", so.startsWith("\u007fELF\u0002") && so[18].code == 0xB7)
        for (w in listOf("setProperty", "CarProperty", "setNewStatus", "mprotect", "setVolume")) assertFalse(w, code.contains(w) || so.contains(w))
    }

    /** Автопарковка: только её плеер речи, в процесс камеры ничего не загружаем, Enforcing не трогаем. */
    @Test
    fun avmHelperIsNarrow() {
        val java = file("native/voice/EvoAvmMute.java").readText()
        assertTrue(java.contains("""HOST.equals(proc) && type == MEDIA_PLAYER && attr.contains("usage=USAGE_EMERGENCY")"""))
        assertTrue(java.contains("""HOST = "com.seres.avm""""))
        val sh = file("$assets/${CarVoicePlan.AVM_SCRIPT}").readLines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        assertFalse(sh.contains("setenforce") || sh.contains("inject"))
        val ver = Regex("VERSION = \"(\\w+)\"").find(java)!!.groupValues[1]
        assertTrue(sh.contains("VERSION=$ver\n"))
        assertTrue(file("$assets/evo-avm-voice.dex").readBytes().toString(Charsets.ISO_8859_1).let { it.startsWith("dex\n") && it.contains("com.seres.avm") })
    }

    /** Процесс Настроек не перезапускаем; permissive — только на время загрузки и с возвратом. */
    @Test
    fun scriptIsCareful() {
        val sh = file("$assets/${CarVoicePlan.SCRIPT}").readLines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        assertFalse(Regex("""(^|[;&|]\s*)\s*(kill|am|pm|settings|stop) """, RegexOption.MULTILINE).containsMatchIn(sh))
        assertEquals(1, Regex("setenforce 0").findAll(sh).count())
        assertTrue(sh.indexOf("evo_lock seres_settings") < sh.indexOf("setenforce 0") && sh.indexOf("setenforce 0") < sh.indexOf("evo_enforce_restore"))
        assertTrue("не больше одной попытки на процесс", sh.contains("already tried"))
    }

    @Test
    fun suppressedWhenRequestHasNoSpeech() {
        val out = row("01.100", "AdasTts", "doDispatch: action = ADS_SPEAK_BEWARE_DOOR_LEFT data = 4110") +
            row("02.000", "AdasTts", "doDispatch: action = ADS_SPEAK_BEWARE_DOOR_LEFT data = 0") +
            row("03.000", "AdasTts", "doDispatch: action = ADS_SPEAK_BEWARE_BEHIND data = 4109") +
            "12-24 21:00:03.010 D/Settings-GlobalAdasTts( 2345): try speak = 请注意后方来车 priority = 2\n"
        assertEquals(listOf("4110" to false, "4109" to true), CarVoicePlan.parseEvents(out).map { it.id to it.spoken })
        assertEquals("12-24 21:00:01.100 4110 ADS_SPEAK_BEWARE_DOOR_LEFT — подавлено", CarVoicePlan.parseEvents(out).first().line())
    }

    /** Подавленная дверь сразу перед другой фразой: чужое `try speak` ей не засчитывается. */
    @Test
    fun neighbourSpeechIsNotMixedUp() {
        val out = row("01.100", "AdasTts", "doDispatch: action = ADS_SPEAK_BEWARE_DOOR_RIGHT data = 4111") +
            row("01.200", "AdasTts", "doDispatch: action = ADS_SPEAK_TAKE_OVER_LEVEL_1 data = 4100") +
            row("01.210", "GlobalAdasTts", "try speak = 请立即接管lv1 priority = 1")
        assertEquals(listOf(false, true), CarVoicePlan.parseEvents(out).map { it.spoken })
    }

    @Test
    fun lightPhrase() {
        val req = row("10.000", "EnergyGlobalUi", "playNightLightOpenAudio")
        fun one(tail: String) = CarVoicePlan.parseEvents(req + tail).single().spoken
        assertEquals(false, one("12-24 21:00:20.000 I/Settings-Now( 0): now\n"))
        assertTrue("ещё может прозвучать", CarVoicePlan.parseEvents(req + "12-24 21:00:12.000 I/Settings-Now( 0): now\n").isEmpty())
        assertEquals(true, one(row("13.005", "EnergyGlobalUi", "playNightLightOpenAudio: type = 0 lang = ru idName = open_light_std_ru")))
        assertEquals("свет уже включили", null, one(row("13.005", "EnergyGlobalUi", "can not play! state is changed!")))
        assertTrue(CarVoicePlan.parseEvents("--------- beginning of main\nмусор\n").isEmpty())
    }

    /** Круиз и перестроение разбираются так же, как дверь; телефон и автопарковку пишут сами помощники. */
    @Test
    fun otherSourcesAreLogged() {
        val out = row("01.000", "AdasTts", "doDispatch: action = ADS_SPEAK_LANE_CRUISE_IS_ACTIVE data = 4106") +
            row("05.000", "AdasTts", "doDispatch: action = ADS_SPEAK_LANE_CHANGE_RIGHT data = 4114") +
            "HOOK up=5 SUPPRESSED phone X=1\nAVM 12-24 21:00:06.000 MUTE com.seres.avm piid=5\nAVM 12-24 21:00:07.000 MISS com.seres.avm piid=6\n" +
            "12-24 21:00:20.000 I/Settings-Now( 0): now\n"
        assertEquals(listOf("4106" to false, "4114" to false), CarVoicePlan.parseEvents(out).map { it.id to it.spoken })
        assertEquals(listOf("up=5 SUPPRESSED phone X=1 — подавлено", "12-24 21:00:06.000 MUTE com.seres.avm piid=5",
            "12-24 21:00:07.000 MISS com.seres.avm piid=6 — прозвучало"), CarVoicePlan.helperEvents(out))
    }
}
