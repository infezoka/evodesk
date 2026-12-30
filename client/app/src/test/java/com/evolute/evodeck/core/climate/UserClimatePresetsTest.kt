package com.evolute.evodeck.core.climate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Пользовательские пресеты: формат хранения (Properties-подобная строка),
 * валидация значений, уникальные id, лимит и построение команд.
 */
class UserClimatePresetsTest {

    private val morning = UserClimatePreset(
        id = "p1", name = "Утро", temp = 23.0, fan = 3, airflow = Airflow.FACE,
        ac = true, auto = true, defrost = false
    )

    @Test
    fun encodeDecodeRoundtrip() {
        val list = listOf(
            morning,
            UserClimatePreset(id = "p2", name = "Зима", temp = 27.5, fan = 9, defrost = true)
        )
        val text = UserClimatePresets.encode(list)
        assertTrue("формат должен быть читаемым", text.startsWith(UserClimatePresets.FORMAT))
        assertEquals(list, UserClimatePresets.decode(text))
    }

    @Test
    fun nameWithSeparatorsSurvivesRoundtrip() {
        val weird = morning.copy(name = "Дача; тест=100%\tи\nперевод")
        val back = UserClimatePresets.decode(UserClimatePresets.encode(listOf(weird)))
        assertEquals(1, back.size)
        assertEquals(weird.name, back[0].name)
    }

    @Test
    fun nullFieldsMeanDoNotTouch() {
        val p = UserClimatePreset(id = "x", name = "Проветривание", fan = null, temp = null)
        val back = UserClimatePresets.decode(UserClimatePresets.encode(listOf(p)))[0]
        assertNull(back.temp)
        assertNull(back.fan)
        assertNull(back.airflow)
        assertNull(back.ac)
        assertNull(back.auto)
        assertNull(back.defrost)
        // И команд из них не строится.
        assertTrue(UserClimatePresets.commands(p, known).isEmpty())
    }

    @Test
    fun brokenValuesBecomeNullInsteadOfGuessing() {
        // Температура вне 17…32 и не на сетке 0,5; вентилятор вне 1…9;
        // обдув — FOOT_WINDOW (с ГУ не выставляется); неизвестное имя режима.
        val text = listOf(
            UserClimatePresets.FORMAT,
            "p1\tКривой\t99.0\t42\tFOOT_WINDOW\t2\t\t",
            "p2\tНоль\t23.2\t0\tMARS\t\t1\t"
        ).joinToString("\n")
        val list = UserClimatePresets.decode(text)
        assertEquals(2, list.size)
        for (p in list) {
            assertNull("уставка $p", p.temp)
            assertNull("вентилятор $p", p.fan)
            assertNull("обдув $p", p.airflow)
        }
        // Некорректный флаг (2) не превращается в «включено».
        assertNull(list[0].ac)
        assertEquals(true, list[1].auto)
    }

    @Test
    fun brokenLinesAndDuplicatesAreSkipped() {
        val text = listOf(
            UserClimatePresets.FORMAT,
            "",
            "мусор без полей",
            "p1\tПервый\t22.0\t\t\t\t\t",
            "p1\tВторой\t24.0\t\t\t\t\t"
        ).joinToString("\n")
        val list = UserClimatePresets.decode(text)
        assertEquals(1, list.size)
        assertEquals("Первый", list[0].name)
        // Не формат — не читаем вовсе.
        assertTrue(UserClimatePresets.decode("какой-то старый блоб").isEmpty())
        assertTrue(UserClimatePresets.decode(null).isEmpty())
    }

    @Test
    fun deleteRemovesOnlyTheRequestedId() {
        val list = listOf(morning, morning.copy(id = "p2", name = "Вечер"))
        val left = UserClimatePresets.remove(list, "p1")
        assertEquals(listOf("p2"), left.map { it.id })
        assertEquals(list, UserClimatePresets.remove(list, "нет-такого"))
    }

    @Test
    fun idsAreUniqueAndGeneratedWhenBlank() {
        var list = emptyList<UserClimatePreset>()
        repeat(3) { i ->
            list = UserClimatePresets.merge(
                list,
                UserClimatePreset(id = "", name = "Набор $i", temp = 22.0)
            )
        }
        assertEquals(3, list.size)
        assertEquals(list.size, list.map { it.id }.distinct().size)
        assertTrue(list.none { it.id.isBlank() })
        // Новый id не совпадает с уже занятым.
        assertEquals("p4", UserClimatePresets.newId(list))
    }

    @Test
    fun saveReplacesBySameId() {
        val list = UserClimatePresets.merge(listOf(morning), morning.copy(name = "Утро 2"))
        assertEquals(1, list.size)
        assertEquals("Утро 2", list[0].name)
    }

    @Test
    fun limitIsTwentyPresets() {
        var list = emptyList<UserClimatePreset>()
        repeat(UserClimatePresets.MAX + 5) { i ->
            list = UserClimatePresets.merge(list, UserClimatePreset(id = "", name = "P$i", temp = 22.0))
        }
        assertEquals(UserClimatePresets.MAX, list.size)
        // Замена существующего работает и на заполненном списке.
        val replaced = UserClimatePresets.merge(list, list[0].copy(name = "Обновлён"))
        assertEquals(UserClimatePresets.MAX, replaced.size)
        assertEquals("Обновлён", replaced[0].name)
    }

    /** Машина: AUTO выкл, A/C выкл, обдув стекла вкл, обдув в ноги. */
    private val known = ClimateState(
        targetTemp = 21.0, fan = 2, airflow = Airflow.FOOT,
        ac = false, auto = false, defrost = true, power = true
    )

    @Test
    fun commandsFollowPresetFields() {
        val cmds = UserClimatePresets.commands(morning, known)
        // FOOT → FACE: одна команда с целевым режимом (код режима, не листалка).
        assertEquals(
            listOf(
                ClimateControl.AUTO, ClimateControl.TEMP, ClimateControl.FAN,
                ClimateControl.AIRFLOW, ClimateControl.AC, ClimateControl.DEFROST
            ),
            cmds.map { it.control }
        )
        // Все команды валидны для контроллера, ключи — из белого списка.
        cmds.forEach { assertNull(ClimateCommands.validate(it)) }
        assertEquals("23.00000", cmds.first { it.control == ClimateControl.TEMP }.value)
        assertEquals("1", cmds.first { it.control == ClimateControl.AC }.value)
        assertEquals("0", cmds.first { it.control == ClimateControl.DEFROST }.value)
        assertEquals(
            listOf(Airflow.FACE.adapterValue.toString()),
            cmds.filter { it.control == ClimateControl.AIRFLOW }.map { it.value }
        )
    }

    @Test
    fun autoOffIsNotRepresentableAsCommand() {
        // Отдельной клавиши «AUTO выключить» нет: auto=false не даёт команды.
        val p = UserClimatePreset(id = "p1", name = "Без авто", auto = false)
        assertTrue(UserClimatePresets.commands(p, known).isEmpty())
        // А defrost=false при включённом обдуве стекла честно шлёт 0.
        val d = UserClimatePresets.commands(p.copy(defrost = false), known)
        assertEquals(listOf(ClimateControl.DEFROST), d.map { it.control })
        assertEquals("0", d[0].value)
    }

    // ------------------------------------------- команды от текущего состояния

    @Test
    fun togglesMatchingStateSendNothing() {
        // A/C, AUTO, обдув стекла и обдув уже как в пресете — ни одного нажатия:
        // клавиши-тумблеры при «слепой» отправке сделали бы обратное.
        val state = known.copy(ac = true, auto = true, defrost = false, airflow = Airflow.FACE)
        val cmds = UserClimatePresets.commands(morning.copy(temp = null, fan = null), state)
        assertTrue("лишние нажатия: $cmds", cmds.isEmpty())
    }

    @Test
    fun unknownStateDoesNotPressBlindly() {
        // Состояние не пришло: тумблеры (включая AUTO) не трогаем, абсолютные
        // значения (уставка, вентилятор, код режима обдува) — шлём.
        val cmds = UserClimatePresets.commands(morning, ClimateState())
        assertEquals(
            listOf(ClimateControl.TEMP, ClimateControl.FAN, ClimateControl.AIRFLOW),
            cmds.map { it.control }
        )
    }

    @Test
    fun airflowStepsAreOneAbsoluteTarget() {
        assertEquals(emptyList<Airflow>(), UserClimatePresets.airflowSteps(Airflow.FOOT, Airflow.FOOT))
        assertEquals(listOf(Airflow.FACE_FOOT), UserClimatePresets.airflowSteps(Airflow.FACE, Airflow.FACE_FOOT))
        // Код режима абсолютный: одна команда при любом исходном режиме, даже неизвестном.
        assertEquals(emptyList<Airflow>(), UserClimatePresets.airflowSteps(Airflow.FACE, Airflow.WINDOW))
        assertEquals(listOf(Airflow.FACE_FOOT), UserClimatePresets.airflowSteps(Airflow.FOOT_WINDOW, Airflow.FACE_FOOT))
        assertEquals(listOf(Airflow.FOOT), UserClimatePresets.airflowSteps(null, Airflow.FOOT))
        // «Ноги+стекло» с ГУ не выставляется — не шлём.
        assertEquals(emptyList<Airflow>(), UserClimatePresets.airflowSteps(Airflow.FACE, Airflow.FOOT_WINDOW))
    }

    @Test
    fun presetGoesToDaemonAsExpectedFifoLines() {
        // Что реально уйдёт демону: порядок строк FIFO и удержание клавиш.
        val p = morning.copy(auto = null, fan = null)
        val lines = UserClimatePresets.commands(p, known).flatMap { cmd ->
            CarPropTransport.fifoLines(cmd.key, cmd.value).orEmpty()
        }
        assertEquals(
            listOf(
                "s 0x21600285 0 float 23.0",
                // Обдув FOOT → FACE: код режима 1, пауза (транспорт), сброс в 0.
                "s 0x21400362 0 int 1",
                "s 0x21400362 0 int 0",
                // A/C: нажатие 300 мс; обдув стекла — тумблер, выключение = нажатие.
                "p 0x21400359 300",
                "p 0x21400366 1000"
            ),
            lines
        )
    }

    @Test
    fun validatedDropsOutOfRangeAndSnapsNothing() {
        val v = UserClimatePresets.validated(
            UserClimatePreset(id = "  p9 ", name = "  Тест  ", temp = 33.0, fan = 10, airflow = Airflow.FOOT_WINDOW)
        )
        assertEquals("p9", v.id)
        assertEquals("Тест", v.name)
        assertNull(v.temp)
        assertNull(v.fan)
        assertNull(v.airflow)
        assertFalse(v.name.isEmpty())
    }

    /**
     * Удалённый пресет убирается и с карточки: новый пресет получит тот же `pN`
     * ([UserClimatePresets.newId]) и не должен сам появиться на карточке.
     */
    @Test
    fun deletedPresetLeavesCardAndReusedIdIsNotShown() {
        val list = listOf(
            UserClimatePreset(id = "p1", name = "Лето"),
            UserClimatePreset(id = "p2", name = "Зима")
        )
        val card = setOf("builtin:Разморозка", "p1", "p2")
        val left = UserClimatePresets.remove(list, "p2")
        val cardLeft = UserClimatePresets.cardWithout(card, "p2")
        assertEquals(setOf("builtin:Разморозка", "p1"), cardLeft)
        // Новый пресет переиспользует освободившийся id, но на карточке его нет.
        val reused = UserClimatePresets.newId(left)
        assertEquals("p2", reused)
        assertFalse(reused in cardLeft)
        // Неизвестный id и пробелы — без лишних изменений.
        assertEquals(cardLeft, UserClimatePresets.cardWithout(cardLeft, "p9"))
        assertEquals(setOf("builtin:Разморозка"), UserClimatePresets.cardWithout(cardLeft, " p1 "))
    }
}
