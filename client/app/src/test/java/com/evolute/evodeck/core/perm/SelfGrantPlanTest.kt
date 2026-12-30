package com.evolute.evodeck.core.perm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfGrantPlanTest {

    private val pkg = "com.evolute.evodeck"
    private val a11y = "com.evolute.evodeck.core.navi.NaviAccessibilityService"

    @Test
    fun runtimeOnlyDangerousAndAvailable() {
        val requested = listOf(
            "android.permission.INTERNET",                 // normal
            "android.permission.SYSTEM_ALERT_WINDOW",      // appop, не runtime
            "android.permission.POST_NOTIFICATIONS",       // API 33
            "car.permission.CAR_CLUSTER_COMMUNICATION",    // signature
            "android.permission.RECORD_AUDIO",             // dangerous
            "com.unknown.PERM"                             // нет в системе
        )
        val prot = mapOf(
            "android.permission.INTERNET" to 0,
            "android.permission.SYSTEM_ALERT_WINDOW" to 2,
            "android.permission.POST_NOTIFICATIONS" to 1,
            "car.permission.CAR_CLUSTER_COMMUNICATION" to 2,
            "android.permission.RECORD_AUDIO" to 1,
            "com.unknown.PERM" to null
        )
        assertEquals(listOf("android.permission.RECORD_AUDIO"), SelfGrantPlan.runtimePerms(requested, prot, 30))
        assertEquals(
            listOf("android.permission.POST_NOTIFICATIONS", "android.permission.RECORD_AUDIO"),
            SelfGrantPlan.runtimePerms(requested, prot, 33)
        )
    }

    @Test
    fun appOpsDependOnManifestAndSdk() {
        val req = listOf("android.permission.SYSTEM_ALERT_WINDOW", "android.permission.POST_NOTIFICATIONS")
        assertEquals(listOf("SYSTEM_ALERT_WINDOW"), SelfGrantPlan.appOps(req, 30))
        assertEquals(listOf("SYSTEM_ALERT_WINDOW", "POST_NOTIFICATION"), SelfGrantPlan.appOps(req, 33))
        assertTrue(SelfGrantPlan.appOps(listOf("android.permission.INTERNET"), 33).isEmpty())
    }

    @Test
    fun mergeKeepsForeignEntriesAndIsIdempotent() {
        assertEquals("$pkg/$a11y", SelfGrantPlan.mergeComponent("null", pkg, a11y))
        assertEquals("$pkg/$a11y", SelfGrantPlan.mergeComponent("", pkg, a11y))
        assertEquals("$pkg/$a11y", SelfGrantPlan.mergeComponent(null, pkg, a11y))
        val foreign = "com.other/com.other.Svc\$Inner"
        val merged = SelfGrantPlan.mergeComponent(foreign + "\n", pkg, a11y)
        assertEquals("$foreign:$pkg/$a11y", merged)
        assertNull(SelfGrantPlan.mergeComponent(merged, pkg, a11y))
        // Короткая форма pkg/.Cls — тоже «уже есть».
        assertNull(SelfGrantPlan.mergeComponent("$pkg/.core.navi.NaviAccessibilityService", pkg, a11y))
    }

    @Test
    fun containsComponent() {
        assertTrue(SelfGrantPlan.containsComponent("a/b.C:$pkg/$a11y", pkg, a11y))
        assertFalse(SelfGrantPlan.containsComponent("null", pkg, a11y))
        assertFalse(SelfGrantPlan.containsComponent("$pkg/${a11y}X", pkg, a11y))
    }

    @Test
    fun shellSafety() {
        assertTrue(SelfGrantPlan.safeForShell("a/b.C\$D:e/f.G"))
        assertFalse(SelfGrantPlan.safeForShell("a/b'; rm -rf /"))
    }

    @Test
    fun outcomeParsing() {
        assertEquals(SelfGrant.Outcome.GRANTED, SelfGrantPlan.outcomeOf(0, ""))
        assertEquals(SelfGrant.Outcome.FAILED, SelfGrantPlan.outcomeOf(1, ""))
        assertEquals(
            SelfGrant.Outcome.FAILED,
            SelfGrantPlan.outcomeOf(0, "Exception occurred while executing: java.lang.SecurityException")
        )
        assertEquals(SelfGrant.Outcome.FAILED, SelfGrantPlan.outcomeOf(0, "Error: Unknown operation string: X"))
    }

    @Test
    fun summaryCounts() {
        val steps = listOf(
            SelfGrant.Step("a", SelfGrant.Outcome.GRANTED),
            SelfGrant.Step("b", SelfGrant.Outcome.ALREADY),
            SelfGrant.Step("c", SelfGrant.Outcome.ALREADY),
            SelfGrant.Step("d", SelfGrant.Outcome.FAILED, "x")
        )
        assertEquals("выдано 1, уже было 2, ошибок 1, пропущено 0", SelfGrantPlan.summary(steps))
        val r = SelfGrant.Result(steps)
        assertEquals(1, r.granted)
        assertEquals(1, r.failed)
    }

    @Test
    fun firstLine() {
        assertEquals("boom", SelfGrantPlan.firstLine("\n  boom\nmore"))
        assertEquals("exit != 0", SelfGrantPlan.firstLine(""))
    }

    /** M6: неудачный boot без ADB не запирает выдачу; время монотонное. */
    @Test
    fun nullAdbDoesNotConsumeInterval() {
        val t = SelfGrantThrottle(SelfGrant.MIN_INTERVAL_MS)
        assertTrue("первый запуск сразу после загрузки", t.allowed(5_000))
        // adb == null: ran() не вызывается (SelfGrant.run) — следующий запуск разрешён.
        assertTrue(t.allowed(6_000))
        t.ran(6_000)
        assertFalse(t.allowed(6_000 + SelfGrant.MIN_INTERVAL_MS - 1))
        assertTrue(t.allowed(6_000 + SelfGrant.MIN_INTERVAL_MS))
        val src = listOf("src/main/java", "app/src/main/java").map { java.io.File(it, "com/evolute/evodeck/core/perm/SelfGrant.kt") }
            .first { it.isFile }.readText()
        assertTrue(src.contains("if (adb != null) throttle.ran(now)"))
        assertTrue(src.contains("SystemClock.elapsedRealtime()"))
    }

    private val otherSvc = "x.y/x.y.Reader"
    private fun secure(value: String?) = "<settings version=\"2\">\n" +
        (value?.let { "<setting id=\"1\" name=\"enabled_accessibility_services\" value=\"$it\" />\n" } ?: "") +
        "<setting id=\"2\" name=\"accessibility_enabled\" value=\"1\" />\n</settings>"

    /** M7: cat убит посреди файла — это не «служб нет»; список не перезаписываем. */
    @Test
    fun truncatedSettingsXmlIsNotEmptyList() {
        val cut = secure(otherSvc).substringBefore("<setting id")
        for (xml in listOf(137 to cut, 0 to cut, 137 to secure(otherSvc))) {
            val cmds = ArrayList<String>()
            val step = SelfGrant.enableA11y(pkg, a11y, 0) { c ->
                cmds += c
                if (c.startsWith("cat ")) xml else 137 to ""
            }
            assertEquals(SelfGrant.Outcome.UNCONFIRMED, step.outcome)
            assertTrue("ничего не пишем: $cmds", cmds.none { it.startsWith("settings put") })
        }
        // XML обрезан, но живое значение есть — чужая служба сохраняется.
        var live = otherSvc
        val step = SelfGrant.enableA11y(pkg, a11y, 0) { c ->
            when {
                c.startsWith("cat ") -> 137 to cut
                c == "settings get secure accessibility_enabled" -> 0 to "1"
                c.startsWith("settings get") -> 0 to live
                else -> { live = c.substringAfter('\'').substringBefore('\''); 0 to "" }
            }
        }
        assertEquals(SelfGrant.Outcome.GRANTED, step.outcome)
        assertEquals("$otherSvc:$pkg/$a11y", live)
    }

    /** Команда «прошла», но службы в списке нет — это не GRANTED. */
    @Test
    fun a11yWithoutEffectIsNotGranted() {
        fun step(live: Pair<Int, String>) = SelfGrant.enableA11y(pkg, a11y, 0) { c ->
            if (c.startsWith("cat ")) 0 to secure(otherSvc) else if (c.startsWith("settings get")) live else 0 to ""
        }
        assertEquals(SelfGrant.Outcome.FAILED, step(0 to otherSvc).outcome)
        assertEquals(SelfGrant.Outcome.UNCONFIRMED, step(137 to "").outcome)
        assertEquals(
            "выдано 0, уже было 0, ошибок 0, пропущено 0, не подтверждено 1",
            SelfGrantPlan.summary(listOf(step(137 to "")))
        )
    }

    @Test
    fun parsesAppOpsXml() {
        val xml = """<app-ops><pkg n="com.evolute.evodeck"><uid n="10053">
            <op n="24" m="0"><st n="1" /></op>
            <op n="29"><st n="2" /></op>
        </uid></pkg><pkg n="other"><uid n="1"><op n="24" m="1" /></uid></pkg></app-ops>"""
        assertEquals("24", SelfGrantPlan.appOpNumber("SYSTEM_ALERT_WINDOW"))
        assertEquals(true, SelfGrantPlan.appOpsAllowedFromXml(xml, "com.evolute.evodeck", "24"))
        assertEquals(false, SelfGrantPlan.appOpsAllowedFromXml(xml, "com.evolute.evodeck", "29"))
        assertEquals(null, SelfGrantPlan.appOpsAllowedFromXml(xml, "com.evolute.evodeck", "11"))
        assertEquals(null, SelfGrantPlan.appOpsAllowedFromXml(xml, "absent", "24"))
    }

    @Test
    fun parsesSecureSettingsXml() {
        val xml = """<settings version="2">
            <setting id="1" name="enabled_accessibility_services" value="a/b:c/d" package="android" />
            <setting id="2" name="enabled_notification_listeners" value="x/y:z/w" />
        </settings>"""
        assertEquals("a/b:c/d", SelfGrantPlan.secureSettingFromXml(xml, "enabled_accessibility_services"))
        assertEquals("x/y:z/w", SelfGrantPlan.secureSettingFromXml(xml, "enabled_notification_listeners"))
        assertEquals(null, SelfGrantPlan.secureSettingFromXml(xml, "missing"))
    }
}
