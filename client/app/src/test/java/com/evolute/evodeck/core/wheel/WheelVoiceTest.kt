package com.evolute.evodeck.core.wheel

import com.evolute.evodeck.core.MuteVoicePlan.Want
import com.evolute.evodeck.core.PosixShell
import com.evolute.evodeck.core.assist.AssistantState
import com.evolute.evodeck.core.assist.VoiceEntry.Way
import com.evolute.evodeck.core.wheel.WheelVoice.Plan
import com.evolute.evodeck.core.wheel.WheelVoice.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Кнопка голоса 231: ровно одно действие на нажатие (docs/WHEEL-KEYS.md §12). */
class WheelVoiceTest {

    private val voice = WheelBinding(WheelAction.VOICE)
    private fun map(vararg b: Pair<WheelGesture, WheelBinding>) =
        b.fold(WheelMapping()) { m, (g, v) -> m.withBinding(WheelKeys.KEY_VOICE, g, v) }

    private fun moduleFile(path: String) = listOf(File(path), File("app", path), File("client/app", path)).first { it.exists() }

    /** Пакеты и способы, как на машине из logs-20261227-1056: Навигатор, Карты, ускоритель и Sera; приложения Алисы нет. */
    private fun car(vararg extra: Pair<String, Way>) = WheelVoice.Installed(
        has = { it in setOf(NAVI, "ru.yandex.yandexmaps", SPEEDUP, SERA) + extra.map { e -> e.first } },
        accepts = { pkg, way -> pkg == NAVI && way == Way.NAVI_LINK || (pkg to way) in extra }
    )
    private val none = WheelVoice.Installed({ false }, { _, _ -> false })
    private fun why(p: Plan) = (p as Plan.Missing).reason

    /** Четыре выбора из журнала 27.12.2026 (10:37–10:39). */
    @Test
    fun everyTargetFromTheLogCallsVoiceOrSaysWhy() {
        assertEquals(Plan.App(NAVI, listOf(Way.NAVI_LINK)), WheelVoice.plan(WheelVoice.TARGET_NAVI, SPEEDUP, car()))
        assertEquals(Plan.Sera, WheelVoice.plan(WheelVoice.TARGET_SYSTEM, SPEEDUP, car()))
        val custom = why(WheelVoice.plan(WheelVoice.TARGET_CUSTOM, SPEEDUP, car()))
        assertTrue(custom, SPEEDUP in custom && "голосовой вызов не принимает" in custom && "Запустить приложение" in custom)
        val alice = why(WheelVoice.plan(WheelVoice.TARGET_ALICE, SPEEDUP, car()))
        assertTrue(alice, "не установлено" in alice && "Яндекс — с Алисой AI" in alice && "выберите «Яндекс Навигатор»" in alice)
        assertFalse("без Навигатора его и не советуем", "Навигатор" in why(WheelVoice.plan(WheelVoice.TARGET_ALICE, "", none)))
    }

    @Test
    fun aliceIsFoundByRealPackageNames() {
        for ((pkg, way) in listOf(
            "com.yandex.searchapp" to Way.ASSIST, "ru.yandex.searchplugin" to Way.ASSIST, "com.yandex.aliceapp" to Way.VOICE_COMMAND
        )) assertEquals(pkg, Plan.App(pkg, listOf(way)), WheelVoice.plan(WheelVoice.TARGET_ALICE, "", car(pkg to way)))
        // Первое установленное голос не принимает — берём следующее, а не сдаёмся.
        val two = car("com.yandex.searchapp" to Way.VOICE_COMMAND, "com.yandex.aliceapp" to Way.ASSIST)
        assertEquals(Plan.App("com.yandex.aliceapp", listOf(Way.ASSIST)), WheelVoice.plan(WheelVoice.TARGET_ALICE, "", two))
        val deaf = WheelVoice.Installed({ it == "com.yandex.searchapp" }, { _, _ -> false })
        assertEquals("com.yandex.searchapp: установлено, но голосовой вызов не принимает", why(WheelVoice.plan(WheelVoice.TARGET_ALICE, "", deaf)))
    }

    @Test
    fun targetNeverFallsBackToAnotherAssistant() {
        assertEquals(Plan.Sera, WheelVoice.plan(WheelVoice.TARGET_SYSTEM, "", none))
        assertEquals("Яндекс Навигатор не установлен", why(WheelVoice.plan(WheelVoice.TARGET_NAVI, "", none)))
        val old = WheelVoice.Installed({ true }, { _, _ -> false })
        assertTrue("yandexnavi://" in why(WheelVoice.plan(WheelVoice.TARGET_NAVI, "", old)))
        assertEquals("a.b не установлен", why(WheelVoice.plan(WheelVoice.TARGET_CUSTOM, "a.b", none)))
        assertEquals("приложение не выбрано", why(WheelVoice.plan(WheelVoice.TARGET_CUSTOM, " ", car())))
        val both = car("a.b" to Way.VOICE_COMMAND, "a.b" to Way.ASSIST)
        assertEquals(Plan.App("a.b", listOf(Way.VOICE_COMMAND, Way.ASSIST)), WheelVoice.plan(WheelVoice.TARGET_CUSTOM, "a.b", both))
        assertEquals("Sera, выбранная из списка, — та же Sera", Plan.Sera, WheelVoice.plan(WheelVoice.TARGET_CUSTOM, SERA, car()))
    }

    /** В релизе имена классов переименованы: в журнале было `получатель system → B0.c0@4902e2f`. */
    @Test
    fun journalNamesTheRecipientInWords() {
        assertEquals("штатная Sera", Plan.Sera.text)
        assertEquals("$NAVI через yandexnavi://", WheelVoice.plan(WheelVoice.TARGET_NAVI, "", car()).text)
        assertTrue(WheelVoice.plan(WheelVoice.TARGET_ALICE, "", none).text.startsWith("вызвать некого: приложение Алисы не установлено"))
        val src = moduleFile("src/main/java/com/evolute/evodeck/core/wheel/WheelVoice.kt").readText()
        assertTrue("\${plan.text}" in src && "\$plan," !in src)
    }

    /** Голос не подменяется обычным запуском приложения. */
    @Test
    fun voiceNeverOpensPlainApp() {
        for (f in listOf("wheel/WheelVoice.kt", "assist/VoiceEntry.kt")) {
            val src = moduleFile("src/main/java/com/evolute/evodeck/core/$f").readText()
            assertFalse(f, "getLaunchIntentForPackage" in src || "ACTION_MAIN" in src)
        }
    }

    /** Navigator: ссылка только открывает окно; голос включает клик по его кнопке через Accessibility. */
    @Test
    fun naviVoiceClicksItsVoiceButton() {
        val src = moduleFile("src/main/java/com/evolute/evodeck/core/wheel/WheelVoice.kt").readText()
        assertTrue("requestVoiceClick", "NaviAccessibilityService.requestVoiceClick" in src)
        assertFalse("по координатам не тапаем", "input tap" in src || "dispatchGesture" in src)
    }

    @Test
    fun oneActionPerPress() {
        val navi = Plan.App(NAVI, listOf(Way.NAVI_LINK))
        assertEquals("Sera отвечает сама", Route.STOCK_HANDLES, WheelVoice.route(231, Plan.Sera, seraSilent = false))
        assertEquals("Sera снята — зовём её", Route.LAUNCH, WheelVoice.route(231, Plan.Sera, seraSilent = true))
        assertEquals("двойного запуска нет", Route.BLOCKED, WheelVoice.route(231, navi, seraSilent = false))
        assertEquals(Route.LAUNCH, WheelVoice.route(231, navi, seraSilent = true))
        assertEquals("другая кнопка Sera не касается", Route.LAUNCH, WheelVoice.route(502, Plan.Sera, seraSilent = false))
    }

    @Test
    fun seraLeavesTheKeyOnlyWhenEvoDeckHasSomethingElseToDo() {
        val sys = WheelVoice.TARGET_SYSTEM
        assertEquals("умолчание", "231:S bcast", WheelAgentSync.wireText(WheelMapping(), sys))
        assertEquals("231:S nosera bcast", WheelAgentSync.wireText(WheelMapping(), WheelVoice.TARGET_NAVI))
        assertEquals(
            "ничего не назначено", "bcast",
            WheelAgentSync.wireText(map(WheelGesture.SINGLE to WheelBinding.EMPTY), WheelVoice.TARGET_NAVI)
        )
        // Долгое отдельно от короткого Sera не различает: отвечает на отпускание до 2 с.
        assertEquals("231 nosera bcast", WheelAgentSync.wireText(map(WheelGesture.LONG to voice), sys))
        assertFalse(WheelVoice.stockSera(map(WheelGesture.DOUBLE to voice), sys))
        assertFalse(WheelVoice.stockSera(map(WheelGesture.SINGLE to WheelBinding(WheelAction.MEDIA_NEXT)), sys))
    }

    @Test
    fun perGestureTargetsResolveIndependently() {
        val on = car("com.yandex.aliceapp" to Way.VOICE_COMMAND, "a.b" to Way.ASSIST)
        fun at(arg: String, global: String) = WheelVoice.planFor(arg, global, "", on)
        assertEquals("штатный на LONG при глобальном навигаторе", Plan.Sera, at(WheelVoice.TARGET_SYSTEM, WheelVoice.TARGET_NAVI))
        assertEquals(Plan.App("com.yandex.aliceapp", listOf(Way.VOICE_COMMAND)), at(WheelVoice.TARGET_ALICE, WheelVoice.TARGET_NAVI))
        assertEquals(Plan.App("a.b", listOf(Way.ASSIST)), at(WheelVoice.argForPackage("a.b"), WheelVoice.TARGET_SYSTEM))
        assertEquals("пустой arg — общая настройка", Plan.App(NAVI, listOf(Way.NAVI_LINK)), at("", WheelVoice.TARGET_NAVI))
        assertTrue(at(WheelVoice.argForPackage(""), WheelVoice.TARGET_SYSTEM) is Plan.Missing)
        assertTrue("ускоритель на одном жесте — тоже отказ", at(WheelVoice.argForPackage(SPEEDUP), WheelVoice.TARGET_SYSTEM) is Plan.Missing)
    }

    @Test
    fun stockSeraUsesBindingTargetWhenSet() {
        val stock = map(WheelGesture.SINGLE to WheelBinding(WheelAction.VOICE, WheelVoice.TARGET_SYSTEM))
        assertTrue("SINGLE system оставляет Sera штатной даже при глобальном navi", WheelVoice.stockSera(stock, WheelVoice.TARGET_NAVI))
        val alice = map(WheelGesture.SINGLE to WheelBinding(WheelAction.VOICE, WheelVoice.TARGET_ALICE))
        assertFalse("SINGLE alice снимает Sera", WheelVoice.stockSera(alice, WheelVoice.TARGET_SYSTEM))
        val split = map(
            WheelGesture.SINGLE to WheelBinding(WheelAction.VOICE, WheelVoice.TARGET_ALICE),
            WheelGesture.LONG to WheelBinding(WheelAction.VOICE, WheelVoice.TARGET_SYSTEM),
            WheelGesture.DOUBLE to WheelBinding(WheelAction.MUSIC_SEARCH)
        )
        assertFalse("с LONG/DOUBLE Sera снимается", WheelVoice.stockSera(split, WheelVoice.TARGET_SYSTEM))
    }

    @Test
    fun protocolCarriesCaptureFlagAndVoiceState() {
        val g = WheelProtocol.parse("GESTURE 231 SINGLE 100 7 cap") as WheelProtocol.Line.Gesture
        assertTrue(g.captured)
        assertFalse((WheelProtocol.parse("GESTURE 231 SINGLE 100 7") as WheelProtocol.Line.Gesture).captured)
        val v = WheelProtocol.parse("VOICE sera=off want=off pid=5 by=dump") as WheelProtocol.Line.Voice
        assertTrue(WheelKeyService.voiceText(v.state).contains("Sera снята с кнопки ["))
        assertTrue(WheelKeyService.voiceText("sera=on want=off").contains("снять не удалось"))
    }

    // ------------------------------------------------ смена получателя туда и обратно

    private val seeded = WheelDefaults.seedVoice(WheelMapping(), WheelVoice.TARGET_NAVI)!!
    private val both = setOf(WheelGesture.LONG, WheelGesture.DOUBLE)

    /** 27.12.2026: Навигатор → «Системный» оставлял назначенное самим EvoDeck, и Sera с кнопки оставалась снятой. */
    @Test
    fun returningToSystemGivesTheKeyBack() {
        val sys = WheelVoice.TARGET_SYSTEM
        assertEquals(both, WheelDefaults.seedable(WheelMapping()))
        assertEquals("так было", "231 nosera bcast", WheelAgentSync.wireText(seeded, sys))
        val back = WheelDefaults.unseedVoice(seeded, both)!!
        assertEquals("231:S bcast", WheelAgentSync.wireText(back, sys))
        assertTrue("следа не осталось", back == WheelMapping() && back.isDefault())
        assertEquals("снова Навигатор — назначается снова", seeded, WheelDefaults.seedVoice(back, WheelVoice.TARGET_NAVI))
    }

    @Test
    fun ownGesturesSurviveReturnToSystem() {
        val next = WheelBinding(WheelAction.MEDIA_NEXT)
        val other = seeded.withBinding(87, WheelGesture.SINGLE, next)
        assertEquals("остальные кнопки не тронуты", next, WheelDefaults.unseedVoice(other, both)!!.binding(87, WheelGesture.SINGLE))

        val changed = seeded.withBinding(WheelKeys.KEY_VOICE, WheelGesture.DOUBLE, next)
        val left = WheelDefaults.unseedVoice(changed, both)!!
        assertEquals(next, left.binding(WheelKeys.KEY_VOICE, WheelGesture.DOUBLE))
        assertFalse(left.isExplicit(WheelKeys.KEY_VOICE, WheelGesture.LONG))

        // То же действие, но выбранное человеком (в auto его нет), остаётся.
        assertEquals(null, WheelDefaults.unseedVoice(seeded, emptySet()))
        val removed = seeded.withBinding(WheelKeys.KEY_VOICE, WheelGesture.LONG, WheelBinding.EMPTY)
        assertTrue("явное «ничего» остаётся", WheelDefaults.unseedVoice(removed, both)!!.isExplicit(WheelKeys.KEY_VOICE, WheelGesture.LONG))
        assertEquals(null, WheelDefaults.unseedVoice(WheelMapping(), both))
    }

    /** Выбор в редакторе помечается раньше записи, а сервис на старте чужой выбор не снимает. */
    @Test
    fun onlyExplicitSwitchRemovesGestures() {
        assertTrue(moduleFile("src/main/java/com/evolute/evodeck/ui/wheel/WheelKeysActivity.kt").readText()
            .contains("store.assignedByUser(target.keyCode, target.gesture)\n        store.save(next)"))
        val service = moduleFile("src/main/java/com/evolute/evodeck/core/wheel/WheelKeyService.kt").readText()
        assertEquals(1, Regex("targetChanged\\(\\)").findAll(service).count())
        assertTrue(service.substringAfter("fun setVoiceTarget(").substringBefore("/** Строка EvoKeys").contains("targetChanged()"))
        assertTrue(service.substringAfter("override fun onCreate()").substringBefore("override fun onStartCommand").contains("seedVoice()"))
    }

    // ------------------------------------------------ запись списка кнопок

    /** 27.12.2026 10:39:38 EvoKeys прочитал `active []` посреди записи: 231 на секунду уходила Sera. */
    @Test
    fun activeIsNeverSeenEmpty() {
        PosixShell.require()
        val dir = PosixShell.tempFolder()
        dir.create()
        try {
            val file = File(dir.root, "keys/active")
            val path = PosixShell.path(file)
            assertTrue(PosixShell.eval(dir.root, WheelAgentSync.writeCommand("231:S bcast", path)).out.contains("SYNC_OK"))
            assertEquals("231:S bcast\n", file.readText())
            assertEquals("временного файла не осталось", listOf("active"), file.parentFile!!.list()!!.toList())
            val loop = "i=0; while [ \$i -lt 100 ]; do " + WheelAgentSync.writeCommand("231 nosera bcast", path) + "; i=\$((i+1)); done"
            var done = false
            val writer = Thread { PosixShell.eval(dir.root, loop); done = true }.apply { start() }
            var bad = 0
            while (!done && writer.isAlive) if (runCatching { file.readText() }.getOrNull()?.isBlank() == true) bad++
            writer.join()
            assertEquals(0, bad)
            assertEquals("231 nosera bcast\n", file.readText())
        } finally {
            dir.delete()
        }
    }

    // ------------------------------------------------ состояние помощника

    @Test
    fun journalSaysWhoAnswersAndWhetherItIsHeard() {
        val stock = AssistantState.line("штатный помощник (Sera)", stock = true, voiceState = "sera=on want=on", want = Want.OFF)
        assertEquals("помощник: кнопка 231 — у штатной Sera, EvoDeck не вмешивается; штатный ассистент звучит", stock)
        val muted = AssistantState.line("Яндекс.Навигатор", stock = false, voiceState = "", want = Want.MUTE)
        assertEquals("помощник: кнопка 231 — ведёт EvoDeck, получатель «Яндекс.Навигатор»; штатный ассистент заглушён", muted)
        assertTrue(AssistantState.line("x", stock = true, voiceState = "sera=off want=on pid=2669 by=dump", want = Want.CHOSEN).contains("после своего перезапуска"))
        assertTrue(WheelKeyService.voiceText("sera=off want=on pid=2669 by=dump").contains("больше не держит Sera снятой"))
    }

    // В git checkout на Windows файл с CRLF: замены ниже ищут `\n`, поэтому приводим к LF.
    private val seen = moduleFile("src/test/resources/diag/voice.txt").readText().replace("\r\n", "\n")
    private fun state(active: String = "85:S 87 88:S 231 502:S nosera bcast", mute: String = "true", op: String = "1", remap: String = "true", keep: String = "") =
        "\n=== assistant\nactive=$active\nvoice=sera=off want=off pid=2669 by=dump\nf_wheel_remap=$remap\nf_mute_voice=$mute\nf_voice_keep_chosen=$keep\nplay_audio=$op\n"

    /** Синтетический device-voice: Sera вызывалась и заговорила, но молча. */
    @Test
    fun realBundleNamesTheMuteToggle() {
        val t = AssistantState.explain(seen + state())
        assertEquals(
            listOf(
                "кнопка 231: Sera снята с кнопки по настройке: получатель «system», но на долгое или двойное назначено своё — нажатие ведёт EvoDeck и сам вызывает Sera",
                "процесс Sera: работает",
                "голос Sera: ЗАГЛУШЁН тумблером «Глушить голос штатного ассистента» (PLAY_AUDIO=ignore): на кнопку и на имя она отвечает, но молча",
                "voice_interaction_service, voice_recognition_service, assistant пустые: на F515 кнопка и Sera ими не пользуются; EvoDeck их только читает"
            ),
            t.lines()
        )
    }

    @Test
    fun explainDoesNotGuess() {
        fun x(raw: String) = AssistantState.explain(raw)
        assertTrue(x(seen + state(active = "231:S bcast", op = "3", mute = "false")).let { "снята с кнопки раньше" in it && "не заглушён EvoDeck" in it })
        val onKey = seen.replace("listKey.sceneType: 521,getPriority: 12,getPolicy: 2,listKey.size: 3\n        mKeyLongPressMap", "listKey.sceneType: 517,getPriority: 12,getPolicy: 2,listKey.size: 3\n        mKeyLongPressMap")
        assertTrue(onKey != seen)
        assertTrue(x(onKey + state(active = "231:S bcast")).startsWith("кнопка 231: отвечает штатная Sera"))
        assertTrue(x(onKey + state()).startsWith("кнопка 231: Sera ещё на кнопке"))
        assertTrue("517 только в долгих нажатиях — не на кнопке", "снята" in x(seen.replace("mKeyLongPressMap index: 0,listKey.sceneType: 521", "mKeyLongPressMap index: 0,listKey.sceneType: 517") + state()))
        assertTrue("остаток после выключения", "хотя тумблер" in x(seen + state(mute = "false")))
        assertTrue("выбран, звук ещё не вернулся", "ЕЩЁ ЗАГЛУШЁН" in x(seen + state(keep = "true")))
        assertTrue("выбран и звучит", "помощник выбран на руле" in x(seen + state(op = "3", keep = "true")))
        assertTrue("тумблер кнопок руля выключен" in x(seen + state(remap = "false")))
        val empty = x("")
        assertTrue(empty, "маршрут не прочитан" in empty && "процесс Sera: не прочитан" in empty && "режим звука не прочитан" in empty && "ЗАГЛУШЁН" !in empty)
    }

    @Test
    fun seraCommandIsBoundedAndAddressed() {
        val c = WheelVoice.SERA_CMD
        assertTrue(c, c.contains("timeout -s KILL") && c.contains("cmd activity startservice") && c.contains("-p com.huawei.voice.car"))
        assertTrue(c, c.contains("""'{"direction":1,"stage":1,"mode":7,"needGreetings":true}'"""))
    }

    private companion object {
        const val NAVI = "ru.yandex.yandexnavi"
        const val SPEEDUP = "su.dsr.f515.ymaps_speedup_native"
        const val SERA = "com.huawei.voice.car"
    }
}
