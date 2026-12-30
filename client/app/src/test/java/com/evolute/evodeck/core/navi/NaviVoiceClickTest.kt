package com.evolute.evodeck.core.navi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Почему кнопка найдена, но не нажата, и когда нажимать ещё раз можно (журнал 28.12.2026, 16:50:56 и 20:02). */
class NaviVoiceClickTest {

    private val id = "control_voice_search_image"
    private fun node(
        result: ClickResult, visible: Boolean = true, enabled: Boolean = true, clickable: Boolean = true, name: String = id
    ) = VoiceNode(name, visible, enabled, clickable, "[10,20][58,68]", result)

    /** Быстрое false — отказ, долгое — система не дождалась ответа: нажатие могло пройти. */
    @Test
    fun falseIsRejectionOnlyWhenAnswerCame() {
        assertEquals(ClickResult.DONE, ClickResult.of(true, 10))
        assertEquals("ответил долго, но «да»", ClickResult.DONE, ClickResult.of(true, 4_900))
        assertEquals(ClickResult.REJECTED, ClickResult.of(false, 10))
        assertEquals(ClickResult.REJECTED, ClickResult.of(false, ClickResult.NO_ANSWER_MS - 1))
        assertEquals(ClickResult.NO_ANSWER, ClickResult.of(false, 5_000))
        assertTrue("меньше срока Android (5 с)", ClickResult.NO_ANSWER_MS < 5_000)
    }

    @Test
    fun rejectionAllowsRetryNoAnswerForbids() {
        val t = VoiceClickTrace()
        t.nextTry()
        t.seen(node(ClickResult.REJECTED))
        assertTrue(t.rejectedNow)
        assertFalse(t.unanswered)
        t.nextTry()
        assertFalse("отказ относится к своей попытке", t.rejectedNow)
        t.seen(node(ClickResult.NO_ANSWER))
        assertTrue(t.unanswered)
        t.nextTry()
        assertTrue("запрет держится до конца вызова", t.unanswered)
        assertTrue(t.unansweredText(), id in t.unansweredText() && "повторно не нажимаю" in t.unansweredText())
    }

    @Test
    fun failureNamesTheReason() {
        val t = VoiceClickTrace()
        repeat(3) {
            t.nextTry()
            t.seen(node(ClickResult.NOT_TRIED, visible = false))
        }
        val navi = listOf("com.android.systemui", NaviVoiceControl.PKG, NaviVoiceControl.PKG)
        val s = t.failText(navi, NaviVoiceControl.PKG, "$id|navi_guidance_toolbar_item_search", 8_040)
        for (part in listOf(
            "найдена, но не нажата", "$id (НЕ видна, включена, кликабельна, рамка [10,20][58,68], ACTION_CLICK не вызывался)",
            "попыток 3 за 8.0 с", "окна=[com.android.systemui,${NaviVoiceControl.PKG}]", "активное=${NaviVoiceControl.PKG}",
            "похожие id=[$id|navi_guidance_toolbar_item_search]"
        )) assertTrue("$part\n$s", part in s)
    }

    /** В журнале — последнее состояние кнопки и число отказов. */
    @Test
    fun lastStateAndRejectionsAreKept() {
        val t = VoiceClickTrace()
        t.nextTry()
        t.seen(node(ClickResult.NOT_TRIED, enabled = false))
        repeat(2) {
            t.nextTry()
            t.seen(node(ClickResult.REJECTED, clickable = false))
        }
        val s = t.failText(listOf(NaviVoiceControl.PKG), NaviVoiceControl.PKG, id, 8_000)
        assertTrue(s, "$id (видна, включена, сама не кликабельна, рамка [10,20][58,68], ACTION_CLICK → отказ ×2)" in s)
        repeat(20) { t.seen(node(ClickResult.NOT_TRIED, name = "n$it")) }
        assertFalse("строка не растёт", "n10 (" in t.failText(emptyList(), "x", "", 1))
    }

    /** 20:02: пустые и окна, и активное — это служба, а не Навигатор. */
    @Test
    fun emptyWindowsBlameTheService() {
        assertTrue(VoiceClickTrace.blind(emptyList(), null))
        assertFalse(VoiceClickTrace.blind(listOf("com.android.systemui"), null))
        assertFalse(VoiceClickTrace.blind(emptyList(), "a"))
        val t = VoiceClickTrace().apply { nextTry() }
        assertTrue("служба доступности не видит ни одного окна — окна=[], активное=null" in t.failText(emptyList(), null, "", 8_000))
        assertTrue("кнопка голосового поиска не найдена" in t.failText(listOf("com.android.systemui"), null, "", 8_000))
    }

    /** Срок прежний; после него — не больше одного нажатия по найденной кнопке, и перед каждым нажатием проверяется отмена. */
    @Test
    fun budgetAndDoublePressGuards() {
        assertEquals(8_000L, NaviAccessibilityService.CLICK_BUDGET_MS)
        assertTrue(NaviAccessibilityService.LAST_CHANCE_MS <= 1_500L)
        val src = listOf(File("src/main/java"), File("app/src/main/java"), File("client/app/src/main/java"))
            .map { File(it, "com/evolute/evodeck/core/navi/NaviAccessibilityService.kt") }.first { it.isFile }.readText()
        val last = src.substringAfter("private fun giveUp(").substringBefore("private class Scan(")
        assertFalse("после срока попытки не продолжаются", "postDelayed" in last || "clickVoice(ask" in last)
        assertEquals(1, Regex("clickIfReady\\(").findAll(last).count())
        assertTrue("stale(ask) || trace.unanswered || SystemClock.elapsedRealtime() >= until + LAST_CHANCE_MS" in last)
        val click = src.substringAfter("private fun clickIfReady(").substringBefore("private fun sameButton(")
        assertEquals("нажатий: кнопка, родитель, вложенная", 3, Regex("performClick\\(").findAll(click).count())
        assertEquals("и проверка перед каждым", 4, Regex("stop\\(\\)").findAll(click).count())
    }
}
