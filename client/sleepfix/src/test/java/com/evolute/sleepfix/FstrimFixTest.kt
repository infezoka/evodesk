package com.evolute.sleepfix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Пороги и команды — те же, что в EvoDeck `FstrimGuard` (проверен на машине 2026-12-10). */
class FstrimFixTest {

    // ------------------------------------------------------------ когда обрезать

    @Test
    fun `trim is needed when it never happened`() {
        assertTrue(FstrimFix.needsTrim(null, 1_000_000L))
        assertTrue(FstrimFix.needsTrim(0L, 1_000_000L))
        assertTrue(FstrimFix.needsTrim(-5L, 1_000_000L))
    }

    @Test
    fun `fresh trim does not need another`() {
        val now = 10_000_000L
        assertFalse(FstrimFix.needsTrim(now - 3600L, now))
        assertFalse(FstrimFix.needsTrim(now - FstrimFix.MAX_AGE_SEC, now))
    }

    @Test
    fun `trim older than three days is needed`() {
        val now = 10_000_000L
        assertEquals(3L * 24 * 3600, FstrimFix.MAX_AGE_SEC)
        assertTrue(FstrimFix.needsTrim(now - FstrimFix.MAX_AGE_SEC - 1L, now))
    }

    @Test
    fun `stamp from the future does not block trim for days`() {
        val now = 10_000_000L
        assertTrue(FstrimFix.needsTrim(now + 7200L, now))
        assertFalse(FstrimFix.needsTrim(now + 60L, now))
    }

    // ------------------------------------------------------------ не раньше 10 минут после загрузки

    @Test
    fun `right after boot the trim waits for the rest of ten minutes`() {
        // BOOT_COMPLETED приходит при uptime 24–34 с: без задержки условие не выполнялось бы никогда.
        assertNull(FstrimFix.trimDelaySec(null))
        assertEquals(585L, FstrimFix.trimDelaySec(30L))
        assertEquals(FstrimFix.START_MARGIN_SEC, FstrimFix.trimDelaySec(FstrimFix.MIN_UPTIME_SEC))
        assertEquals(0L, FstrimFix.trimDelaySec(FstrimFix.MIN_UPTIME_SEC + FstrimFix.START_MARGIN_SEC))
        assertEquals(0L, FstrimFix.trimDelaySec(7200L))
    }

    @Test
    fun `trim can start only after ten minutes of uptime`() {
        assertFalse(FstrimFix.canStartNow(null))
        assertFalse(FstrimFix.canStartNow(0L))
        assertFalse(FstrimFix.canStartNow(600L))
        assertTrue(FstrimFix.canStartNow(3600L))
    }

    @Test
    fun `lock outlives the planned start by a grace period`() {
        assertEquals(30L + 585L + FstrimFix.LOCK_GRACE_SEC, FstrimFix.lockUntil(30L, 585L))
    }

    // ------------------------------------------------------------ команды

    @Test
    fun `job 808 is cancelled by package and id`() {
        assertEquals("cmd jobscheduler cancel android 808", FstrimFix.cancelCommand())
        assertEquals("cmd jobscheduler get-job-state android 808", FstrimFix.jobStateCommand())
    }

    @Test
    fun `service files live in one directory`() {
        assertEquals("/data/local/tmp/sleepfix", FstrimFix.DIR)
        for (path in listOf(FstrimFix.LOG, FstrimFix.STAMP, FstrimFix.LOCK)) {
            assertTrue(path, path.startsWith(FstrimFix.DIR + "/"))
        }
    }

    @Test
    fun `trim command waits first, survives the adb session and stamps only success`() {
        val cmd = FstrimFix.trimCommand(585L)
        assertTrue(cmd, cmd.startsWith("nohup sh -c 'echo \$\$ > ${FstrimFix.LOCK}/pid; sleep 585; "))
        assertTrue(cmd, cmd.contains("sm fstrim >> ${FstrimFix.LOG} 2>&1; rc=\$?;"))
        assertTrue(cmd, cmd.contains("echo \"rc=\$rc \$(date +%s)\" >> ${FstrimFix.LOG};"))
        assertTrue(cmd, cmd.contains("[ \$rc -eq 0 ] && date +%s > ${FstrimFix.STAMP};"))
        assertTrue(cmd, cmd.contains("&& rm -rf ${FstrimFix.LOCK}' </dev/null >/dev/null 2>&1 &"))
        assertTrue(cmd, cmd.endsWith("</dev/null >/dev/null 2>&1 &"))
        // Скрипт внутри одинарных кавычек: кавычка сломала бы команду.
        assertEquals(2, cmd.count { it == '\'' })
    }

    @Test
    fun `deferred trim checks that the app is still installed`() {
        val cmd = FstrimFix.trimCommand(0L)
        assertTrue(cmd.startsWith("nohup sh -c 'echo \$\$ > ${FstrimFix.LOCK}/pid; sleep 0; "))
        val guard = cmd.indexOf("pm list packages ${FstrimFix.PKG}")
        assertTrue(guard > 0)
        assertTrue("проверка пакета должна идти до обрезки", guard < cmd.indexOf("sm fstrim >>"))
        // Точное совпадение строки: com.evolute.sleepfix.debug — не тот пакет.
        assertTrue(cmd, cmd.contains("grep -qx \"package:${FstrimFix.PKG}\""))
        assertFalse(cmd, cmd.contains("grep -q package:"))
    }

    @Test
    fun `script releases the lock only while it still owns it`() {
        val cmd = FstrimFix.trimCommand(585L)
        assertFalse("безусловного rm быть не должно", cmd.contains("; rm -rf"))
        assertEquals(2, Regex("\\[ \"\\$\\(cat ${Regex.escape(FstrimFix.LOCK)}/pid 2>/dev/null\\)\" = \"\\$\\$\" ] && rm -rf").findAll(cmd).count())
    }

    @Test
    fun `lock is an atomic directory tied to this boot and taken together with the launch`() {
        val cmd = FstrimFix.startCommand(1515L, 615L, "abc-123", 585L)
        assertTrue(cmd, cmd.startsWith("mkdir -p ${FstrimFix.DIR}; if mkdir ${FstrimFix.LOCK} 2>/dev/null; then "))
        assertTrue(cmd.contains("echo 'abc-123' > ${FstrimFix.LOCK}/boot"))
        assertTrue(cmd.contains("echo 1515 > ${FstrimFix.LOCK}/until"))
        assertTrue(cmd.contains("echo 615 > ${FstrimFix.LOCK}/start"))
        assertTrue(cmd.contains(FstrimFix.trimCommand(585L) + " echo \"LOCK_OK pid=\$!\""))
        assertTrue(cmd.endsWith("else echo LOCK_BUSY; fi"))
        assertFalse("снятия без условия быть не должно", cmd.replace(FstrimFix.trimCommand(585L), "").contains("rm -rf"))
        assertEquals("abc-123", FstrimFix.safeBootId("a'b;c-123"))
    }

    @Test
    fun `stale lock is removed only if its owner did not change`() {
        val release = FstrimFix.releaseCommand(FstrimFix.LockOwner("old-boot", 77L))
        assertEquals(
            "[ \"\$(cat ${FstrimFix.LOCK}/boot 2>/dev/null)\" = 'old-boot' ] && " +
                "[ \"\$(cat ${FstrimFix.LOCK}/pid 2>/dev/null)\" = '77' ] && rm -rf ${FstrimFix.LOCK}",
            release
        )
        assertTrue(FstrimFix.releaseCommand(FstrimFix.LockOwner(null, null)).contains("= '' ] && rm"))
        val cmd = FstrimFix.startCommand(1515L, 615L, "b1", 0L, FstrimFix.LockOwner("old-boot", 77L))
        assertTrue(cmd.startsWith("$release; mkdir -p "))
    }

    @Test
    fun `launch and verify answers are parsed`() {
        assertEquals(4242L, FstrimFix.startedPid("LOCK_OK pid=4242\n"))
        assertNull(FstrimFix.startedPid("LOCK_BUSY"))
        assertNull(FstrimFix.startedPid("sh: syntax error"))
        assertEquals(true to 4242L, FstrimFix.parseVerify("OWNER_ALIVE 4242\n"))
        assertEquals(false to 4242L, FstrimFix.parseVerify("OWNER_DEAD 4242"))
        assertEquals(false to null, FstrimFix.parseVerify("OWNER_DEAD \n"))
        assertNull(FstrimFix.parseVerify("kill: bad pid"))
    }

    @Test
    fun `lock liveness follows the owner process`() {
        fun state(extra: String, uptime: Long = 100) = FstrimFix.parseProbe(
            "boot=b1\nuptime=$uptime.5 1.0\nlockboot=b1\nlockuntil=1515\nlockstart=615\n$extra"
        ).lockState
        assertEquals(FstrimFix.LockState.FREE, FstrimFix.parseProbe("boot=b1\nuptime=1.0 1.0\nlock=0").lockState)
        // Живой владелец держит блокировку и после «срока»: uptime шёл во сне, sleep — нет.
        assertEquals(FstrimFix.LockState.LIVE, state("lock=1\nlockpid=77\nlockalive=1", uptime = 99_999))
        // Мёртвый владелец — блокировка брошена, даже если срок не вышел.
        assertEquals(FstrimFix.LockState.STALE, state("lock=1\nlockpid=77\nlockalive=0"))
        // Без PID (скрипт ещё не записал) — по запасному сроку.
        assertEquals(FstrimFix.LockState.LIVE, state("lock=1\nlockpid=\nlockalive=0"))
        assertEquals(FstrimFix.LockState.STALE, state("lock=1\nlockpid=\nlockalive=0", uptime = 1515))
        // Блокировка прошлой загрузки — брошена при любом PID.
        assertEquals(
            FstrimFix.LockState.STALE,
            FstrimFix.parseProbe("boot=b2\nuptime=1.0 1.0\nlock=1\nlockboot=b1\nlockpid=77\nlockalive=1").lockState
        )
        // Каталог без файлов (сбой записи) — брошен.
        assertEquals(FstrimFix.LockState.STALE, FstrimFix.parseProbe("boot=b1\nuptime=1.0 1.0\nlock=1").lockState)
    }

    // ------------------------------------------------------------ разбор ответов машины

    @Test
    fun `probe reads key-value lines of the device`() {
        val p = FstrimFix.parseProbe(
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
        val p = FstrimFix.parseProbe("boot=\nuptime=\nnow=1700000000\nstamp=\nsys=\nlockboot=\nlockuntil=\nlockstart=\nuid=")
        assertNull(p.bootId)
        assertNull(p.uptimeSec)
        assertNull(p.ownStampSec)
        assertNull(p.sysStampSec)
        assertNull(p.lastTrimSec)
        assertNull(p.trimAgeSec())
        assertFalse(p.trimPending)
    }

    @Test
    fun `later system trim counts as the last trim`() {
        val p = FstrimFix.parseProbe("now=1000\nstamp=100\nsys=900")
        assertEquals(900L, p.lastTrimSec)
        assertEquals(100L, p.trimAgeSec())
    }

    @Test
    fun `trim age is unknown when the device clock is unknown`() {
        val p = FstrimFix.parseProbe("uptime=10.0 1.0\nstamp=100\nsys=200")
        assertNull(p.trimAgeSec())
        assertEquals(200L, p.lastTrimSec)
    }

    @Test
    fun `trim is pending only in the same boot and before the deadline`() {
        fun pending(boot: String, lockBoot: String, uptime: Long, until: Long, start: Long): Boolean {
            val p = FstrimFix.parseProbe(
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
        fun startsIn(uptime: Long) = FstrimFix.parseProbe(
            "boot=b1\nuptime=$uptime.5 1.0\nlockboot=b1\nlockuntil=1515\nlockstart=615"
        ).trimStartsInSec()
        assertEquals(515L, startsIn(100))
        assertEquals(0L, startsIn(615))
        assertEquals(0L, startsIn(900))
    }

    @Test
    fun `last run comes from the rc line of the trim log`() {
        assertEquals(FstrimFix.Run(0, 1700000044L), FstrimFix.lastRun("start 1700000001\nTrimmed\nrc=0 1700000044\n"))
        assertEquals(FstrimFix.Run(255, 1700000050L), FstrimFix.lastRun("rc=0 1\nrc=255 1700000050\n"))
        assertNull(FstrimFix.lastRun("start 1700000001\n"))
        assertNull(FstrimFix.lastRun(""))
    }

    @Test
    fun `age text stays short`() {
        assertEquals("ещё не было", FstrimFix.ageText(null))
        assertEquals("45 с назад", FstrimFix.ageText(45))
        assertEquals("12 мин назад", FstrimFix.ageText(12 * 60))
        assertEquals("3 ч назад", FstrimFix.ageText(3 * 3600 + 59 * 60))
        assertEquals("2 дн назад", FstrimFix.ageText(2 * 86400 + 7200))
        assertEquals("меньше минуты", FstrimFix.delayText(0))
        assertEquals("меньше минуты", FstrimFix.delayText(59))
        assertEquals("10 мин", FstrimFix.delayText(585))
    }
}
