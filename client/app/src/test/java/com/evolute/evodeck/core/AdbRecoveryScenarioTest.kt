package com.evolute.evodeck.core

import com.evolute.evodeck.api.AdbEarly
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Право → перезагрузка → подъём ADB: модель ГУ с вендорским сбросом `adb_enabled`, решения — из рабочих политик. */
class AdbRecoveryScenarioTest {

    private var now = 0L

    /** ГУ: adbd слушает 5555, пока `adb_enabled=1`; каждая загрузка сбрасывает настройку в 0. */
    private inner class Hu(var granted: Boolean, var adbEnabled: Int) {
        var writes = 0
        val listening get() = adbEnabled == 1

        fun vendorReboot() {
            adbEnabled = 0
        }

        fun early(): AdbAutoEnablePolicy.Outcome {
            val out = AdbAutoEnablePolicy.run(
                Deadline.after(AdbAutoEnablePolicy.EARLY_BUDGET_MS, clock = { now }, sleeper = { now += it }),
                granted, { adbEnabled }, { listening }
            ) {
                check(granted) { "запись без права" }
                writes++
                adbEnabled = 1
            }
            if (out.up && AdbEarly.persistNeeded(unlocked = true, canWrite = granted)) catchUp()
            return out
        }

        fun catchUp() {
            if (AdbPersist.catchUpDue(granted, listening, lastTryAt = 0, now = now)) granted = true
        }
    }

    @Test
    fun cleanInstallWithClosedAdbCannotHelpItself() {
        val hu = Hu(granted = false, adbEnabled = 0)
        repeat(3) {
            hu.vendorReboot()
            val r = hu.early()
            assertFalse("перезагрузка не помогает", r.up)
            assertTrue(r.describe().contains("нет WRITE_SECURE_SETTINGS"))
        }
        assertEquals("без права ничего не пишем", 0, hu.writes)
        assertEquals("и не ждём", 0L, now)
        hu.catchUp()
        assertFalse(hu.granted)
    }

    @Test
    fun manualToggleOnceIsEnoughForAllNextReboots() {
        val hu = Hu(granted = false, adbEnabled = 0)
        hu.early()
        hu.adbEnabled = 1 // «Отладка по USB» вручную
        hu.catchUp()
        assertTrue(hu.granted)
        repeat(3) {
            hu.vendorReboot()
            assertTrue(hu.early().up)
        }
        assertEquals("одна запись на загрузку", 3, hu.writes)
    }

    @Test
    fun rebootBeforeGrantReturnsToClosedState() {
        val hu = Hu(granted = false, adbEnabled = 1)
        hu.vendorReboot()
        assertFalse(hu.early().up)
    }

    @Test
    fun apkUpdateWithLiveAdbTakesTheRight() {
        val hu = Hu(granted = false, adbEnabled = 1)
        assertTrue(hu.early().up)
        assertTrue("MY_PACKAGE_REPLACED: порт жив, права нет", hu.granted)
        assertEquals("живой adbd не трогаем", 0, hu.writes)
    }

    @Test
    fun catchUpDoesNotSpendTheTryOnClosedPort() {
        val t = AdbPersist.RETRY_MS
        assertFalse(AdbPersist.catchUpDue(granted = false, listening = false, lastTryAt = 0, now = 5))
        assertTrue(AdbPersist.catchUpDue(granted = false, listening = true, lastTryAt = 0, now = 5))
        assertFalse("отказ в «Разрешить отладку» не вызывает вопрос снова", AdbPersist.catchUpDue(false, true, 100, 100 + t - 1))
        assertTrue(AdbPersist.catchUpDue(false, true, 100, 100 + t))
        assertFalse("право есть", AdbPersist.catchUpDue(true, true, 0, 5))
    }

    @Test
    fun repeatedFailureIsLoggedOnce() {
        assertTrue(AdbPersist.news("test", "отказ"))
        assertFalse(AdbPersist.news("test", "отказ"))
        assertTrue("другая причина", AdbPersist.news("test", "отказ 2"))
    }
}
