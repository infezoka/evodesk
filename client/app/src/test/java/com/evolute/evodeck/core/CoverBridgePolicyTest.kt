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

}
