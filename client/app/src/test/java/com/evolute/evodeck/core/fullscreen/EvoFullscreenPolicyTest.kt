package com.evolute.evodeck.core.fullscreen

import com.evolute.evodeck.core.maps.MapsFullscreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Исходный policy_control «Полного экрана EvoDeck» и совместность с «Полным экраном карт». */
class EvoFullscreenPolicyTest {
    private val evo = "com.evolute.evodeck"
    private val navi = "ru.yandex.yandexnavi"

    @Test
    fun `original drops own package and keeps foreign`() {
        assertEquals(
            "immersive.status=foo:immersive.full=com.other,$navi",
            EvoFullscreen.originalPolicy("immersive.status=foo:immersive.full=com.other,$navi,$evo", evo, null)
        )
        assertEquals("", EvoFullscreen.originalPolicy("", evo, null))
    }

    @Test
    fun `original drops package held by maps fullscreen`() {
        assertEquals(
            "immersive.status=foo:immersive.full=com.other",
            EvoFullscreen.originalPolicy("immersive.status=foo:immersive.full=com.other,$navi,$evo", evo, navi)
        )
        assertEquals("", EvoFullscreen.originalPolicy("immersive.full=$navi", evo, navi))
        // Управляемый пакет совпадает с отдельным — не ломается.
        assertEquals("", EvoFullscreen.originalPolicy("immersive.full=$evo", evo, evo))
    }

    @Test
    fun `maps on, evodeck on, maps off, evodeck off - no stray immersive`() {
        var policy = ""
        // Карты включили первыми (их исходное — пусто).
        policy = MapsFullscreen.enable(policy, navi)
        // EvoDeck: исходное без пакета карт.
        val evoOriginal = EvoFullscreen.originalPolicy(policy, evo, navi)
        policy = MapsFullscreen.enable(policy, evo)
        // Карты выключили.
        policy = MapsFullscreen.disable(policy, navi, "")
        // EvoDeck выключили: пакет карт не должен вернуться.
        policy = MapsFullscreen.disable(policy, evo, evoOriginal)
        assertEquals("", policy)
        assertFalse(MapsFullscreen.hasFullscreen(policy, navi))
    }

    @Test
    fun `evodeck on, maps on, evodeck off, maps off - no stray immersive`() {
        var policy = ""
        val evoOriginal = EvoFullscreen.originalPolicy(policy, evo, null)
        policy = MapsFullscreen.enable(policy, evo)
        // Карты: исходное без пакета EvoDeck (его держит «Полный экран EvoDeck»).
        val mapsOriginal = EvoFullscreen.originalPolicy(policy, navi, evo)
        policy = MapsFullscreen.enable(policy, navi)
        policy = MapsFullscreen.disable(policy, evo, evoOriginal)
        policy = MapsFullscreen.disable(policy, navi, mapsOriginal)
        assertEquals("", policy)
        assertFalse(MapsFullscreen.hasFullscreen(policy, evo))
    }
}
