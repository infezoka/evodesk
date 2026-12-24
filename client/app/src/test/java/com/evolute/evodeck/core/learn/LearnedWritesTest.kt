package com.evolute.evodeck.core.learn

import com.evolute.evodeck.core.climate.CarPropTransport
import com.evolute.evodeck.core.climate.ClimateSignals
import com.evolute.evodeck.core.compat.CarIds
import com.evolute.evodeck.core.compat.CompatProfile
import com.evolute.evodeck.core.compat.CompatStore
import com.evolute.evodeck.core.compat.Firmware
import com.evolute.evodeck.core.compat.Names260717
import com.evolute.evodeck.core.compat.PropTables
import com.evolute.evodeck.core.compat.ReferenceNames
import com.evolute.evodeck.core.compat.WriteGate
import com.evolute.evodeck.core.seat.SeatChannel
import com.evolute.evodeck.core.seat.SeatZone
import com.evolute.evodeck.core.steering.SteeringHeat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Кому и когда разрешена запись по обучению: запрет по умолчанию, хранение, выбор команды, приоритет статики. */
class LearnedWritesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val spec = WriteAllow.of("light.rear_fog")!!
    private val fog = LearnCatalog.byId(spec.action)!!
    private val learnedId = "0x21400600"
    private val status = "0x21400440"
    /** Новая сборка: раскладка наша, но имени команды ПТФ в таблице нет, а под новым номером — похожее свойство. */
    private val names = ReferenceNames.NAMES - spec.refId + (learnedId to "IVI_REARFOGLAMPREQ")
    private val fw = Firmware("SAI_OS/F515/F515:11/RQ3A.211001.001/170:user/test-keys", mapOf("com.seres.hvac" to "3.0 (30)"))
    private val env = env(names)

    private val command = command(learnedId, "IVI_REARFOGLAMPREQ")

    private fun env(names: Map<String, String>, fw: Firmware = this.fw, model: String? = "F515", gate: String? = null) =
        DynamicWritePolicy.Env(fw, fw, names, names.mapValues { (_, n) -> if (n.startsWith("IVI_")) 2 else 1 }, model, gate, "dev-1")

    private fun command(key: String, name: String) = LearnedCommand(
        key, name, "INT32", 2, listOf(CommandStep("включено", 1.0, 1.0)), CommandStep(WriteRules.BACK, 2.0, 0.0), status, false, "dev-1", 900L, "1.129 (130)"
    )

    private fun read(command: LearnedCommand? = null, action: LearnAction = fog, key: String = status) = LearnedBinding(
        action.id, action.title, key, "BCM_REARFOGLAMPSTATUS", action.readId, 0.0, listOf(LearnPosition("включено", 1.0)), 0.0,
        Evidence.TOGGLED, 3L, 5L, 6L, "1.129 (130)", observed = listOf(ObservedCommand(learnedId, "IVI_REARFOGLAMPREQ")), command = command
    )

    private fun own(vararg b: LearnedBinding) = b.associateBy { it.action }

    /** Проверенное чтение функции [action] с её обычными значениями на прошивке [names]. */
    private fun taught(action: String, names: Map<String, String>, before: Double? = null, values: List<Double>? = null): LearnedBinding {
        val a = LearnCatalog.byId(action)!!
        val s = WriteAllow.of(action)!!
        val from = before ?: when { action == "steering.heat" -> 4.0; s.kind == WriteKind.SETPOINT -> 22.0; else -> 0.0 }
        val v = values ?: when (s.kind) {
            WriteKind.LEVELS -> s.values.map { it.toDouble() }
            WriteKind.KEY -> listOf(1.0)
            WriteKind.MODE -> listOf(0.0, 1.0, 2.0)
            WriteKind.STEPS -> listOf(2.0, 4.0)
            WriteKind.SETPOINT -> listOf(24.0)
        }
        val key = LearnNames.resolve(a.readId!!, names) ?: a.readId!!
        return LearnedBinding(action, a.title, key, names[key], a.readId, from, v.mapIndexed { i, x -> LearnPosition(a.label(i), x) }, from, Evidence.TOGGLED, 3L, 5L, 6L, "x")
    }

    /** Как [CommandCheck] сохраняет проверенную команду. */
    private fun LearnedBinding.with(p: CommandPlan) = copy(
        command = LearnedCommand(p.key, p.name, p.type, p.access, p.walk.steps, p.walk.back, p.readKey, p.source == CommandSource.STATIC, "dev-1", 900L, "x", p.down)
    )

    /** Полная таблица 260717: якоря теста и имена, которых среди них нет. */
    private val n260717 = Names260717.TABLE + mapOf(
        "0x21600532" to "IVI_DRIVERTEMPCSET", "0x21600377" to "IVI_PASSENGERTEMPCSET", "0x214002ce" to "IVI_DRVHEATREQ", "0x214002c9" to "IVI_RLSEATHEATREQ",
        "0x214002e0" to "IVI_KEYCTRLDRIVERSEATVENT", "0x21400368" to "IVI_MAXACKEY", "0x214002f4" to "IVI_AUTOWIPER_GEAR", "0x21400363" to "IVI_AUTORAINWIPERREQ",
        "0x21400308" to "IVI_VEHICLEREPAIRMODEREQ", "0x21400373" to "IVI_REARKEY", "0x214002ea" to "IVI_ACDUALZONESYNC"
    )
    private val fw260717 = Firmware("SAI_OS/F515/F515:11/RQ3A.211001.002/291:user/test-keys", mapOf("com.seres.settings" to "SAIOS_V2_SeresCarSettings_260717_efa6cb8e6d_7470-f515 (1)"))

    @Before
    @After
    fun reset() {
        WriteGate.resetForTest()
        CarIds.resetForTest()
        ClimateSignals.driverLeft = false
    }

    // ── Белый список ────────────────────────────────────────────────────────────────────

    @Test
    fun onlyListedActionsAreAllowed() {
        val seats = SeatZone.entries.flatMap { z -> listOf("seat.heat.${z.code}", "seat.vent.${z.code}") }
        assertEquals(
            setOf("light.rear_fog", "steering.heat", "climate.power", "climate.auto", "climate.ac", "climate.recirc", "climate.airflow", "climate.fan",
                "climate.temp", "climate.temp_pass", "glass.rear_heat", "glass.front_defrost") + seats, WriteAllow.ALL.map { it.action }.toSet()
        )
        val listed = WriteAllow.ALL.map { it.action }.toSet()
        for (a in LearnCatalog.ALL) assertEquals(a.id, if (a.id in listed) null else DynamicWritePolicy.NOT_ALLOWED, DynamicWritePolicy.refusal(env, a.id))
        assertTrue(LearnCatalog.ALL.filter { it.group == LearnGroup.BODY || it.group == LearnGroup.DRIVE }.none { it.id in listed })
        for (a in listOf("glass.wipers", "glass.rain_auto", "glass.mirror_fold", LearnCatalog.custom("Двери")!!.id)) assertEquals(a, DynamicWritePolicy.NOT_ALLOWED, DynamicWritePolicy.refusal(env, a))
        for (s in WriteAllow.ALL) {
            val a = LearnCatalog.byId(s.action)!!
            assertNull("не адаптер", a.adapterKey)
            assertEquals("${s.action}: команда та же, что в каталоге", a.writeId, s.refId)
            assertNotNull("${s.action}: есть чтение", a.readId)
            assertTrue("${s.action}: своё имя подходит", s.name.containsMatchIn(ReferenceNames.ALL.getValue(s.refId)))
            assertFalse("${s.action}: своё имя не запрещено", WriteAllow.forbidden(s, ReferenceNames.ALL.getValue(s.refId)))
            if (s.kind == WriteKind.LEVELS || s.kind == WriteKind.MODE) assertEquals("${s.action}: значение на каждое положение", a.positions.size, s.values.size)
            s.needs.forEach { assertTrue("${s.action}: ${it.id}", it.id in ReferenceNames.NAMES) }
        }
        assertEquals(WriteAllow.ALL.size, WriteAllow.ALL.map { it.refId }.toSet().size)
    }

    /** Имена запрещённых узлов не проходят ни для одного действия, в том числе с хвостом, похожим на своё имя. */
    @Test
    fun forbiddenNamesNeverPass() {
        val bad = listOf(
            "IVI_UNLOCK_SW", "IVI_LOCK_SW", "IVI_VOICECTRLWINDOWLF", "IVI_VOICECTRLTAILGATE", "IVI_CHARGESTARTTIMEVALID", "IVI_DOORKEY", "IVI_DOORLOCKKEY", "IVI_ROOFAUTOKEY",
            "IVI_POWERKEY", "IVI_POWEROFFKEY", "IVI_DRIVEMODEKEY", "IVI_VEHICLEMODESET", "IVI_EPBKEY", "IVI_BRAKEKEY", "IVI_REGENKEY", "IVI_CHARGEPORTKEY", "IVI_AIRBAGOFFKEY", "IVI_SMARTKEY",
            "IVI_HOODKEY", "IVI_TRUNKKEY", "IVI_BMSHEATREQ", "IVI_BATTERYHEATSET", "IVI_WINDOWDEFROSTKEY", "IVI_REARDOORFOG", "IVI_STEERINGMODE", "IVI_KEYCTRLDRIVERSEATVENT", "IVI_SEATBELTREQ", "IVI_AUTOWIPER_GEAR",
            "IVI_VOICECTRLTAILGATEVALID", "IVI_MAXACKEY", "IVI_REARKEY", "IVI_ENGHEATSET"
        )
        for (s in WriteAllow.ALL) for (n in bad) {
            val key = if (s.type == "FLOAT") "0x21600600" else learnedId
            assertNotNull("${s.action} ← $n", WriteRules.commandRefusal(s, key, 2, names + (key to n), emptyList()))
        }
    }

    // ── Где разрешено ───────────────────────────────────────────────────────────────────

    @Test
    fun unknownSurroundingsAreDenied() {
        assertNull(DynamicWritePolicy.refusal(env, spec.action))
        fun why(e: DynamicWritePolicy.Env) = DynamicWritePolicy.refusal(e, spec.action)
        assertNull("полный привод известен", why(env.copy(model = "F5154WD")))
        assertTrue(why(env.copy(model = "f515d"))!!.contains("f515d"))
        for (m in listOf(null, "", " ")) assertEquals("модель неизвестна — нельзя", DynamicWritePolicy.NO_MODEL, why(env.copy(model = m)))
        assertEquals(DynamicWritePolicy.NO_FIRMWARE, why(env.copy(firmware = null)))
        assertEquals(DynamicWritePolicy.NO_FIRMWARE, why(env.copy(profile = null)))
        assertEquals("таблица снята с прошлой прошивки", DynamicWritePolicy.NO_FIRMWARE, why(env.copy(profile = fw.copy(packages = emptyMap()))))
        assertEquals("пакеты не прочитаны", DynamicWritePolicy.NO_FIRMWARE, fw.copy(packages = emptyMap()).let { why(env.copy(firmware = it, profile = it)) })
        assertEquals("обрывок таблицы", DynamicWritePolicy.NO_NAMES, why(env.copy(names = mapOf(learnedId to "IVI_REARFOGLAMPREQ"))))
        assertEquals(DynamicWritePolicy.NO_NAMES, why(env.copy(names = emptyMap())))
        assertEquals(DynamicWritePolicy.NO_ACCESS, why(env.copy(access = emptyMap())))
    }

    /** Каждая функция списка на 260717, переднем и полном приводе: до проверки — нельзя, после — свой номер, а предохранитель закрыт. */
    @Test
    fun verifiedCommandsWorkOnShiftedFirmware() {
        WriteGate.onNames(n260717)
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
        for (model in listOf("F515", "F5154WD")) for (s in WriteAllow.ALL) {
            val e = env(n260717, fw260717, model, WriteGate.refusal())
            val b = taught(s.action, n260717)
            val id = "$model ${s.action}"
            if (model == "F5154WD" && s.other4wd != null) continue
            assertNull(id, DynamicWritePolicy.refusal(e, s.action))
            val before = CommandResolver.resolve(s, e, own(b))
            assertFalse("$id: проверки чтения мало", before.learned)
            assertEquals(s.refId, before.key)
            val p = WriteRules.plans(s, e, own(b)).first()
            assertEquals("$id: точное имя — первым", CommandSource.NAME, p.source)
            assertEquals(id, LearnNames.resolve(s.refId, n260717), p.key)
            assertNotEquals("$id: номер из кода здесь чужой", s.refId, p.key)
            val ref = CommandResolver.resolve(s, e, own(b.with(p)))
            assertEquals(id, p.key, ref.key)
            assertTrue(id, ref.learned)
            if (s.downId != null) assertEquals(LearnNames.resolve(s.downId!!, n260717), ref.command!!.down)
        }
        assertEquals("статика не открылась", WriteGate.OTHER, WriteGate.refusal())
        for (key in listOf("ID_VCH_DRIVER_DOOR_LOCK_STATUS", "ID_VCH_WIN_POSITION_FL")) assertEquals(WriteGate.OTHER, WriteGate.adapterRefusal(key))
    }

    /** На 260717 нашими старыми номерами заняты чужие узлы: по ним не решаем, решает имя. */
    @Test
    fun reusedNumbersAreJudgedByName() {
        val steer = WriteAllow.of("steering.heat")!!
        val rr = WriteAllow.of("seat.heat.rr")!!
        val access = env(n260717).access
        assertEquals("тот же номер, но подогрев сиденья", "IVI_VOICECTRLRRSEATHEAT", n260717[steer.refId])
        assertNotNull(WriteRules.commandRefusal(steer, steer.refId, 2, n260717, emptyList()))
        assertNull(WriteRules.commandRefusal(rr, steer.refId, access[steer.refId], n260717, emptyList()))
    }

    // ── Хранение ────────────────────────────────────────────────────────────────────────

    @Test
    fun fileKeepsTheCommandAndOldFilesStillRead() {
        val full = LearnedBook(fw, 10L, own(read(command)))
        assertEquals(full, LearnedBook.parse(full.toJson()))
        // Простая команда записана ровно как в прежней версии — без новых полей.
        assertTrue(full.toJson(), full.toJson().contains(
            "\"write\":{\"id\":\"$learnedId\",\"name\":\"IVI_REARFOGLAMPREQ\",\"type\":\"INT32\",\"access\":2,\"values\":{\"on\":1,\"off\":2}," +
                "\"readId\":\"$status\",\"fromTable\":false,\"device\":\"dev-1\",\"writeVerifiedAt\":900,\"app\":\"1.129 (130)\"}"
        ))
        assertEquals("файл прежней версии действует", learnedId, CommandResolver.resolve(spec, env, LearnedBook.parse(full.toJson())!!.bindings).key)
        // Без команды текст ровно прежний: старые версии и сервер читают его как раньше.
        val plain = full.copy(bindings = own(read().copy(observed = emptyList())))
        for (w in listOf("\"write\"", "writeVerifiedAt", "observedCommands")) assertFalse(w, plain.toJson().contains(w))
        val old = LearnedBook.parse(plain.toJson())!!.bindings.getValue(spec.action)
        assertTrue("чтение действует", old.verified)
        assertNull(old.command)
        assertEquals("команда не выучена", DynamicWritePolicy.use(env, spec.action, own(old)))
        // Испорченная команда не отнимает чтение и прав не даёт.
        for ((from, to) in listOf("\"writeVerifiedAt\":900" to "\"writeVerifiedAt\":0", "\"access\":2,\"values\":{\"on\":1" to "\"access\":2,\"values\":{\"on\":1.5", "\"device\":\"dev-1\"" to "\"device\":null")) {
            val text = full.toJson().replace(from, to)
            assertTrue(to, text != full.toJson())
            val b = LearnedBook.parse(text)!!.bindings.getValue(spec.action)
            assertTrue(b.verified)
            assertNotNull(to, DynamicWritePolicy.use(env, spec.action, own(b)))
        }
    }

    @Test
    fun manyLevelsPairsAndFloatsSurviveTheFile() {
        val e = env(n260717, fw260717, "F515", WriteGate.OTHER)
        for (action in listOf("seat.heat.rl", "steering.heat", "climate.airflow", "climate.fan", "climate.temp", "climate.auto")) {
            val s = WriteAllow.of(action)!!
            val b = taught(action, n260717).let { it.with(WriteRules.plans(s, e, own(it)).first()) }
            val back = LearnedBook.parse(LearnedBook(fw260717, 1L, own(b)).toJson())!!.bindings
            assertEquals(action, b, back.getValue(action))
            assertTrue(action, CommandResolver.resolve(s, e, back).learned)
        }
        val s = WriteAllow.of("climate.temp")!!
        val half = taught("climate.temp", n260717, 21.5, listOf(23.5))
        val t = LearnedBook(fw260717, 1L, own(half.with(WriteRules.plans(s, e, own(half)).first()))).toJson()
        assertTrue(t, t.contains("\"values\":{\"on\":23.5,\"off\":21.5}"))
    }

    /** Право записи не приезжает: ни со сборкой, ни с сервера, ни файлом с чужой машины. */
    @Test
    fun sharedBindingsNeverCarryACommand() {
        val dir = tmp.newFolder()
        val store = LearnedStore(dir)
        val text = LearnedBook(fw, 10L, own(read(command))).toJson()
        for (name in listOf(LearnedStore.BUNDLED, LearnedStore.SERVER)) {
            assertEquals(1, store.installShared(name, fw, listOf(text)))
            assertFalse(File(dir, name).readText().contains("writeVerifiedAt"))
            // Даже подложенный мимо installShared.
            File(dir, name).writeText(text)
        }
        assertNull(store.shared(fw).getValue(spec.action).command)
        assertNull(store.active(fw).getValue(spec.action).command)
        assertTrue(store.own(fw).isEmpty())
        assertEquals(spec.refId, CommandResolver.resolve(spec, env, store.own(fw)).key)
        store.save(fw, read(command), 11L)
        assertEquals("команда проверена на другой машине", DynamicWritePolicy.use(env.copy(device = "dev-2"), spec.action, store.own(fw)))
        assertNull(read(command).withoutCommand().command)
        val src = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        assertTrue("рабочие команды — только из своих привязок", File(src, "com/evolute/evodeck/core/learn/LearnedCommands.kt").readText().let { !it.contains(".active(") && !it.contains(".shared(") })
    }

    @Test
    fun revokingOrNewFirmwareReturnsToTheStaticPath() {
        val dir = tmp.newFolder()
        val store = LearnedStore(dir)
        store.save(fw, read(command), 10L)
        assertEquals(CommandRef(learnedId, command), CommandResolver.resolve(spec, env, store.own(fw)))
        val next = fw.copy(packages = mapOf("com.seres.hvac" to "3.1 (31)"))
        assertEquals(spec.refId, CommandResolver.resolve(spec, env.copy(firmware = next, profile = next), store.own(next)).key)
        assertEquals("пакет обновился, таблица ещё старая", spec.refId, CommandResolver.resolve(spec, env.copy(firmware = next), store.own(next)).key)
        store.save(fw, store.own(fw).getValue(spec.action).copy(command = null), 11L)
        assertEquals("отозвана", spec.refId, CommandResolver.resolve(spec, env, store.own(fw)).key)
        assertTrue("чтение осталось", store.own(fw).getValue(spec.action).verified)
        store.save(fw, read(command), 12L)
        store.remove(fw, spec.action, 13L)
        assertEquals("привязка удалена", spec.refId, CommandResolver.resolve(spec, env, store.own(fw)).key)
    }

    // ── Приоритет ───────────────────────────────────────────────────────────────────────

    @Test
    fun staticPathComesFirstWhenItIsAllowed() {
        val known = env(ReferenceNames.NAMES)
        for (s in WriteAllow.ALL) {
            assertTrue(s.action, WriteRules.tableKnows(s, known.names))
            val b = taught(s.action, known.names)
            val p = WriteRules.plans(s, known, own(b)).single()
            assertEquals(s.action, CommandSource.STATIC to s.refId, p.source to p.key)
            assertEquals(s.action, CommandRef(s.refId), CommandResolver.resolve(s, known, own(b.with(p))))
            // Раскладка сдвинута в другом месте: статика закрыта, а свой проверенный номер — тот же.
            val shut = known.copy(gate = WriteGate.OTHER)
            assertTrue(s.action, CommandResolver.resolve(s, shut, own(b.with(p))).learned)
            assertFalse(s.action, CommandResolver.resolve(s, shut, own(b)).learned)
            // Полный привод: проверенная команда важнее номера из кода, без неё — всё как раньше.
            assertEquals(s.action, s.other4wd == null, CommandResolver.resolve(s, known.copy(model = "F5154WD"), own(b.with(p))).learned)
            assertEquals(s.refId, CommandResolver.resolve(s, known.copy(model = "F5154WD"), own(b)).key)
        }
        assertEquals("таблицы нет — решает код, как раньше", CommandRef(spec.refId), CommandResolver.resolve(spec, env.copy(names = emptyMap()), own(read(command))))
    }

    /** Каждое условие перепроверяется при использовании: одного файла мало. */
    @Test
    fun everyConditionIsNeededToSendTheLearnedNumber() {
        fun key(c: LearnedCommand?, e: DynamicWritePolicy.Env = env, change: (LearnedBinding) -> LearnedBinding = { it }) = CommandResolver.resolve(spec, e, own(change(read(c)))).key
        assertEquals(learnedId, key(command))
        for ((why, c) in mapOf(
            "нет команды" to null, "не проверена записью" to command.copy(writeVerifiedAtMs = 0L), "чужая машина" to command.copy(device = "dev-2"),
            "другие значения" to command.copy(steps = listOf(CommandStep("включено", 3.0, 1.0))), "другой возврат" to command.copy(back = CommandStep("", 1.0, 0.0)),
            "лишнее положение" to command.copy(steps = command.steps + CommandStep("ещё", 1.0, 2.0)), "не команда" to command.copy(access = 3),
            "другой тип" to command.copy(type = "FLOAT"), "другое имя" to command.copy(name = "IVI_REARFOGLAMPSET2"), "лишняя пара" to command.copy(down = "0x21400601"),
            "проверяли по другому сигналу" to command.copy(readKey = "0x21402842"), "с зоной" to command.copy(key = "$learnedId@1"),
            "чужой номер" to command.copy(key = "0x21400364")
        )) assertEquals(why, spec.refId, key(c))
        assertEquals("чтение больше не проверено", spec.refId, key(command) { it.copy(verifiedAtMs = 0L) })
        assertEquals("чтение не вернулось", spec.refId, key(command) { it.copy(evidence = Evidence.NOT_RETURNED) })
        assertEquals("доступ в прошивке другой", spec.refId, key(command, env.copy(access = env.access + (learnedId to 3))))
        assertEquals("список свойств не прочитан", spec.refId, key(command, env.copy(access = emptyMap())))
        assertEquals("имя сменилось", spec.refId, key(command, env.copy(names = names + (learnedId to "IVI_REARFOGLAMPREQ2"))))
        assertEquals("модель не ответила", spec.refId, key(command, env.copy(model = null)))
        // Пара вентилятора: «меньше» пропало из прошивки.
        val e = env(n260717, fw260717, "F515", WriteGate.OTHER)
        val fan = WriteAllow.of("climate.fan")!!
        val b = taught("climate.fan", n260717).let { it.with(WriteRules.plans(fan, e, own(it)).single()) }
        assertTrue(CommandResolver.resolve(fan, e, own(b)).learned)
        val down = b.command!!.down!!
        assertFalse(CommandResolver.resolve(fan, e.copy(names = n260717 - down), own(b)).learned)
        assertFalse(CommandResolver.resolve(fan, e.copy(access = e.access + (down to 1)), own(b)).learned)
    }

    /** Чтение и запись не берут номера друг у друга, а предохранитель о выученном не знает. */
    @Test
    fun readingAndTheGateDoNotChange() {
        val plain = LearnedReads.overrides(listOf(read()), names)
        assertEquals(plain, LearnedReads.overrides(listOf(read(command)), names))
        assertFalse(learnedId in plain.values)
        val dir = tmp.newFolder()
        CompatStore(dir).save(CompatProfile(fw, "1.129 (130)"))
        File(dir, CompatStore.NAMES).writeText(PropTables.names(names))
        LearnedStore(dir).save(fw, read(command), 10L)
        CarIds.load(dir)
        assertTrue(CarIds.current.moved.none { it.value == learnedId || it.key == spec.refId })
        assertTrue("предохранитель от команды не зависит", CarIds.current.sameForWrite)
        val src = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        fun code(p: String) = File(src, "com/evolute/evodeck/core/$p").readText().replace(Regex("/\\*[\\s\\S]*?\\*/|//.*"), "")
        for (f in listOf("learn/LearnedWrites.kt", "learn/WriteSpecs.kt", "learn/DynamicWritePolicy.kt")) for (w in listOf("LearnedReads", "CarIds", "WriteGate.on")) assertFalse("$f $w", code(f).contains(w))
        assertFalse(code("compat/CarIds.kt").contains("command"))
        for (w in listOf("LearnedCommand", "DynamicWritePolicy", "WriteAllow")) assertFalse(w, code("compat/WriteGate.kt").contains(w))
    }

    // ── Выбор команды ───────────────────────────────────────────────────────────────────

    @Test
    fun doubtfulCandidatesAreRejected() {
        fun why(key: String, name: String?, access: Int? = 2, own: List<LearnedBinding> = emptyList()) =
            WriteRules.commandRefusal(spec, key, access, if (name == null) names - key else names + (key to name), own)
        assertNull(why(learnedId, "IVI_REARFOGLAMPREQ"))
        assertTrue(why(learnedId, null)!!.contains("имени"))
        for (a in listOf(null, 0, 1, 3)) assertTrue("access=$a", why(learnedId, "IVI_REARFOGLAMPREQ", a)!!.contains("не команда"))
        assertTrue(why("0x21600600", "IVI_REARFOGLAMPREQ")!!.contains("тип"))
        assertTrue(why("$learnedId@4", "IVI_REARFOGLAMPREQ")!!.contains("зон"))
        for (n in listOf(
            "IVI_REARDOORFOG", "IVI_REARFOGWINDOW", "IVI_LOCK_SW", "IVI_REARFOG_POWER", "IVI_REARFOGKEY", "IVI_FRONTREARFOG", "IVI_REARFOG_CHARGE", "IVI_REARFOG_TAILGATE"
        )) assertTrue(n, why(learnedId, n)!!.contains("запрещённым"))
        for (n in listOf("IVI_LOWBEAMSET", "IVI_LOGOLAMP_SET", "IVI_HAZARD", "IVI_FOG")) assertTrue(n, why(learnedId, n)!!.contains("не похоже"))
        assertTrue("номер известного сигнала, а где он теперь — неизвестно", why("0x21400529", "IVI_REARFOGLAMPREQ")!!.contains("неизвестно"))
        assertTrue("имя известного сигнала", why(learnedId, "BCM_REARFOGLAMPSTATUS")!!.contains("другой известный"))
        assertTrue("по нему читаем", why(learnedId, "IVI_REARFOGLAMPREQ", own = listOf(read(key = learnedId)))!!.contains("читается"))
        val other = read(command, LearnCatalog.byId("light.front_fog")!!, "0x2140044d")
        assertTrue("один номер — одна функция", why(learnedId, "IVI_REARFOGLAMPREQ", own = listOf(other))!!.contains("другой функции"))
        assertTrue("и вторая клавиша тоже", why(learnedId, "IVI_REARFOGLAMPREQ", own = listOf(other.copy(command = command.copy(key = "0x21400777", down = learnedId))))!!.contains("другой функции"))
    }

    private fun snap(vararg v: Pair<String, Double>, access: Map<String, Int> = mapOf(learnedId to 2, "0x21400601" to 2, "0x21400602" to 1)) =
        LearnSnapshot(1L, mapOf(status to 0.0) + v, access)

    @Test
    fun observedCommandsMustMoveLikeACommand() {
        val table = names + ("0x21400601" to "IVI_REARFOGLAMPSECOND") + ("0x21400602" to "IVI_REARFOGLAMPTHIRD")
        val idle = listOf(snap(learnedId to 0.0, "0x21400601" to 0.0, "0x21400602" to 0.0), snap(learnedId to 0.0, "0x21400601" to 0.0, "0x21400602" to 0.0))
        fun seen(on: Double, off: Double) = WriteRules.observe(fog, table, idle, listOf(snap(learnedId to on, "0x21400601" to 0.0, "0x21400602" to on)), snap(learnedId to off))
        assertEquals("access=1 и неподвижное не берём", listOf(ObservedCommand(learnedId, "IVI_REARFOGLAMPREQ")), seen(1.0, 2.0))
        assertEquals("вернулось к прежнему", 1, seen(1.0, 0.0).size)
        assertTrue("включение — не то значение", seen(3.0, 2.0).isEmpty())
        assertTrue("возврат — не то значение", seen(1.0, 1.0).isEmpty())
        assertTrue("само дёргается", WriteRules.observe(fog, table, listOf(idle[0], snap(learnedId to 2.0)), listOf(snap(learnedId to 1.0)), snap(learnedId to 2.0)).isEmpty())
        assertTrue("возврат не сняли", WriteRules.observe(fog, table, idle, listOf(snap(learnedId to 1.0)), null).isEmpty())
        assertTrue("не из белого списка", WriteRules.observe(LearnCatalog.byId("body.lock")!!, table, idle, listOf(snap(learnedId to 1.0)), snap(learnedId to 2.0)).isEmpty())
        // Ступени: все по порядку, прямому или обратному.
        val heat = LearnCatalog.byId("seat.heat.fl")!!
        val seats = names + (learnedId to "IVI_VOICECTRLDRVSEATHEATLV")
        fun levels(vararg v: Double) = WriteRules.observe(heat, seats, listOf(snap(learnedId to 0.0)), v.map { snap(learnedId to it) }, snap(learnedId to 0.0)).size
        assertEquals(listOf(1, 1, 0, 0), listOf(levels(1.0, 2.0, 3.0), levels(3.0, 2.0, 1.0), levels(1.0, 3.0, 2.0), levels(1.0, 2.0)))
    }

    /** Наблюдения нет, но в таблице прошивки есть похожая команда — предлагаем её с источником; выбирает человек. */
    @Test
    fun tableGivesCandidatesWhenNothingWasObserved() {
        val e = env(n260717, fw260717, "F515", WriteGate.OTHER)
        fun found(action: String, b: LearnedBinding = taught(action, n260717)) = WriteRules.plans(WriteAllow.of(action)!!, e, own(b)).associate { it.name to it.source }
        // IVI_DRVHEATREQ выключается числом 4, а не 0: проверка включила бы подогрев и не смогла выключить.
        assertEquals(mapOf("IVI_VOICECTRLDRIVERSEATHEAT" to CommandSource.NAME), found("seat.heat.fl"))
        // Штатно водителя на F515 ставит PASSENGERTEMPCSET, на полном приводе — DRIVERTEMPCSET: предлагаем обе, решает проверка.
        assertEquals(mapOf("IVI_VOICESETRIGHTZONETEMP" to CommandSource.NAME, "IVI_DRIVERTEMPCSET" to CommandSource.TABLE, "IVI_PASSENGERTEMPCSET" to CommandSource.TABLE), found("climate.temp"))
        assertEquals("команда, известная как водительская, пассажиру не подходит", setOf("IVI_VOICESETLEFTZONETEMP", "IVI_DRIVERTEMPCSET", "IVI_PASSENGERTEMPCSET"), found("climate.temp_pass").keys)
        assertEquals(setOf("IVI_ACKEY"), found("climate.ac").keys)
        val seen = taught("seat.heat.rl", n260717).copy(related = listOf(RelatedSignal("0x214002c9", "IVI_RLSEATHEATREQ", 2), RelatedSignal("0x2140034e", "IVI_LOCK_SW", 2)))
        assertEquals("и увиденная при обучении тоже", mapOf("IVI_VOICECTRLRLSEATHEAT" to CommandSource.NAME), found("seat.heat.rl", seen))
        // Имени нет ни точного, ни похожего — команды нет.
        assertTrue(WriteRules.plans(spec, env.copy(names = names - learnedId, access = env.access - learnedId), own(read().copy(observed = emptyList()))).isEmpty())
        assertTrue(CommandCheck.NO_COMMAND.startsWith("команда не найдена"))
        for (s in CommandSource.entries.filter { it != CommandSource.STATIC }) assertTrue(s.label.contains("таблица") || s.label.contains("наблюдение"))
    }

    @Test
    fun plansNeedVerifiedReadingAndLeaveTheChoiceToTheHuman() {
        val p = WriteRules.plans(spec, env, own(read())).single()
        assertEquals(CommandPlan(spec, learnedId, "IVI_REARFOGLAMPREQ", "INT32", 2, CommandSource.SEEN, status, "BCM_REARFOGLAMPSTATUS", command.walk), p)
        assertTrue("чтение не проверено", WriteRules.plans(spec, env, own(read().copy(verifiedAtMs = 0L))).isEmpty())
        assertEquals("не замечена при обучении, но есть в таблице", CommandSource.TABLE, WriteRules.plans(spec, env, own(read().copy(observed = emptyList()))).single().source)
        assertFalse("файл с чужим номером", WriteRules.plans(spec, env, own(read().copy(observed = listOf(ObservedCommand("0x21400341", "IVI_LOCK_SW"))))).any { it.key == "0x21400341" })
        val src = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val ui = File(src, "com/evolute/evodeck/ui/diagnostics/CommandCheckBlock.kt").readText()
        assertTrue("заранее ничего не выбрано", ui.contains("mutableStateOf<CommandPlan?>(null)"))
        assertTrue("источник виден", ui.contains("p.source.label"))
        assertEquals("отправка — только из этой кнопки", 1, src.walkTopDown().filter { it.extension == "kt" }.sumOf { it.readText().split("CommandCheck.run(").size - 1 })
        assertFalse("номер не вводят", ui.contains("TextField"))
    }

    // ── Положения ───────────────────────────────────────────────────────────────────────

    private fun sends(action: String, b: LearnedBinding) = WriteRules.walks(WriteAllow.of(action)!!, b).map { w -> (w.steps + w.back).map { it.send to it.read } }

    @Test
    fun everyPositionMustBeLearned() {
        val r = ReferenceNames.NAMES
        assertEquals(listOf(listOf(1.0 to 1.0, 2.0 to 2.0, 3.0 to 3.0, 0.0 to 0.0)), sends("seat.vent.rr", taught("seat.vent.rr", r)))
        assertEquals(listOf(listOf(1.0 to 1.0, 2.0 to 2.0, 3.0 to 3.0, 4.0 to 4.0)), sends("steering.heat", taught("steering.heat", r)))
        // Чтение шло наоборот: предлагаем и прямой, и обратный порядок, решит проверка.
        assertEquals(listOf(listOf(1.0 to 3.0, 2.0 to 2.0, 3.0 to 1.0, 0.0 to 0.0), listOf(3.0 to 3.0, 2.0 to 2.0, 1.0 to 1.0, 0.0 to 0.0)),
            sends("seat.heat.fl", taught("seat.heat.fl", r, values = listOf(3.0, 2.0, 1.0))))
        assertEquals(listOf(listOf(1.0 to 0.0, 3.0 to 1.0, 5.0 to 2.0, 3.0 to 1.0)), sends("climate.airflow", taught("climate.airflow", r, before = 1.0)))
        assertEquals(listOf(listOf(1.0 to 1.0, 1.0 to 2.0, 1.0 to 3.0, 1.0 to 4.0, 1.0 to 0.0)), sends("climate.fan", taught("climate.fan", r)))
        assertEquals(listOf(listOf(24.0 to 24.0, 22.0 to 22.0)), sends("climate.temp", taught("climate.temp", r)))
        assertEquals(listOf(listOf(1.0 to 1.0, 1.0 to 0.0)), sends("climate.ac", taught("climate.ac", r)))
        for ((why, b) in mapOf(
            "не все ступени" to taught("seat.heat.fl", r, values = listOf(1.0, 2.0)), "одинаковые" to taught("seat.heat.fl", r, values = listOf(1.0, 1.0, 2.0)),
            "выключено = ступень" to taught("seat.heat.fl", r, before = 2.0), "исходный обдув не отмечен" to taught("climate.airflow", r, before = 4.0),
            "вентилятор не по ступеням" to taught("climate.fan", r, values = listOf(1.0, 2.0)), "уставка вне сетки" to taught("climate.temp", r, values = listOf(24.3)),
            "уставка вне пределов" to taught("climate.temp", r, values = listOf(40.0)), "не изменилось" to taught("climate.auto", r, before = 1.0)
        )) {
            assertTrue(why, WriteRules.walks(WriteAllow.of(b.action)!!, b).isEmpty())
            assertTrue(why, WriteRules.walkRefusal(WriteAllow.of(b.action)!!, b)!!.contains("обучите функцию заново"))
            assertTrue(why, WriteRules.plans(WriteAllow.of(b.action)!!, env(r, gate = WriteGate.OTHER), own(b)).isEmpty())
        }
    }

    // ── Строки обычных команд ───────────────────────────────────────────────────────────

    /** Карточки, сценарии и руль шлют прежние строки; к выученному номеру они приводятся в одном месте. */
    @Test
    fun ordinaryCommandsAreRoutedToTheVerifiedNumber() {
        val e = env(n260717, fw260717, "F515", WriteGate.OTHER)
        val all = own(*WriteAllow.ALL.map { s -> taught(s.action, n260717).let { it.with(WriteRules.plans(s, e, own(it)).first()) } }.toTypedArray())
        fun route(line: String, own: Map<String, LearnedBinding> = all) = LearnedRoute.of(line) { CommandResolver.resolve(it, e, own) }
        fun line(l: String) = (route(l) as LearnedRoute.Send).cmd.line
        assertEquals("l seat.heat.fl 0x21400298 2", line(SeatZone.DRIVER.line(SeatChannel.HEAT, 2)))
        assertEquals("l steering.heat 0x214002cd 4", line(SteeringHeat.commandLine(0)))
        assertEquals("l climate.auto 0x21400369 press", line(CarPropTransport.fifoPressKey("ID_HVAC_AUTO_ON")!!))
        assertEquals("l climate.fan.up 0x2140036a press", line(CarPropTransport.fifoPress(CarPropTransport.FAN_UP)))
        assertEquals("l climate.fan.down 0x2140036b press", line(CarPropTransport.fifoPress(CarPropTransport.FAN_DOWN)))
        assertEquals("l climate.temp 0x21600290 22.5", line(CarPropTransport.fifoSet("ID_HVAC_TEMP_FL", "22.5")!!))
        val mode = CarPropTransport.airflowLines("4")!!
        assertEquals("l climate.airflow 0x21400370 3", line(mode[0]))
        assertTrue("сброс кода делает демон", route(mode[1]) is LearnedRoute.Nothing)
        // Каждый ключ климата ведёт к своей функции, и строка статики — от её же номера.
        for (k in listOf("ID_HVAC_AUTO_ON", "ID_HVAC_AC_ON", "ID_HVAC_RECIRCLE", "ID_HVAC_POWER_ON", "ID_HVAC_REAR_DEFROST", "ID_HVAC_DEFROST_NOW", "ID_HVAC_TEMP_FL", "ID_HVAC_TEMP_FR"))
            assertEquals(k, CarPropTransport.action(k), WriteAllow.byRef(CarPropTransport.fifoLine(k, "22")!!.split(" ")[1])!!.action)
        val seat = (route(SeatZone.DRIVER.line(SeatChannel.HEAT, 0)) as LearnedRoute.Send).cmd
        assertTrue("выключение можно и на ходу", seat.off && seat.repeatable)
        assertFalse((route("p 0x2140035b 1000") as LearnedRoute.Send).cmd.repeatable)
        for (bad in listOf("s 0x2140028d 0 int 7", "s 0x21600285 0 float 35.0", "s 0x21600285 0 float 22.3", "p 0x2140028d 300", "s 0x2140035b 0 int 1", "s 0x2140028d 0 int x"))
            assertTrue(bad, route(bad) is LearnedRoute.Refuse)
        // Двери, окна, люк, ПТФ этим путём не ходят; не проверено — прежний путь и прежний отказ.
        for (l in listOf("s 0x21400289 0 int 100", "p 0x21400340 300", "p 0x21400341 300", "s 0x21400291 0 int 0", "s 0x214002e1 0 int 1", "g", "a", "q", "")) assertNull(l, route(l))
        assertNull(route(SeatZone.DRIVER.line(SeatChannel.HEAT, 2), emptyMap()))
        // Обратный порядок, подтверждённый проверкой: ступень 1 — это число 3.
        val back = taught("seat.heat.fl", n260717, values = listOf(3.0, 2.0, 1.0))
        val turned = back.with(WriteRules.plans(WriteAllow.of("seat.heat.fl")!!, e, own(back))[1])
        assertEquals("l seat.heat.fl 0x21400298 3", (route(SeatZone.DRIVER.line(SeatChannel.HEAT, 1), own(turned)) as LearnedRoute.Send).cmd.line)
    }

    /** Условия «сейчас»: каждое отдельно закрывает запись. */
    @Test
    fun carMustBeStandingAndTheScreenOpen() {
        val ok = CommandFacts(200L, 0, 15, true, true, true, null)
        assertNull(ok.refusal())
        assertNull("обычная команда: экран обучения не нужен", ok.copy(visible = null).refusal())
        for ((why, f) in mapOf(
            "едем" to ok.copy(speedKmh = 1), "скорость неизвестна" to ok.copy(speedKmh = null), "не P" to ok.copy(gear = 14), "селектор неизвестен" to ok.copy(gear = null),
            "зажигание" to ok.copy(ready = false), "зажигание неизвестно" to ok.copy(ready = null), "экран погас" to ok.copy(screenOn = false),
            "ушли с экрана" to ok.copy(visible = false), "автоматика" to ok.copy(automation = "Автоклимат EvoDeck"),
            "данные старые" to ok.copy(ageMs = 5_000L), "данных нет" to ok.copy(ageMs = null)
        )) assertNotNull(why, f.refusal())
    }

    /** Уставка полного привода: карточка берёт левую зону, только когда ею управляет проверенная команда; номер из кода — никогда. */
    @Test
    fun driverZoneFollowsTheVerifiedCommandOnly() {
        val raw = mapOf(ClimateSignals.LEFT_ZONE to 22.0)
        assertNull(ClimateSignals.setpoint(raw))
        assertTrue(ClimateSignals.otherZone(raw))
        assertEquals(ClimateSignals.OTHER_ZONE, ClimateSignals.setpointRefusal(raw))
        ClimateSignals.driverLeft = true
        assertEquals(22.0, ClimateSignals.setpoint(raw)!!, 0.0)
        assertFalse(ClimateSignals.otherZone(raw))
        assertEquals("номер из кода пишет в другую зону", ClimateSignals.OTHER_ZONE, ClimateSignals.setpointRefusal(raw))
    }
}
