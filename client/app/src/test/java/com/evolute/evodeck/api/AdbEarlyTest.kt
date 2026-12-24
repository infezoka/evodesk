package com.evolute.evodeck.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbEarlyTest {

    @Test
    fun handledActions() {
        assertEquals("locked-boot", AdbEarly.tag("android.intent.action.LOCKED_BOOT_COMPLETED"))
        assertEquals("boot", AdbEarly.tag("android.intent.action.BOOT_COMPLETED"))
        assertEquals("replaced", AdbEarly.tag("android.intent.action.MY_PACKAGE_REPLACED"))
        assertNull(AdbEarly.tag("android.intent.action.PACKAGE_REPLACED"))
        assertNull(AdbEarly.tag(null))
    }

    @Test
    fun rootOnlyOnUnlockedBoot() {
        assertTrue(AdbEarly.rootAllowed("boot", unlocked = true))
        assertFalse("ключ ADB в CE — до разблокировки нельзя", AdbEarly.rootAllowed("locked-boot", unlocked = false))
        assertFalse(AdbEarly.rootAllowed("boot", unlocked = false))
        assertFalse("после обновления APK adbd не перезапускаем", AdbEarly.rootAllowed("replaced", unlocked = true))
    }

    @Test
    fun broadcastHeldOnlyForRootOnBoot() {
        assertTrue(AdbEarly.holdBroadcast("boot", unlocked = true))
        assertFalse(AdbEarly.holdBroadcast("locked-boot", unlocked = false))
        assertFalse(AdbEarly.holdBroadcast("locked-boot", unlocked = true))
        assertFalse(AdbEarly.holdBroadcast("replaced", unlocked = true))
    }

    @Test
    fun followUpsOnlyAfterBoot() {
        assertTrue(AdbEarly.followUpAllowed("boot"))
        assertTrue(AdbEarly.followUpAllowed("locked-boot"))
        assertFalse(AdbEarly.followUpAllowed("replaced"))
    }
}
