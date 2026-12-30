package com.evolute.evodeck.core.navi

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NaviVoiceControlTest {

    @Test
    fun findsVoiceControlById() {
        for (id in NaviVoiceControl.IDS) {
            assertTrue(id, NaviVoiceControl.matches("ru.yandex.yandexnavi:id/$id", null))
            assertTrue(id, NaviVoiceControl.matches("ru.yandex.yandexnavi:id/$id", "Голосовой поиск"))
            assertTrue(id, NaviVoiceControl.matches(id, null))
        }
        assertTrue(NaviVoiceControl.matches("ru.yandex.yandexnavi:id/other_open_voice_search", null))
        assertTrue(NaviVoiceControl.matches(null, "Голосовой поиск"))
        assertTrue(NaviVoiceControl.matches(null, "Алиса"))
        assertTrue(NaviVoiceControl.matches(null, "Voice Search"))
    }

    @Test
    fun ignoresOtherControls() {
        assertFalse(NaviVoiceControl.matches("ru.yandex.yandexnavi:id/map_controls_zoom_in", "Приблизить"))
        assertFalse(NaviVoiceControl.matches("ru.yandex.yandexnavi:id/navi_service_open_search", "Поиск"))
        assertFalse(NaviVoiceControl.matches(null, null))
        assertFalse(NaviVoiceControl.matches(null, ""))
        // Место на карте, а не кнопка.
        assertFalse(NaviVoiceControl.matches(null, "Кафе «Алиса», 4,8"))
        assertTrue(NaviVoiceControl.matches(null, "Позвать Алису"))
    }

    /** Значок без своего клика нажимаем через родителя, но не через строку поиска, в которой он стоит. */
    @Test
    fun parentIsTheSameButtonOnly() {
        assertTrue(NaviVoiceControl.sameButton(48, 48, 48, 48))
        assertTrue(NaviVoiceControl.sameButton(24, 24, 72, 72))
        assertTrue(NaviVoiceControl.sameButton(48, 48, 120, 64))
        assertFalse(NaviVoiceControl.sameButton(48, 48, 600, 64))
        assertFalse(NaviVoiceControl.sameButton(48, 48, 1920, 1080))
        assertFalse(NaviVoiceControl.sameButton(0, 0, 48, 48))
    }

    private val service get() = listOf(File("src/main/java"), File("app/src/main/java"), File("client/app/src/main/java"))
        .map { File(it, "com/evolute/evodeck/core/navi/NaviAccessibilityService.kt") }.first { it.isFile }.readText()

    /**
     * 1.142–1.144: очередь потока чистилась сразу после постановки повтора, и попытка была одна. Журнал 27.12.2026, 15:11–15:13: десять
     * нажатий, четыре клика и ни одной строки «не найдена».
     */
    @Test
    fun retryIsNotCancelledByItself() {
        assertFalse("removeCallbacksAndMessages" in service)
        val click = service.substringAfter("private fun clickVoice(").substringBefore("private fun finished(")
        assertTrue(click, "handler.postDelayed({ clickVoice(ask, until) }, step)" in click && "else CLICK_STEP_MS" in click && "if (stale(ask)) return" in click)
        assertTrue("срок по часам", "SystemClock.elapsedRealtime() + CLICK_BUDGET_MS" in service)
        assertTrue(NaviAccessibilityService.CLICK_BUDGET_MS in 5_000L..10_000L)
    }

    /** Запрос узла ждёт чужой main-поток до 5 с: из нашего main — только постановка в очередь. */
    @Test
    fun foreignWindowsAreReadOffMain() {
        assertTrue("Handler(worker.looper)" in service && "worker.quit()" in service)
        assertFalse("getMainLooper" in service)
        val event = service.substringAfter("override fun onAccessibilityEvent(").substringBefore("private fun rootOf(")
        assertFalse(event, "rootInActiveWindow" in event || "windows" in event)
        val wheel = listOf(File("src/main/java"), File("app/src/main/java"), File("client/app/src/main/java"))
            .map { File(it, "com/evolute/evodeck/core/wheel/WheelVoice.kt") }.first { it.isFile }.readText()
        assertFalse("нажатие с руля приходит в main", "isActive()" in wheel)
    }

    @Test
    fun serviceClicksNodeNotCoordinates() {
        val root = listOf(File("src/main/java"), File("app/src/main/java"), File("client/app/src/main/java"))
            .map { File(it, "com/evolute/evodeck/core/navi/NaviAccessibilityService.kt") }.first { it.isFile }.readText()
        assertTrue(root, "ACTION_CLICK" in root && "findAccessibilityNodeInfosByViewId" in root)
        assertTrue(root, "isVisibleToUser" in root && "isEnabled" in root)
        assertTrue(root, "requestVoiceClick" in root && "connected" in root)
        assertFalse(root, "dispatchGesture" in root || "input tap" in root)
    }
}
