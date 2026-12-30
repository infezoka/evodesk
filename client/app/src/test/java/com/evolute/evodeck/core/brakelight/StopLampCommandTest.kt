package com.evolute.evodeck.core.brakelight

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Почему `actuator=unavailable`: ищем команду стоп-сигналов в сокращённых тестовых таблицах обеих раскладок. */
class StopLampCommandTest {

    private fun rows(fw: String) = StopLampCommandTest::class.java.getResource("/compat/props-$fw.txt")!!.readText().lines()
        .filter { it.startsWith("0x") }.map { it.split(' ') }

    private fun names(fw: String) = rows(fw).associate { it[0] to it[2] }
    private fun access(fw: String) = rows(fw).associate { it[0] to it[1].toInt() }

    @Test
    fun noFirmwareHasStopLampCommand() {
        for (fw in listOf("251231", "260717")) {
            assertEquals(fw, emptyList<String>(), StopLampCommand.candidates(names(fw), access(fw)))
            val commands = access(fw).count { it.value and 2 != 0 }
            val why = StopLampCommand.why(names(fw), access(fw))
            assertTrue(why, why.contains("команд $commands, для стоп-сигналов ни одной"))
        }
    }

    @Test
    fun readableWarningsAreNotCommandsAndNewNameIsOnlyReported() {
        val names = mapOf("0x1" to "LAMP_BRAKE_SYSTEM_WARNING", "0x2" to "IC_BRAKEOILLVLOWWARNING", "0x3" to "IVI_STOPLAMPSET")
        assertTrue(StopLampCommand.candidates(names, mapOf("0x1" to 1, "0x2" to 2)).isEmpty())
        val access = mapOf("0x1" to 1, "0x2" to 2, "0x3" to 2)
        assertEquals(listOf("IVI_STOPLAMPSET (0x3)"), StopLampCommand.candidates(names, access))
        assertTrue(StopLampCommand.why(names, access).endsWith("не изучена, не отправляем"))
        assertTrue(StopLampCommand.why(emptyMap(), emptyMap()).contains("ещё не прочитана"))
    }

    private fun snap(s: BrakeLightSettings, a: BrakeLightActuator) = RegenBrakeLightController(s, a).snapshot()

    @Test
    fun journalAndCardNameTheReasonEvenWhenOff() {
        val why = StopLampCommand.why(names("260717"), access("260717"))
        val off = snap(BrakeLightSettings(), UnavailableActuator { why })
        assertEquals(
            "Стопы при рекуперации: выключены, лампами не управляем — $why [master=false actuator=unavailable policy=R13H_STRICT]",
            BrakeLightRuntime.describe(off)
        )
        val st = BrakeLightStatus.of(off)
        assertEquals(AutoStopKind.OFF, st.kind)
        assertEquals("Стопы при рекуперации: выкл., на этой машине недоступны", st.line)
        assertEquals(why, st.detail)
        assertNull(st.clusterNote)

        val on = snap(BrakeLightSettings(master = true), UnavailableActuator { why })
        assertEquals(AutoStopKind.UNAVAILABLE, BrakeLightStatus.of(on).kind)
        assertEquals(why, BrakeLightStatus.of(on).detail)

        val dry = snap(BrakeLightSettings(master = true, dryRun = true), DryRunActuator())
        assertNull(dry.unavailable)
        assertTrue(BrakeLightRuntime.describe(dry).contains("включены, проверка без ламп"))
    }

    /** Новая причина не открывает новый путь: реального актуатора в сборке по-прежнему нет. */
    @Test
    fun noRealActuatorInTheBuild() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val dir = File(root, "com/evolute/evodeck/core/brakelight")
        for (f in dir.listFiles()!!) {
            val code = f.readText()
            assertFalse(f.name, Regex("isReal\\s*(: Boolean)?\\s*=\\s*true").containsMatchIn(code))
            for (bad in listOf("CarServeLink", "HvacDaemon", "PlatformAdapterClient", "SelinuxWindow", "import com.evolute.evodeck.core.Adb")) {
                assertFalse("${f.name}: $bad", code.contains(bad))
            }
        }
    }
}
