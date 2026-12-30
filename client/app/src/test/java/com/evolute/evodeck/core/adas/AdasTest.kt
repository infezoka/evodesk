package com.evolute.evodeck.core.adas

import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.compat.CarIds
import com.evolute.evodeck.core.compat.Names260717
import com.evolute.evodeck.core.compat.PropDump
import com.evolute.evodeck.core.compat.PropTables
import com.evolute.evodeck.core.compat.ReferenceNames
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** Штатные помощники: коды приборки, разбор снимка PPS и журнал. Раскладка — из прошивки SW2.29.C, internal ADAS notes. */
class AdasTest {

    @After
    fun reset() = CarIds.resetForTest()

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun line(key: String, b: ByteArray) = "$key:json:{\"len\":${b.size},\"value\":\"${Base64.getEncoder().encodeToString(b)}\"}"

    /** Сцена: A — красная машина в 24,5 м, D — синий грузовик в 60 м; остальные места пусты. */
    private val scene = ByteArray(70).also { s ->
        bytes(0x21, 0, 0, 49, 0x01, 0xf4).copyInto(s, 16)
        bytes(0x13, 0, 0, 120, 0x02, 0x12).copyInto(s, 16 + 3 * 6)
    }

    // ---- коды ----

    @Test
    fun codesFollowTheClusterTable() {
        val byCode = AdasWarn.ALL.associateBy { it.code }
        assertEquals("код занят один раз", AdasWarn.ALL.size, byCode.size)
        assertEquals("номер занят один раз", AdasWarn.ALL.size, AdasWarn.ALL.map { it.id }.toSet().size)
        assertEquals(33, AdasWarn.of(0x07)!!.id)
        assertEquals("риск столкновения", AdasWarn.of(0x07)!!.text)
        assertEquals(32, AdasWarn.of(0x08)!!.id)
        assertEquals(
            "столкновение — только эти два кода",
            setOf(0x07, 0x08), AdasWarn.ALL.filter { it.kind == AdasWarn.Kind.COLLISION }.map { it.code }.toSet()
        )
        assertTrue("покой в таблицу не входит", AdasWarn.ALL.none { AdasWarn.none(it.code) })
        assertNull("код 23 в прошивке есть, подписи нет", AdasWarn.of(0x23))
    }

    @Test
    fun idleAndUnknownCodesAreNotWarnings() {
        assertEquals("предупреждений нет", AdasWarn.describe(AdasWarn.byte(255.0)))
        assertEquals("предупреждений нет", AdasWarn.describe(AdasWarn.byte(0.0)))
        assertEquals("нет данных", AdasWarn.describe(AdasWarn.byte(null)))
        for (bad in listOf(Double.NaN, -1.0, 256.0, 7.5)) assertNull("$bad", AdasWarn.byte(bad))
        assertEquals("незнакомое предупреждение (код 23)", AdasWarn.describe(0x23))
        assertEquals("риск столкновения (код 07)", AdasWarn.describe(7))
    }

    // ---- снимок PPS ----

    @Test
    fun ppsObjectsAreDecodedFromTelnetOutput() {
        val text = "login: root\r\n# cat /pps/vehicle/mcu2soc/VehicleAdasWarn\r\n@VehicleAdasWarn\r\n" + line(AdasPps.WARN, bytes(0x07, 0x01)) +
            "\r\n@VehicleAdas\r\n" + line(AdasPps.SCENE, scene) + "\r\n@AdasLampData\r\n" + line(AdasPps.LAMPS, bytes(1, 0, 0, 0, 2, 0, 0, 0, 0, 3)) +
            "\r\n@AdasRadarData\r\n" + line(AdasPps.PARKING, bytes(0, 45, 90, 0, 0, 0, 0, 0, 0, 0, 0, 0)) +
            "\r\n@VehicleGauges\r\n" + line(AdasPps.GAUGES, bytes(1, 4, 0, 0, 0, 0, 0, 0)) + "\r\n# __END__\r\n"
        assertEquals(listOf(7, 1), AdasPps.bytes(text, AdasPps.WARN)!!.map { it.toInt() })
        val t = AdasPps.targets(AdasPps.bytes(text, AdasPps.SCENE)!!)
        assertEquals(listOf('A', 'D'), t.map { it.slot })
        assertEquals(AdasPps.Target('A', 1, 2, 24.5, 0.0), t[0])
        assertEquals(3, t[1].kind)
        assertEquals(1, t[1].color)
        assertEquals(60.0, t[1].aheadM, 1e-9)
        assertEquals(-3.0, t[1].sideM, 1e-9)

        val note = AdasPps.explain(text)
        assertTrue(note, note.contains("приборка: риск столкновения (код 07)"))
        assertTrue(note, note.contains("A вид 1 цвет 2, 24.5 м"))
        assertTrue(note, note.contains("помеха двери: слева 1, справа 0"))
        assertTrue(note, note.contains("поперёк спереди: слева 0, справа 2"))
        assertTrue(note, note.contains("парктроник спереди, см: 0 45 90 0 0 0"))
        assertTrue("старший байт первый", note.contains("скорость на приборке: 260"))
        assertTrue(note, note.contains("сторонний fcwd: не найден"))
        assertTrue(note, note.contains("файлы приборки: не сверены"))
    }

    @Test
    fun wrongLengthOrGarbageIsNoData() {
        assertNull(AdasPps.bytes("", AdasPps.WARN))
        assertNull(AdasPps.bytes("McuToSocAdasWarn:json:{\"len\":2,\"value\":\"***\"}", AdasPps.WARN))
        assertNull("три байта — чужая раскладка", AdasPps.bytes(line(AdasPps.WARN, bytes(7, 1, 0)), AdasPps.WARN))
        assertEquals("косая черта в JSON экранирована", listOf(-1, 0),
            AdasPps.bytes("McuToSocAdasWarn:json:{\"len\":2,\"value\":\"\\/wA=\"}", AdasPps.WARN)!!.map { it.toInt() })
        assertTrue(AdasPps.targets(ByteArray(12)).isEmpty())
        val note = AdasPps.explain("QNXCMD_FAIL ConnectException: refused")
        assertTrue(note, note.contains("приборка: нет данных") && note.contains("цели: нет данных"))
    }

    @Test
    fun configAndForeignDaemonAreReported() {
        val note = AdasPps.explain(
            "[seres.platform.config.medium.range.radar]: [1]\n[seres.platform.config.multi.purpose.camera]: [0]\n" +
                "     pid Arguments\n 5214237 /dev/shmem/fcwd model=/var/log/fcw\n" + line(AdasPps.WARN, bytes(0xff, 0))
        )
        assertTrue(note, note.startsWith("Радар впереди: есть, Камера впереди: нет, Радары по углам: неизвестно\n"))
        assertTrue(note, note.contains("предупреждений нет"))
        assertTrue(note, note.contains("сторонний fcwd: запущен"))
        assertTrue(AdasPps.explain("# pidin -p fcwd -f an\n-rwx 1 root 72528 /dev/shmem/fcwd").contains("fcwd: не найден"))
    }

    /** Таблицы верны только для разобранных файлов приборки: другой хеш виден сразу. */
    @Test
    fun clusterFilesAreComparedWithTheDecodedOnes() {
        val dir = "/bin/cluster/hmi/sai_clusterhmi"
        val same = AdasPps.HMI.entries.joinToString("\r\n") { "SHA256($dir/${it.key})= ${it.value}" }
        assertTrue(AdasPps.explain("# openssl dgst -sha256 $dir/laneline.kzb\r\n$same").contains("файлы приборки: те же, что разобраны\n"))
        val other = AdasPps.explain(same.replace("a2af740c", "00000000"))
        assertTrue(other, other.contains("файлы приборки: не совпали: laneline.kzb\n"))
        assertTrue(AdasPps.explain("sh: openssl: not found").contains("файлы приборки: не сверены"))
    }

    /** Штатные «Настройки» показывают пункты радара и камеры только при значении 1. */
    @Test
    fun sensorsFollowTheFactoryRule() {
        val conf = mapOf("medium.range.radar" to "0", "multi.purpose.camera" to "", "short.range.radar.one" to "1")
        assertEquals(
            listOf("Радар впереди" to "нет", "Камера впереди" to "неизвестно", "Радары по углам" to "есть"),
            AdasMonitor.sensors(conf::getValue)
        )
        assertEquals("код 2", AdasPps.installed("2"))
        assertEquals("не на машине свойства нет", "неизвестно", AdasMonitor.sensors().first().second)
    }

    /** Снимок свойств машины 20.12.2026: камера на стоянке. */
    @Test
    fun canIntegersInsideFloatAreShownAsNumbers() {
        assertEquals(2047, AdasPps.canRaw(2.868E-42))
        assertEquals(28, AdasPps.canRaw(3.9E-44))
        assertNull(AdasPps.canRaw(0.0))
        assertNull(AdasPps.canRaw(366.7))
        val dump = PropDump(mapOf("0x21600227" to 1, "0x21600100" to 1), emptyMap(), emptyMap(), mapOf("0x21600227" to 2.868E-42, "0x21600100" to 366.7))
        val text = PropTables.values(dump, mapOf("0x21600227" to "MPC_LANEEQUATIONC1", "0x21600100" to "BMS_BATTVOLT"))
        assertEquals("0x21600100 BMS_BATTVOLT 1 366.70\n0x21600227 MPC_LANEEQUATIONC1 1 2047\n", text)
    }

    @Test
    fun driverAssistGroupsReachTheLogPackage() {
        for (n in listOf("MRR_FCWONOFFSTS", "MRR_ACC_TARGETRANGE", "MPC_FRONTCAMERAESTATUS", "LAMP_FCW_CLOSED_FAULT", "LAMP_ACC_WARN_ID", "RCW_WARNINGREQ"))
            assertTrue(n, PropTables.valueAllowed(n))
        for (n in listOf("TBOX_IMEI", "PEPS_KEYID", "NAVI_X", "VIN_1ST")) assertFalse(n, PropTables.valueAllowed(n))
    }

    // ---- поток и журнал ----

    @Test
    fun signalsAreReadOnlyAndFollowTheFirmware() {
        for ((id, name) in mapOf(AdasWarn.ID to "LAMP_ACC_WARN_ID", AdasMonitor.FCW_ID to "MRR_FCWPREWARNING", AdasMonitor.AEB_REQ_ID to "MRR_AEBREQ")) {
            assertEquals(name, ReferenceNames.READ_ONLY[id])
            assertTrue(name, id in VehicleGateway.watchIds(emptyList()))
        }
        val tester = CarIds.of(Names260717.TABLE)
        assertEquals("0x214001e8", tester.actual(AdasMonitor.FCW_ID))
        val s = VehicleGateway.parseLine(tester.toReference("EVOCAR_T t=1 0x214001e8=2 0x214001dd=1 0x214028de=255"))
        assertEquals("на 260717 0x214001dd — другой сигнал", 2.0, s.raw.getValue(AdasMonitor.FCW_ID), 0.0)
    }

    private fun AdasLog.at(ms: Long, code: Int, vararg more: Pair<String, Int>, speed: Int? = 43) =
        feed(mapOf(AdasWarn.ID to code.toDouble()) + more.associate { it.first to it.second.toDouble() }, speed, ms)

    @Test
    fun warningIsLoggedOnceWithSpeed() {
        val log = AdasLog()
        assertNull(log.at(0, 255))
        assertEquals("приборка: риск столкновения (код 07), 43 км/ч", log.at(1_000, 7))
        assertNull("держится", log.at(1_200, 7))
        assertNull("снялось", log.at(3_000, 255))
        assertNull("мигнуло снова", log.at(4_000, 7))
        assertNull(log.at(5_000, 255))
        assertNotNull("новый случай", log.at(1_000 + AdasLog.REPEAT_MS, 7))
        assertEquals("приборка: экстренное торможение (код 08)", log.at(40_000, 8, speed = null))
    }

    @Test
    fun radarFlagsAreLoggedOnChangeOnly() {
        val log = AdasLog()
        assertNull("что было при подключении — не событие", log.at(0, 255, AdasMonitor.FCW_ID to 1, AdasMonitor.AEB_ID to 0))
        assertEquals("экстренное торможение (ESP), код 1; радар предупреждает о сближении, код 2, 43 км/ч",
            log.at(200, 255, AdasMonitor.FCW_ID to 2, AdasMonitor.AEB_ID to 1))
        assertNull("отпустило", log.at(400, 255, AdasMonitor.FCW_ID to 0, AdasMonitor.AEB_ID to 0))
        assertNull("сигнал пропал", log.feed(emptyMap(), 43, 600))
        assertNull(log.feed(mapOf(AdasWarn.ID to Double.NaN), 43, 800))
    }

    @Test
    fun trafficJamDoesNotFloodTheJournal() {
        val log = AdasLog()
        var t = 0L
        var lines = 0
        var last: String? = null
        while (t < AdasLog.HOUR_MS) {
            for (c in listOf(0x1e, 255, 0x12, 255)) {
                log.at(t, c)?.let { lines++; last = it }
                t += 1_000
            }
        }
        assertEquals(AdasLog.MAX_LINES, lines)
        assertTrue(last!!, last!!.endsWith("дальше до конца часа не пишу"))
        assertNotNull("следующий час", log.at(t + AdasLog.HOUR_MS, 7))
    }

    @Test
    fun screenRowsTellMissingFromIdle() {
        val rows = AdasMonitor.rows(mapOf(AdasWarn.ID to 255.0, AdasMonitor.AEB_ID to 0.0, "0x214001d5" to 2.0)).toMap()
        assertEquals("предупреждений нет", rows["Приборка"])
        assertEquals("нет", rows["Экстренное торможение"])
        assertEquals("нет данных", rows["Радар просит торможение"])
        assertEquals("код 2", rows["Помеха двери слева"])
    }
}
