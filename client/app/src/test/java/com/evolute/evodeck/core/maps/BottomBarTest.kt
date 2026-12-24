package com.evolute.evodeck.core.maps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Панели SeresSystemUI (`BottomCarSystemBar`/`TopCarSystemBar`) и полноэкранный
 * оконный режим: разбор `dumpsys window` / `dumpsys activity activities`,
 * честный вердикт и признак необходимости восстановления после перезапуска.
 */
class BottomBarTest {

    private val navi = MapsRuntime.NAVI

    /** Так выглядит блок окна в `dumpsys window windows` (сокращённо). */
    private fun windowDump(vararg windows: Pair<String, String>): String = windows.joinToString("\n") { (name, vis) ->
        """
        Window #2 Window{2d4a1f8 u0 $name}:
          mDisplayId=0 rootTaskId=1 mSession=Session{7c1 u0 com.android.systemui}
          mAttrs={(0,0)(fillx100) gr=BOTTOM ty=NAVIGATION_BAR_PANEL}
          mViewVisibility=$vis mHaveFrame=true mObscured=false
        """.trimIndent()
    }

    @Test
    fun `visible panels parse as visible`() {
        val raw = windowDump(
            "BottomCarSystemBar" to "0x0",
            "TopCarSystemBar" to "0x0"
        )
        val panels = BottomBar.parse(raw)
        assertEquals(BottomBar.Visibility.VISIBLE, panels.bottom)
        assertEquals(BottomBar.Visibility.VISIBLE, panels.top)
        assertEquals(false, panels.hidden)
        assertTrue(panels.anyVisible)
    }

    @Test
    fun `gone and invisible panels are hidden`() {
        val gone = BottomBar.parse(windowDump("BottomCarSystemBar" to "0x8", "TopCarSystemBar" to "0x4"))
        assertEquals(BottomBar.Visibility.HIDDEN, gone.bottom)
        assertEquals(BottomBar.Visibility.HIDDEN, gone.top)
        assertEquals(true, gone.hidden)
        assertEquals(listOf(BottomBar.BOTTOM, BottomBar.TOP), gone.names(BottomBar.Visibility.HIDDEN))
    }

    @Test
    fun `missing panel is unknown and never counts as hidden`() {
        val raw = windowDump("BottomCarSystemBar" to "0x0")
        val panels = BottomBar.parse(raw)
        assertEquals(BottomBar.Visibility.VISIBLE, panels.bottom)
        assertEquals(BottomBar.Visibility.UNKNOWN, panels.top)
        assertEquals(false, panels.hidden)

        val empty = BottomBar.parse("dumpsys: permission denied")
        assertEquals(BottomBar.Visibility.UNKNOWN, empty.bottom)
        assertEquals(BottomBar.Visibility.UNKNOWN, empty.top)
        assertNull(empty.hidden)
    }

    @Test
    fun `one hidden panel means the other one is the blocker`() {
        val panels = BottomBar.parse(windowDump("BottomCarSystemBar" to "0x8", "TopCarSystemBar" to "0x0"))
        assertEquals(false, panels.hidden)
        assertEquals(listOf(BottomBar.TOP), panels.names(BottomBar.Visibility.VISIBLE))
    }

    @Test
    fun `verdict fails when panels are still on screen after enabling`() {
        val visible = BottomBar.Panels(BottomBar.Visibility.VISIBLE, BottomBar.Visibility.VISIBLE)
        val v = BottomBar.verdict(enabled = true, panels = visible)
        assertTrue(v.failed)
        assertEquals(false, v.hidden)
        assertTrue(v.text.contains(BottomBar.BOTTOM))
    }

    @Test
    fun `verdict reports success only for confirmed hidden panels`() {
        val hidden = BottomBar.Panels(BottomBar.Visibility.HIDDEN, BottomBar.Visibility.HIDDEN)
        val on = BottomBar.verdict(enabled = true, panels = hidden)
        assertFalse(on.failed)
        assertEquals(true, on.hidden)

        // Выключение при скрытых панелях — ошибка: обещали вернуть, не вернули.
        val off = BottomBar.verdict(enabled = false, panels = hidden)
        assertTrue(off.failed)
    }

    @Test
    fun `unknown panel state is not a success claim`() {
        val unknown = BottomBar.Panels(BottomBar.Visibility.UNKNOWN, BottomBar.Visibility.UNKNOWN)
        val v = BottomBar.verdict(enabled = true, panels = unknown)
        assertFalse(v.failed)
        assertNull(v.hidden)
        assertTrue(v.text.contains("не подтверждено"))
    }

    @Test
    fun `disabling with visible panels is fine`() {
        val visible = BottomBar.Panels(BottomBar.Visibility.VISIBLE, BottomBar.Visibility.UNKNOWN)
        val v = BottomBar.verdict(enabled = false, panels = visible)
        assertFalse(v.failed)
        assertEquals(false, v.hidden)
    }

    @Test
    fun `probe command asks only for our windows with context`() {
        val cmd = BottomBar.probeCommand()
        assertTrue(cmd.contains("dumpsys window windows"))
        assertTrue(cmd.contains(BottomBar.BOTTOM))
        assertTrue(cmd.contains(BottomBar.TOP))
        assertTrue(cmd.contains("-aA14"))
    }

    @Test
    fun `task mode is read from dumpsys activity line`() {
        val raw = "  * Task{8f2a3c1 #123 type=standard A=10123:$navi U=0 visible=true " +
            "mode=fullscreen fitScreen=true}"
        assertEquals("fullscreen", BottomBar.modeOf(raw, navi))
        assertTrue(BottomBar.isFullscreen(BottomBar.modeOf(raw, navi)))
    }

    @Test
    fun `split screen mode is not fullscreen`() {
        val raw = """
            Task{8f2a3c1 #10 type=standard A=10123:$navi U=0 visible=true mode=split-screen-primary}
            Task{9aa10 #11 type=standard A=10123:com.example.other U=0 visible=true mode=fullscreen}
        """.trimIndent()
        assertEquals("split-screen-primary", BottomBar.modeOf(raw, navi))
        assertFalse(BottomBar.isFullscreen(BottomBar.modeOf(raw, navi)))
        assertEquals("fullscreen", BottomBar.modeOf(raw, "com.example.other"))
    }

    @Test
    fun `mode is found in a task block when header and package are on different lines`() {
        val raw = """
            RootTask id=1 bounds=[0,0][1920,720] displayId=0 userId=0 mode=fullscreen
              mResumedActivity: ActivityRecord{3c1 u0 $navi/.MainActivity t1}
        """.trimIndent()
        assertEquals("fullscreen", BottomBar.modeOf(raw, navi))
    }

    @Test
    fun `unknown task gives no mode`() {
        assertNull(BottomBar.modeOf("Task{#1 mode=fullscreen}", navi))
        assertNull(BottomBar.modeOf("", navi))
        assertNull(BottomBar.modeOf("Task{ #1 mode=fullscreen}", " "))
        assertFalse(BottomBar.isFullscreen(null))
        assertFalse(BottomBar.isFullscreen("pinned"))
        assertTrue(BottomBar.isFullscreen("1"))
    }

    @Test
    fun `launch commands`() {
        val full = BottomBar.startCommand("$navi/.MainActivity")
        assertTrue(full.contains("--windowingMode 1"))
        assertTrue(full.contains("--display 0"))
        assertTrue(full.contains("-n '$navi/.MainActivity'"))
        val plain = BottomBar.plainStartCommand("$navi/.MainActivity")
        assertFalse(plain.contains("--windowingMode"))
        assertTrue(plain.contains("-n '$navi/.MainActivity'"))
        // Кавычки в компоненте не ломают shell-команду.
        assertEquals("'a'\\''b'", BottomBar.quote("a'b"))
    }

    @Test
    fun `recovery is needed only when the toggle is off and our package stayed in policy`() {
        val original = "immersive.status=apps"
        val withUs = MapsFullscreen.enable(original, navi)

        assertFalse(BottomBar.needsRecovery(intended = true, activePkg = navi, policy = withUs, pkg = navi))
        assertTrue(BottomBar.needsRecovery(intended = false, activePkg = navi, policy = withUs, pkg = navi))
        assertTrue(BottomBar.needsRecovery(intended = false, activePkg = null, policy = withUs, pkg = navi))
        assertFalse(BottomBar.needsRecovery(intended = false, activePkg = null, policy = original, pkg = navi))
        assertFalse(BottomBar.needsRecovery(intended = false, activePkg = null, policy = "", pkg = navi))
    }

    @Test
    fun `foreign wildcard in policy does not trigger recovery`() {
        val foreign = "immersive.status=apps:immersive.full=*"
        assertFalse(
            BottomBar.needsRecovery(intended = false, activePkg = null, policy = foreign, pkg = navi)
        )
        // Пакет EvoDeck в списке (рядом с чужими) по-прежнему требует снятия.
        assertTrue(
            BottomBar.needsRecovery(
                intended = false, activePkg = null,
                policy = "immersive.full=*,com.example.other,$navi", pkg = navi
            )
        )
    }

    @Test
    fun `two enables write the same value and a restart restores the original`() {
        // Имитация prefs (policy_original) + settings global policy_control.
        val original = "immersive.status=apps:immersive.full=com.example.other"
        var stored: String? = null
        var policy = original

        fun enable() {
            if (stored == null) stored = original
            policy = MapsFullscreen.enable(policy, navi)
        }
        fun disable() {
            policy = MapsFullscreen.disable(policy, navi, stored)
            stored = null
        }

        enable()
        val afterFirst = policy
        enable()
        // Второе включение ничего не меняет — одна запись, одно состояние.
        assertEquals(afterFirst, policy)
        assertEquals("$original,$navi", policy)
        assertEquals(1, MapsFullscreen.fullPackages(policy).count { it == navi })

        disable()
        assertEquals(original, policy)
        assertNull(stored)
    }

    @Test
    fun `failed attempt is rolled back to the previous policy value`() {
        // Откат — это запись исходного значения; проверяем, что после него пакет
        // EvoDeck не остаётся в policy_control и чужие пары целы.
        val original = "immersive.status=apps:immersive.full=com.example.other"
        val applied = MapsFullscreen.enable(original, navi)
        assertTrue(MapsFullscreen.hasFullscreen(applied, navi))

        val rolledBack = MapsFullscreen.disable(applied, navi, original)
        assertFalse(MapsFullscreen.hasFullscreen(rolledBack, navi))
        assertEquals(original, rolledBack)
    }

    @Test
    fun `restart with leftover policy restores original and clears our package`() {
        // Сценарий: процесс умер, тумблер выключен, policy_control остался.
        val original = "immersive.status=apps"
        val leftover = MapsFullscreen.enable(original, navi)
        assertTrue(BottomBar.needsRecovery(intended = false, activePkg = navi, policy = leftover, pkg = navi))
        val restored = MapsFullscreen.disable(leftover, navi, original)
        assertEquals(original, restored)
        assertFalse(MapsFullscreen.hasFullscreen(restored, navi))
        assertFalse(BottomBar.needsRecovery(intended = false, activePkg = null, policy = restored, pkg = navi))
    }
}
