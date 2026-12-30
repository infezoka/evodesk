package com.evolute.evodeck.core.perm

import com.evolute.evodeck.core.perm.PermissionManager.Kind
import com.evolute.evodeck.core.perm.PermissionManager.Report
import com.evolute.evodeck.core.perm.PermissionManager.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Чистая логика PermissionManager: парсеры вывода ADB на фикстурах Android 11
 * и фильтрация плана. Android-классы не нужны.
 */
class PermissionManagerTest {

    // ------------------------------------------------------ am get-current-user

    @Test
    fun currentUserParsesPlainNumber() {
        assertEquals(0, Perms.parseCurrentUser("0"))
        assertEquals(0, Perms.parseCurrentUser("0\n"))
        assertEquals(10, Perms.parseCurrentUser("10\n"))
    }

    @Test
    fun currentUserParsesLabeledOutput() {
        assertEquals(0, Perms.parseCurrentUser("Current user: 0\n"))
        assertEquals(3, Perms.parseCurrentUser("  Current user: 3  "))
    }

    @Test
    fun currentUserFallsBackToZero() {
        assertEquals(0, Perms.parseCurrentUser(""))
        assertEquals(0, Perms.parseCurrentUser("error: no devices"))
        assertEquals(0, Perms.parseCurrentUser("-1"))
    }

    // ------------------------------------------------- dumpsys package (Android 11)

    private val DUMPSYS = """
        Packages:
          Package [com.example.app] (8f3a1c2):
            userId=10123
            pkg=Package{9b1c0 com.example.app}
            codePath=/data/app/~~aaa/com.example.app-bbb==
            versionCode=42 minSdk=26 targetSdk=30
            flags=[ HAS_CODE ALLOW_CLEAR_USER_DATA ]
            dataDir=/data/user/0/com.example.app
            install permissions:
              android.permission.INTERNET: granted=true
              android.permission.FOREGROUND_SERVICE: granted=true
              android.permission.PACKAGE_USAGE_STATS: granted=true
              android.permission.WRITE_SETTINGS: granted=true
            User 0: ceDataInode=32768 installed=true hidden=false suspended=false stopped=false notLaunched=false enabled=0
              gids=[3003]
              runtime permissions:
                android.permission.ACCESS_BACKGROUND_LOCATION: granted=true, flags=[ USER_SET|USER_SENSITIVE_WHEN_GRANTED]
                android.permission.ACCESS_FINE_LOCATION: granted=true, flags=[ USER_SET]
                android.permission.CAMERA: granted=false, flags=[ USER_SENSITIVE_WHEN_DENIED]
                android.permission.READ_PHONE_STATE: granted=false, flags=[]
              restricted permissions:
                android.permission.READ_SMS: granted=false
            User 10: ceDataInode=0 installed=true hidden=false suspended=false stopped=false notLaunched=false enabled=0
              gids=[]
              runtime permissions:
                android.permission.CAMERA: granted=true, flags=[ USER_SET]
        """.trimIndent()

    @Test
    fun dumpsysParsesCurrentUserRuntimeOnly() {
        val m = Perms.parseDumpsysPermissions(DUMPSYS, 0)
        // В блоке User 0 камера запрещена — тест ловит подмену пользователя.
        assertEquals(false, m["android.permission.CAMERA"])
        assertEquals(true, m["android.permission.ACCESS_FINE_LOCATION"])
        assertEquals(true, m["android.permission.ACCESS_BACKGROUND_LOCATION"])
        assertEquals(false, m["android.permission.READ_PHONE_STATE"])
    }

    @Test
    fun dumpsysIgnoresInstallAndRestrictedPermissions() {
        val m = Perms.parseDumpsysPermissions(DUMPSYS, 0)
        assertFalse(m.containsKey("android.permission.INTERNET"))
        assertFalse(m.containsKey("android.permission.FOREGROUND_SERVICE"))
        assertFalse(m.containsKey("android.permission.PACKAGE_USAGE_STATS"))
        assertFalse(m.containsKey("android.permission.READ_SMS"))
    }

    @Test
    fun dumpsysPicksRequestedUser() {
        val m = Perms.parseDumpsysPermissions(DUMPSYS, 10)
        assertEquals(1, m.size)
        assertEquals(true, m["android.permission.CAMERA"])
    }

    @Test
    fun dumpsysUnknownUserGivesEmptyMap() {
        assertTrue(Perms.parseDumpsysPermissions(DUMPSYS, 7).isEmpty())
    }

    @Test
    fun dumpsysWithoutUserBlockIsReadAsIs() {
        val legacy = """
            runtime permissions:
              android.permission.CAMERA: granted=true, flags=[]
              android.permission.RECORD_AUDIO: granted=false, flags=[]
            install permissions:
              android.permission.INTERNET: granted=true
        """.trimIndent()
        val m = Perms.parseDumpsysPermissions(legacy, 0)
        assertEquals(mapOf("android.permission.CAMERA" to true, "android.permission.RECORD_AUDIO" to false), m)
    }

    @Test
    fun dumpsysEmptyOutputIsSafe() {
        assertTrue(Perms.parseDumpsysPermissions("", 0).isEmpty())
    }

    // ----------------------------------------------------- appops get (Android 11)

    private val APPOPS = """
        SYSTEM_ALERT_WINDOW: allow
        MANAGE_EXTERNAL_STORAGE: deny
        POST_NOTIFICATION: default
        Uid mode: COARSE_LOCATION: allow
        Uid mode: GET_USAGE_STATS: allow
        Fine location:
        	COARSE_LOCATION: allow; time=+1h2m3s4ms ago; duration=+5ms
        	FINE_LOCATION: ignore
        """.trimIndent()

    @Test
    fun appOpsParsesPackageModes() {
        val m = Perms.parseAppOps(APPOPS)
        assertEquals("allow", m["SYSTEM_ALERT_WINDOW"])
        assertEquals("deny", m["MANAGE_EXTERNAL_STORAGE"])
        assertEquals("default", m["POST_NOTIFICATION"])
    }

    @Test
    fun appOpsParsesUidModeAndNestedLines() {
        val m = Perms.parseAppOps(APPOPS)
        assertEquals("allow", m["GET_USAGE_STATS"])
        assertEquals("allow", m["COARSE_LOCATION"])
        assertEquals("ignore", m["FINE_LOCATION"])
    }

    @Test
    fun appOpsUidModeWinsOverPackageMode() {
        val m = Perms.parseAppOps(
            "SYSTEM_ALERT_WINDOW: allow\nUid mode: SYSTEM_ALERT_WINDOW: ignore\n"
        )
        assertEquals("ignore", m["SYSTEM_ALERT_WINDOW"])
    }

    @Test
    fun appOpsIgnoresNoise() {
        val m = Perms.parseAppOps("Package com.example.app:\nNo operations.\n")
        assertTrue(m.isEmpty())
    }

    @Test
    fun appOpStateMapsModes() {
        assertEquals(State.GRANTED, Perms.appOpState("allow"))
        assertEquals(State.DENIED, Perms.appOpState("deny"))
        assertEquals(State.DENIED, Perms.appOpState("ignore"))
        assertEquals(State.DENIED, Perms.appOpState("default"))
        assertEquals(State.DENIED, Perms.appOpState("foreground"))
        assertEquals(State.UNKNOWN, Perms.appOpState("что-то"))
    }

    @Test
    fun appOpMissingAfterResetIsDefaultNotUnknown() {
        // Откат: `appops set ... default` — операция без истории пропадает из `appops get`.
        val after = Perms.parseAppOps("Uid mode: COARSE_LOCATION: ignore\nCAMERA: allow")
        assertEquals(State.DENIED, Perms.appOpStateOrDefault(after, true, "SYSTEM_ALERT_WINDOW"))
        assertEquals(State.DENIED, Perms.appOpStateOrDefault(emptyMap(), true, "MANAGE_EXTERNAL_STORAGE"))
        // Есть в выводе — берём режим как есть.
        assertEquals(State.GRANTED, Perms.appOpStateOrDefault(after, true, "CAMERA"))
        assertEquals(State.DENIED, Perms.appOpStateOrDefault(after, true, "COARSE_LOCATION"))
        // Снимок не прочитан — честное «неизвестно».
        assertEquals(State.UNKNOWN, Perms.appOpStateOrDefault(emptyMap(), false, "SYSTEM_ALERT_WINDOW"))
    }

    // -------------------------------------------------- deviceidle whitelist

    private val WHITELIST = """
        system-excidle,com.android.providers.downloads,1000
        system,com.android.shell,2000
        user,com.example.app,10123
    """.trimIndent()

    @Test
    fun whitelistFindsExactPackage() {
        assertTrue(Perms.parseWhitelist(WHITELIST, "com.example.app"))
    }

    @Test
    fun whitelistDoesNotMatchPrefixOrNeighbour() {
        assertFalse(Perms.parseWhitelist(WHITELIST, "com.example.ap"))
        assertFalse(Perms.parseWhitelist(WHITELIST, "com.example.app2"))
        assertFalse(Perms.parseWhitelist("", "com.example.app"))
    }

    // ---------------------------------------------------- resolve-activity

    @Test
    fun resolveActivityTakesLastComponent() {
        val out = """
            priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true
            com.example.app/.MainActivity
        """.trimIndent()
        assertEquals("com.example.app/.MainActivity", Perms.parseResolveActivity(out))
    }

    @Test
    fun resolveActivityFullClassNameAndNoMatch() {
        assertEquals(
            "com.example.app/com.example.app.ui.Main",
            Perms.parseResolveActivity("com.example.app/com.example.app.ui.Main\n")
        )
        assertNull(Perms.parseResolveActivity("No activity found\n"))
    }

    // --------------------------------------------------------- фильтр плана

    private val DANGEROUS = Perms.PROTECTION_DANGEROUS
    private val SIGNATURE = 2
    private val NORMAL = 0

    @Test
    fun filterPlanKeepsOnlyDangerous() {
        val requested = listOf(
            "android.permission.CAMERA",
            "android.permission.INTERNET",
            "android.permission.READ_CONTACTS",
            "android.permission.BIND_ACCESSIBILITY_SERVICE"
        )
        val protection = mapOf(
            "android.permission.CAMERA" to DANGEROUS,
            "android.permission.INTERNET" to NORMAL,
            "android.permission.READ_CONTACTS" to DANGEROUS,
            "android.permission.BIND_ACCESSIBILITY_SERVICE" to SIGNATURE
        )
        val plan = Perms.filterPlan(requested, protection, sdk = 30)
        assertEquals(
            listOf("android.permission.CAMERA", "android.permission.READ_CONTACTS"),
            plan.map { it.permission }
        )
        assertTrue(plan.all { it.state == State.UNKNOWN })
    }

    @Test
    fun filterPlanSkipsPermissionUnknownToSdk() {
        val plan = Perms.filterPlan(
            listOf("android.permission.SOME_VENDOR_THING"),
            mapOf("android.permission.SOME_VENDOR_THING" to null),
            sdk = 30
        )
        assertEquals(1, plan.size)
        assertEquals(State.SKIPPED, plan[0].state)
        assertTrue(plan[0].detail.contains("SDK 30"))
    }

    @Test
    fun filterPlanSkipsPostNotificationsBelowApi33() {
        val prot = mapOf("android.permission.POST_NOTIFICATIONS" to DANGEROUS)
        val on30 = Perms.filterPlan(listOf("android.permission.POST_NOTIFICATIONS"), prot, sdk = 30)
        assertEquals(State.SKIPPED, on30.single().state)
        assertTrue(on30.single().detail.contains("33"))

        val on33 = Perms.filterPlan(listOf("android.permission.POST_NOTIFICATIONS"), prot, sdk = 33)
        assertEquals(State.UNKNOWN, on33.single().state)
    }

    @Test
    fun filterPlanSkipsBackgroundLocationBelowApi29() {
        val prot = mapOf("android.permission.ACCESS_BACKGROUND_LOCATION" to DANGEROUS)
        assertEquals(
            State.SKIPPED,
            Perms.filterPlan(listOf("android.permission.ACCESS_BACKGROUND_LOCATION"), prot, sdk = 28).single().state
        )
        assertEquals(
            State.UNKNOWN,
            Perms.filterPlan(listOf("android.permission.ACCESS_BACKGROUND_LOCATION"), prot, sdk = 30).single().state
        )
    }

    @Test
    fun filterPlanExcludesSpecialAppOps() {
        val requested = listOf(
            "android.permission.SYSTEM_ALERT_WINDOW",
            "android.permission.PACKAGE_USAGE_STATS"
        )
        // Защита у них не dangerous, но проверяем и явное исключение.
        val prot = mapOf(
            "android.permission.SYSTEM_ALERT_WINDOW" to DANGEROUS,
            "android.permission.PACKAGE_USAGE_STATS" to DANGEROUS
        )
        val plan = Perms.filterPlan(
            requested, prot, sdk = 30,
            specials = setOf(
                "android.permission.SYSTEM_ALERT_WINDOW",
                "android.permission.PACKAGE_USAGE_STATS"
            )
        )
        assertTrue(plan.isEmpty())
    }

    @Test
    fun filterPlanIsDeterministic() {
        val requested = listOf(
            "android.permission.RECORD_AUDIO",
            "android.permission.CAMERA",
            "android.permission.CAMERA"
        )
        val prot = mapOf(
            "android.permission.RECORD_AUDIO" to DANGEROUS,
            "android.permission.CAMERA" to DANGEROUS
        )
        val plan = Perms.filterPlan(requested, prot, sdk = 30)
        assertEquals(
            listOf("android.permission.CAMERA", "android.permission.RECORD_AUDIO"),
            plan.map { it.permission }
        )
    }

    // ------------------------------------------------------- порядок выдачи

    @Test
    fun orderRuntimePutsLocationFirstThenBackground() {
        val ordered = Perms.orderRuntime(
            listOf(
                "android.permission.POST_NOTIFICATIONS",
                "android.permission.ACCESS_BACKGROUND_LOCATION",
                "android.permission.CAMERA",
                "android.permission.ACCESS_COARSE_LOCATION",
                "android.permission.ACCESS_FINE_LOCATION"
            )
        )
        assertEquals(
            listOf(
                "android.permission.ACCESS_FINE_LOCATION",
                "android.permission.ACCESS_COARSE_LOCATION",
                "android.permission.ACCESS_BACKGROUND_LOCATION",
                "android.permission.CAMERA",
                "android.permission.POST_NOTIFICATIONS"
            ),
            ordered
        )
    }

    @Test
    fun orderRuntimeWithoutLocationKeepsAlphabetical() {
        assertEquals(
            listOf("android.permission.CAMERA", "android.permission.RECORD_AUDIO"),
            Perms.orderRuntime(listOf("android.permission.RECORD_AUDIO", "android.permission.CAMERA"))
        )
        assertTrue(Perms.orderRuntime(emptyList()).isEmpty())
    }

    // ---------------------------------------------------------------- Report

    private fun item(key: String, state: State, kind: Kind = Kind.RUNTIME) =
        PermissionManager.Item(key, key, kind, true, state)

    @Test
    fun reportSummaryCounts() {
        val r = Report(
            pkg = "com.example.app",
            user = 0,
            items = listOf(
                item("android.permission.CAMERA", State.GRANTED),
                item("android.permission.RECORD_AUDIO", State.DENIED),
                item(PermissionManager.KEY_IDLE, State.SKIPPED, Kind.IDLE)
            ),
            granted = 1,
            skipped = 1,
            failures = 1
        )
        assertEquals("выдано 1, пропущено 1, ошибок 1", r.summary())
        assertFalse(r.ok)
    }

    @Test
    fun reportOkWhenNoFailures() {
        val r = Report("pkg", 0, emptyList(), granted = 2, skipped = 1, failures = 0)
        assertTrue(r.ok)
        assertEquals("выдано 2, пропущено 1, ошибок 0", r.summary())
    }
}
