package com.evolute.evodeck.core

import com.evolute.evodeck.core.SelinuxHoldPolicy.Action
import com.evolute.evodeck.core.SelinuxHoldPolicy.Hold
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelinuxHoldPolicyTest {

    private fun live(name: String, owed: Boolean = false) = Hold(name, 100, pidAlive = true, ageS = 2, owed = owed)
    private fun dead(name: String, owed: Boolean = false) = Hold(name, 100, pidAlive = false, ageS = 2, owed = owed)

    @Test
    fun liveness() {
        assertTrue(SelinuxHoldPolicy.isLive(live("a")))
        assertFalse(SelinuxHoldPolicy.isLive(dead("a")))
        // pid жив, но hold старше MAX_AGE_S — протух (pid переиспользован / владелец завис).
        assertFalse(SelinuxHoldPolicy.isLive(Hold("a", 1, true, SelinuxHoldPolicy.MAX_AGE_S + 1, false)))
        // Возраст не прочитан — решает только pid.
        assertTrue(SelinuxHoldPolicy.isLive(Hold("a", 1, true, -1, false)))
        // mkdir сделан, pid ещё пишется — живой только в пределах NO_PID_GRACE_S.
        assertTrue(SelinuxHoldPolicy.isLive(Hold("a", null, false, 3, false)))
        assertFalse(SelinuxHoldPolicy.isLive(Hold("a", null, false, SelinuxHoldPolicy.NO_PID_GRACE_S + 1, false)))
        assertFalse(SelinuxHoldPolicy.isLive(Hold("a", null, false, -1, false)))
    }

    /** Климат + установка одновременно: первый закончивший не возвращает Enforcing. */
    @Test
    fun twoOwnersLastOneRestores() {
        // Окно EvoDeck закрывается, пока жив hold EvoInstall.
        val first = SelinuxHoldPolicy.decide(
            selfOwed = true, deferred = false,
            holds = listOf(live("evo-inject-se-evoinstall-900.lock"))
        )
        assertEquals(Action.DEFER, first.action)
        assertEquals(listOf("evo-inject-se-evoinstall-900.lock"), first.live)
        // EvoInstall заканчивает последним: сам Enforcing не снимал, но долг (deferred) есть.
        val last = SelinuxHoldPolicy.decide(selfOwed = false, deferred = true, holds = emptyList())
        assertEquals(Action.RESTORE, last.action)
    }

    @Test
    fun noDebtNoTouch() {
        // Permissive выставлен не нами и долга нет — не трогаем.
        assertEquals(Action.NOTHING, SelinuxHoldPolicy.decide(false, false, emptyList()).action)
        assertEquals(Action.NOTHING, SelinuxHoldPolicy.decide(false, false, listOf(live("x.lock"))).action)
    }

    /** Владелец упал посреди окна (kill -9): его owed переходит к выжившему. */
    @Test
    fun staleOwedHoldIsTakenOver() {
        val v = SelinuxHoldPolicy.decide(
            selfOwed = false, deferred = false,
            holds = listOf(dead("evo-inject-se-hvacd-77.lock", owed = true), dead("evo-inject-dialer.lock"))
        )
        assertEquals(Action.RESTORE, v.action)
        assertEquals(listOf("evo-inject-se-hvacd-77.lock", "evo-inject-dialer.lock"), v.stale)
        val cmd = SelinuxHoldPolicy.restoreCmd(v)
        // Окно удаляется целиком, лок инжекта (мьютекс evo_lock) — только его owed.
        assertTrue(cmd, cmd.contains("rm -rf ${SelinuxHoldPolicy.DIR}/evo-inject-se-hvacd-77.lock"))
        assertTrue(cmd, cmd.contains("rm -f ${SelinuxHoldPolicy.DIR}/evo-inject-dialer.lock/owed"))
        assertFalse(cmd, cmd.contains("rm -rf ${SelinuxHoldPolicy.DIR}/evo-inject-dialer.lock"))
        assertTrue(cmd, cmd.indexOf("rm -f ${SelinuxHoldPolicy.DEFERRED}") > cmd.indexOf("setenforce 1"))
        assertTrue("последняя строка — режим: $cmd", cmd.endsWith("echo \"\$E\""))
    }

    @Test
    fun staleOwedWithLiveOtherDefersDebt() {
        val v = SelinuxHoldPolicy.decide(
            selfOwed = false, deferred = false,
            holds = listOf(dead("evo-inject-se-a-1.lock", owed = true), live("evo-inject-se-b-2.lock"))
        )
        assertEquals(Action.DEFER, v.action)
        val cmd = SelinuxHoldPolicy.deferCmd(v)
        assertTrue(cmd, cmd.contains(": > ${SelinuxHoldPolicy.DEFERRED}"))
        assertTrue(cmd, cmd.contains(SelinuxHoldPolicy.HOLD_MARK))
        assertFalse(cmd, cmd.contains("setenforce"))
    }

    @Test
    fun forceRestoresLeftoverPermissive() {
        assertEquals(Action.RESTORE, SelinuxHoldPolicy.decide(false, false, emptyList(), force = true).action)
        assertEquals(Action.DEFER, SelinuxHoldPolicy.decide(false, false, listOf(live("x.lock")), force = true).action)
    }

    /** Старый EvoInstall (pid-файл) смотрит только свой deferred — дублируем долг туда. */
    @Test
    fun legacyInstallerHold() {
        val v = SelinuxHoldPolicy.decide(true, false, listOf(live(SelinuxHoldPolicy.LEGACY_NAME)))
        assertEquals(Action.DEFER, v.action)
        assertTrue(v.legacyLive)
        assertTrue(SelinuxHoldPolicy.deferCmd(v).contains(SelinuxHoldPolicy.LEGACY_DEFERRED))
        // Протухший pid-файл не удаляем как каталог.
        val s = SelinuxHoldPolicy.decide(true, false, listOf(dead(SelinuxHoldPolicy.LEGACY_NAME)))
        assertEquals(Action.RESTORE, s.action)
        assertTrue(s.stale.isEmpty())
    }

    @Test
    fun parseScanOutput() {
        val out = """
            EVO_HOLD evo-inject-se-evoinstall-900.lock 900 1 4 1
            EVO_HOLD evo-inject-dialer.lock - 0 -1 0
            EVO_HOLD selinux-install.hold 812 0 30 0
            EVO_DEFERRED
            EVO_ENF=Permissive
        """.trimIndent()
        val s = SelinuxHoldPolicy.parseScan(out)
        assertEquals(3, s.holds.size)
        assertEquals(Hold("evo-inject-se-evoinstall-900.lock", 900, true, 4, true), s.holds[0])
        assertNull(s.holds[1].pid)
        assertEquals(-1L, s.holds[1].ageS)
        assertTrue(s.deferred)
        assertEquals(false, s.enforce)
        val e = SelinuxHoldPolicy.parseScan("EVO_ENF=Enforcing")
        assertTrue(e.holds.isEmpty())
        assertFalse(e.deferred)
        assertEquals(true, e.enforce)
    }

    /** Порядок шага 1: долг пишется ДО снятия своего hold (гонка двух последних владельцев). */
    @Test
    fun releaseWritesDebtBeforeDroppingOwnHold() {
        val own = SelinuxHoldPolicy.lockPath("evodeck", 42)
        val cmd = SelinuxHoldPolicy.releaseScanCmd(own, owed = true)
        val debt = cmd.indexOf(": > ${SelinuxHoldPolicy.DEFERRED}")
        val drop = cmd.indexOf("rm -rf $own")
        assertTrue(cmd, debt in 0 until drop)
        assertTrue(cmd, cmd.indexOf("EVO_HOLD") > drop)
        assertFalse(SelinuxHoldPolicy.releaseScanCmd(own, owed = false).contains(": > ${SelinuxHoldPolicy.DEFERRED}"))
    }

    @Test
    fun failedSetenforceKeepsDebt() {
        val cmd = SelinuxHoldPolicy.restoreCmd(SelinuxHoldPolicy.decide(true, false, emptyList()))
        assertTrue("долг пишется до setenforce: $cmd", cmd.startsWith(": > ${SelinuxHoldPolicy.DEFERRED}"))
        assertTrue("и стирается только при Enforcing: $cmd", cmd.contains("[ \"\$E\" = Enforcing ] && rm -f ${SelinuxHoldPolicy.DEFERRED}"))
    }

    /** SELinux уже Permissive чужим окном: hold берём без owed и при закрытии режим не трогаем. */
    @Test
    fun joinForeignPermissiveWithoutOwed() {
        assertFalse(SelinuxHoldPolicy.acquireCmd("evodeck", 42).contains("owed"))
        val owner = live("evo-inject-se-evoinstall-900.lock", owed = true)
        // Чужой владелец закрывается, пока жив наш hold без owed: долг остаётся нам.
        val foreign = SelinuxHoldPolicy.decide(true, false, listOf(live("evo-inject-se-evodeck-42.lock")))
        assertEquals(Action.DEFER, foreign.action)
        // Мы закрываемся: владелец ещё работает — ничего; ушёл и оставил долг — возвращаем мы.
        assertEquals(Action.NOTHING, SelinuxHoldPolicy.decide(false, false, listOf(owner)).action)
        assertEquals(Action.RESTORE, SelinuxHoldPolicy.decide(false, true, emptyList()).action)
    }

    /** Возраст — по /proc/uptime из meta; настенные часы только у pid-файла старого EvoInstall. */
    @Test
    fun wallClockJumpKeepsLiveHold() {
        val scan = SelinuxHoldPolicy.releaseScanCmd(null, owed = false)
        assertTrue(scan, scan.contains("/proc/uptime"))
        assertTrue(scan, scan.indexOf("m=\$u") < scan.indexOf("date +%s"))
        // Скачок часов на возраст не влияет: он приходит из uptime и мал.
        assertTrue(SelinuxHoldPolicy.isLive(Hold("a", 1, pidAlive = true, ageS = 5, owed = true)))
    }

    @Test
    fun acquireMarksOwedBeforeSetenforce() {
        val cmd = SelinuxHoldPolicy.acquireCmd("evodeck", 42)
        val l = SelinuxHoldPolicy.lockPath("evodeck", 42)
        assertEquals("/dev/evodeck-hold/evo-inject-se-evodeck-42.lock", l)
        assertTrue("реестр пишет только root: $cmd", cmd.contains("chmod 755 ${SelinuxHoldPolicy.DIR}"))
        assertTrue(cmd, cmd.contains("mkdir $l"))
        assertTrue(cmd, cmd.contains("echo 42 > $l/pid"))
        assertTrue("meta раньше pid: $cmd", cmd.indexOf("> $l/meta") in 0 until cmd.indexOf("> $l/pid"))
        assertEquals(": > $l/owed", SelinuxHoldPolicy.oweCmd("evodeck", 42))
        assertFalse(cmd, cmd.contains("setenforce"))
    }

    /** Имя из вывода сканера с метасимволами shell в команды не попадает. */
    @Test
    fun unsafeNamesAreNotCleaned() {
        val v = SelinuxHoldPolicy.decide(true, false, listOf(dead("evo-inject-x;rm -rf /.lock")))
        assertTrue(v.stale.isEmpty())
    }
}
