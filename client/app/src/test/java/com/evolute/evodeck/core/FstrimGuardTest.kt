package com.evolute.evodeck.core

import com.evolute.evodeck.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Пороги, команды и блокировка обрезки FITRIM. Логика перенесена из
 * `client/sleepfix/FstrimFix.kt` (проверена на машине 2026-12-10).
 */
class FstrimGuardTest {

    private val pkg: String get() = BuildConfig.APPLICATION_ID

    // ------------------------------------------------------------ когда обрезать

    @Test
    fun `no trim record means trim needed`() {
        assertTrue(FstrimGuard.needsTrim(null, 1_000_000L))
        assertTrue(FstrimGuard.needsTrim(0L, 1_000_000L))
        assertTrue(FstrimGuard.needsTrim(-5L, 1_000_000L))
    }

    @Test
    fun `fresh trim does not need another`() {
        val now = 10_000_000L
        assertFalse(FstrimGuard.needsTrim(now - 3600L, now))
        assertFalse(FstrimGuard.needsTrim(now - FstrimGuard.MAX_AGE_SEC, now))
    }

    @Test
    fun `trim older than three days is needed`() {
        val now = 10_000_000L
        assertEquals(3L * 24 * 3600, FstrimGuard.MAX_AGE_SEC)
        assertTrue(FstrimGuard.needsTrim(now - FstrimGuard.MAX_AGE_SEC - 1L, now))
    }

    @Test
    fun `stamp from the future does not block trim for days`() {
        val now = 10_000_000L
        assertTrue(FstrimGuard.needsTrim(now + 7200L, now))
        assertFalse(FstrimGuard.needsTrim(now + 60L, now))
    }

    // ------------------------------------------------------------ не раньше 10 минут после загрузки

    @Test
    fun `right after boot the trim waits for the rest of ten minutes`() {
        // BOOT_COMPLETED приходит при uptime 24–34 с: без задержки условие не выполнялось бы никогда.
        assertNull(FstrimGuard.trimDelaySec(null))
        assertEquals(585L, FstrimGuard.trimDelaySec(30L))
        assertEquals(FstrimGuard.START_MARGIN_SEC, FstrimGuard.trimDelaySec(FstrimGuard.MIN_UPTIME_SEC))
        assertEquals(0L, FstrimGuard.trimDelaySec(FstrimGuard.MIN_UPTIME_SEC + FstrimGuard.START_MARGIN_SEC))
        assertEquals(0L, FstrimGuard.trimDelaySec(7200L))
    }

    @Test
    fun `trim starts only after ten minutes of uptime`() {
        assertFalse(FstrimGuard.canStartNow(null))
        assertFalse(FstrimGuard.canStartNow(0L))
        assertFalse(FstrimGuard.canStartNow(FstrimGuard.MIN_UPTIME_SEC))
        assertTrue(FstrimGuard.canStartNow(FstrimGuard.MIN_UPTIME_SEC + FstrimGuard.START_MARGIN_SEC))
        assertTrue(FstrimGuard.canStartNow(3600L))
        // Старое имя оставлено для совместимости и ведёт себя так же.
        assertFalse(FstrimGuard.canTrimNow(600L))
        assertTrue(FstrimGuard.canTrimNow(3600L))
    }

    @Test
    fun `lock outlives the planned start by a grace period`() {
        assertEquals(30L + 585L + FstrimGuard.LOCK_GRACE_SEC, FstrimGuard.lockUntil(30L, 585L))
    }

    // ------------------------------------------------------------ команды

    @Test
    fun `job 808 is cancelled by package and id`() {
        assertEquals("cmd jobscheduler cancel android 808", FstrimGuard.cancelCommand())
        assertEquals("cmd jobscheduler get-job-state android 808", FstrimGuard.jobStateCommand())
    }

    @Test
    fun `service files live in one directory`() {
        for (path in listOf(FstrimGuard.LOG, FstrimGuard.STAMP, FstrimGuard.LOCK)) {
            assertTrue(path, path.startsWith(FstrimGuard.BASE + "/"))
        }
    }

    @Test
    fun `trim command waits first, survives the adb session and stamps only success`() {
        val cmd = FstrimGuard.trimCommand(585L, pkg)
        assertTrue(cmd, cmd.startsWith("nohup sh -c 'echo \$\$ > ${FstrimGuard.LOCK}/pid; sleep 585; "))
        assertTrue(cmd, cmd.contains("sm fstrim >> ${FstrimGuard.LOG} 2>&1; rc=\$?;"))
        assertTrue(cmd, cmd.contains("echo \"rc=\$rc \$(date +%s)\" >> ${FstrimGuard.LOG};"))
        assertTrue(cmd, cmd.contains("[ \$rc -eq 0 ] && date +%s > ${FstrimGuard.STAMP};"))
        assertTrue(cmd, cmd.contains("&& rm -rf ${FstrimGuard.LOCK}' </dev/null >/dev/null 2>&1 &"))
        assertTrue(cmd.endsWith("</dev/null >/dev/null 2>&1 &"))
        // Скрипт внутри одинарных кавычек: кавычка сломала бы команду.
        assertEquals(2, cmd.count { it == '\'' })
    }

    @Test
    fun `deferred trim checks that the app is still installed`() {
        val cmd = FstrimGuard.trimCommand(0L, pkg)
        val guard = cmd.indexOf("cmd package list packages $pkg")
        assertTrue(guard > 0)
        assertTrue("проверка пакета должна идти до обрезки", guard < cmd.indexOf("sm fstrim >>"))
        // Точное совпадение строки: com.evolute.evodeck.debug — не пакет EvoDeck.
        assertTrue(cmd, cmd.contains("grep -qx \"package:$pkg\""))
        assertFalse(cmd, cmd.contains("grep -q package:"))
    }

    @Test
    fun `script releases the lock only while it still owns it`() {
        val cmd = FstrimGuard.trimCommand(585L, pkg)
        assertFalse("безусловного rm быть не должно", cmd.contains("; rm -rf"))
        // Три выхода скрипта: пакет удалён, установлен отдельный SleepFix, обрезка завершена.
        // В каждом блокировка снимается условно, по PID.
        assertEquals(
            3,
            Regex("\\[ \"\\$\\(cat ${Regex.escape(FstrimGuard.LOCK)}/pid 2>/dev/null\\)\" = \"\\$\\$\" ] && rm -rf")
                .findAll(cmd).count()
        )
    }

    @Test
    fun `package name cannot break out of the shell command`() {
        val cmd = FstrimGuard.trimCommand(0L, "com.evolute.evodeck'; reboot; '")
        assertTrue(cmd, cmd.contains("package:com.evolute.evodeckreboot"))
        assertEquals(2, cmd.count { it == '\'' })
        assertEquals(BuildConfig.APPLICATION_ID, FstrimGuard.safePackage(""))
    }

    @Test
    fun `lock is an atomic directory tied to this boot and taken together with the launch`() {
        val cmd = FstrimGuard.startCommand(1515L, 615L, "abc-123", 585L, pkg)
        assertTrue(cmd, cmd.startsWith("mkdir -p ${FstrimGuard.BASE}; if mkdir ${FstrimGuard.LOCK} 2>/dev/null; then "))
        assertTrue(cmd.contains("echo 'abc-123' > ${FstrimGuard.LOCK}/boot"))
        assertTrue(cmd.contains("echo 1515 > ${FstrimGuard.LOCK}/until"))
        assertTrue(cmd.contains("echo 615 > ${FstrimGuard.LOCK}/start"))
        assertTrue(cmd.contains(FstrimGuard.trimCommand(585L, pkg) + " echo \"LOCK_OK pid=\$!\""))
        assertTrue(cmd.endsWith("else echo LOCK_BUSY; fi"))
        assertFalse("снятия без условия быть не должно", cmd.replace(FstrimGuard.trimCommand(585L, pkg), "").contains("rm -rf"))
        assertEquals("abc-123", FstrimGuard.safeBootId("a'b;c-123"))
    }

    @Test
    fun `stale lock is removed only if its owner did not change`() {
        val release = FstrimGuard.releaseCommand(FstrimGuard.LockOwner("old-boot", 77L))
        assertEquals(
            "[ \"\$(cat ${FstrimGuard.LOCK}/boot 2>/dev/null)\" = 'old-boot' ] && " +
                "[ \"\$(cat ${FstrimGuard.LOCK}/pid 2>/dev/null)\" = '77' ] && rm -rf ${FstrimGuard.LOCK}",
            release
        )
        assertTrue(FstrimGuard.releaseCommand(FstrimGuard.LockOwner(null, null)).contains("= '' ] && rm"))
        val cmd = FstrimGuard.startCommand(1515L, 615L, "b1", 0L, pkg, FstrimGuard.LockOwner("old-boot", 77L))
        assertTrue(cmd.startsWith("$release; mkdir -p "))
    }

    @Test
    fun `launch and verify answers are parsed`() {
        assertEquals(4242L, FstrimGuard.startedPid("LOCK_OK pid=4242\n"))
        assertNull(FstrimGuard.startedPid("LOCK_BUSY"))
        assertNull(FstrimGuard.startedPid("sh: syntax error"))
        assertEquals(true to 4242L, FstrimGuard.parseVerify("OWNER_ALIVE 4242\n"))
        assertEquals(false to 4242L, FstrimGuard.parseVerify("OWNER_DEAD 4242"))
        assertEquals(false to null, FstrimGuard.parseVerify("OWNER_DEAD \n"))
        assertNull(FstrimGuard.parseVerify("kill: bad pid"))
    }

    @Test
    fun `lock liveness follows the owner process`() {
        fun state(extra: String, uptime: Long = 100) = FstrimGuard.parseProbe(
            "boot=b1\nuptime=$uptime.5 1.0\nlockboot=b1\nlockuntil=1515\nlockstart=615\n$extra"
        ).lockState
        assertEquals(FstrimGuard.LockState.FREE, FstrimGuard.parseProbe("boot=b1\nuptime=1.0 1.0\nlock=0").lockState)
        // Живой владелец держит блокировку и после «срока»: uptime шёл во сне, sleep — нет.
        assertEquals(FstrimGuard.LockState.LIVE, state("lock=1\nlockpid=77\nlockalive=1", uptime = 99_999))
        // Мёртвый владелец — блокировка брошена, даже если срок не вышел.
        assertEquals(FstrimGuard.LockState.STALE, state("lock=1\nlockpid=77\nlockalive=0"))
        // Без PID (скрипт ещё не записал) — по запасному сроку.
        assertEquals(FstrimGuard.LockState.LIVE, state("lock=1\nlockpid=\nlockalive=0"))
        assertEquals(FstrimGuard.LockState.STALE, state("lock=1\nlockpid=\nlockalive=0", uptime = 1515))
        // Блокировка прошлой загрузки — брошена при любом PID.
        assertEquals(
            FstrimGuard.LockState.STALE,
            FstrimGuard.parseProbe("boot=b2\nuptime=1.0 1.0\nlock=1\nlockboot=b1\nlockpid=77\nlockalive=1").lockState
        )
        // Каталог без файлов (сбой записи) — брошен.
        assertEquals(FstrimGuard.LockState.STALE, FstrimGuard.parseProbe("boot=b1\nuptime=1.0 1.0\nlock=1").lockState)
    }

    // ------------------------------------------------------------ разбор ответов машины

    @Test
    fun `probe reads key-value lines of the device`() {
        val p = FstrimGuard.parseProbe(
            """
            boot=11111111-2222-3333-4444-555555555555
            uptime=612.44 2345.10
            now=1700000000
            stamp=1699900000
            sys=1699800000
            lockboot=11111111-2222-3333-4444-555555555555
            lockuntil=1515
            lockstart=615
            uid=0
            """.trimIndent()
        )
        assertEquals("11111111-2222-3333-4444-555555555555", p.bootId)
        assertEquals(612L, p.uptimeSec)
        assertEquals(1700000000L, p.nowSec)
        assertEquals(1699900000L, p.ownStampSec)
        assertEquals(1699800000L, p.sysStampSec)
        assertEquals("0", p.uid)
        // Последняя обрезка — более поздняя из двух отметок.
        assertEquals(1699900000L, p.lastTrimSec)
        assertEquals(100_000L, p.trimAgeSec())
    }

    @Test
    fun `empty answers become nulls instead of zeros`() {
        val p = FstrimGuard.parseProbe("boot=\nuptime=\nnow=1700000000\nstamp=\nsys=\nlockboot=\nlockuntil=\nlockstart=\nuid=")
        assertNull(p.bootId)
        assertNull(p.uptimeSec)
        assertNull(p.ownStampSec)
        assertNull(p.sysStampSec)
        assertNull(p.lastTrimSec)
        assertNull(p.trimAgeSec())
        assertFalse(p.trimPending)
    }

    @Test
    fun `trim is pending only in the same boot and before the deadline`() {
        fun pending(boot: String, lockBoot: String, uptime: Long, until: Long, start: Long): Boolean {
            val p = FstrimGuard.parseProbe(
                "boot=$boot\nuptime=$uptime.5 1.0\nlockboot=$lockBoot\nlockuntil=$until\nlockstart=$start"
            )
            return p.trimPending
        }
        assertTrue(pending(boot = "b1", lockBoot = "b1", uptime = 100, until = 1515, start = 615))
        // Блокировка осталась от прошлой загрузки.
        assertFalse(pending(boot = "b1", lockBoot = "b0", uptime = 100, until = 1515, start = 615))
        // Скрипт не отработал и блокировка просрочена.
        assertFalse(pending(boot = "b1", lockBoot = "b1", uptime = 1515, until = 1515, start = 615))
        // Блокировки нет.
        assertFalse(pending(boot = "b1", lockBoot = "", uptime = 100, until = 1515, start = 615))
    }

    @Test
    fun `pending trim reports time left or that it should be running`() {
        fun startsIn(uptime: Long) = FstrimGuard.parseProbe(
            "boot=b1\nuptime=$uptime.5 1.0\nlockboot=b1\nlockuntil=1515\nlockstart=615"
        ).trimStartsInSec()
        assertEquals(515L, startsIn(100))
        assertEquals(0L, startsIn(615))
        assertEquals(0L, startsIn(900))
    }

    @Test
    fun `job state is recognised by known wordings`() {
        assertEquals(FstrimGuard.JobState.CANCELLED, FstrimGuard.parseJobState("Job not found"))
        // «unknown» от jobscheduler означает, что задания в очереди нет (отмена удалась).
        assertEquals(FstrimGuard.JobState.CANCELLED, FstrimGuard.parseJobState("unknown"))
        assertEquals(FstrimGuard.JobState.CANCELLED, FstrimGuard.parseJobState("Unknown job"))
        assertEquals(FstrimGuard.JobState.RUNNING, FstrimGuard.parseJobState("Running"))
        assertEquals(FstrimGuard.JobState.SCHEDULED, FstrimGuard.parseJobState("Waiting"))
        assertEquals(FstrimGuard.JobState.UNKNOWN, FstrimGuard.parseJobState("some new wording"))
    }

    /** Реальные ответы F515 (2026-12-21, root adbd u:r:su:s0, Enforcing). */
    private val f515Report =
        "Canceling job android/#808 in user 0\nNo matching job found.\n__CANCEL_RC=124\n" +
            "unknown(1000/jid808)\nCould not find job 808 in package android / user 0\n__STATE_RC=124\n"

    @Test
    fun `f515 job state wording means the job is absent`() {
        assertEquals(FstrimGuard.JobState.CANCELLED, FstrimGuard.parseJobState("unknown(1000/jid808)"))
        assertEquals(FstrimGuard.JobState.CANCELLED, FstrimGuard.parseJobState("unknown(1000/jid808)\r\n"))
        assertEquals(
            FstrimGuard.JobState.CANCELLED,
            FstrimGuard.parseJobState("Could not find job 808 in package android / user 0")
        )
        assertEquals(FstrimGuard.JobState.CANCELLED, FstrimGuard.parseJobState("No matching job found."))
        // «unknown» внутри фразы — не отсутствие задания.
        assertEquals(FstrimGuard.JobState.UNKNOWN, FstrimGuard.parseJobState("state unknown yet"))
    }

    @Test
    fun `cancel command is bounded by timeout and reports both exit codes`() {
        val cmd = FstrimGuard.cancelAndCheckCommand()
        val t = FstrimGuard.CMD_TIMEOUT_SEC
        assertEquals(
            BinderCmd.PROBE + "timeout $t \$_b cmd jobscheduler cancel android 808 </dev/null 2>&1; echo \"__CANCEL_RC=\$?\"; " +
                "timeout $t \$_b cmd jobscheduler get-job-state android 808 </dev/null 2>&1; echo \"__STATE_RC=\$?\"",
            cmd
        )
    }

    @Test
    fun `cancel report parses f515 output`() {
        val r = FstrimGuard.parseCancelReport(f515Report.replace("\n", "\r\n"))
        assertEquals("Canceling job android/#808 in user 0\nNo matching job found.", r.cancelOut)
        assertEquals(124, r.cancelRc)
        assertEquals(124, r.stateRc)
        assertEquals(FstrimGuard.JobState.CANCELLED, r.state)
        assertTrue("timeout у cmd — штатно", r.rcOk(r.cancelRc))
        assertFalse(r.rcOk(127))
        assertFalse(r.rcOk(null))
        val broken = FstrimGuard.parseCancelReport("sh: timeout: not found")
        assertNull(broken.cancelRc)
        assertNull(broken.stateRc)
    }

    @Test
    fun `cancel retries a dropped session and stays quiet on success`() {
        val log = mutableListOf<String>()
        val calls = mutableListOf<Int>()
        val report = FstrimGuard.cancelWith(
            shellFor = { attempt ->
                { _: String ->
                    calls += attempt
                    if (attempt == 0) throw java.io.EOFException() else ShellResult(0, f515Report)
                }
            },
            log = { log += it },
            pause = {}
        )
        assertEquals(listOf(0, 1), calls)
        assertEquals(FstrimGuard.JobState.CANCELLED, report!!.state)
        assertTrue("успешный повтор не пишет ошибку: $log", log.isEmpty())
    }

    @Test
    fun `cancel logs the cause when every attempt fails`() {
        val log = mutableListOf<String>()
        val report = FstrimGuard.cancelWith(
            shellFor = { { _: String -> throw java.io.EOFException() } },
            log = { log += it },
            pause = {}
        )
        assertNull(report)
        assertEquals(1, log.size)
        assertTrue(log[0], log[0].startsWith("FITRIM: отменить job 808 не удалось (2 попытки): EOFException"))
    }

    @Test
    fun `cancel warns only about real problems`() {
        fun run(out: String): List<String> {
            val log = mutableListOf<String>()
            FstrimGuard.cancelWith(shellFor = { { _: String -> ShellResult(0, out) } }, log = { log += it }, pause = {})
            return log
        }
        assertTrue(run(f515Report).isEmpty())
        // get-job-state не успел ответить, но cancel сказал «нет такого задания».
        assertTrue(run("No matching job found.\n__CANCEL_RC=124\n__STATE_RC=124\n").isEmpty())
        val queued = run("Canceling job android/#808 in user 0\n__CANCEL_RC=124\nwaiting\n__STATE_RC=124\n")
        assertEquals(listOf("FITRIM: job 808 всё ещё в очереди"), queued)
        val noTimeout = run("sh: timeout: not found\n__CANCEL_RC=127\nsh: timeout: not found\n__STATE_RC=127\n")
        assertEquals(2, noTimeout.size)
        assertTrue(noTimeout[0], noTimeout[0].startsWith("FITRIM: cancel вернул 127"))
    }

    @Test
    fun `last run comes from the rc line of the trim log`() {
        assertEquals(FstrimGuard.Run(0, 1700000044L), FstrimGuard.lastRun("start 1700000001\nTrimmed\nrc=0 1700000044\n"))
        assertEquals(FstrimGuard.Run(255, 1700000050L), FstrimGuard.lastRun("rc=0 1\nrc=255 1700000050\n"))
        assertNull(FstrimGuard.lastRun("start 1700000001\n"))
        assertNull(FstrimGuard.lastRun(""))
    }

    @Test
    fun `age text stays short`() {
        assertEquals("ещё не было", FstrimGuard.ageText(null))
        assertEquals("45 с назад", FstrimGuard.ageText(45))
        assertEquals("12 мин назад", FstrimGuard.ageText(12 * 60))
        assertEquals("3 ч назад", FstrimGuard.ageText(3 * 3600 + 59 * 60))
        assertEquals("2 дн назад", FstrimGuard.ageText(2 * 86400 + 7200))
        assertEquals("меньше минуты", FstrimGuard.delayText(0))
        assertEquals("меньше минуты", FstrimGuard.delayText(59))
        assertEquals("10 мин", FstrimGuard.delayText(585))
    }
}
