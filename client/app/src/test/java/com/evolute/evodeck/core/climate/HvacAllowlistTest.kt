package com.evolute.evodeck.core.climate

import com.evolute.evodeck.core.steering.SteeringHeat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Демон климата пишет только ID из своего белого списка: команда приложения вне списка получает
 * `property not allowed` (так было с обогревом руля в 1.103). Сверяем список с кодом приложения.
 */
class HvacAllowlistTest {

    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "native/src").isDirectory }
    private val java = File(root, "native/src/EvoHvacDaemon.java").readText()
    private val allowed = Regex("0x[0-9a-f]{8}").findAll(
        java.substringAfter("int[] ALLOWED = {").substringBefore("};")
    ).map { it.value }.toSet()

    @Test
    fun steeringHeatIsAllowed() = assertTrue(SteeringHeat.COMMAND_ID in allowed)

    /** Все строки `s 0x…`/`p 0x…`, которые приложение собирает из констант команд. */
    @Test
    fun everyCommandIdInCodeIsAllowed() {
        val dir = listOf("src/main/java", "app/src/main/java").map { File(it, "com/evolute/evodeck") }.first { it.isDirectory }
        val used = listOf(
            "core/seat/SeatCommands.kt" to Regex("0x214002[89ab][0-9a-f]"),
            "core/steering/SteeringHeat.kt" to Regex("COMMAND_ID = \"(0x[0-9a-f]{8})\""),
            "core/climate/CarPropClimateTransport.kt" to Regex("const val \\w*KEY\\w* = \"(0x[0-9a-f]{8})\""),
            "scenario/FeatureCatalog.kt" to Regex("\"[sp] (0x[0-9a-f]{8})")
        ).flatMap { (f, re) ->
            re.findAll(File(dir, f).readText()).map { m -> m.groupValues.last() }.toList()
        }.toSet()
        assertTrue("нашли команды: $used", used.size >= 10)
        assertEquals("нет в ALLOWED демона", emptySet<String>(), used - allowed)
    }

    @Test
    fun versionsMatch() =
        assertEquals(HvacDaemon.DAEMON_VERSION, Regex("DAEMON_VERSION = (\\d+);").find(java)!!.groupValues[1])
}
