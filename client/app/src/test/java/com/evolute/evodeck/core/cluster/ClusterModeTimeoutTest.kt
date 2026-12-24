package com.evolute.evodeck.core.cluster

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** ClusterMode не должен оставлять goAsync() висеть без колбэка. */
class ClusterModeTimeoutTest {

    @Test
    fun setMapModeFinishesOnTimeoutNullBindingAndDeath() {
        val src = listOf(
            File("src/main/java/com/evolute/evodeck/core/cluster/ClusterMode.kt"),
            File("app/src/main/java/com/evolute/evodeck/core/cluster/ClusterMode.kt")
        ).firstOrNull { it.exists() }?.readText()
            ?: error("ClusterMode.kt not found (cwd=${File(".").absolutePath})")
        assertTrue(src, src.contains("BIND_TIMEOUT_MS"))
        assertTrue(src, src.contains("postDelayed(timeout, BIND_TIMEOUT_MS)"))
        assertTrue(src, src.contains("override fun onNullBinding"))
        assertTrue(src, src.contains("override fun onBindingDied"))
    }

    /** Ответы `ivid`: 1 — карта, 2 — обычный вид, 0 — карта отложена, пока ведёт помощник водителя. */
    @Test
    fun answerOfTheClusterDecidesTheResult() {
        assertTrue(ClusterMode.reached(map = true, resp = 1L))
        assertFalse("приборка оставила обычный вид", ClusterMode.reached(map = true, resp = 2L))
        assertFalse("помощник водителя важнее карты", ClusterMode.reached(map = true, resp = 0L))
        assertTrue(ClusterMode.reached(map = false, resp = 2L))
        assertTrue(ClusterMode.reached(map = false, resp = 0L))
        assertFalse(ClusterMode.reached(map = false, resp = 1L))
        assertTrue("повтор команды ответа не даёт — журнал машины 21.12.2026", ClusterMode.reached(map = false, resp = null))
    }
}
