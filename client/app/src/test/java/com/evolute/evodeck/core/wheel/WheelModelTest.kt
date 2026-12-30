package com.evolute.evodeck.core.wheel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Модель кнопки 231: «вызвать помощника» и «открыть приложение» — разные действия, цель своя у каждого нажатия. */
class WheelModelTest {
    private val key = WheelKeys.KEY_VOICE

    @Test
    fun callingAssistantIsNotOpeningApp() {
        assertEquals(WheelActionGroup.VOICE, WheelAction.VOICE.group)
        assertEquals(WheelActionGroup.APP, WheelAction.APP.group)
        assertTrue("приложению пакет обязателен", WheelAction.APP.needsArg)
        assertFalse("голосу — нет: пусто значит общая настройка", WheelAction.VOICE.needsArg)
        assertTrue(WheelAction.VOICE.hint, "слушает" in WheelAction.VOICE.hint)
        val navi = WheelVoice.PKG_NAVI
        assertNotEquals(WheelBinding(WheelAction.APP, navi), WheelBinding(WheelAction.VOICE, WheelVoice.argForPackage(navi)))
    }

    @Test
    fun eachGestureKeepsItsOwnAssistant() {
        val m = WheelMapping()
            .withBinding(key, WheelGesture.SINGLE, WheelBinding(WheelAction.VOICE, WheelVoice.TARGET_NAVI))
            .withBinding(key, WheelGesture.DOUBLE, WheelBinding(WheelAction.VOICE, WheelVoice.argForPackage(" com.yandex.aliceapp ")))
            .withBinding(key, WheelGesture.LONG, WheelBinding(WheelAction.VOICE, WheelVoice.TARGET_SYSTEM))
        val back = WheelMappingCodec.decode(WheelMappingCodec.encode(m))
        assertEquals(listOf("navi", "pkg:com.yandex.aliceapp", "system"), listOf(WheelGesture.SINGLE, WheelGesture.DOUBLE, WheelGesture.LONG).map { back.binding(key, it).arg })
        assertFalse("Sera с кнопки снята: одним нажатием отвечает один", WheelVoice.stockSera(back, WheelVoice.TARGET_SYSTEM))
    }

    /** Смена общей цели меняет получателя, а не назначение кнопки. */
    @Test
    fun defaultFollowsTheCommonSetting() {
        assertEquals(WheelBinding(WheelAction.VOICE), WheelMapping().binding(key, WheelGesture.SINGLE))
        assertTrue(WheelVoice.stockSera(WheelMapping(), WheelVoice.TARGET_SYSTEM))
        for (t in listOf(WheelVoice.TARGET_NAVI, WheelVoice.TARGET_ALICE, WheelVoice.TARGET_CUSTOM)) assertFalse(t, WheelVoice.stockSera(WheelMapping(), t))
    }
}
