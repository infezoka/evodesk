package com.evolute.evodeck.core

import com.evolute.evodeck.core.AdbAutoEnablePolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Ранний подъём ADB: решения и ограниченные повторы — на подменённых часах, без пауз. */
class AdbAutoEnablePolicyTest {

    private var now = 0L
    private fun deadline(ms: Long) = Deadline.after(ms, clock = { now }, sleeper = { now += it })

    @Test
    fun liveAdbdIsNeverToggled() {
        assertEquals(Action.NONE, AdbAutoEnablePolicy.decide(1, listening = true))
        assertEquals("значение неизвестно, но порт жив — не трогаем", Action.NONE, AdbAutoEnablePolicy.decide(null, true))
        assertEquals("жив, но 0 — дописать 1 без 1→0", Action.WRITE_ONE, AdbAutoEnablePolicy.decide(0, true))
    }

    @Test
    fun deadAdbdGetsWriteOrToggle() {
        assertEquals(Action.WRITE_ONE, AdbAutoEnablePolicy.decide(0, listening = false))
        assertEquals("1→1 не будит AdbService", Action.TOGGLE, AdbAutoEnablePolicy.decide(1, false))
        assertEquals(Action.TOGGLE, AdbAutoEnablePolicy.decide(null, false))
    }

    @Test
    fun alreadyUpDoesNothing() {
        val writes = ArrayList<Action>()
        val r = AdbAutoEnablePolicy.run(deadline(20_000), true, { 1 }, { true }) { writes += it }
        assertTrue(r.up)
        assertTrue(writes.isEmpty())
        assertEquals(0L, now)
    }

    @Test
    fun vendorResetIsHealedWithOneWrite() {
        var setting = 0
        var started = false
        val r = AdbAutoEnablePolicy.run(deadline(20_000), true, { setting }, { started && now >= 1_000 }) {
            setting = 1; started = true
        }
        assertTrue(r.up)
        assertEquals(listOf(Action.WRITE_ONE), r.writes)
        assertTrue("ждали опросом, не весь WAIT_MS", now < AdbAutoEnablePolicy.WAIT_MS)
    }

    @Test
    fun retriesAreBounded() {
        val writes = ArrayList<Action>()
        val r = AdbAutoEnablePolicy.run(deadline(60_000), true, { 1 }, { false }) { writes += it }
        assertFalse(r.up)
        assertEquals(AdbAutoEnablePolicy.MAX_TRIES, writes.size)
        assertTrue(writes.all { it == Action.TOGGLE })
        assertTrue(r.describe().contains("НЕ поднялся"))
    }

    @Test
    fun retriesStopAtDeadline() {
        val writes = ArrayList<Action>()
        val r = AdbAutoEnablePolicy.run(deadline(5_000), true, { 0 }, { false }) { writes += it }
        assertFalse(r.up)
        assertTrue("за 5 с — не больше двух записей", writes.size in 1..2)
        assertTrue(now <= 5_000)
    }

    @Test
    fun noPermissionNoWrites() {
        val writes = ArrayList<Action>()
        val r = AdbAutoEnablePolicy.run(deadline(20_000), false, { 0 }, { false }) { writes += it }
        assertFalse(r.up)
        assertTrue(writes.isEmpty())
        assertTrue(r.describe().contains("WRITE_SECURE_SETTINGS"))
    }

    @Test
    fun followUpOnlyWhenPortClosed() {
        assertFalse(AdbAutoEnablePolicy.followUpNeeded(listening = true, canWrite = true))
        assertFalse(AdbAutoEnablePolicy.followUpNeeded(listening = false, canWrite = false))
        assertTrue(AdbAutoEnablePolicy.followUpNeeded(listening = false, canWrite = true))
    }

    @Test
    fun earlyBudgetFitsBroadcastLimit() {
        // Упорядоченный BOOT_COMPLETED держим недолго: остальные приёмники ждут.
        assertTrue(AdbAutoEnablePolicy.EARLY_BUDGET_MS <= 20_000L)
        assertTrue(AdbAutoEnablePolicy.ROOT_BUDGET_MS < AdbAutoEnablePolicy.EARLY_BUDGET_MS)
    }

    private fun src(path: String): String =
        listOf(File(path), File("app", path)).first { it.exists() }.readText()

    @Test
    fun manifestRegistersEarlyReceiver() {
        val m = src("src/main/AndroidManifest.xml")
        val i = m.indexOf("android:name=\".api.AdbEarlyReceiver\"")
        assertTrue("нет AdbEarlyReceiver", i > 0)
        val block = m.substring(i, m.indexOf("</receiver>", i))
        assertTrue(block.contains("android:directBootAware=\"true\""))
        assertTrue(block.contains("android:priority=\"1000\""))
        assertTrue(block.contains("android.intent.action.LOCKED_BOOT_COMPLETED"))
        assertTrue(block.contains("android.intent.action.BOOT_COMPLETED"))
        assertTrue(block.contains("android.intent.action.MY_PACKAGE_REPLACED"))
    }

    @Test
    fun ensureAdbUsesPolicyNotBlindToggle() {
        val f = src("src/main/java/com/evolute/evodeck/core/AdbShell.kt")
        val body = f.substring(f.indexOf("fun ensureAdb("), f.indexOf("private fun promoteRoot("))
        assertTrue(body.contains("AdbAutoEnable.bringUp("))
        assertFalse("слепое 1→0→1 рвёт живой adbd", body.contains("AdbAutoEnable.enable("))
    }
}
