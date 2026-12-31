package com.evolute.evodeck.core

import com.evolute.evodeck.feature.FeatureCatalog
import com.evolute.evodeck.feature.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverBridgePolicyTest {

    @Test
    fun defaultOn() {
        assertTrue(CoverBridgePolicy.enabledFrom(null))
        assertFalse(CoverBridgePolicy.enabledFrom(false))
        assertTrue(CoverBridgePolicy.enabledFrom(true))
    }

    @Test
    fun throttle() {
        assertTrue(CoverBridgePolicy.shouldEnsure(true, false, 0L, 1_000L, 45_000L))
        assertFalse(CoverBridgePolicy.shouldEnsure(false, false, 0L, 1_000L, 45_000L))
        assertFalse(CoverBridgePolicy.shouldEnsure(true, true, 0L, 1_000L, 45_000L))
        assertFalse(CoverBridgePolicy.shouldEnsure(true, false, 10_000L, 50_000L, 45_000L))
        assertTrue(CoverBridgePolicy.shouldEnsure(true, false, 10_000L, 55_000L, 45_000L))
    }

    @Test
    fun screenOffBlocksEnsure() {
        assertFalse(CoverBridgePolicy.shouldEnsure(true, false, 0L, 1_000L, 45_000L, screenOn = false))
        assertTrue(CoverBridgePolicy.shouldEnsure(true, false, 0L, 1_000L, 45_000L, screenOn = true))
    }

    @Test
    fun localPlayers() {
        assertTrue(CoverBridgePolicy.isLocalPlayer(MusicPackages.YANDEX_MUSIC_LITE))
        assertTrue(CoverBridgePolicy.isLocalPlayer(MusicPackages.YANDEX_MUSIC))
        assertFalse(CoverBridgePolicy.isLocalPlayer("com.android.bluetooth"))
        assertFalse(CoverBridgePolicy.isLocalPlayer("com.seres.media.listen"))
        assertFalse(CoverBridgePolicy.isLocalPlayer(null))
    }


    @Test
    fun coverModesAndMigration() {
        assertEquals(CoverBridge.CoverMode.EVODECK, CoverBridgePolicy.modeFrom(null, null))
        assertEquals(CoverBridge.CoverMode.EVODECK, CoverBridgePolicy.modeFrom(null, true))
        assertEquals(CoverBridge.CoverMode.STOCK, CoverBridgePolicy.modeFrom(null, false))
        assertEquals(CoverBridge.CoverMode.HIDDEN, CoverBridgePolicy.modeFrom("hidden", true))
        assertEquals(CoverBridge.CoverMode.STOCK, CoverBridgePolicy.modeFrom("stock", true))
        assertEquals(CoverBridge.CoverMode.HIDDEN, CoverBridgePolicy.modeFrom(null, null, "hidden"))
        assertEquals(CoverBridge.CoverMode.EVODECK, CoverBridgePolicy.modeFrom(null, null, "on"))
        assertEquals(CoverBridge.CoverMode.STOCK, CoverBridgePolicy.modeFrom(null, null, "off"))
        assertEquals(Pair(false, false), CoverBridgePolicy.scriptFlags(CoverBridge.CoverMode.STOCK))
        assertEquals(Pair(true, false), CoverBridgePolicy.scriptFlags(CoverBridge.CoverMode.EVODECK))
        assertEquals(Pair(false, true), CoverBridgePolicy.scriptFlags(CoverBridge.CoverMode.HIDDEN))
        assertFalse(CoverBridgePolicy.shouldEnsureOnMedia(CoverBridge.CoverMode.STOCK, true, false))
        assertFalse(CoverBridgePolicy.shouldEnsureOnMedia(CoverBridge.CoverMode.HIDDEN, true, true))
        assertTrue(CoverBridgePolicy.shouldEnsureOnMedia(CoverBridge.CoverMode.EVODECK, true, false))
        assertFalse(CoverBridgePolicy.shouldEnsureOnMedia(CoverBridge.CoverMode.EVODECK, true, true))
        assertFalse(CoverBridgePolicy.shouldEnsureOnMedia(CoverBridge.CoverMode.HIDDEN, false, false))
        assertEquals(CoverBridge.CoverMode.EVODECK, CoverBridgePolicy.modeForToggle(CoverBridge.CoverMode.STOCK, true))
        assertEquals(CoverBridge.CoverMode.HIDDEN, CoverBridgePolicy.modeForToggle(CoverBridge.CoverMode.HIDDEN, true))
        assertEquals(CoverBridge.CoverMode.STOCK, CoverBridgePolicy.modeForToggle(CoverBridge.CoverMode.EVODECK, false))
        assertEquals("Штатная", CoverBridge.label(CoverBridge.CoverMode.STOCK))
        assertEquals("EvoDeck", CoverBridge.label(CoverBridge.CoverMode.EVODECK))
        assertEquals("Скрыта", CoverBridge.label(CoverBridge.CoverMode.HIDDEN))
        assertTrue(CoverBridgePolicy.shouldLogEnsure(null, "APPLY_OK x"))
        assertFalse(CoverBridgePolicy.shouldLogEnsure("APPLY_OK x", "APPLY_OK x"))
        assertTrue(CoverBridgePolicy.shouldLogEnsure("APPLY_OK x", "ошибка: нет хоста"))
        assertEquals(CoverBridge.CoverMode.EVODECK, CoverBridge.nextMode(CoverBridge.CoverMode.STOCK))
        assertEquals(CoverBridge.CoverMode.HIDDEN, CoverBridge.nextMode(CoverBridge.CoverMode.EVODECK))
        assertEquals(CoverBridge.CoverMode.STOCK, CoverBridge.nextMode(CoverBridge.CoverMode.HIDDEN))
    }
}
