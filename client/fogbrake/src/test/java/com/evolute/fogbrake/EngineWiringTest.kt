package com.evolute.fogbrake

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Обвязка Android-части (сервис, мост, движок) — проверка по исходникам, как в
 * SleepWiringTest: Service/Context/dadb в JVM-тесте не запустить, а логика вынесена
 * в чистые функции (см. engine/EngineRules.kt, SerialWriter, DecisionLog).
 */
class EngineWiringTest {

    private val root: File =
        listOf(File("src/main/java"), File("fogbrake/src/main/java")).firstOrNull { it.exists() }
            ?: error("не найден src/main/java (cwd=${File(".").absolutePath})")

    private fun code(rel: String): String =
        File(root, rel).readText().lineSequence().map { it.substringBefore("//") }.joinToString("\n")

    @Test
    fun serviceStopsItselfWhenAutomationIsOff() {
        val svc = code("com/evolute/fogbrake/FogBrakeService.kt")
        val cmd = svc.substringAfter("fun onStartCommand(").substringBefore("override fun onDestroy")
        assertTrue(cmd.contains("if (!FogBrakeEngine.start(this))"))
        assertEquals("stopSelf и при ACTION_STOP, и при выключенной автоматике", 2, Regex("stopSelf\\(").findAll(cmd).count())
        assertTrue(cmd.contains("stopSelf(startId)"))
        assertTrue(svc.contains("notificationTexts(FogBrakeEngine.status)"))
    }

    @Test
    fun bridgeWritesNeverRunOnCallerThread() {
        val link = code("com/evolute/fogbrake/CarLink.kt")
        val writes = Regex("\\b(st|s)\\.write\\(").findAll(link).map { it.range.first }.toList()
        assertTrue(writes.size >= 5)
        for (pos in writes) {
            val before = link.substring(0, pos)
            val queued = maxOf(before.lastIndexOf("writer.post {"), before.lastIndexOf("writer.close {"))
            val fn = before.lastIndexOf("fun ")
            assertTrue("запись в сокет вне очереди: ${link.substring(pos, pos + 30)}", queued > fn)
        }
        assertFalse(link.contains("writeLock"))
        assertTrue("кадры после stop() не доставляются", link.contains("if (stopping) return"))
    }

    @Test
    fun engineKeepsDebtAndParsesEvents() {
        val eng = code("com/evolute/fogbrake/FogBrakeEngine.kt")
        assertTrue(eng.contains("beamDebtToPersist(snap, persistedBeam, persistedTrip)"))
        assertTrue(eng.contains("BridgeEvent.parse(line, CarLink.FOG_ID)"))
        assertFalse("EVOCAR_SET без проверки id", eng.contains("startsWith(\"EVOCAR_SET\")"))
        assertTrue(eng.contains("ownLampAfterRestart("))
        assertTrue("сторож получает остаток попыток", eng.contains("startInternal(app, left)"))
        assertFalse(eng.contains("repeat(4)"))
    }
}
