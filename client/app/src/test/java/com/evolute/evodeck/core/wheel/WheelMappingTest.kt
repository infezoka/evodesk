package com.evolute.evodeck.core.wheel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Модель мапинга: умолчания, сериализация и переопределения. */
class WheelMappingTest {

    @Test
    fun defaultsKeepOnlyVoiceAndLeaveMediaButtonsStock() {
        val m = WheelDefaults.mapping()
        // 85/87/88/24/25/164 не назначены: работают штатно (системный активный поток/HUD).
        assertTrue(m.binding(WheelKeys.KEY_PLAY_PAUSE, WheelGesture.SINGLE).isNone)
        assertTrue(m.binding(WheelKeys.KEY_NEXT, WheelGesture.SINGLE).isNone)
        assertTrue(m.binding(WheelKeys.KEY_PREVIOUS, WheelGesture.SINGLE).isNone)
        assertTrue(m.binding(WheelKeys.KEY_VOLUME_UP, WheelGesture.SINGLE).isNone)
        assertTrue(m.binding(WheelKeys.KEY_VOLUME_DOWN, WheelGesture.SINGLE).isNone)
        assertTrue(m.binding(WheelKeys.KEY_VOLUME_MUTE, WheelGesture.SINGLE).isNone)
        assertEquals(
            WheelBinding(WheelAction.VOICE),
            m.binding(WheelKeys.KEY_VOICE, WheelGesture.SINGLE)
        )
        // Двойное и долгое по умолчанию не назначены.
        assertTrue(m.binding(WheelKeys.KEY_VOICE, WheelGesture.DOUBLE).isNone)
        assertTrue(m.binding(WheelKeys.KEY_VOICE, WheelGesture.LONG).isNone)
        assertTrue(m.isDefault())
    }

    @Test
    fun unknownKeyAndGestureAreEmpty() {
        val m = WheelDefaults.mapping()
        assertTrue(m.binding(999, WheelGesture.SINGLE).isNone)
    }

    @Test
    fun roundTripKeepsEverything() {
        val m = WheelDefaults.mapping()
            .withBinding(85, WheelGesture.DOUBLE, WheelBinding(WheelAction.APP, "ru.yandex.music"))
            .withBinding(85, WheelGesture.LONG, WheelBinding(WheelAction.SCREEN, "climate"))
            .withBinding(231, WheelGesture.LONG, WheelBinding(WheelAction.VOLUME_UP))
        val decoded = WheelMappingCodec.decode(WheelMappingCodec.encode(m))
        for (code in m.keyCodes()) {
            for (gesture in WheelGesture.entries) {
                assertEquals("$code ${gesture.name}", m.binding(code, gesture), decoded.binding(code, gesture))
            }
        }
    }

    @Test
    fun explicitNoneOverridesDefault() {
        val m = WheelDefaults.mapping()
            .withBinding(231, WheelGesture.SINGLE, WheelBinding.EMPTY)
        val decoded = WheelMappingCodec.decode(WheelMappingCodec.encode(m))
        assertTrue(decoded.binding(231, WheelGesture.SINGLE).isNone)
        assertFalse(decoded.isDefault())
        // Соседняя кнопка 85 осталась не назначена (штатно).
        assertTrue(decoded.binding(85, WheelGesture.SINGLE).isNone)
    }

    @Test
    fun resetMeansEmptyOverrides() {
        // Сброс в хранилище — это удаление текста: decode(null) = умолчания.
        val decoded = WheelMappingCodec.decode(null)
        assertTrue(decoded.isDefault())
        assertEquals(
            WheelBinding(WheelAction.VOICE),
            decoded.binding(WheelKeys.KEY_VOICE, WheelGesture.SINGLE)
        )
    }

    @Test
    fun unknownTokensAreIgnored() {
        val broken = """
            v1
            999 nonsense MEDIA_NEXT
            85 TRIPLE MEDIA_NEXT
            86 SINGLE NOPE
            87 SINGLE APP
            88 SINGLE SCREEN unknown_screen
            231 LONG VOICE
        """.trimIndent()
        val m = WheelMappingCodec.decode(broken)
        // Непонятные строки не применяются: 85/87/88 остаются не назначенными (штатно).
        assertTrue(m.binding(85, WheelGesture.SINGLE).isNone)
        assertTrue(m.binding(88, WheelGesture.SINGLE).isNone)
        assertEquals(WheelBinding(WheelAction.VOICE), m.binding(231, WheelGesture.LONG))
    }

    @Test
    fun perGestureVoiceTargetsRoundTrip() {
        val m = WheelDefaults.mapping()
            .withBinding(231, WheelGesture.SINGLE, WheelBinding(WheelAction.VOICE, WheelVoice.TARGET_ALICE))
            .withBinding(231, WheelGesture.LONG, WheelBinding(WheelAction.VOICE, WheelVoice.TARGET_SYSTEM))
            .withBinding(231, WheelGesture.DOUBLE, WheelBinding(WheelAction.VOICE, WheelVoice.argForPackage("com.yandex.aliceapp")))
        val text = WheelMappingCodec.encode(m)
        assertTrue("231 SINGLE VOICE alice" in text)
        assertTrue("231 LONG VOICE system" in text)
        assertTrue("231 DOUBLE VOICE pkg:com.yandex.aliceapp" in text)
        val decoded = WheelMappingCodec.decode(text)
        for (gesture in WheelGesture.entries) {
            assertEquals(gesture.name, m.binding(231, gesture), decoded.binding(231, gesture))
        }
    }

    @Test
    fun extraKeyCodesAreShownInUiList() {
        val m = WheelMappingCodec.decode("v1\n120 SINGLE VOLUME_UP\n")
        assertTrue(m.keyCodes().contains(120))
        assertEquals(listOf(120), m.extraKeyCodes())
        // Каталожные кнопки на месте, даже без строк в файле.
        assertTrue(m.keyCodes().containsAll(WheelKeys.CATALOG.map { it.code }))
    }

    @Test
    fun encodedFormatIsStableAndReadable() {
        val m = WheelMapping().withBinding(85, WheelGesture.SINGLE, WheelBinding(WheelAction.VOLUME_UP))
        assertEquals(
            "v1\n85 SINGLE VOLUME_UP\n",
            WheelMappingCodec.encode(m)
        )
    }

    @Test
    fun appActionRequiresPackage() {
        val m = WheelMappingCodec.decode("v1\n85 SINGLE APP\n")
        // Без пакета назначение отбрасывается, чтобы не было «пустого» APP.
        assertTrue(m.binding(85, WheelGesture.SINGLE).isNone)
    }

    @Test
    fun allAssignableActionsHaveTitles() {
        for (action in WheelAction.assignable) {
            assertTrue(action.title.isNotBlank())
        }
    }

    @Test
    fun climateRecircTogglesByStatus() {
        val recirc = WheelAction.CLIMATE_RECIRC
        assertTrue(recirc.confirmed)
        assertTrue(WheelClimate.hasCommand(recirc))
        // Остальные климат-действия тоже имеют подтверждённый ключ F515.
        val others = WheelAction.assignable.filter {
            it.group == WheelActionGroup.CLIMATE && it != recirc
        }
        assertTrue(others.isNotEmpty())
        assertTrue(others.all { it.confirmed && WheelClimate.hasCommand(it) })
    }
}
