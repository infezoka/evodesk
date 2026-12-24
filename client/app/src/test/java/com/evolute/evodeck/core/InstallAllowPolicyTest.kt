package com.evolute.evodeck.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallAllowPolicyTest {

    @Test
    fun defaultOn() {
        assertTrue(InstallAllowPolicy.enabledFrom(null))
        assertFalse(InstallAllowPolicy.enabledFrom(false))
        assertTrue(InstallAllowPolicy.enabledFrom(true))
    }

    @Test
    fun throttle() {
        assertTrue(InstallAllowPolicy.shouldEnsure(true, false, 0L, 1_000L, 30_000L))
        assertFalse(InstallAllowPolicy.shouldEnsure(false, false, 0L, 1_000L, 30_000L))
        assertFalse(InstallAllowPolicy.shouldEnsure(true, true, 0L, 1_000L, 30_000L))
        assertFalse(InstallAllowPolicy.shouldEnsure(true, false, 10_000L, 35_000L, 30_000L))
        assertTrue(InstallAllowPolicy.shouldEnsure(true, false, 10_000L, 40_000L, 30_000L))
    }

    @Test
    fun screenOffBlocksEnsure() {
        assertFalse(InstallAllowPolicy.shouldEnsure(true, false, 0L, 1_000L, 30_000L, screenOn = false))
        assertTrue(InstallAllowPolicy.shouldEnsure(true, false, 0L, 1_000L, 30_000L, screenOn = true))
    }

    /** Монтирование подтверждено: открытие EvoDeck и загрузка скрипт не повторяют, хранитель и выбор APK — повторяют. */
    @Test
    fun confirmedMountIsNotReapplied() {
        for (r in listOf("home", "boot", "keeper", "pick_apk")) assertFalse(r, InstallAllowPolicy.redundant(r, confirmed = false))
        assertTrue(InstallAllowPolicy.redundant("home", confirmed = true))
        assertTrue(InstallAllowPolicy.redundant("boot", confirmed = true))
        assertFalse("проба увидела, что монтирования нет", InstallAllowPolicy.redundant("keeper", confirmed = true))
        assertFalse(InstallAllowPolicy.redundant("pick_apk", confirmed = true))
    }
}
