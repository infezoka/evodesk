package com.evolute.evodeck.api

import com.evolute.evodeck.feature.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Внешний API: только TOGGLE, применение через CapabilityExecutor и commit prefs. */
class ApiToggleTest {

    private fun src(path: String): String =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }?.readText()
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    @Test
    fun onlyTogglesAreAccepted() {
        val recent = apiToggleFeature("firmware_logs")!!
        assertEquals(Kind.TOGGLE, recent.kind)
        assertNull(apiToggleFeature("maps_restart")) // ACTION
        assertNull(apiToggleFeature("split_screen")) // SOON
        assertNull(apiToggleFeature("no_such"))
        assertNull(apiToggleFeature(null))
    }

    @Test
    fun receiverAppliesThroughExecutorAndCommitsPrefs() {
        val api = src("src/main/java/com/evolute/evodeck/api/EvoApiReceiver.kt")
        assertTrue(api, api.contains("CapabilityExecutor.apply(ctx, feature, on, source = \"api\")"))
        assertTrue(api, api.contains("val key = \"f_\${feature.id}\"") && api.contains("putBoolean(key, on).commit()"))
        assertTrue(api, api.contains("apiToggleFeature"))
    }

    @Test
    fun dashboardRollsBackFailedToggleInPrefs() {
        val dash = src("src/main/java/com/evolute/evodeck/DashboardActivity.kt")
        assertTrue(dash.contains("failedToggleState(on)"))
        assertTrue(dash.contains("putBoolean(\"f_\${feature.id}\", old).apply()"))
    }

    @Test
    fun applierRejectsEmptyScript() {
        val applier = src("src/main/java/com/evolute/evodeck/core/Applier.kt")
        assertTrue(applier.contains("у фичи нет apply-скрипта"))
        val adbShell = src("src/main/java/com/evolute/evodeck/core/AdbShell.kt")
        assertTrue(adbShell.contains("if (res.exitCode != 0)"))
    }
}
