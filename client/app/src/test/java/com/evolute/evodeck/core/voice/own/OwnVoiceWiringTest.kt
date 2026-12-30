package com.evolute.evodeck.core.voice.own

import com.evolute.evodeck.core.climate.ClimateState
import com.evolute.evodeck.core.climate.ClimateTuning
import com.evolute.evodeck.core.voice.VoiceExecResult
import com.evolute.evodeck.core.wheel.WheelVoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OwnVoiceWiringTest {

    private fun file(path: String) = listOf(File("."), File("app"), File("client/app")).map { File(it, path) }.first { it.exists() }
    private fun src(path: String) = file("src/main/java/com/evolute/evodeck/$path").readText()
    private fun code(s: String) = s.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").lines().joinToString("\n") { it.substringBefore("//") }

    private val own get() = (file("src/main/java/com/evolute/evodeck/core/voice/own").listFiles()!! + file("src/main/java/com/evolute/evodeck/core/voice/asr").listFiles()!!).toList()

    /** Штатный помощник не источник текста, не исполнитель и не запасной путь. */
    @Test
    fun noSeraAnywhere() {
        for (f in own) {
            val c = code(f.readText())
            for (bad in listOf("com.huawei", "SERA", "Plan.Sera", "AssistLaunch.assistant", "callSera", "WAKEUP", "vassistant")) assertFalse("${f.name}: $bad", bad in c)
        }
        assertFalse("com.huawei.voice.car" in file("src/main/res/xml/navi_accessibility.xml").readText())
        assertFalse("huawei" in src("core/navi/NaviAccessibilityService.kt"))
        val start = src("core/wheel/WheelVoice.kt").substringAfter("private fun startOwn(").substringBefore("internal fun callSera(")
        assertTrue("OwnVoice.press(ctx)" in start)
        assertFalse("Sera(" in start)
        assertFalse(file("src/main/java/com/evolute/evodeck/core/assist").list()!!.any { it.startsWith("VoiceR") || it.startsWith("VoicePhrase") })
    }

    /** Кнопку 231 штатный помощник не получает, а пока он на ней — второй голос не запускаем. */
    @Test
    fun buttonIsTakenFromSera() {
        assertFalse(WheelVoice.isStockTarget("", WheelVoice.TARGET_BRIDGE))
        assertEquals(WheelVoice.Route.BLOCKED, WheelVoice.route(231, WheelVoice.Plan.Bridge, seraSilent = false))
        assertEquals(WheelVoice.Route.LAUNCH, WheelVoice.route(231, WheelVoice.Plan.Bridge, seraSilent = true))
        assertFalse("Sera распозна" in WheelVoice.Plan.Bridge.text)
    }

    /** Голос сам в машину не пишет: только через слои с их запретами. */
    @Test
    fun carOnlyThroughGuardedLayers() {
        for (f in own) {
            val c = code(f.readText())
            for (bad in listOf("ID_VCH", "evo-adapter", "0x214", "CarProperty", "HvacDaemon", "allowOpen = true", "WriteGate")) assertFalse("${f.name}: $bad", bad in c)
        }
        val car = src("core/voice/own/VoiceCar.kt")
        assertTrue("VoiceCommandRegistry.execute(app, id)" in car && "VoiceCommandRegistry.refusal(app, cmd)" in car)
        val execute = src("core/voice/VoiceCommandRegistry.kt").substringAfter("suspend fun execute(")
        assertTrue("проверки стоят в самом исполнении", execute.indexOf("refusal(ctx, cmd)") in 0 until execute.indexOf("adbShell.apply"))
        val refusal = src("core/voice/VoiceCommandRegistry.kt").substringAfter("fun refusal(").substringBefore("suspend fun execute(")
        for (must in listOf("WriteGate.refusal()", "allowOpen", "isParked()")) assertTrue(must, must in refusal)
    }

    /** Звук и модель: микрофон только в службе с типом microphone, на диск не пишем, модели в репозитории нет. */
    @Test
    fun microphoneAndPrivacy() {
        val manifest = file("src/main/AndroidManifest.xml").readText()
        assertTrue("android.permission.RECORD_AUDIO" in manifest && "FOREGROUND_SERVICE_MICROPHONE" in manifest)
        val service = manifest.substringAfter("VoiceListenService").substringBefore("/>")
        assertTrue(service, "exported=\"false\"" in service && "\"microphone\"" in service)
        for (n in listOf("asr/MicSource.kt", "asr/Listener.kt", "asr/VoskEngine.kt")) assertFalse(n, Regex("FileOutputStream|writeBytes|outputStream").containsMatchIn(code(src("core/voice/$n"))))
        assertFalse(file("src/main/assets").walk().any { it.name.endsWith(".mdl") || it.name.endsWith(".fst") })
        val ports = src("core/voice/own/OwnVoice.kt")
        assertTrue("окно раньше службы", ports.indexOf("overlay.open()") in 0 until ports.indexOf("VoiceListenService.begin(app)"))
    }

    /** R8 иначе переименует то, что нативный код ищет по имени. */
    @Test
    fun releaseKeepsJna() {
        val r8 = file("proguard-rules.pro").readText()
        assertTrue("-keep class com.sun.jna.** { *; }" in r8 && "-keep class org.vosk.** { *; }" in r8)
    }

    @Test
    fun settings() {
        assertEquals(55.75 to 37.61, OwnVoiceSettings.point("55.75, 37.61"))
        assertEquals(56.8587 to 35.9176, OwnVoiceSettings.point(" 56,8587; 35,9176 "))
        assertNull(OwnVoiceSettings.point("Ленина 25"))
        assertNull(OwnVoiceSettings.point("155.5, 37.6"))
        assertEquals("фразы в журнал по умолчанию не пишутся", 0, OwnVoiceSettings().debugPhrases)
        assertEquals("yandexnavi://build_route_on_map?lat_to=55.750000&lon_to=37.610000", VoiceNavi.routeUri(55.75 to 37.61))
        assertEquals("yandexnavi://map_search?text=%D0%B4%D0%BE%D0%BC%201", VoiceNavi.searchUri("дом 1"))
        val dialog = src("ui/sound/OwnVoiceDialog.kt")
        for (t in listOf("Скачать модель", "Микрофон", "Музыка", "Адрес дома", "Открывать окна, люк и шторку голосом", "Состояние")) assertTrue(t, t in dialog)
        assertTrue("OwnVoiceDialog(" in src("DashboardActivity.kt"))
        assertFalse("Системные команды: " in src("DashboardActivity.kt"))
    }

    @Test
    fun refusalsAreInPlainWords() {
        fun r(s: String) = VoiceCar.refusal(VoiceExecResult(false, s, "причина"))
        assertTrue(r("write_closed").text.startsWith("Команда закрыта на этой прошивке"))
        assertTrue("Голос EvoDeck" in r("remote_open_disabled").text)
        assertTrue("передача P" in r("not_parked").text)
        assertFalse(r("transport").ok)
    }

    @Test
    fun climateCommands() {
        val s = ClimateState(targetTemp = 21.0, ac = false)
        val t = ClimateTuning()
        assertEquals(t.wire(22.0)!!, VoiceCar.climate(VoiceAction.TempStep(1.0), s, t)!!.value.toDouble(), 0.01)
        assertNull("нет уставки — шагать не от чего", VoiceCar.climate(VoiceAction.TempStep(1.0), ClimateState(), t))
        assertNull("вне диапазона", VoiceCar.climate(VoiceAction.Temp(50.0), s, t))
        assertEquals("1", VoiceCar.climate(VoiceAction.Comfort(VoiceAction.Switch.AC, true), s, t)!!.value)
        assertTrue(VoiceCar.same(VoiceAction.Comfort(VoiceAction.Switch.AC, false), s))
        assertNull("состояние неизвестно — тумблер не трогаем", VoiceCar.climate(VoiceAction.Comfort(VoiceAction.Switch.AC, true), ClimateState(), t))
    }

    private fun f(id: String? = null, hint: String? = null, text: String? = null, edit: Boolean = true, pass: Boolean = false, on: Boolean = true) =
        ScreenPick.Field(id, hint, text, edit, pass, on)

    /** Прежний мост вписывал запрос в первое попавшееся поле. */
    @Test
    fun searchFieldIsNotTheFirstOne() {
        assertEquals(1, ScreenPick.searchField(listOf(f("a:id/chat", "Сообщение"), f("a:id/search_edit"))))
        assertEquals(1, ScreenPick.searchField(listOf(f(null, "Имя"), f(null, "Трек, альбом, исполнитель"))))
        assertEquals("одно поле без id — Compose", 0, ScreenPick.searchField(listOf(f())))
        assertEquals(-1, ScreenPick.searchField(listOf(f(null, "Имя"), f(null, "Город"))))
        assertEquals(-1, ScreenPick.searchField(listOf(f(pass = true))))
        assertEquals(-1, ScreenPick.searchField(listOf(f("a:id/search_edit", on = false), f("a:id/search_label", edit = false))))
    }

    @Test
    fun labelsAndButtons() {
        assertTrue(ScreenPick.matches("улица Ленина, 25", "улица ленина 25"))
        assertFalse(ScreenPick.matches("улица Ленина, 7", "улица ленина 25"))
        assertTrue(ScreenPick.matches("Кино — Группа крови", "группа крови"))
        assertFalse(ScreenPick.matches("Поиск", "рок"))
        assertTrue(ScreenPick.matches("Моя волна", "моя волна"))
        assertFalse(ScreenPick.matches("что угодно", ""))
        assertTrue(ScreenPick.isSearchButton("ru.yandex.yandexnavi:id/navi_service_open_search", null))
        assertTrue(ScreenPick.isSearchButton(null, "Поиск"))
        assertFalse(ScreenPick.isSearchButton("ru.yandex.yandexnavi:id/navi_service_open_voice_search", null))
        assertFalse(ScreenPick.isSearchButton(null, "Голосовой поиск"))
    }

    @Test
    fun startedMeansSomethingChanged() {
        val a = Track(true, "Одна", "Кино")
        assertTrue(Track.started(null, a))
        assertTrue(Track.started(a.copy(playing = false), a))
        assertTrue(Track.started(a, a.copy(title = "Другая")))
        assertFalse("тот же трек играл и раньше", Track.started(a, a))
        assertFalse(Track.started(null, a.copy(playing = false)))
        assertFalse(Track.started(null, null))
    }
}
