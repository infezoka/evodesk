package com.evolute.evodeck.scenario

/**
 * Каталог функций автомобиля, доступных сценариям.
 *
 * Только чистые данные и маппинг «функция + значение → команда»: ни одного Android-вызова.
 * Команды идут двумя путями, которые уже проверены в EvoDeck:
 *  - строкой в FIFO демона климата [com.evolute.evodeck.core.climate.CarPropTransport.FIFO]
 *    (`s <id> <area> <type> <value>` — запись CarProperty, `p <id> <hold_ms>` — нажатие клавиши);
 *  - ключом вендорского адаптера `set <key> <value>` через
 *    [com.evolute.evodeck.core.PlatformAdapterClient] (binder из процесса EvoDeck).
 *
 * [FeatureAvailability.VERIFIED] — команда проверена на машине (климат, 2026-12-10).
 * [FeatureAvailability.CANDIDATE] — свойство/ключ в прошивке есть и помечено writable,
 * но поведение на машине не подтверждено; рантайм выполняет такие команды только после
 * явного разрешения в редакторе ([ScenarioSafety]).
 */
enum class FeatureCategory(val title: String) {
    CLIMATE("Климат"),
    SEATS("Сиденья"),
    STEERING("Руль"),
    DOORS("Двери и окна")
}

/** Иконка функции в редакторе; пути рисует UI (`ui/scenario`). */
enum class FeatureIcon { TEMP, FAN, AIRFLOW, RECIRC, DEFROST, AUTO, AC, SEAT_HEAT, SEAT_VENT, WINDOW, MODE, POWER }

/** Насколько команда подтверждена на машине. */
enum class FeatureAvailability(val title: String) {
    VERIFIED("проверено"),
    CANDIDATE("не проверено")
}

/** Куда уходит команда функции. */
sealed interface FeatureCommand {
    /** Прямая запись CarProperty через демон климата. */
    data class Write(val id: String, val area: Int, val type: String) : FeatureCommand

    /** Нажатие вендорской клавиши: set 1 → пауза → set 0. */
    data class Press(val id: String, val holdMs: Int) : FeatureCommand

    /**
     * Ключ `ISeresPlatformAdapter`: `set <key> <value>` через
     * [com.evolute.evodeck.core.PlatformAdapterClient] из процесса EvoDeck.
     * [fixedValue] — в адаптер всегда уходит эта строка, а значение сценария лишь
     * выбирает «выполнить» (например, `doors.unlock=1.0` → `ID_VCH_DRIVER_DOOR_LOCK_STATUS=0`).
     * null — уходит целое значение сценария.
     */
    data class Adapter(val key: String, val fixedValue: String? = null) : FeatureCommand
}

/** Допустимое значение параметра функции и его подпись. */
data class FeatureValue(val value: Double, val label: String)

/** Функция каталога: что делает, как выглядит в UI и какой командой записывается. */
data class ScenarioFeature(
    val id: String,
    val category: FeatureCategory,
    val title: String,
    val icon: FeatureIcon,
    val command: FeatureCommand,
    val values: List<FeatureValue>,
    val availability: FeatureAvailability = FeatureAvailability.VERIFIED,
    /** Пояснение для UI и документации: что именно не проверено. */
    val note: String = ""
) {
    /** Есть ли выбор значения (температура, уровень) или это просто «выполнить». */
    val selectable: Boolean get() = values.size > 1
}

object ScenarioFeatures {

    /** Ступени подогрева/вентиляции сиденья: 0 — выкл, 1…3 — уровень. */
    private val levels = listOf(
        FeatureValue(0.0, "выкл"),
        FeatureValue(1.0, "1"),
        FeatureValue(2.0, "2"),
        FeatureValue(3.0, "3")
    )

    private val onOff = listOf(FeatureValue(0.0, "выкл"), FeatureValue(1.0, "вкл"))

    private val press = listOf(FeatureValue(1.0, "Выполнить"))

    /** Уставка: 17…32 °C с шагом 0.5, как в ClimateLimits. */
    private val temperatures: List<FeatureValue> = buildList {
        var t = 17.0
        while (t <= 32.0 + 1e-9) {
            add(FeatureValue(t, num(t)))
            t += 0.5
        }
    }

    /**
     * Удержание клавиши — те же значения, что у карточки климата
     * ([com.evolute.evodeck.core.climate.CarPropTransport], проверено 2026-12-12):
     * вентилятор и A/C — 300 мс; AUTO, обдув, забор воздуха — 1 с (300 мс не срабатывает).
     */
    private const val HOLD_STEP_MS = com.evolute.evodeck.core.climate.CarPropTransport.HOLD_STEP_MS
    private const val HOLD_AC_MS = com.evolute.evodeck.core.climate.CarPropTransport.HOLD_TOGGLE_MS
    private const val HOLD_KEY_MS = com.evolute.evodeck.core.climate.CarPropTransport.HOLD_KEY_MS

    /** Люк: закрыть, если открыт (статус ID_VCH_ROOF_POSITION/0x2140044f + `ID_VCH_ROOF_POSITION=0`). */
    const val SUNROOF_CLOSE_IF_OPEN = "sunroof.close_if_open"

    /** Ключ адаптера положения люка: 0 — закрыт, 100 — открыт (так закрывает штатный адаптер). */
    const val ROOF_POSITION_KEY = "ID_VCH_ROOF_POSITION"

    /** Шторка люка: закрыть (ключ адаптера, статус не читается). */
    const val SUNSHADE_CLOSE = "sunshade.close"

    /**
     * Ключ-команда шторки люка. Значения — как в штатный адаптер (dex, рецепты `sunshade_open` /
     * `sunshade_close` / `sunshade_stop`): "1" — открыть, "2" — закрыть, "3" — стоп.
     * "0" — не команда: адаптер принимал вызов, readback оставался 1, шторка не двигалась
     * (журнал машины 1.81). Положение — отдельный ключ ID_VCH_ROOF_SUNSHADER_POSITION.
     */
    const val SUNSHADE_OPEN_KEY = "ID_VCH_ROOF_SUNSHADER_OPEN"
    const val SUNSHADE_CMD_OPEN = "1"
    const val SUNSHADE_CMD_CLOSE = "2"
    const val SUNSHADE_CMD_STOP = "3"

    /** Статус люка `BCM_SUNROOFSTS`, чтение из потока машины. */
    const val SUNROOF_STATUS_ID = "0x2140044f"

    /**
     * Статус люка подтверждён на машине (0 — закрыт, > 0 — открыт). Пока false, статус 0
     * не останавливает закрытие: если датчик «немой» (всегда 0, как масса сиденья), правило
     * никогда не закрыло бы люк. Закрытие закрытого люка ничего не меняет. После проверки
     * на машине (кнопка «Проверить» показывает статус до/после) — выставить true.
     */
    const val SUNROOF_STATUS_VERIFIED = false

    /** Что делать с люком по статусу. */
    enum class CloseDecision {
        /** Открыт — закрыть. */
        CLOSE,
        /** Закрыт по подтверждённому статусу — ничего не слать (успех). */
        SKIP_CLOSED,
        /** Статус 0, но не подтверждён, или данных нет — закрыть на всякий случай. */
        CLOSE_UNSURE
    }

    /**
     * Решение «закрыть, если открыт» по статусу люка [status] (null — нет свежих данных).
     * [statusVerified] — семантика статуса подтверждена на машине ([SUNROOF_STATUS_VERIFIED]).
     */
    fun sunroofDecision(status: Double?, statusVerified: Boolean = SUNROOF_STATUS_VERIFIED): CloseDecision = when {
        status == null || status.isNaN() -> CloseDecision.CLOSE_UNSURE
        status > 0.5 -> CloseDecision.CLOSE
        statusVerified -> CloseDecision.SKIP_CLOSED
        else -> CloseDecision.CLOSE_UNSURE
    }

    /** Что делать с клавишей-тумблером при желаемом состоянии. */
    enum class ToggleDecision {
        /** Состояние отличается — нажать один раз. */
        PRESS,
        /** Уже в нужном состоянии — ничего не нажимать (успех). */
        SKIP,
        /** Состояние неизвестно/устарело — не нажимать: слепое нажатие могло бы выключить. */
        UNKNOWN
    }

    /**
     * Решение для тумблера (обдув стекла): [current] — статус `0x214004b7` из свежего
     * снимка (null — нет данных), [want] — желаемое состояние из значения сценария.
     */
    fun toggleDecision(current: Boolean?, want: Boolean): ToggleDecision = when (current) {
        null -> ToggleDecision.UNKNOWN
        want -> ToggleDecision.SKIP
        else -> ToggleDecision.PRESS
    }

    /** Значение сценария тумблера → желаемое состояние (1 — вкл, 0 — выкл). */
    fun wantOn(value: Double): Boolean = value >= 0.5

    /**
     * Команда адаптера для функции: `["set", key, value]`; null — команда не через адаптер.
     * Значение — [FeatureCommand.Adapter.fixedValue], иначе целое значение сценария.
     */
    fun adapterArgs(feature: ScenarioFeature, value: Double): List<String>? = when (val c = feature.command) {
        is FeatureCommand.Adapter -> listOf("set", c.key, c.fixedValue ?: value.toInt().toString())
        is FeatureCommand.Write, is FeatureCommand.Press -> null
    }

    /** Число без локали и лишних нулей: 17 → «17», 17.5 → «17.5». */

    val ALL: List<ScenarioFeature> = listOf(
        // ---------------------------------------------------------------- Климат
        ScenarioFeature(
            "climate.temp", FeatureCategory.CLIMATE, "Температура, водитель", FeatureIcon.TEMP,
            FeatureCommand.Write("0x21600285", 0, "float"), temperatures
        ),
        ScenarioFeature(
            "climate.temp_pass", FeatureCategory.CLIMATE, "Температура, пассажир", FeatureIcon.TEMP,
            FeatureCommand.Write("0x21600284", 0, "float"), temperatures,
            FeatureAvailability.CANDIDATE,
            "Свойство пассажирской зоны есть в адаптере; проверена только зона водителя (0x21600285)."
        ),
        ScenarioFeature(
            "climate.fan_up", FeatureCategory.CLIMATE, "Вентилятор: ступень выше", FeatureIcon.FAN,
            FeatureCommand.Press("0x2140035c", HOLD_STEP_MS), press,
            note = "Уровень относительный: одно нажатие = одна ступень (статус 0x214004ad)."
        ),
        ScenarioFeature(
            "climate.fan_down", FeatureCategory.CLIMATE, "Вентилятор: ступень ниже", FeatureIcon.FAN,
            FeatureCommand.Press("0x2140035d", HOLD_STEP_MS), press,
            note = "Уровень относительный: одно нажатие = одна ступень (статус 0x214004ad)."
        ),
        ScenarioFeature(
            "climate.airflow", FeatureCategory.CLIMATE, "Режим обдува", FeatureIcon.AIRFLOW,
            FeatureCommand.Write("0x21400362", 0, "int"),
            // Значение — Airflow.adapterValue; в машину уходит код режима 1/3/5 с
            // удержанием и сбросом в 0 (CarPropClimateTransport, проверено 2026-12-19).
            // «Стекло» здесь нет: Airflow.WINDOW не выставляется кодом, обдув стекла —
            // отдельная функция climate.defrost.
            listOf(
                FeatureValue(1.0, "лицо"),
                FeatureValue(4.0, "лицо и ноги"),
                FeatureValue(2.0, "ноги")
            ),
            note = "0x21400362 — код режима, а не листалка; обдув стекла — отдельной функцией."
        ),
        ScenarioFeature(
            "climate.airlet", FeatureCategory.CLIMATE, "Забор воздуха: переключить", FeatureIcon.RECIRC,
            FeatureCommand.Press("0x21400367", HOLD_KEY_MS), press
        ),
        ScenarioFeature(
            "climate.defrost", FeatureCategory.CLIMATE, "Обдув стекла", FeatureIcon.DEFROST,
            FeatureCommand.Press("0x21400366", HOLD_KEY_MS), onOff,
            note = "Клавиша-тумблер (статус 0x214004b7): значение — желаемое состояние; клавиша " +
                "нажимается только если статус свежий и отличается. Без статуса — ничего не делаем."
        ),
        ScenarioFeature(
            "climate.auto", FeatureCategory.CLIMATE, "AUTO: нажать", FeatureIcon.AUTO,
            FeatureCommand.Press("0x2140035b", HOLD_KEY_MS), press
        ),
        ScenarioFeature(
            "climate.ac", FeatureCategory.CLIMATE, "A/C: нажать", FeatureIcon.AC,
            FeatureCommand.Press("0x21400359", HOLD_AC_MS), press
        ),

        // --------------------------------------------------------------- Сиденья
        seat("seat.heat.fl", "Подогрев: водитель", "0x2140028d", FeatureIcon.SEAT_HEAT, levels),
        seat("seat.heat.fr", "Подогрев: пассажир", "0x2140028e", FeatureIcon.SEAT_HEAT, levels),
        seat("seat.vent.fl", "Вентиляция: водитель", "0x2140028f", FeatureIcon.SEAT_VENT, levels),
        seat("seat.vent.fr", "Вентиляция: пассажир", "0x21400290", FeatureIcon.SEAT_VENT, levels),
        seat("seat.heat.rl", "Подогрев: задний левый", "0x214002b4", FeatureIcon.SEAT_HEAT, levels),
        seat("seat.heat.rr", "Подогрев: задний правый", "0x214002b5", FeatureIcon.SEAT_HEAT, levels),
        seat("seat.vent.rl", "Вентиляция: задний левый", "0x214002b6", FeatureIcon.SEAT_VENT, levels),
        seat("seat.vent.rr", "Вентиляция: задний правый", "0x214002b7", FeatureIcon.SEAT_VENT, levels),

        // ------------------------------------------------------------- Руль
        ScenarioFeature(
            "wheel.heat", FeatureCategory.STEERING, "Обогрев руля", FeatureIcon.SEAT_HEAT,
            FeatureCommand.Write("0x214002c1", 0, "int"),
            listOf(
                FeatureValue(4.0, "выкл"),
                FeatureValue(1.0, "1"),
                FeatureValue(2.0, "2"),
                FeatureValue(3.0, "3")
            ),
            FeatureAvailability.VERIFIED,
            note = "Проверено на машине 2026-12-22: команда 0x214002c1 (1/2/3 — ступени, 4 — выкл), " +
                "статус 0x21400423 (4/0 — выкл, 1/2/3 — ступени)."
        ),

        // ---------------------------------------------------------- Двери и окна
        ScenarioFeature(
            "sunroof.close", FeatureCategory.DOORS, "Люк: закрыть", FeatureIcon.WINDOW,
            FeatureCommand.Adapter(ROOF_POSITION_KEY, fixedValue = "0"),
            listOf(FeatureValue(0.0, "закрыть")),
            FeatureAvailability.CANDIDATE,
            "Адаптер ID_VCH_ROOF_POSITION = 0 (0 — закрыт, 100 — открыт; так закрывает штатный адаптер) через " +
                "PlatformAdapterClient из процесса EvoDeck. Запись CarProperty 0x21400291 люк не закрывала. " +
                "В EvoDeck на машине не проверено."
        ),
        // Люк «если открыт»: та же запись ID_VCH_ROOF_POSITION = 0, но сначала смотрим
        // положение (адаптер из процесса EvoDeck, иначе BCM_SUNROOFSTS 0x2140044f из потока,
        // см. [sunroofDecision]). Пока статус не подтверждён, 0 закрытие не отменяет.
        ScenarioFeature(
            SUNROOF_CLOSE_IF_OPEN, FeatureCategory.DOORS, "Люк: закрыть, если открыт", FeatureIcon.WINDOW,
            FeatureCommand.Adapter(ROOF_POSITION_KEY, fixedValue = "0"),
            listOf(FeatureValue(0.0, "закрыть")),
            FeatureAvailability.CANDIDATE,
            "Адаптер ID_VCH_ROOF_POSITION = 0 после проверки положения (ID_VCH_ROOF_POSITION, иначе статус " +
                "0x2140044f): > 0 — открыт, закрываем; 0 — закрыт (пока статус не подтверждён на машине, " +
                "закрытие всё равно отправляется — для закрытого люка команда ничего не меняет); нет данных — " +
                "закрываем. В EvoDeck на машине не проверено."
        ),
        // Шторка: CarProperty для неё неизвестен, только ключ адаптера. штатный адаптер закрывает
        // командой ID_VCH_ROOF_SUNSHADER_OPEN = "2" (не "0"). Значение сценария (0.0/1.0 в
        // старых правилах) игнорируется — уходит fixedValue. «Закрыть» шлётся всегда.
        ScenarioFeature(
            SUNSHADE_CLOSE, FeatureCategory.DOORS, "Шторка люка: закрыть", FeatureIcon.WINDOW,
            FeatureCommand.Adapter(SUNSHADE_OPEN_KEY, fixedValue = SUNSHADE_CMD_CLOSE),
            listOf(FeatureValue(0.0, "закрыть")),
            FeatureAvailability.CANDIDATE,
            "Адаптер ID_VCH_ROOF_SUNSHADER_OPEN = 2 (команда «закрыть», как в штатный адаптер: 1 — открыть, " +
                "2 — закрыть, 3 — стоп) через PlatformAdapterClient из процесса EvoDeck. Значение 0 " +
                "адаптер принимал, но шторка не двигалась. Readback этого ключа не отражает положение. " +
                "Значение 2 в EvoDeck на машине не проверено."
        ),
        window("window.fl", "Окно: переднее левое", "0x21400289"),
        window("window.fr", "Окно: переднее правое", "0x2140028a"),
        window("window.rl", "Окно: заднее левое", "0x2140028b"),
        window("window.rr", "Окно: заднее правое", "0x2140028c"),
        ScenarioFeature(
            "doors.unlock", FeatureCategory.DOORS, "Двери: отпереть", FeatureIcon.WINDOW,
            FeatureCommand.Adapter("ID_VCH_DRIVER_DOOR_LOCK_STATUS", fixedValue = "0"), press,
            FeatureAvailability.CANDIDATE,
            "Адаптер ID_VCH_DRIVER_DOOR_LOCK_STATUS = 0 через PlatformAdapterClient (так отпирает штатный адаптер: " +
                "«Включили P → Отпереть двери»). Клавиша IVI_UNLOCK_SW 0x21400340 двери не отпирала. " +
                "Отпирание асинхронное — readback не сверяется. В EvoDeck на машине не проверено."
        ),
        ScenarioFeature(
            "doors.lock", FeatureCategory.DOORS, "Двери: запереть", FeatureIcon.WINDOW,
            FeatureCommand.Press("0x21400341", HOLD_KEY_MS), press,
            FeatureAvailability.CANDIDATE,
            "IVI_LOCK_SW 0x21400341 (press 300 мс); на машине не проверено."
        )
    )

    private fun seat(
        id: String,
        title: String,
        prop: String,
        icon: FeatureIcon,
        values: List<FeatureValue>
    ) = ScenarioFeature(
        id, FeatureCategory.SEATS, title, icon,
        FeatureCommand.Write(prop, 0, "int"), values,
        // Передний ряд проверен на машине 2026-12-20, задний — 2026-12-21:
        // запись 0x2140028d…90 / 0x214002b4…b7 меняет статус 0x21400244…47 /
        // 0x2140024c…4f 1:1 (docs/VEHICLE-SIGNALS.md).
        FeatureAvailability.VERIFIED,
        "Команда $prop проверена на машине (статус меняется 1:1), выполняется через очередь карточек сидений."
    )

    private fun window(id: String, title: String, prop: String) = ScenarioFeature(
        id, FeatureCategory.DOORS, title, FeatureIcon.WINDOW,
        FeatureCommand.Write(prop, 0, "int"),
        listOf(FeatureValue(0.0, "закрыть"), FeatureValue(1.0, "открыть")),
        FeatureAvailability.CANDIDATE,
        "Записываемое вендорское свойство $prop (только запись); 0/1 — предположение, на машине не проверено. " +
            "IVI_WINDOW_SET 0x21400288 не выводится: смысл значения неизвестен."
    )

    private val byId: Map<String, ScenarioFeature> = ALL.associateBy { it.id }

    fun byId(id: String): ScenarioFeature? = byId[id.trim()]

    fun byCategory(category: FeatureCategory): List<ScenarioFeature> = ALL.filter { it.category == category }

    /** Значение параметра по точному совпадению (или null — такого варианта в каталоге нет). */
    fun valueOf(feature: ScenarioFeature, value: Double): FeatureValue? =
        feature.values.firstOrNull { Math.abs(it.value - value) < 1e-9 }

    fun accepts(feature: ScenarioFeature, value: Double): Boolean =
        !value.isNaN() && valueOf(feature, value) != null

    /** Подпись значения «выключено» в каталоге: по нему ищется значение возврата. */
    const val OFF_LABEL = "выкл"

    /**
     * Во что вернуть функцию после «включить на время»: значение «выкл» из каталога.
     * null — возврат невозможен или не нужен: у функции нет «выкл» (нажатия клавиш,
     * уставка температуры, окна/люк — автоматическое движение стекла не планируем) или
     * [value] уже «выкл».
     */
    fun revertValue(feature: ScenarioFeature, value: Double): Double? {
        val off = feature.values.firstOrNull { it.label == OFF_LABEL } ?: return null
        return if (Math.abs(off.value - value) < 1e-9) null else off.value
    }

    /** Салон (`AC_INCARTEMP`): по нему пресеты и редактор выключают подогрев и вентиляцию. */
    const val CABIN_TEMP_ID = com.evolute.evodeck.core.climate.ClimateSignals.IN_CAR

    /**
     * Показывает ли машина, что функция выключена: статус сиденья 0, руля 0/4, обдува стекла 0.
     * null — статуса у функции нет или он не прочитан.
     */
    fun isOff(featureId: String, values: Map<String, Double>): Boolean? {
        com.evolute.evodeck.core.seat.SeatZone.ofFeature(featureId)?.let { (zone, channel) ->
            return level(values, zone.statusId(channel))?.let { it == 0 }
        }
        return when (featureId) {
            WHEEL_HEAT -> com.evolute.evodeck.core.steering.SteeringHeat
                .decode(readSignal(values, com.evolute.evodeck.core.steering.SteeringHeat.STATUS_ID))?.let { it == 0 }
            DEFROST -> level(values, "0x214004b7")?.let { it == 0 }
            else -> null
        }
    }

    private fun level(values: Map<String, Double>, id: String): Int? =
        readSignal(values, id)?.takeIf { !it.isNaN() }?.toInt()

    /** Обогрев руля: 1…3 — ступени, 4 — выкл. */
    const val WHEEL_HEAT = "wheel.heat"

    /** Можно ли выбрать длительность «на 10/20 минут» для функции с этим значением. */
    fun supportsDuration(feature: ScenarioFeature, value: Double): Boolean =
        accepts(feature, value) && revertValue(feature, value) != null

    /**
     * Строка FIFO демона климата для функции; null — команда идёт не через FIFO (адаптер).
     */
    fun fifoLine(feature: ScenarioFeature, value: Double): String? {
        // Режим обдува — две записи с паузой (код, затем 0): идёт через транспорт климата.
        if (feature.id == AIRFLOW) return null
        return when (val c = feature.command) {
            is FeatureCommand.Write -> {
                val v = if (c.type == "float") num(value) else value.toInt().toString()
                "s ${c.id} ${c.area} ${c.type} $v"
            }
            is FeatureCommand.Press -> "p ${c.id} ${c.holdMs}"
            is FeatureCommand.Adapter -> null
        }
    }

    /** Функция «режим обдува»: значение — [com.evolute.evodeck.core.climate.Airflow.adapterValue]. */
    const val AIRFLOW = "climate.airflow"

    /** Функция «обдув стекла»: 1 — включить, 0 — выключить (клавиша-тумблер + статус). */
    const val DEFROST = "climate.defrost"

    private fun num(d: Double): String =
        if (d == Math.floor(d) && Math.abs(d) < 1e12) d.toLong().toString() else d.toString()
}
