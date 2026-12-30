package com.evolute.evodeck.core.assist

import com.evolute.evodeck.core.assist.VoiceEntry.Way
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Голосовой вход помощников и проверка, что после вызова кто-то слушает. */
class VoiceEntryTest {
    private fun src(path: String) = listOf(File(path), File("app", path)).first { it.exists() }.readText()

    @Test
    fun eachAssistantIsCalledItsOwnWay() {
        assertEquals("у Навигатора голосовых intent-filter нет: 119 нажатий, все MAIN", listOf(Way.NAVI_LINK), VoiceEntry.ways("ru.yandex.yandexnavi"))
        for (p in listOf("com.yandex.searchapp", "ru.yandex.searchplugin")) assertEquals(p, listOf(Way.ASSIST), VoiceEntry.ways(p))
        assertEquals(Way.VOICE_COMMAND, VoiceEntry.ways("com.yandex.aliceapp").first())
        assertEquals("«слушай» раньше, чем «открой помощника»", listOf(Way.VOICE_COMMAND, Way.ASSIST), VoiceEntry.ways("a.b"))
    }

    /** ASSIST без пакета на F515 открывает браузер; из службы без NEW_TASK запуск падает; пакеты видны (targetSdk 34). */
    @Test
    fun callsAreAddressedAndPackagesVisible() {
        val code = src("src/main/java/com/evolute/evodeck/core/assist/VoiceEntry.kt").substringAfter("fun intent(").substringBefore("fun accepts(")
        val intents = code.lines().filter { "Intent(" in it && "->" in it }
        assertEquals(Way.entries.size, intents.size)
        assertTrue(code, intents.all { ".setPackage(pkg)" in it } && "FLAG_ACTIVITY_NEW_TASK" in code)
        val q = src("src/main/AndroidManifest.xml").substringAfter("<queries>").substringBefore("</queries>")
        (VoiceEntry.ALICE_PACKAGES + VoiceEntry.PKG_NAVI).forEach { assertTrue(it, "\"$it\"" in q) }
    }

    @Test
    fun nextWayIsTriedOnlyAfterRefusal() {
        val tried = ArrayList<Way>()
        val ok = VoiceEntry.first(listOf(Way.VOICE_COMMAND, Way.ASSIST)) { tried += it; if (it == Way.ASSIST) null else "SecurityException" }
        assertEquals(Way.ASSIST, ok.way)
        assertEquals(listOf(Way.VOICE_COMMAND, Way.ASSIST), tried)
        tried.clear()
        assertEquals(Way.VOICE_COMMAND, VoiceEntry.first(listOf(Way.VOICE_COMMAND, Way.ASSIST)) { tried += it; null }.way)
        assertEquals("второго запуска нет", 1, tried.size)
        val no = VoiceEntry.first(listOf(Way.VOICE_COMMAND, Way.ASSIST)) { "ActivityNotFoundException" }
        assertNull(no.way)
        assertEquals("VOICE_COMMAND: ActivityNotFoundException; ASSIST: ActivityNotFoundException", no.why)
    }

    /** Экран открылся — ещё не значит, что слушает. */
    @Test
    fun listeningIsConfirmedByNewRecordingOnly() {
        val wakeWord = setOf(7)
        var t = 0
        assertEquals(600L, MicWatch.wait(wakeWord, { if (++t >= 3) setOf(7, 9) else wakeWord }, {}))
        assertNull("своё слово Sera слушает всегда", MicWatch.wait(wakeWord, { wakeWord }, {}))
        assertNull("запись закончилась — не началась", MicWatch.wait(wakeWord, { emptySet() }, {}))
        assertNull(MicWatch.wait(wakeWord, { null }, {}))
        var slept = 0L
        MicWatch.wait(emptySet(), { emptySet() }, { slept += it })
        assertEquals(MicWatch.LIMIT_MS, slept)
        assertNull("следующее нажатие отменяет слежку", MicWatch.wait(emptySet(), { setOf(1) }, {}, { false }))
        assertTrue(MicWatch.text("Навигатор", 600).contains("можно говорить"))
        assertTrue(MicWatch.text("Навигатор", null).contains("не слушает"))
        assertTrue("Навигатор пишет звук и до нажатия", MicWatch.naviText("Навигатор", null).contains("уже писал звук до нажатия"))
        assertFalse("запись сами не ведём", src("src/main/java/com/evolute/evodeck/core/assist/MicWatch.kt").contains("AudioRecord("))
    }

    /** 27.12.2026: Sera отвечала, но `PLAY_AUDIO` был закрыт тумблером EvoDeck. */
    @Test
    fun mutedAssistantIsNamedInTheAnswer() {
        assertTrue(AssistLaunch.MUTED, "Глушить голос штатного ассистента" in AssistLaunch.MUTED)
        val s = src("src/main/java/com/evolute/evodeck/core/assist/AssistLaunch.kt").substringAfter("fun assistant(").substringBefore("val SCREEN_CMD")
        assertTrue("if (r.ok) r.copy(detail = r.detail + (muted(ctx)" in s)
        assertTrue("тумблер пользователя не снимаем", "MuteVoiceBridge.set" !in s)
    }
}
