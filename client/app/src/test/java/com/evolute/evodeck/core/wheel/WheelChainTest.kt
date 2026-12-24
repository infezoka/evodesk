package com.evolute.evodeck.core.wheel

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Цепочка «агент → сокет → сервис → детектор»: протокол, мгновенное одиночное без
 * назначенного двойного, регрессия сброса детектора на разрыве соединения и разбор
 * самопроверки.
 */
class WheelChainTest {

    private fun moduleFile(path: String): File =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    // ------------------------------------------------------------ протокол

    @Test
    fun parsesAgentGestureLine() {
        assertEquals(
            WheelProtocol.Line.Gesture(85, WheelGesture.SINGLE, 7L),
            WheelProtocol.parse("GESTURE 85 SINGLE 1734690000000 7\n")
        )
        assertEquals(
            WheelProtocol.Line.Gesture(231, WheelGesture.LONG, null),
            WheelProtocol.parse("GESTURE 231 LONG")
        )
    }

    @Test
    fun rejectsBrokenLines() {
        assertNull(WheelProtocol.parse(""))
        assertNull(WheelProtocol.parse("GESTURE"))
        assertNull(WheelProtocol.parse("GESTURE x SINGLE"))
        assertNull(WheelProtocol.parse("GESTURE 85 TRIPLE"))
        assertNull(WheelProtocol.parse("GESTURE 0 SINGLE"))
        assertNull(WheelProtocol.parse("KEY 85 0 0 0 0"))
    }

    @Test
    fun parsesPing() {
        assertEquals(WheelProtocol.Line.Ping("123"), WheelProtocol.parse("PING 123"))
    }

    // ------------------------------------------------------------ детектор

    @Test
    fun singleFiresImmediatelyWhenNoDoubleAssigned() {
        var now = 0L
        val d = WheelGestureDetector(350, waitsForDouble = { it == 85 }) { now }
        // 87: двойного нет — одиночное сразу, без окна.
        assertEquals(listOf(WheelGestureDetector.Fired(87, WheelGesture.SINGLE)), d.onGesture(87, WheelGesture.SINGLE))
        assertFalse(d.hasPending)
        // 85: двойное назначено — ждём окно.
        assertTrue(d.onGesture(85, WheelGesture.SINGLE).isEmpty())
        now += 100
        assertEquals(listOf(WheelGestureDetector.Fired(85, WheelGesture.DOUBLE)), d.onGesture(85, WheelGesture.SINGLE))
    }

    @Test
    fun immediateSingleFlushesPendingOfOtherKeyFirst() {
        val d = WheelGestureDetector(350, waitsForDouble = { it == 85 }) { 0L }
        d.onGesture(85, WheelGesture.SINGLE)
        assertEquals(
            listOf(
                WheelGestureDetector.Fired(85, WheelGesture.SINGLE),
                WheelGestureDetector.Fired(88, WheelGesture.SINGLE)
            ),
            d.onGesture(88, WheelGesture.SINGLE)
        )
    }

    @Test
    fun brokenMappingPredicateFallsBackToWaiting() {
        val d = WheelGestureDetector(350, waitsForDouble = { error("prefs") }) { 0L }
        assertTrue(d.onGesture(85, WheelGesture.SINGLE).isEmpty())
        assertTrue(d.hasPending)
    }

    /**
     * Регрессия: агент открывает новое соединение на каждое нажатие, а сервис сбрасывал
     * детектор на каждом разрыве — одиночное стиралось из окна, и работало только долгое.
     * Сброс допустим только в onDestroy.
     */
    @Test
    fun serviceDoesNotResetDetectorOnDisconnect() {
        val src = moduleFile("src/main/java/com/evolute/evodeck/core/wheel/WheelKeyService.kt").readText()
        val code = src.lines().filterNot { it.trim().startsWith("//") || it.trim().startsWith("*") }
        assertEquals(1, code.count { it.contains("detector.reset()") })
        val destroy = src.substringAfter("override fun onDestroy()").substringBefore("private fun loop()")
        assertTrue(destroy.contains("detector.reset()"))
    }

        // ------------------------------------------------------------ самопроверка

    private fun local(
        toggle: Boolean = true,
        running: Boolean = true,
        listening: Boolean = true,
        gestures: Long = 0
    ) = WheelDiagnostics.Local(
        toggleOn = toggle, serviceRunning = running, listening = listening,
        gestures = gestures, lastLine = "", lastLineAgoMs = null, lastError = "",
        canDrawOverlays = true, notificationAccess = true
    )

    private val healthyRoot = """
        enabled=on
        status=on
        marker=1234
        pid=1234
        killed=no
        agentjs=yes
        selinux=Enforcing
        ---log
        2026-12-20T10:00:00.000Z installed pid=1234 boolean=true
        2026-12-20T10:00:05.000Z key=85 SINGLE held=120ms
    """.trimIndent()

    @Test
    fun healthyChainHasNoProblem() {
        val r = WheelDiagnostics.parse(local(gestures = 1), healthyRoot)
        assertNull(r.firstProblem?.let { "${it.title}: ${it.detail}" }, r.firstProblem)
        assertEquals(2, r.agentLog.size)
    }

    @Test
    fun staleMarkerIsReported() {
        val r = WheelDiagnostics.parse(local(), healthyRoot.replace("marker=1234", "marker=999"))
        val p = r.firstProblem
        assertNotNull(p)
        assertTrue(p!!.title.contains("agent.pid"))
    }

    @Test
    fun disabledFlagIsFirstAgentProblem() {
        val r = WheelDiagnostics.parse(local(), healthyRoot.replace("enabled=on", "enabled=off"))
        assertTrue(r.firstProblem!!.title.contains("enabled"))
    }

    @Test
    fun deliveryFailureFromOldAndNewAgentLog() {
        val old = healthyRoot.replace(
            "2026-12-20T10:00:05.000Z key=85",
            "2026-12-20T10:00:05.000Z send error: java.io.IOException: Connection refused\n2026-12-20T10:00:05.001Z key=85"
        )
        assertEquals(false, WheelDiagnostics.parse(local(), old).checks.first { it.title.startsWith("Доставка") }.ok)
        val new = healthyRoot.replace("held=120ms", "held=120ms -> stock (no listener)")
        assertEquals(false, WheelDiagnostics.parse(local(), new).checks.first { it.title.startsWith("Доставка") }.ok)
    }

    @Test
    fun residentUsesEvoKeysProcessAndVersion() {
        val ok = WheelAgentSync.parseResident("m=4321 p=4321 h=EVO_KEYS_AGENT_VERSION=j6 w=EVO_KEYS_AGENT_VERSION=j6")
        assertTrue(ok.current)
        val dead = WheelAgentSync.parseResident("m=4321 p= h=EVO_KEYS_AGENT_VERSION=j6 w=EVO_KEYS_AGENT_VERSION=j6")
        assertFalse(dead.current)
        val old = WheelAgentSync.parseResident("m=4321 p=4321 h=EVO_KEYS_AGENT_VERSION=j5 w=EVO_KEYS_AGENT_VERSION=j6")
        assertFalse(old.current)
    }

    @Test
    fun noRootAndStoppedServiceAreReported() {
        val r = WheelDiagnostics.parse(local(running = false, listening = false), null)
        assertTrue(r.checks.any { it.title == "Root ADB" && it.ok == false })
        assertTrue(r.checks.any { it.title.startsWith("Приёмник") && it.ok == false })
    }

    @Test
    fun uncheckedRootIsNotAProblem() {
        val r = WheelDiagnostics.parse(local(), null, rootChecked = false)
        assertNull(r.firstProblem)
    }

    @Test
    fun installFailureIsReported() {
        val root = healthyRoot.replace("installed pid=1234 boolean=true", "install failed: ClassNotFoundException")
        val r = WheelDiagnostics.parse(local(), root)
        assertTrue(r.checks.any { it.title.startsWith("Запуск") && it.ok == false })
    }
}
