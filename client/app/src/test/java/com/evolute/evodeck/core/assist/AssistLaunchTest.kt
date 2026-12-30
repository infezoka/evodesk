package com.evolute.evodeck.core.assist

import com.evolute.evodeck.core.MusicPackages
import com.evolute.evodeck.core.assist.AssistLaunch.How
import com.evolute.evodeck.core.wheel.WheelAction
import com.evolute.evodeck.core.wheel.WheelAgentSync
import com.evolute.evodeck.core.wheel.WheelBinding
import com.evolute.evodeck.core.wheel.WheelDefaults
import com.evolute.evodeck.core.wheel.WheelGesture
import com.evolute.evodeck.core.wheel.WheelGesture.DOUBLE
import com.evolute.evodeck.core.wheel.WheelGesture.LONG
import com.evolute.evodeck.core.wheel.WheelGesture.SINGLE
import com.evolute.evodeck.core.wheel.WheelGestureDetector
import com.evolute.evodeck.core.wheel.WheelGestureDetector.Fired
import com.evolute.evodeck.core.wheel.WheelMapping
import com.evolute.evodeck.core.wheel.WheelMappingCodec
import com.evolute.evodeck.core.wheel.WheelVoice
import com.evolute.evodeck.scenario.Action
import com.evolute.evodeck.scenario.ActionSink
import com.evolute.evodeck.scenario.LoopGuard
import com.evolute.evodeck.scenario.Rule
import com.evolute.evodeck.scenario.RuleStore
import com.evolute.evodeck.scenario.RuleValidator
import com.evolute.evodeck.scenario.ScenarioCheck
import com.evolute.evodeck.scenario.SystemEvent
import com.evolute.evodeck.scenario.Trigger
import com.evolute.evodeck.scenario.describe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Штатный помощник и поиск в Яндекс Музыке: с руля (231) и из сценариев. */
class AssistLaunchTest {

    private fun src(path: String) = listOf(File(path), File("app", path)).first { it.exists() }.readText()

    // ------------------------------------------------------------------ помощник

    @Test
    fun assistantAnswerIsUnderstood() {
        val ok = AssistLaunch.parse("Starting service: Intent { act=com.huawei.ai.wakeup.WAKEUP_RECEIVER pkg=com.huawei.voice.car (has extras) }\n")
        assertTrue(ok.ok)
        // am печатает ошибку после «Starting service» и завершается с кодом 0.
        val bad = mapOf(
            "Starting service: Intent { … }\nError: Not found; no service started." to "службы нет",
            "Starting service: Intent { … }\nError: Requires permission huawei.android.permission.HW_SIGNATURE_OR_SYSTEM" to "нет прав",
            "java.lang.SecurityException: Not allowed" to "нет прав",
            "Error: app is in background uid null" to "background",
            "" to "не ответила вовремя",
            "Killed" to "не ответила вовремя",
            "???" to "непонятный ответ"
        )
        bad.forEach { (out, why) ->
            val r = AssistLaunch.parse(out)
            assertFalse(out, r.ok)
            assertTrue("$out → ${r.detail}", why in r.detail && r.detail.startsWith("помощник не вызван"))
        }
    }

    /** Служба отказала — экран того же помощника; команда промолчала — второй раз не зовём. */
    @Test
    fun screenIsTriedOnlyAfterDefiniteRefusal() {
        fun run(service: String, screen: String): Pair<AssistLaunch.Result, Int> {
            var n = 0
            return AssistLaunch.call { cmd -> n++; if ("startservice" in cmd) service else screen } to n
        }
        val okService = "Starting service: Intent { … }"
        assertEquals(1, run(okService, "").second)
        val (late, calls) = run("Killed", "Starting: Intent { … }")
        assertFalse(late.ok)
        assertEquals(1, calls)
        val (viaScreen, two) = run("Error: Not found; no service started.", "Starting: Intent { act=android.intent.action.VIEW }")
        assertTrue(viaScreen.ok && "экраном" in viaScreen.detail)
        assertEquals(2, two)
        val none = run("Error: Not found; no service started.", "Error: Activity not started, unable to resolve Intent").first
        assertTrue("причина — первая", !none.ok && "службы нет" in none.detail)
        assertTrue(AssistLaunch.SCREEN_CMD.let { "timeout -s KILL" in it && "cmd activity start -a" in it && "com.huawei.voice.car/" in it })
    }

    @Test
    fun missingOrDisabledAssistantIsNamed_nothingElseIsOpened() {
        assertTrue(AssistLaunch.reason(null)!!.contains("не установлен"))
        assertTrue(AssistLaunch.reason(false)!!.contains("отключён"))
        assertNull(AssistLaunch.reason(true))
        val s = src("src/main/java/com/evolute/evodeck/core/assist/AssistLaunch.kt")
        assertFalse("замены Навигатором нет", "yandexnavi" in s || "ACTION_ASSIST" in s)
    }

    // ------------------------------------------------------------------ поиск

    @Test
    fun searchPrefersLite_oneAppOnly() {
        val lite = MusicPackages.YANDEX_MUSIC_LITE
        assertEquals(listOf(lite to How.SEARCH, lite to How.APP), AssistLaunch.searchPlan { true }.map { it.pkg to it.how })
        assertEquals("ru.yandex.music", AssistLaunch.searchPlan { it == "ru.yandex.music" }.first().pkg)
        assertEquals("com.yandex.music", AssistLaunch.searchPlan { it == "com.yandex.music" }.first().pkg)
        assertTrue(AssistLaunch.searchPlan { false }.isEmpty())
    }

    @Test
    fun searchFallsBackToAppWithReason() {
        val plan = AssistLaunch.searchPlan { it == MusicPackages.YANDEX_MUSIC_LITE }
        var started = 0
        val ok = AssistLaunch.runSearch(plan) { started++; null }
        assertTrue(ok.ok && ok.detail.startsWith("поиск в Яндекс Музыке"))
        assertEquals("приложение второй раз не открываем", 1, started)

        val app = AssistLaunch.runSearch(plan) { if (it.how == How.SEARCH) "нет экрана" else null }
        assertTrue(app.ok)
        assertEquals("открыта Яндекс Музыка без поиска — нет экрана", app.detail)

        val none = AssistLaunch.runSearch(plan) { "сбой ${it.how}" }
        assertFalse(none.ok)
        assertTrue(none.detail, none.detail.endsWith("сбой APP"))
        assertEquals("Яндекс Музыка не установлена", AssistLaunch.runSearch(emptyList()) { null }.detail)
    }

    /** Запуск из службы, адресно, пакеты видны приложению (targetSdk 34). */
    @Test
    fun intentsAreAddressedAndVisible() {
        val s = src("src/main/java/com/evolute/evodeck/core/assist/AssistLaunch.kt")
        assertTrue("FLAG_ACTIVITY_NEW_TASK" in s)
        assertTrue("setClassName(s.pkg, LITE_ACTIVITY)" in s && ".setPackage(s.pkg)" in s)
        val q = src("src/main/AndroidManifest.xml").substringAfter("<queries>").substringBefore("</queries>")
        (AssistLaunch.MUSIC_PACKAGES + AssistLaunch.ASSISTANT_PACKAGE).forEach { assertTrue(it, "\"$it\"" in q) }
    }

    // ------------------------------------------------------------------ кнопка 231

    private val navi = WheelVoice.TARGET_NAVI

    @Test
    fun voiceKeyGetsLongAndDouble_singleIsKept() {
        val m = WheelDefaults.seedVoice(WheelMapping(), navi)!!
        assertEquals(WheelBinding(WheelAction.VOICE), m.binding(231, SINGLE))
        assertEquals(WheelBinding(WheelAction.ASSISTANT), m.binding(231, LONG))
        assertEquals(WheelBinding(WheelAction.MUSIC_SEARCH), m.binding(231, DOUBLE))
        assertEquals("агент перехватывает все нажатия, Sera снята", "231 nosera bcast", WheelAgentSync.wireText(m, navi))
        // 85/87/88/24/25/164 — по-прежнему штатно.
        assertEquals(listOf(231), WheelAgentSync.activeCodes(m))
        assertEquals("переживает перезапуск", m.entries(), WheelMappingCodec.decode(WheelMappingCodec.encode(m)).entries())
        assertNull("второй раз менять нечего", WheelDefaults.seedVoice(m, navi))
    }

    @Test
    fun seedRespectsUserChoice() {
        assertNull("голос у штатного помощника — кнопку не трогаем", WheelDefaults.seedVoice(WheelMapping(), WheelVoice.TARGET_SYSTEM))
        assertNull("кнопка снята — не трогаем", WheelDefaults.seedVoice(WheelMapping().withBinding(231, SINGLE, WheelBinding.EMPTY), navi))
        val next = WheelBinding(WheelAction.MEDIA_NEXT)
        val mine = WheelMapping().withBinding(231, LONG, next).withBinding(231, DOUBLE, WheelBinding.EMPTY)
        assertNull("своё назначение и явное «ничего» остаются", WheelDefaults.seedVoice(mine, navi))
        val half = WheelDefaults.seedVoice(WheelMapping().withBinding(231, LONG, next), navi)!!
        assertEquals(next, half.binding(231, LONG))
        assertEquals(WheelAction.MUSIC_SEARCH, half.binding(231, DOUBLE).action)
    }

    /** Двойное ждёт 350 мс только там, где оно назначено; долгое не ждёт никогда. */
    @Test
    fun singleWaitsOnlyIfDoubleAssigned() {
        var now = 0L
        fun det(m: WheelMapping) = WheelGestureDetector(waitsForDouble = { !m.binding(it, DOUBLE).isNone }) { now }
        val plain = det(WheelMapping())
        assertEquals(listOf(Fired(231, SINGLE)), plain.onGesture(231, SINGLE))

        val d = det(WheelDefaults.seedVoice(WheelMapping(), navi)!!)
        assertTrue(d.onGesture(231, SINGLE).isEmpty())
        now = 349
        assertTrue(d.tick().isEmpty())
        now = 350
        assertEquals(listOf(Fired(231, SINGLE)), d.tick())
        now = 1_000
        d.onGesture(231, SINGLE)
        now = 1_200
        assertEquals("одиночное отменено", listOf(Fired(231, DOUBLE)), d.onGesture(231, SINGLE))
        assertEquals(listOf(Fired(231, LONG)), d.onGesture(231, LONG))
        assertEquals("другие кнопки без задержки", listOf(Fired(87, SINGLE)), d.onGesture(87, SINGLE))
    }

    /** EvoKeys: долгое уходит на 0,7 с, UP вводится на 1,5 с — раньше аппаратного сброса. */
    @Test
    fun longFiresBeforeForcedRelease() {
        val f = listOf("../../native/src/EvoKeys.java", "../native/src/EvoKeys.java", "native/src/EvoKeys.java").map { File(it) }.first { it.exists() }
        fun ms(name: String) = Regex("$name = (\\d+)").find(f.readText())!!.groupValues[1].toInt()
        assertTrue(ms("LONG_MS") <= 700)
        assertTrue(ms("VOICE_UP_MS") in (ms("LONG_MS") + 1)..1_500)
    }

    // ------------------------------------------------------------------ сценарии

    private fun rule(vararg a: Action) = Rule("r", "r", true, listOf(Trigger.Event(SystemEvent.ACC_ON)), emptyList(), a.toList())

    @Test
    fun scenarioActions_jsonAndValidation() {
        val rules = listOf(rule(Action.Assistant), rule(Action.Wait(500), Action.SearchYandexMusic).copy(id = "s"))
        val json = RuleStore.encode(rules)
        assertTrue(json, "\"assistant\"" in json && "\"searchYandexMusic\"" in json)
        assertEquals(rules, RuleStore.decode(json))
        rules.forEach { assertTrue(RuleValidator.validate(it).isEmpty()) }
        assertTrue(RuleValidator.validate(rule(Action.Assistant, Action.Assistant)).single().contains("дважды"))
        assertTrue(RuleValidator.validate(rule(Action.Assistant, Action.SearchYandexMusic)).single().contains("оставьте одно"))
        assertEquals("Assistant", Action.Assistant.describe())
        assertTrue("в машину ничего не пишут — в том числе на 260717", LoopGuard.writes(rules[0]).isEmpty() && LoopGuard.writes(rules[1]).isEmpty())
    }

    /** Причина отказа доходит до карточки правила. */
    @Test
    fun scenarioFailureHasReason() {
        val sink = object : ActionSink {
            override fun execute(ruleId: String, action: Action) = false
            override fun lastDetail() = AssistLaunch.reason(null)
        }
        val step = ScenarioCheck.runActions(rule(Action.Assistant), sink).single()
        assertFalse(step.ok)
        assertTrue(step.detail.contains("не установлен"))
    }
}
