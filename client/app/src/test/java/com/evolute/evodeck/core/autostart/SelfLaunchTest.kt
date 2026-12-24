package com.evolute.evodeck.core.autostart

import com.evolute.evodeck.core.BinderCmd
import com.evolute.evodeck.core.Links
import com.evolute.evodeck.feature.FeatureCatalog
import com.evolute.evodeck.feature.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfLaunchTest {

    @Test
    fun enabledByDefault() {
        assertTrue(SelfLaunch.enabledFrom(null))
        assertTrue(SelfLaunch.enabledFrom(true))
        assertFalse(SelfLaunch.enabledFrom(false))
    }

    @Test
    fun decision() {
        assertEquals(SelfLaunch.Method.NONE, SelfLaunch.decide(false, true, true).method)
        assertEquals(SelfLaunch.Method.ADB, SelfLaunch.decide(true, true, false).method)
        assertEquals(SelfLaunch.Method.ADB, SelfLaunch.decide(true, true, true).method)
        assertEquals(SelfLaunch.Method.OVERLAY, SelfLaunch.decide(true, false, true).method)
        val none = SelfLaunch.decide(true, false, false)
        assertEquals(SelfLaunch.Method.NONE, none.method)
        assertTrue(none.reason.isNotBlank())
    }

    @Test
    fun amStartCommandAndResult() {
        assertEquals(
            BinderCmd.line("am start -n p/p.Home -f ${0x10020000}", 15),
            SelfLaunch.amStartCmd("p/p.Home")
        )
        assertTrue(SelfLaunch.amStartOk(0, "Starting: Intent { cmp=p/p.Home }"))
        assertTrue(
            SelfLaunch.amStartOk(
                0,
                "Starting: Intent { }\nWarning: Activity not started, its current task has been brought to the front"
            )
        )
        assertFalse(SelfLaunch.amStartOk(0, "Error: Activity class {p/p.X} does not exist."))
        assertFalse(SelfLaunch.amStartOk(255, ""))
    }

    @Test
    fun delayedStartIsRunByTheMachine() {
        val cmd = SelfLaunch.delayedStartCmd("p/p.Home", 10L)
        assertEquals(
            "nohup sh -c 'sleep 10; ${SelfLaunch.amStartCmd("p/p.Home")}' " +
                "</dev/null >/dev/null 2>&1 &",
            cmd
        )
        // Скрипт внутри одинарных кавычек: кавычка сломала бы команду.
        assertEquals(2, cmd.count { it == '\'' })
        assertEquals(10L, SelfLaunch.BOOT_DELAY_SEC)
        assertEquals(SelfLaunch.BOOT_DELAY_MS, SelfLaunch.BOOT_DELAY_SEC * 1000)
        assertTrue(SelfLaunch.delayedStartCmd("p/p.Home", -5L).contains("sleep 0;"))
    }

    @Test
    fun toggleInCatalogUsesSamePrefKey() {
        val f = FeatureCatalog.byId(SelfLaunch.FEATURE_ID)!!
        assertEquals(Kind.TOGGLE, f.kind)
        assertTrue("скрипта нет — Applier обрабатывает сам", f.script.isBlank())
        assertEquals("f_${f.id}", SelfLaunch.PREF_KEY)
        assertEquals("features", SelfLaunch.PREF_FILE)
    }

    @Test
    fun earlyBootStartsNotLaunchedYet() {
        assertFalse(SelfLaunch.earlyBootLaunched())
    }

    @Test
    fun oneOwnerOpensHomeAndNeverOverAutostartApps() {
        val d = SelfLaunch::decideLate
        assertEquals(SelfLaunch.Late.SCHEDULE, d(true, false, false))
        assertEquals("ранний путь взялся", SelfLaunch.Late.SKIP, d(true, true, false))
        assertEquals("экран лёг бы поверх приложений", SelfLaunch.Late.SKIP, d(true, false, true))
        assertEquals(SelfLaunch.Late.SKIP, d(true, true, true))
        for (early in listOf(true, false)) for (foreign in listOf(true, false)) {
            assertEquals(SelfLaunch.Late.SKIP, d(false, early, foreign))
        }
    }

    @Test
    fun homeOpensAfterAutostartOnlyIfNothingStarted() {
        assertFalse("приложения остаются сверху", SelfLaunch.openHomeAfterAutostart(true, started = 1, homeSeen = false))
        assertTrue(SelfLaunch.openHomeAfterAutostart(true, started = 0, homeSeen = false))
        assertFalse(SelfLaunch.openHomeAfterAutostart(true, started = 0, homeSeen = true))
        assertFalse(SelfLaunch.openHomeAfterAutostart(false, started = 0, homeSeen = false))
    }

    @Test
    fun recheckKeepsAutostartAppsOnTop() {
        for (n in 0..SelfLaunch.MAX_RERAISE) assertEquals(
            SelfLaunch.Recheck.DONE,
            SelfLaunch.recheck(true, resumed = false, touched = false, reraised = n, seen = false, foreign = true)
        )
        assertEquals(SelfLaunch.Recheck.DONE, SelfLaunch.recheck(false, resumed = false, touched = false, reraised = 0))
    }

    @Test
    fun homeIsNotOpenedBeforeBootCompleted() {
        assertFalse(com.evolute.evodeck.api.AdbEarly.selfLaunchAllowed("locked-boot"))
        assertFalse(com.evolute.evodeck.api.AdbEarly.selfLaunchAllowed("replaced"))
        assertTrue(com.evolute.evodeck.api.AdbEarly.selfLaunchAllowed("boot"))
        assertTrue(SelfLaunch.EARLY_DELAY_MS >= 3_000L)
        assertTrue("EvoDeck открывается до приложений", Autostart.START_DELAY_MS > SelfLaunch.EARLY_DELAY_MS)
    }

    @Test
    fun recheckReraisesThenHandsOver() {
        assertEquals(SelfLaunch.Recheck.DONE, SelfLaunch.recheck(true, resumed = true, touched = false, reraised = 0))
        // Пользователь уже работает с экраном и сам открыл другое — не перебиваем.
        assertEquals(SelfLaunch.Recheck.DONE, SelfLaunch.recheck(true, resumed = false, touched = true, reraised = 0))
        assertEquals(SelfLaunch.Recheck.RERAISE, SelfLaunch.recheck(true, resumed = false, touched = false, reraised = 0))
        assertEquals(
            SelfLaunch.Recheck.HAND_OVER,
            SelfLaunch.recheck(true, resumed = false, touched = false, reraised = SelfLaunch.MAX_RERAISE)
        )
    }

    /** Экран уже был показан и пользователь ушёл в другое — повторно не вытаскиваем. */
    @Test
    fun recheckDoesNotReraiseAfterHomeWasShown() {
        assertEquals(
            SelfLaunch.Recheck.DONE,
            SelfLaunch.recheck(true, resumed = false, touched = false, reraised = 0, seen = true)
        )
        assertEquals(
            SelfLaunch.Recheck.DONE,
            SelfLaunch.recheck(true, resumed = false, touched = false, reraised = SelfLaunch.MAX_RERAISE, seen = true)
        )
    }

    /** HAND_OVER поднимает экран сам (BootReceiver мог уже принять SKIP), но не поверх выбора пользователя. */
    @Test
    fun handOverLaunchesOnlyWhenHomeNeverShown() {
        assertTrue(SelfLaunch.handOverNeeded(true, resumed = false, touched = false, seen = false))
        assertFalse(SelfLaunch.handOverNeeded(false, resumed = false, touched = false, seen = false))
        assertFalse(SelfLaunch.handOverNeeded(true, resumed = true, touched = false, seen = false))
        assertFalse(SelfLaunch.handOverNeeded(true, resumed = false, touched = true, seen = false))
        assertFalse(SelfLaunch.handOverNeeded(true, resumed = false, touched = false, seen = true))
    }

    @Test
    fun resumedMarksHomeSeen() {
        SelfLaunch.homeResumed = true
        assertTrue(SelfLaunch.homeSeen)
        SelfLaunch.homeResumed = false
        assertTrue("seen не сбрасывается при уходе с экрана", SelfLaunch.homeSeen)
    }

    @Test
    fun thanksUrl() {
        assertTrue(Links.THANKS_URL.startsWith("https://"))
        assertEquals("pay.cloudtips.ru/p/de260b0a", Links.display(Links.THANKS_URL))
    }
}
