package com.evolute.evodeck.core.fogbrake

import com.evolute.evodeck.core.compat.CarIds
import com.evolute.evodeck.core.compat.Names260717
import com.evolute.evodeck.core.compat.WriteGate
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Что карточка ПТФ говорит, когда команда закрыта или моста нет. */
class FogBrakeStatusTest {

    @Before
    @After
    fun reset() {
        WriteGate.resetForTest()
        CarIds.resetForTest()
    }

    private class Lamp(override val isAvailable: Boolean, override val whyUnavailable: String? = null) : FogLampActuator {
        override val id = "test"
        override fun set(on: Boolean) = error("команд быть не должно")
        override fun ping() = Unit
    }

    private fun snap(lamp: FogLampActuator, master: Boolean = true): FogBrakeSnapshot =
        FogBrakeController(FogBrakeSettings(master = master), lamp).apply { onTick(100) }.snapshot()

    @Test
    fun otherFirmwareIsNamedBeforeAndAfterTurningOn() {
        WriteGate.onNames(Names260717.TABLE)
        val block = FogBlock.of(learned = false, refusal = WriteGate.refusal())!!
        assertEquals("закрыто, другая прошивка", block.short)
        assertTrue(block.detail.contains("Проверить команду"))

        val off = FogBrakeStatus.disabled(block)
        assertEquals(FogStatusKind.DISABLED, off.kind)
        assertEquals("ПТФ-стоп: выкл. · закрыто, другая прошивка", off.line)
        assertNull("на приборке о выключенном молчим", off.clusterNote)

        val on = FogBrakeStatus.of(snap(Lamp(false)), block)
        assertEquals(FogStatusKind.BLOCKED, on.kind)
        assertFalse("«активно» не пишем", on.kind.working)
        assertEquals("ПТФ-стоп: закрыто", on.clusterNote)
        assertEquals(block.detail, on.detail)
    }

    @Test
    fun learnedCommandOpensAndUnknownFirmwareWaits() {
        assertNull("проверенная на машине команда", FogBlock.of(learned = true, refusal = WriteGate.OTHER))
        assertNull("251231", FogBlock.of(learned = false, refusal = null))
        assertEquals("прошивка ещё не проверена", FogBlock.of(false, WriteGate.UNKNOWN)!!.short)
        assertTrue(FogBlock.of(false, WriteGate.OTHER, "прошивка сменилась")!!.detail.startsWith("Проверенная команда не действует: прошивка сменилась."))
        assertEquals(FogBrakeStatus.DISABLED, FogBrakeStatus.disabled(null))
    }

    /** Тест лампы при закрытой команде показывает, где открыть доступ, а не сырой текст WriteGate. */
    @Test
    fun testPulseExplainsWhereToOpenTheCommand() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val pulse = File(root, "com/evolute/evodeck/core/fogbrake/FogBrakeRuntime.kt").readText()
            .substringAfter("fun testPulse(").substringBefore("private fun stopSession")
        assertTrue("подсказка из FogBlock", pulse.contains("blockOf(cmd)?.detail"))
    }

    @Test
    fun faultShowsItsReason() {
        val down = FogBrakeStatus.of(snap(Lamp(false, "evo.dex не готов: ADB не передал файл")))
        assertEquals(FogStatusKind.FAULT, down.kind)
        assertEquals("ПТФ-стоп: нет связи", down.line)
        assertEquals("evo.dex не готов: ADB не передал файл", down.detail)
        assertEquals("связь поднимается секунды — это не ошибка", "ПТФ-стоп: нет связи", down.clusterNote)
        val failed = FogBrakeStatus.of(snap(Lamp(false)).copy(linked = true, reason = "Watchdog выключил ПТФ"))
        assertEquals("ПТФ-стоп: сбой", failed.line)
        assertEquals("ПТФ-стоп: сбой", failed.clusterNote)
        assertEquals("ПТФ-стоп: защита", FogBrakeStatus.of(snap(Lamp(true)).copy(tripped = true)).clusterNote)
        assertEquals(FogStatusKind.DISABLED, FogBrakeStatus.of(snap(Lamp(false), master = false), null).kind)
    }

    /** Закрытая команда: ни ADB, ни `EvoCar serve`, ни окна SELinux. Открывать её рантайм не умеет. */
    @Test
    fun blockedRuntimeDoesNotStartTheBridge() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        fun src(n: String) = File(root, "com/evolute/evodeck/core/fogbrake/$n").readText()
        val loop = src("FogBrakeRuntime.kt").substringAfter("private suspend fun superviseBridge(")
        val gate = loop.indexOf("if (closed != null) {")
        assertTrue("проверка до моста", gate in 0 until loop.indexOf("CarServeLink("))
        assertTrue(loop.substring(gate, loop.indexOf("CarServeLink(")).contains("continue"))
        val link = src("CarServeLink.kt")
        val dex = link.indexOf("port.dexRefusal()?.let")
        assertTrue("без целого evo.dex ни окна, ни serve", dex in 0 until link.indexOf("window = port.window()"))
        assertTrue(link.substring(dex, link.indexOf("window = port.window()")).contains("return@Thread"))
        assertTrue("предохранитель перед самой отправкой остался", link.substringAfter("fun set(on: Boolean) {").take(300).contains("WriteGate.refusal()"))
    }
}
