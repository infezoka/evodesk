package com.evolute.evodeck.scenario

import com.evolute.evodeck.core.VehicleGateway
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Карта значений рантайма сценариев: каждый сигнал каталога доступен и коротким ключом,
 * и propId. Редактор пишет в триггер ключ (`doorLock`), а сигналы без поля в State
 * приходят только сырым propId — раньше такие триггеры не срабатывали никогда.
 */
class ScenarioSignalValuesTest {

    private fun state(vararg raw: Pair<String, Double>, speed: Int? = null) =
        VehicleGateway.State(speedKmh = speed, raw = raw.toMap())

    @Test
    fun rawOnlySignalsGetCatalogKey() {
        val v = ScenarioRuntime.signalValues(
            state("0x2140045a" to 2.0, "0x21400248" to 1.0, "0x214004bc" to 0.0, "0x2140dead" to 5.0)
        )
        assertEquals(2.0, v.getValue("doorLock"), 0.0)
        assertEquals(1.0, v.getValue("drSeatMass"), 0.0)
        assertEquals(0.0, v.getValue("climateAc"), 0.0)
        // propId остаются: условия готовых сценариев адресуют сигнал так.
        assertEquals(2.0, v.getValue("0x2140045a"), 0.0)
        // Чужие propId не получают выдуманных ключей.
        assertEquals(5.0, v.getValue("0x2140dead"), 0.0)
    }

    @Test
    fun gatewayKeysAreNotOverriddenByRaw() {
        // speedKmh уже отфильтрован диапазоном; сырое значение не подменяет ключ.
        val v = ScenarioRuntime.signalValues(state("0x214028c2" to 9_999.0, speed = 42))
        assertEquals(42.0, v.getValue("speed"), 0.0)
        assertEquals(9_999.0, v.getValue("0x214028c2"), 0.0)
        // Нет данных — NaN (движок такие значения отбрасывает), без подмены сырым.
        val empty = ScenarioRuntime.signalValues(state("0x214028c2" to 9_999.0))
        assertTrue(empty.getValue("speed").isNaN())
        assertTrue(empty.getValue("fuel").isNaN())
    }

    @Test
    fun keyTriggerOnRawOnlySignalFires() {
        val lock = Rule(
            "lock", "Замок", true,
            listOf(Trigger.Change("doorLock", 1.0, from = 2.0)), emptyList(),
            listOf(Action.Notify("сел в машину")), 0L, 0
        )
        val seat = Rule(
            "seat", "Сиденье", true,
            listOf(Trigger.Threshold("drSeatMass", CmpOp.GT, 0.5)), emptyList(),
            listOf(Action.Notify("водитель")), 0L, 0
        )
        val e = ScenarioEngine()
        assertEquals(emptyMap<String, List<String>>(), e.setRules(listOf(lock, seat)))

        val armed = ScenarioRuntime.signalValues(state("0x2140045a" to 2.0, "0x21400248" to 0.0))
        assertTrue(e.tick(0, armed).isEmpty())
        val done = e.tick(1_000, ScenarioRuntime.signalValues(state("0x2140045a" to 1.0, "0x21400248" to 1.0)))
        assertEquals(listOf("lock: Notify(сел в машину)", "seat: Notify(водитель)"), done)
    }

    @Test
    fun withoutAliasKeyTriggerStillFires() {
        // С аудита 21.12 триггер читает сигнал через readSignal (как условия): карта без
        // копии под ключом (сухой прогон, тесты) больше не делает триггер «немым».
        val rule = Rule(
            "lock", "Замок", true, listOf(Trigger.Change("doorLock", 1.0)), emptyList(),
            listOf(Action.Notify("x")), 0L, 0
        )
        val e = ScenarioEngine().also { it.setRules(listOf(rule)) }
        e.tick(0, mapOf("0x2140045a" to 2.0))
        assertEquals(listOf("lock: Notify(x)"), e.tick(1_000, mapOf("0x2140045a" to 1.0)))
    }

    /** Улица и пыль: без верного флага или вне диапазона правило видит «нет данных», и по ключу, и по номеру. */
    @Test
    fun airSignalsRespectValidFlag() {
        fun values(raw: String) = ScenarioRuntime.signalValues(com.evolute.evodeck.core.VehicleGateway.parseLine("EVOCAR_T t=1 $raw"))
        val ok = values("0x2160049b=-7.5 0x2140049c=0 0x214004bf=80 0x214004c0=0")
        assertEquals(-7.5, ok.getValue("outsideTemp"), 0.0)
        assertEquals(80.0, ok.getValue("pm25Cabin"), 0.0)
        for (bad in listOf("0x2160049b=-7.5 0x2140049c=1 0x214004bf=80 0x214004c0=1", "0x2160049b=-7.5 0x214004bf=80",
            "0x2160049b=87.5 0x2140049c=0 0x214004bf=1023 0x214004c0=0")) {
            val v = values(bad)
            for (k in listOf("outsideTemp", "0x2160049b", "pm25Cabin", "0x214004bf")) assertTrue("$bad: $k", v.getValue(k).isNaN())
        }
        assertFalse("сигнала нет — ключа нет", "outsideTemp" in values("0x214028c2=0"))
    }

    /** Снимок машины 25.12.2026, зарядка от сети: ВВБ 366,7 В, сеть 211 В. Раньше второе показывалось как первое. */
    @Test
    fun batteryVoltageIsNotChargerInput() {
        val on = VehicleGateway.parseLine("t=1 0x21600100=366.70 0x21400124=211 0x214028cb=208 0x21600123=23.60")
        assertEquals(366.7, on.voltage!!, 1e-9)
        assertEquals(211.0, VehicleGateway.chargerVoltage(on.raw)!!, 0.0)
        val v = ScenarioRuntime.signalValues(on)
        assertEquals(211.0, v.getValue("voltage"), 0.0)
        assertEquals(366.7, v.getValue("voltageHv"), 1e-9)

        val off = ScenarioRuntime.signalValues(VehicleGateway.parseLine("t=1 0x21600100=355.1 0x21400124=0 0x214028cb=65535"))
        for (k in listOf("voltage", "0x21400124", "0x214028cb")) assertTrue("без кабеля — нет данных: $k", off.getValue(k).isNaN())
        assertEquals(355.1, off.getValue("voltageHv"), 1e-9)
    }

    /** Экран зарядки приборки гаснет минут через пять, и там 65535, а зарядка идёт дальше: значение не пропадает. */
    @Test
    fun chargerVoltageSurvivesClusterScreen() {
        val line = VehicleGateway.parseLine("t=1 0x21400124=213 0x214028cb=65535 0x21600123=23.20")
        val v = ScenarioRuntime.signalValues(line)
        for (k in listOf("voltage", "0x21400124", "0x214028cb")) assertEquals(k, 213.0, v.getValue(k), 0.0)
        assertEquals("0x21400124", SignalCatalog.byKey("voltage")!!.id)
        assertEquals("номер экрана приборки сам по себе не источник", null, VehicleGateway.chargerVoltage(mapOf("0x214028cb" to 208.0)))
    }
}
