package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Решение о перезапуске adbd от root: разбор ответов, cooldown и лимит попыток. */
class AdbRootPolicyTest {

    private var now = 1_000L
    private fun state() = AdbRootPolicy.State(clock = { now })

    @Test
    fun parsesAdbdReplies() {
        assertEquals(AdbRootPolicy.Reply.RESTARTING, AdbRootPolicy.parseReply("restarting adbd as root"))
        assertEquals(AdbRootPolicy.Reply.ALREADY, AdbRootPolicy.parseReply("adbd is already running as root"))
        assertEquals(
            AdbRootPolicy.Reply.REFUSED,
            AdbRootPolicy.parseReply("adbd cannot run as root in production builds")
        )
        assertEquals(AdbRootPolicy.Reply.REFUSED, AdbRootPolicy.parseReply(""))
        assertEquals(AdbRootPolicy.Reply.REFUSED, AdbRootPolicy.parseReply(null))
    }

    @Test
    fun parsesUid() {
        assertEquals(0, AdbRootPolicy.parseUid("0\n"))
        assertEquals(2000, AdbRootPolicy.parseUid(" 2000 \r\n"))
        assertNull(AdbRootPolicy.parseUid("id: unknown option"))
        assertNull(AdbRootPolicy.parseUid(""))
        assertNull(AdbRootPolicy.parseUid(null))
    }

    @Test
    fun confirmedRootSkipsCheckUntilRecheck() {
        val s = state()
        assertTrue(s.needsCheck())
        s.markRoot()
        assertFalse(s.needsCheck())
        now += AdbRootPolicy.ROOT_RECHECK_MS
        assertTrue(s.needsCheck())
    }

    @Test
    fun attemptsRespectCooldownAndLimit() {
        val s = state()
        assertTrue(s.claimAttempt())
        assertFalse("cooldown", s.claimAttempt())
        now += AdbRootPolicy.COOLDOWN_MS - 1
        assertFalse(s.claimAttempt())
        now += 1
        assertTrue(s.claimAttempt())
        now += AdbRootPolicy.COOLDOWN_MS
        assertTrue(s.claimAttempt())
        now += AdbRootPolicy.COOLDOWN_MS
        assertFalse("лимит за процесс", s.claimAttempt())
        assertEquals(AdbRootPolicy.MAX_ATTEMPTS, s.attempts())
    }

    @Test
    fun claimReportsReason() {
        val s = state()
        assertEquals(AdbRootPolicy.Claim.OK, s.claim())
        assertEquals(AdbRootPolicy.Claim.COOLDOWN, s.claim())
        assertEquals(AdbRootPolicy.COOLDOWN_MS, s.cooldownLeftMs())
        repeat(AdbRootPolicy.MAX_ATTEMPTS - 1) {
            now += AdbRootPolicy.COOLDOWN_MS
            assertEquals(AdbRootPolicy.Claim.OK, s.claim())
        }
        now += AdbRootPolicy.COOLDOWN_MS
        assertEquals(AdbRootPolicy.Claim.LIMIT, s.claim())
        assertEquals(0L, s.cooldownLeftMs())
    }

    @Test
    fun shouldLogIsRateLimitedPerKey() {
        val s = state()
        assertTrue(s.shouldLog("a"))
        assertFalse(s.shouldLog("a"))
        assertTrue("другой ключ", s.shouldLog("b"))
        now += AdbRootPolicy.LOG_REPEAT_MS
        assertTrue(s.shouldLog("a"))
    }

    /** Успех — раз в 30 мин, но после сбоя сразу. */
    @Test
    fun okLinesAreRareButReturnAfterFailure() {
        val s = state()
        assertTrue(s.shouldLog("root-cached", AdbRootPolicy.LOG_OK_REPEAT_MS))
        now += AdbRootPolicy.LOG_REPEAT_MS * 5
        assertFalse(s.shouldLog("root-cached", AdbRootPolicy.LOG_OK_REPEAT_MS))
        s.forgetOkLogs()
        assertTrue(s.shouldLog("root-cached", AdbRootPolicy.LOG_OK_REPEAT_MS))
    }

    @Test
    fun parsesPropsAndTcpPort() {
        val p = AdbRootPolicy.parseProps("dbg=1 secure=1 root= tcp=5555 ptcp=\n")
        assertEquals("1", p["dbg"])
        assertEquals("", p["root"])
        assertTrue(AdbRootPolicy.tcpPortConfigured(p))
        assertFalse(AdbRootPolicy.productionBuild(p))
        val none = AdbRootPolicy.parseProps("dbg=0 secure=1 root= tcp= ptcp=0")
        assertFalse(AdbRootPolicy.tcpPortConfigured(none))
        assertTrue(AdbRootPolicy.productionBuild(none))
        assertTrue(AdbRootPolicy.parseProps("").isEmpty())
        assertTrue(AdbRootPolicy.parseProps(null).isEmpty())
        assertTrue(AdbRootPolicy.tcpPortConfigured(AdbRootPolicy.parseProps("ptcp=5555")))
    }

    @Test
    fun claimDropsStaleRootMark() {
        val s = state()
        s.markRoot()
        now += AdbRootPolicy.ROOT_RECHECK_MS
        // перепроверка показала uid != 0 → попытка и сброс отметки root
        assertTrue(s.claimAttempt())
        assertTrue(s.needsCheck())
    }

    @Test
    fun probeGivesUidAndContext() {
        val p = AdbRootPolicy.parseProps(
            "uid=0 ctx=u:r:su:s0 enf=Enforcing su=/system/xbin/su dbg=1 secure=1 root=1 tcp=5555 ptcp=5555\n"
        )
        assertEquals(0, AdbRootPolicy.probeUid(p))
        assertEquals("u:r:su:s0", p["ctx"])
        assertTrue(AdbRootPolicy.suContext(p["ctx"]))
        assertTrue(AdbRootPolicy.tcpPortConfigured(p))
        // `id` не ответил числом / пустой su
        val bad = AdbRootPolicy.parseProps("uid= ctx=u:r:shell:s0 enf= su=")
        assertNull(AdbRootPolicy.probeUid(bad))
        assertEquals("", bad["su"])
        assertFalse(AdbRootPolicy.suContext(bad["ctx"]))
        assertFalse(AdbRootPolicy.suContext(null))
    }

    @Test
    fun rootHintFlagsSelinux() {
        fun hint(s: String) = AdbRootPolicy.rootHint(AdbRootPolicy.parseProps(s))
        assertTrue(hint("uid=0 ctx=u:r:shell:s0 enf=Enforcing")!!.contains("не su"))
        assertTrue(hint("uid=0 ctx=u:r:su:s0 enf=Enforcing")!!.contains("Enforcing"))
        assertNull(hint("uid=0 ctx=u:r:su:s0 enf=Permissive"))
        assertNull(hint("uid=0 ctx=u:r:adbd:s0 enf=Permissive"))
    }

    @Test
    fun probeCommandIsLinePerKeyWithoutQuotesOrTr() {
        val c = AdbRootPolicy.PROBE_CMD
        // 1.64: одна строка в кавычках с tr дала в журнале только uid=0.
        assertFalse(c.contains("\""))
        assertFalse(c.contains("tr -d"))
        assertTrue(c.contains("echo ctx=\$(cat /proc/self/attr/current 2>/dev/null)"))
        listOf("uid", "ctx", "idz", "enf", "sel", "su", "dbg", "secure", "root", "tcp", "ptcp").forEach {
            assertTrue(it, c.contains("echo $it=\$("))
        }
        // скобки $( … ) сбалансированы
        assertEquals(c.count { it == '(' }, c.count { it == ')' })
    }

    @Test
    fun multiLineProbeWithNulAndNoise() {
        val out = "uid=0\nctx=u:r:su:s0\u0000\nidz=u:r:su:s0\nenf=Enforcing\nsel=1\n" +
            "su=\ndbg=1\nsecure=1\nroot=1\ntcp=5555\nptcp=\n/system/bin/sh: getenforce: not found\n"
        val p = AdbRootPolicy.parseProps(out)
        assertEquals(0, AdbRootPolicy.probeUid(p))
        assertEquals("u:r:su:s0", p["ctx"])
        assertEquals("u:r:su:s0", AdbRootPolicy.context(p))
        assertEquals(true, AdbRootPolicy.enforcing(p))
        assertEquals("", p["su"])
        assertTrue(AdbRootPolicy.tcpPortConfigured(p))
        val s = AdbRootPolicy.summary(p)
        assertTrue(s, s.contains("uid=0") && s.contains("ctx=u:r:su:s0") && s.contains("enf=Enforcing"))
        assertTrue(s, s.contains("su=?") && s.contains("service.adb.root=1"))
    }

    @Test
    fun emptyProbeMeansPortNotConfigured() {
        assertTrue(AdbRootPolicy.portCheckRequired(AdbRootPolicy.parseProps("")))
        assertTrue(AdbRootPolicy.portCheckRequired(emptyMap()))
        assertFalse(AdbRootPolicy.portCheckRequired(AdbRootPolicy.parseProps("tcp=5555")))
        assertFalse(AdbRootPolicy.portCheckRequired(AdbRootPolicy.parseProps("ptcp=5555")))
    }

    @Test
    fun contextAndEnforceFallbacks() {
        // attr/current пуст — берём id -Z; getenforce нет — /sys/fs/selinux/enforce
        val p = AdbRootPolicy.parseProps("uid=0\nctx=\nidz=u:r:shell:s0\nenf=\nsel=1")
        assertEquals("u:r:shell:s0", AdbRootPolicy.context(p))
        assertEquals(true, AdbRootPolicy.enforcing(p))
        assertEquals(false, AdbRootPolicy.enforcing(AdbRootPolicy.parseProps("sel=0")))
        assertEquals(false, AdbRootPolicy.enforcing(AdbRootPolicy.parseProps("enf=Permissive sel=1")))
        assertNull(AdbRootPolicy.enforcing(AdbRootPolicy.parseProps("uid=0")))
        // мусор вместо контекста не считается контекстом
        assertEquals("", AdbRootPolicy.context(AdbRootPolicy.parseProps("ctx=cat:")))
        assertEquals("", AdbRootPolicy.firstLine("\u0000\n  \n"))
        assertEquals("Enforcing", AdbRootPolicy.firstLine("\nEnforcing\u0000\n"))
    }

    @Test
    fun rootHintWhenUnknownAndSetenforceHint() {
        fun hint(s: String) = AdbRootPolicy.rootHint(AdbRootPolicy.parseProps(s))
        assertTrue(hint("uid=0")!!.contains("не прочитаны"))
        assertTrue(hint("uid=0 ctx=u:r:shell:s0")!!.contains("режим SELinux не прочитан"))
        assertTrue(hint("uid=0 idz=u:r:shell:s0 sel=1")!!.contains("не su"))
        val shellNoSu = AdbRootPolicy.setenforceHint(AdbRootPolicy.parseProps("ctx=u:r:shell:s0 su= root= dbg=0"))
        assertTrue(shellNoSu, shellNoSu.contains("su нет") && shellNoSu.contains("dbg=0"))
        assertTrue(AdbRootPolicy.setenforceHint(AdbRootPolicy.parseProps("ctx=u:r:su:s0")).contains("домен su"))
        assertTrue(AdbRootPolicy.setenforceHint(emptyMap()).contains("неизвестен"))
    }
}
