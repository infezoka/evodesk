package com.evolute.sleepfix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Сценарии обслуживания на фейковой машине: что запускается, что блокируется, что в журнале. */
class MaintenanceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val machine = FakeShell()
    private val log by lazy { SleepLog(File(tmp.root, "sleepfix.log")) }
    private val journal: String get() = log.tail(500).joinToString("\n")

    private val day = 24 * 3600L

    @Test
    fun `boot cancels job 808 and defers an overdue trim`() {
        machine.uptimeSec = 30L
        machine.sysStampSec = machine.nowSec - 4 * day

        val res = Maintenance.apply(machine, force = false, log = log, reason = "boot")

        assertFalse("задание должно быть отменено", machine.jobPresent)
        assertEquals(Maintenance.TrimOutcome.STARTED, res.outcome)
        assertEquals(585L, res.delaySec)
        assertEquals(585L, machine.launchedDelaySec())
        assertEquals(machine.bootId, machine.lock?.get("boot"))
        assertEquals("1515", machine.lock?.get("until"))
        assertEquals("615", machine.lock?.get("start"))
        // Отмена — первой командой, до всего остального.
        assertEquals(FstrimFix.cancelCommand(), machine.commands.first())
        assertTrue(journal, journal.contains("fix[boot]: задание 808 → CANCELLED"))
        assertTrue(journal, journal.contains("trim[boot]: запланирована"))
    }

    @Test
    fun `recent trim is left alone`() {
        machine.sysStampSec = machine.nowSec - 3600L

        val res = Maintenance.apply(machine, force = false, log = log, reason = "boot")

        assertEquals(Maintenance.TrimOutcome.NOT_NEEDED, res.outcome)
        assertNull("обрезку запускали, а не должны были", machine.trimLaunched)
        assertFalse(machine.jobPresent)
    }

    @Test
    fun `own stamp also counts as a recent trim`() {
        machine.ownStampSec = machine.nowSec - 2 * day
        machine.sysStampSec = machine.nowSec - 10 * day

        val res = Maintenance.apply(machine, force = false, log = log, reason = "boot")

        assertEquals(Maintenance.TrimOutcome.NOT_NEEDED, res.outcome)
        assertNull(machine.trimLaunched)
    }

    @Test
    fun `trim starts at once once uptime passed ten minutes`() {
        machine.uptimeSec = 1200L
        machine.sysStampSec = machine.nowSec - 4 * day

        val res = Maintenance.apply(machine, force = false, log = log, reason = "boot")

        assertEquals(Maintenance.TrimOutcome.STARTED, res.outcome)
        assertEquals(0L, res.delaySec)
        assertEquals(0L, machine.launchedDelaySec())
        assertEquals("2100", machine.lock?.get("until"))
        assertEquals("1200", machine.lock?.get("start"))
    }

    @Test
    fun `forced trim ignores age but keeps the uptime rule`() {
        machine.sysStampSec = machine.nowSec - 600L

        assertEquals(Maintenance.TrimOutcome.STARTED, Maintenance.apply(machine, force = true, log = log, reason = "now").outcome)

        machine.lock = null
        machine.uptimeSec = 3600L
        val atOnce = Maintenance.apply(machine, force = true, log = log, reason = "now")
        assertEquals(Maintenance.TrimOutcome.STARTED, atOnce.outcome)
        assertEquals(0L, atOnce.delaySec)
    }

    @Test
    fun `pending trim is not started twice`() {
        machine.sysStampSec = machine.nowSec - 4 * day
        val first = Maintenance.apply(machine, force = false, log = log, reason = "boot")
        val second = Maintenance.startTrim(machine, Maintenance.probe(machine)!!, log, reason = "now")

        assertEquals(Maintenance.TrimOutcome.STARTED, first.outcome)
        assertEquals(Maintenance.TrimOutcome.PENDING, second.outcome)
        assertEquals(1, machine.launches())
    }

    @Test
    fun `live owner keeps the lock even after uptime passed its deadline`() {
        // ГУ спало: /proc/uptime ушёл за until, а sleep скрипта стоял — скрипт ещё ждёт.
        machine.lock = mutableMapOf("boot" to machine.bootId, "until" to "10", "start" to "5", "pid" to "77")
        machine.alivePids += 77L
        machine.sysStampSec = machine.nowSec - 4 * day

        val res = Maintenance.apply(machine, force = false, log = log, reason = "boot")

        assertEquals(Maintenance.TrimOutcome.PENDING, res.outcome)
        assertEquals("77", machine.lock?.get("pid"))
        assertEquals(0, machine.launches())
    }

    @Test
    fun `dead owner's lock is replaced`() {
        machine.lock = mutableMapOf("boot" to machine.bootId, "until" to "99999", "start" to "5", "pid" to "77")
        machine.sysStampSec = machine.nowSec - 4 * day

        val res = Maintenance.apply(machine, force = false, log = log, reason = "boot")

        assertEquals(Maintenance.TrimOutcome.STARTED, res.outcome)
        assertTrue(machine.lock?.get("pid") != "77")
        assertTrue(journal, journal.contains("снимаем брошенную блокировку"))
    }

    @Test
    fun `stale lock taken over by a new owner is not removed`() {
        machine.lock = mutableMapOf("boot" to machine.bootId, "until" to "99999", "start" to "5", "pid" to "77")
        machine.onLockAttempt = {
            machine.lock = mutableMapOf("boot" to machine.bootId, "until" to "99999", "start" to "5", "pid" to "88")
            machine.alivePids += 88L
        }
        machine.sysStampSec = machine.nowSec - 4 * day

        val res = Maintenance.apply(machine, force = false, log = log, reason = "boot")

        assertEquals(Maintenance.TrimOutcome.PENDING, res.outcome)
        assertEquals("88", machine.lock?.get("pid"))
        assertEquals(0, machine.launches())
    }

    @Test
    fun `script that died at once is reported and its lock released`() {
        machine.scriptDiesAtOnce = true
        machine.sysStampSec = machine.nowSec - 4 * day

        val res = Maintenance.apply(machine, force = false, log = log, reason = "boot")

        assertEquals(Maintenance.TrimOutcome.FAILED, res.outcome)
        assertNull("блокировка должна быть снята", machine.lock)
        assertTrue(journal, journal.contains("скрипт обрезки завершился сразу"))
    }

    @Test
    fun `immediate trim that already finished is not a failure`() {
        machine.uptimeSec = 3600L
        machine.scriptDiesAtOnce = true
        machine.sysStampSec = machine.nowSec - 4 * day
        // Скрипт успел дописать итог, пока шла проверка.
        machine.onRun = { if (it == FstrimFix.verifyCommand()) machine.log += "rc=0 1700000040\n" }

        val res = Maintenance.apply(machine, force = false, log = log, reason = "now")

        assertEquals(Maintenance.TrimOutcome.STARTED, res.outcome)
    }

    @Test
    fun `expired deadline skips everything but still releases the broadcast`() {
        var now = 0L
        val deadline = Deadline.after(100L, clock = { now })
        now = 200L
        var released = 0

        val res = Maintenance.apply(machine, force = false, log = log, reason = "boot", deadline = deadline) { released++ }

        assertEquals(Maintenance.TrimOutcome.FAILED, res.outcome)
        assertEquals(1, released)
        assertTrue(machine.commands.isEmpty())
        assertTrue(journal, journal.contains("не успели"))
    }

    @Test
    fun `deadline running out after the cancel stops before the trim`() {
        var now = 0L
        val deadline = Deadline.after(100L, clock = { now })
        machine.onRun = { now += 60L }
        machine.sysStampSec = machine.nowSec - 4 * day
        var released = 0

        val res = Maintenance.apply(machine, force = false, log = log, reason = "boot", deadline = deadline) { released++ }

        assertEquals(Maintenance.TrimOutcome.FAILED, res.outcome)
        assertFalse("задание отменено до истечения срока", machine.jobPresent)
        assertEquals(1, released)
        assertEquals(0, machine.launches())
        assertTrue(journal, journal.contains("не успели за отведённое время"))
    }

    @Test
    fun `lock left from the previous boot is replaced`() {
        machine.lock = mutableMapOf("boot" to "00000000-0000-0000-0000-000000000000", "until" to "5000", "start" to "600")
        machine.sysStampSec = machine.nowSec - 4 * day

        val res = Maintenance.apply(machine, force = false, log = log, reason = "boot")

        assertEquals(Maintenance.TrimOutcome.STARTED, res.outcome)
        assertEquals(machine.bootId, machine.lock?.get("boot"))
    }

    @Test
    fun `expired lock is replaced`() {
        machine.lock = mutableMapOf("boot" to machine.bootId, "until" to "10", "start" to "5")
        machine.sysStampSec = machine.nowSec - 4 * day

        assertEquals(Maintenance.TrimOutcome.STARTED, Maintenance.apply(machine, force = false, log = log, reason = "boot").outcome)
        assertEquals("1515", machine.lock?.get("until"))
    }

    @Test
    fun `lock taken by a concurrent run means pending`() {
        machine.onLockAttempt = {
            machine.lock = mutableMapOf("boot" to machine.bootId, "until" to "9999", "start" to "600")
        }
        machine.sysStampSec = machine.nowSec - 4 * day

        val res = Maintenance.apply(machine, force = false, log = log, reason = "boot")

        assertEquals(Maintenance.TrimOutcome.PENDING, res.outcome)
        assertNull(machine.trimLaunched)
    }

    @Test
    fun `failed launch releases the lock`() {
        machine.trimLaunchFails = true
        machine.sysStampSec = machine.nowSec - 4 * day

        val res = Maintenance.apply(machine, force = false, log = log, reason = "boot")

        assertEquals(Maintenance.TrimOutcome.FAILED, res.outcome)
        assertNull("блокировка должна быть снята", machine.lock)
        assertTrue(journal, journal.contains("ОШИБКА trim[boot]"))
    }

    @Test
    fun `unknown uptime never launches a trim`() {
        machine.uptimeSec = null
        machine.sysStampSec = machine.nowSec - 4 * day

        val res = Maintenance.apply(machine, force = true, log = log, reason = "now")

        assertEquals(Maintenance.TrimOutcome.FAILED, res.outcome)
        assertEquals("uptime недоступен", res.detail)
        assertNull(machine.trimLaunched)
        assertNull(machine.lock)
    }

    @Test
    fun `missing boot id never launches a trim`() {
        machine.bootId = ""
        machine.sysStampSec = machine.nowSec - 4 * day

        assertEquals(Maintenance.TrimOutcome.FAILED, Maintenance.apply(machine, force = true, log = log, reason = "now").outcome)
        assertNull(machine.trimLaunched)
    }

    @Test
    fun `cancel is trusted only after the job state confirms it`() {
        assertEquals(FstrimFix.JobState.CANCELLED, Maintenance.cancelJob(machine).state)

        machine.jobPresent = true
        machine.cancelIgnored = true
        assertEquals(FstrimFix.JobState.SCHEDULED, Maintenance.cancelJob(machine).state)
    }

    @Test
    fun `unrecognised job answer goes to the journal verbatim`() {
        machine.cancelIgnored = true
        machine.jobRaw = "Something unexpected"

        Maintenance.apply(machine, force = false, log = log, reason = "boot")

        assertTrue(journal, journal.contains("задание 808 → UNKNOWN (Something unexpected)"))
    }

    @Test
    fun `awaitTrim returns a new result and gives up on timeout`() {
        machine.log = "start 1\nrc=0 100\n"
        val before = Maintenance.lastRun(machine)
        assertEquals(FstrimFix.Run(0, 100L), before)

        assertNull(Maintenance.awaitTrim(machine, before, timeoutMs = 50L, pollMs = 10L))

        machine.log += "rc=255 130\n"
        assertEquals(FstrimFix.Run(255, 130L), Maintenance.awaitTrim(machine, before, timeoutMs = 1000L, pollMs = 10L))
    }
}
