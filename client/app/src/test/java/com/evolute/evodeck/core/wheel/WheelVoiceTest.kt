package com.evolute.evodeck.core.wheel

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

    @Test
    fun targetNeverFallsBackToAnotherAssistant() {
        val none = { _: String -> false }
        assertEquals(Plan.Sera, WheelVoice.plan(WheelVoice.TARGET_SYSTEM, "", none))
        assertEquals(Plan.App(WheelVoice.PKG_NAVI), WheelVoice.plan(WheelVoice.TARGET_NAVI, "") { true })
        assertTrue(WheelVoice.plan(WheelVoice.TARGET_NAVI, "", none) is Plan.Missing)
        assertEquals(Plan.App("ru.yandex.alice"), WheelVoice.plan(WheelVoice.TARGET_ALICE, "") { it == "ru.yandex.alice" })
        assertTrue(WheelVoice.plan(WheelVoice.TARGET_ALICE, "", none) is Plan.Missing)
        assertEquals(Plan.App("a.b"), WheelVoice.plan(WheelVoice.TARGET_CUSTOM, "a.b") { it == "a.b" })
        assertTrue(WheelVoice.plan(WheelVoice.TARGET_CUSTOM, "a.b", none) is Plan.Missing)
        assertTrue(WheelVoice.plan(WheelVoice.TARGET_CUSTOM, "") { true } is Plan.Missing)
    }

    /** ACTION_ASSIST без пакета на F515 открывает браузер. */
    @Test
    fun assistIsAlwaysAddressed() {
        val src = moduleFile("src/main/java/com/evolute/evodeck/core/wheel/WheelVoice.kt").readText()
        val assist = src.lines().filter { "Intent(Intent.ACTION_ASSIST)" in it || "Intent(ACTION_VOICE_COMMAND)" in it }
        assertEquals(2, assist.size)
        assertTrue(assist.all { ".setPackage(pkg)" in it })
    }

    @Test
    fun oneActionPerPress() {
        val navi = Plan.App(WheelVoice.PKG_NAVI)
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
        val none = { _: String -> false }
        assertEquals(
            "штатный на LONG при глобальном навигаторе",
            Plan.Sera,
            WheelVoice.planFor(WheelVoice.TARGET_SYSTEM, WheelVoice.TARGET_NAVI, "", none)
        )
        assertEquals(
            Plan.App("ru.yandex.alice"),
            WheelVoice.planFor(WheelVoice.TARGET_ALICE, WheelVoice.TARGET_NAVI, "") { it == "ru.yandex.alice" }
        )
        assertEquals(
            Plan.App("a.b"),
            WheelVoice.planFor(WheelVoice.argForPackage("a.b"), WheelVoice.TARGET_SYSTEM, "") { it == "a.b" }
        )
        assertEquals(
            "пустой arg — общая настройка",
            Plan.App(WheelVoice.PKG_NAVI),
            WheelVoice.planFor("", WheelVoice.TARGET_NAVI, "") { true }
        )
        assertTrue(WheelVoice.planFor(WheelVoice.argForPackage(""), WheelVoice.TARGET_SYSTEM, "") { true } is Plan.Missing)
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

    @Test
    fun seraCommandIsBoundedAndAddressed() {
        val c = WheelVoice.SERA_CMD
        assertTrue(c, c.contains("timeout -s KILL") && c.contains("cmd activity startservice") && c.contains("-p com.huawei.voice.car"))
        assertTrue(c, c.contains("""'{"direction":1,"stage":1,"mode":7,"needGreetings":true}'"""))
    }
}
