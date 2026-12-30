package com.evolute.evodeck.core.perm

import com.evolute.evodeck.core.BinderCmd
import com.evolute.evodeck.core.perm.PermExec.Outcome
import com.evolute.evodeck.core.perm.PermissionManager.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Выдача на F515: таймауты, пакетная волна, appops.xml, вердикт по факту. */
class PermExecTest {

    // ------------------------------------------------------------ классификация

    @Test
    fun timeoutCodesAreTimeout() {
        assertEquals(Outcome.TIMEOUT, PermExec.classify(137, ""))
        assertEquals(Outcome.TIMEOUT, PermExec.classify(124, ""))
        assertEquals(Outcome.TIMEOUT, PermExec.classify(143, "Killed"))
    }

    @Test
    fun okAndErrors() {
        assertEquals(Outcome.OK, PermExec.classify(0, ""))
        assertEquals(Outcome.ERROR, PermExec.classify(255, ""))
        assertEquals(
            Outcome.ERROR,
            PermExec.classify(0, "Exception occurred while executing 'grant':\njava.lang.SecurityException: x")
        )
        assertEquals(
            Outcome.ERROR,
            PermExec.classify(255, "java.lang.IllegalArgumentException: Permission android.permission.INTERNET is not a changeable permission type")
        )
    }

    @Test
    fun reasonsAreHuman() {
        assertTrue(PermExec.reason(Outcome.TIMEOUT, "").contains("зависла"))
        assertTrue(
            PermExec.reason(Outcome.ERROR, "IllegalArgumentException: ... is not a changeable permission type")
                .contains("не runtime")
        )
        assertTrue(
            PermExec.reason(Outcome.ERROR, "SecurityException: Package x has not requested permission y")
                .contains("не запрашивает")
        )
        assertTrue(
            PermExec.reason(Outcome.ERROR, "SecurityException: Cannot grant system fixed permission")
                .contains("fixed")
        )
        assertEquals("", PermExec.reason(Outcome.OK, "whatever"))
    }

    @Test
    fun wrapAddsKillTimeout() {
        assertEquals(
            BinderCmd.PROBE + "timeout -s KILL 8 \$_b cmd package grant p x 2>&1",
            PermExec.wrap("pm grant p x")
        )
        assertEquals("timeout -s KILL 10 dumpsys package p 2>&1", PermExec.wrap("dumpsys package p", 10))
        assertEquals("timeout -s KILL 8 cat /data/system/appops.xml 2>&1",
            PermExec.wrap("cat /data/system/appops.xml", 8))
    }

    @Test
    fun safeToken() {
        assertTrue(PermExec.safeToken("com.example.heavy.app"))
        assertTrue(PermExec.safeToken("android.permission.ACCESS_FINE_LOCATION"))
        assertFalse(PermExec.safeToken("a;rm -rf /"))
        assertFalse(PermExec.safeToken("a b"))
        assertFalse(PermExec.safeToken(""))
    }

    // ---------------------------------------------------------------- волна

    @Test
    fun batchScriptRunsAllInParallelUnderTimeout() {
        val s = PermExec.batchScript(listOf("pm grant --user 0 p A", "pm grant --user 0 p B"))
        assertTrue(s.startsWith("set -f; "))
        assertTrue(s.endsWith("wait"))
        assertEquals(2, Regex(Regex.escape("timeout -s KILL 8 \$_b cmd package grant")).findAll(s).count())
        assertEquals(2, Regex("""\) & """).findAll(s).count())
        assertTrue(s.contains("echo \"__EVO_R 0 \$r\""))
        assertTrue(s.contains("echo \"__EVO_R 1 \$r\""))
        assertFalse(s.contains('\n'))
    }

    @Test
    fun parseBatchByIndexInAnyOrder() {
        val out = """
            __EVO_R 1 137
            __EVO_R 0 0
            junk line
            __EVO_R 2 255 Exception occurred while executing 'grant': java.lang.SecurityException: no
        """.trimIndent()
        val r = PermExec.parseBatch(out)
        assertEquals(0 to "", r[0])
        assertEquals(137 to "", r[1])
        assertEquals(255, r[2]!!.first)
        assertTrue(r[2]!!.second.startsWith("Exception"))
        assertNull(r[3])
    }

    // --------------------------------------------------------------- вердикт

    @Test
    fun alreadyGrantedIsNotRun() {
        val v = PermExec.verdict(already = true, outcome = null, out = "", after = State.GRANTED)
        assertEquals(State.GRANTED, v.state)
        assertTrue(v.already)
    }

    @Test
    fun hungButAppliedIsSuccess() {
        val v = PermExec.verdict(false, Outcome.TIMEOUT, "", State.GRANTED)
        assertEquals(State.GRANTED, v.state)
        assertFalse(v.already)
        assertTrue(v.detail.contains("проверено по состоянию"))
    }

    @Test
    fun hungAndNotAppliedIsFailure() {
        val v = PermExec.verdict(false, Outcome.TIMEOUT, "", State.DENIED)
        assertEquals(State.DENIED, v.state)
        assertTrue(v.detail.contains("зависла"))
    }

    @Test
    fun hungAndUnreadableIsUnconfirmed() {
        val v = PermExec.verdict(false, Outcome.TIMEOUT, "", null)
        assertEquals(State.UNKNOWN, v.state)
        assertTrue(v.detail.startsWith("не подтверждено"))
    }

    @Test
    fun okButStateUnchangedIsFailure() {
        val v = PermExec.verdict(false, Outcome.OK, "", State.DENIED)
        assertEquals(State.DENIED, v.state)
        assertTrue(v.detail.contains("не изменилось"))
    }

    @Test
    fun okWithUnreadableStateTrustsExitCode() {
        assertEquals(State.GRANTED, PermExec.verdict(false, Outcome.OK, "", null).state)
    }

    @Test
    fun errorWithUnreadableStateIsFailure() {
        val v = PermExec.verdict(false, Outcome.ERROR, "SecurityException: boom", null)
        assertEquals(State.DENIED, v.state)
        assertTrue(v.detail.contains("boom"))
    }

    @Test
    fun notRunBecauseOfBudget() {
        val v = PermExec.verdict(false, null, "", State.DENIED)
        assertEquals(State.UNKNOWN, v.state)
        assertTrue(v.detail.contains("время вышло"))
    }

    // ------------------------------------------------------------ appops.xml

    private val XML = """
        <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
        <app-ops v="1">
        <uid n="10123">
        <op n="92" m="0" />
        </uid>
        <uid n="10200">
        <op n="92" m="0" />
        </uid>
        <pkg n="com.other">
        <uid n="10200" p="false">
        <op n="24" m="0" />
        </uid>
        </pkg>
        <pkg n="com.example.heavy.app">
        <uid n="10123" p="false">
        <op n="24" m="0">
        <st n="214748364801" t="1700000000000" />
        </op>
        <op n="23" m="1" />
        <op n="66" />
        </uid>
        </pkg>
        </app-ops>
    """.trimIndent()

    private val OPS = listOf(
        "SYSTEM_ALERT_WINDOW", "WRITE_SETTINGS", "REQUEST_INSTALL_PACKAGES",
        "MANAGE_EXTERNAL_STORAGE", "GET_USAGE_STATS"
    )

    @Test
    fun xmlModesForPackage() {
        val m = PermExec.appOpModesFromXml(XML, "com.example.heavy.app", 10123, OPS)!!
        assertEquals("allow", m["SYSTEM_ALERT_WINDOW"])
        assertEquals("ignore", m["WRITE_SETTINGS"])
        assertEquals("default", m["REQUEST_INSTALL_PACKAGES"]) // нет m=
        assertEquals("allow", m["MANAGE_EXTERNAL_STORAGE"]) // uid-режим
        assertEquals("default", m["GET_USAGE_STATS"]) // нет записи
    }

    @Test
    fun xmlDoesNotLeakOtherPackages() {
        val m = PermExec.appOpModesFromXml(XML, "com.missing", 10999, OPS)!!
        assertTrue(m.values.all { it == "default" })
    }

    @Test
    fun xmlUidOnlyFromTopLevel() {
        // <uid n="10200" p="false"> внутри чужого <pkg> не должен считаться uid-блоком.
        val m = PermExec.appOpModesFromXml(XML, "com.other", 10200, OPS)!!
        assertEquals("allow", m["SYSTEM_ALERT_WINDOW"])
        assertEquals("allow", m["MANAGE_EXTERNAL_STORAGE"])
        assertEquals("default", m["WRITE_SETTINGS"])
    }

    @Test
    fun xmlUidModeWinsOverPackageMode() {
        val xml = """
            <app-ops v="1">
            <uid n="10123">
            <op n="24" m="1" />
            </uid>
            <pkg n="p.x">
            <uid n="10123" p="false">
            <op n="24" m="0" />
            </uid>
            </pkg>
            </app-ops>
        """.trimIndent()
        assertEquals("ignore", PermExec.appOpModesFromXml(xml, "p.x", 10123, OPS)!!["SYSTEM_ALERT_WINDOW"])
    }

    @Test
    fun xmlNotTextIsNull() {
        assertNull(PermExec.appOpModesFromXml("", "p", 1, OPS))
        assertNull(PermExec.appOpModesFromXml("ABX\u0000binary", "p", 1, OPS))
    }

    // -------------------------------------------------------- dumpsys package

    private val DUMP = """
        Packages:
          Package [com.example.heavy.app] (1a2b3c):
            userId=10123
            install permissions:
              android.permission.INTERNET: granted=true
            User 0: ceDataInode=1 installed=true
              runtime permissions:
                android.permission.ACCESS_FINE_LOCATION: granted=false, flags=[ USER_SENSITIVE_WHEN_GRANTED]
                android.permission.READ_PHONE_STATE: granted=true, flags=[ SYSTEM_FIXED|GRANTED_BY_DEFAULT ]
                android.permission.CAMERA: granted=false, flags=[ POLICY_FIXED ]
            User 10: ceDataInode=2 installed=true
              runtime permissions:
                android.permission.RECORD_AUDIO: granted=false, flags=[ SYSTEM_FIXED ]
    """.trimIndent()

    @Test
    fun uidFromDumpsys() {
        assertEquals(10123, PermExec.parseUid(DUMP, 0))
        assertEquals(1_010_123, PermExec.parseUid(DUMP, 10))
        assertNull(PermExec.parseUid("nothing", 0))
    }

    @Test
    fun fixedOnlyForUser() {
        assertEquals(
            setOf("android.permission.READ_PHONE_STATE", "android.permission.CAMERA"),
            PermExec.parseFixed(DUMP, 0)
        )
        assertEquals(setOf("android.permission.RECORD_AUDIO"), PermExec.parseFixed(DUMP, 10))
    }

    @Test
    fun dumpsysRuntimeStillParsed() {
        val r = Perms.parseDumpsysPermissions(DUMP, 0)
        assertEquals(false, r["android.permission.ACCESS_FINE_LOCATION"])
        assertEquals(true, r["android.permission.READ_PHONE_STATE"])
        assertNull(r["android.permission.INTERNET"])
    }

    // ---------------------------------------------------------------- журнал

    @Test
    fun journalLineAndSummary() {
        val r = PermissionManager.Report(
            "com.example.heavy.app", 0, emptyList(),
            granted = 3, skipped = 1, failures = 1, already = 2, unconfirmed = 1
        )
        assertEquals(
            "Разрешения com.example.heavy.app (выдача): выдано 3, уже 2, ошибок 1, не подтверждено 1",
            PermExec.journalLine("выдача", r)
        )
        assertEquals("выдано 3, уже было 2, пропущено 1, ошибок 1, не подтверждено 1", r.summary())
    }

    @Test
    fun modeNames() {
        assertEquals("allow", PermExec.modeName(0))
        assertEquals("ignore", PermExec.modeName(1))
        assertEquals("deny", PermExec.modeName(2))
        assertEquals("default", PermExec.modeName(3))
        assertEquals("foreground", PermExec.modeName(4))
    }
}
