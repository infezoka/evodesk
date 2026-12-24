package com.evolute.evodeck.scenario

/**
 * Единый справочник русских подписей для всего, что видит пользователь в сценариях.
 *
 * Правило: технические ключи (`speed`, `batteryTemp`) и сырые propId (`0x214028c2`)
 * в основной список не попадают. Ключ нужен только для хранения правила, а человеку
 * показывается [title] с единицей измерения. Сырой id выводится лишь в экспертной
 * подсказке [expert].
 *
 * Здесь нет Android-вызовов: объект используют и UI, и unit-тесты.
 */
object ScenarioLabels {

    /** Русское название сигнала по короткому ключу каталога. */
    private val SIGNAL_TITLES: Map<String, String> = linkedMapOf(
        "speed" to "Скорость",
        "power" to "Мощность ВВБ",
        "accelPos" to "Педаль газа",
        "soc" to "Заряд ВВБ",
        "batteryTemp" to "Температура в салоне",
        "fuel" to "Остаток топлива",
        "voltage" to "Напряжение на входе зарядки",
        "current" to "Ток зарядки от сети",
        "engineRpm" to "Обороты ДВС",
        "voltageHv" to "Напряжение ВВБ",
        "climateFan" to "Вентилятор, ступень",
        "climateAirflow" to "Режим обдува",
        "climateAuto" to "Климат: AUTO",
        "climateAc" to "Климат: A/C",
        "climateDefrost" to "Обдув стекла включён",
        "climatePower" to "Климат включён",
        "gear" to "Передача",
        "climate" to "Уставка климата",
        "gearSel" to "Селектор передач",
        "brake" to "Педаль тормоза",
        "drSeatMass" to "Масса сиденья водителя",
        "passSeatMass" to "Масса сиденья пассажира",
        "flSeatHeat" to "Подогрев сиденья водителя",
        "flSeatVent" to "Вентиляция сиденья водителя",
        "frSeatHeat" to "Подогрев сиденья пассажира",
        "frSeatVent" to "Вентиляция сиденья пассажира",
        "rlSeatHeat" to "Подогрев заднего левого сиденья",
        "rlSeatVent" to "Вентиляция заднего левого сиденья",
        "rrSeatHeat" to "Подогрев заднего правого сиденья",
        "rrSeatVent" to "Вентиляция заднего правого сиденья",
        "steerWheelHeat" to "Обогрев руля",
        "doorLock" to "Замок двери водителя",
        "sunroof" to "Люк",
        "winFl" to "Окно переднее левое",
        "winFr" to "Окно переднее правое",
        "winRl" to "Окно заднее левое",
        "winRr" to "Окно заднее правое",
        "rearDefrost" to "Обогрев заднего стекла",
        "outsideTemp" to "Температура на улице",
        "pm25Cabin" to "Мелкая пыль в салоне",
        "carReady" to "Готова к езде",
        "driveModeState" to "Режим езды",
        "tractionMode" to "Режим тяги",
        "regenLevel" to "Рекуперация",
        "hazard" to "Аварийная сигнализация",
        "turnLeft" to "Левый поворотник",
        "turnRight" to "Правый поворотник",
        "chargeCable" to "Кабель зарядки подключён",
        "acCharging" to "Идёт зарядка от сети",
        "discharging" to "Идёт разрядка наружу",
        "epbApplied" to "Ручник затянут",
        "dark" to "Темно на улице",
        "alarmState" to "Охрана, код",
        "lowSoc" to "Низкий заряд ВВБ",
        "dowLeft" to "Помеха двери слева, код",
        "dowRight" to "Помеха двери справа, код"
    )

    /** Значения, у которых есть имя: ключ сигнала → код → подпись. */
    private val CODE_TITLES: Map<String, Map<Int, String>> = mapOf(
        "driveModeState" to mapOf(0 to "комфорт", 1 to "эко", 2 to "спорт", 3 to "снег", 4 to "мокро (только 4WD)"),
        "tractionMode" to mapOf(4 to "только электро", 1 to "приоритет электро", 0 to "авто", 2 to "приоритет топлива"),
        "regenLevel" to mapOf(2 to "слабая", 1 to "средняя", 0 to "сильная")
    )

    /** Чего о сигнале стоит знать до выбора в правиле. */
    private val NOTES: Map<String, String> = mapOf(
        "turnLeft" to "может мигать вместе с лампой",
        "turnRight" to "может мигать вместе с лампой",
        "voltage" to "только с кабелем; без него данных нет",
        "chargeCable" to "считается и разгрузочный кабель",
        "alarmState" to "0 — в поездке; остальные коды не проверены",
        "dowLeft" to "коды не проверены",
        "dowRight" to "коды не проверены"
    )

    /** Подсказка редактора: какие бывают коды и что неизвестно; null — добавить нечего. */
    fun hint(spec: SignalSpec): String? =
        CODE_TITLES[spec.key]?.entries?.joinToString(", ") { "${it.key} — ${it.value}" } ?: NOTES[spec.key]

    /** Единицы из каталога (латиница/сокращения) → как писать по-русски. */
    private val UNIT_TITLES: Map<String, String> = mapOf(
        "km/h" to "км/ч",
        "kW" to "кВт",
        "rpm" to "об/мин",
        "ug/m3" to "мкг/м³",
        "V" to "В",
        "A" to "А",
        "°C" to "°C",
        "%" to "%"
    )

    /** Название сигнала без единицы: «Скорость». */
    fun title(spec: SignalSpec): String = SIGNAL_TITLES[spec.key] ?: "Неизвестный сигнал"

    /** Название по ключу или propId; неизвестный токен не показывается сырым ключом. */
    fun title(token: String): String = when (val spec = lookup(token)) {
        null -> "Неизвестный сигнал"
        else -> title(spec)
    }

    /** Название с единицей: «Скорость, км/ч», «Заряд ВВБ, %». */
    fun titled(spec: SignalSpec): String = title(spec) + unitSuffix(spec)

    /** Единица по-русски: `V` → «В», `km/h` → «км/ч». */
    fun unit(spec: SignalSpec): String = UNIT_TITLES[spec.unit] ?: spec.unit

    /** Пробел и единица для подписи; пустая строка, если единицы нет. */
    fun unitSuffix(spec: SignalSpec): String = unit(spec).takeIf { it.isNotEmpty() }?.let { " $it" } ?: ""

    /**
     * Значение для человека: булевы сигналы — «да/нет», остальные — число с единицей.
     */
    fun valueText(spec: SignalSpec?, value: Double): String = when {
        value.isNaN() -> "—"
        spec?.type == SignalType.BOOL -> if (value != 0.0) "да" else "нет"
        else -> spec?.let { CODE_TITLES[it.key]?.get(value.toInt())?.takeIf { value == Math.rint(value) } } ?: num(value) + (spec?.let(::unitSuffix) ?: "")
    }

    /** Значение по ключу/propId, с единицей из каталога. */
    fun valueText(token: String, value: Double): String = valueText(lookup(token), value)

    /**
     * Экспертная подсказка: русское имя, единица и сырой propId.
     * Только для служебной строки, не для основного списка.
     */
    fun expert(spec: SignalSpec): String = titled(spec) + " (" + spec.id + ")"

    /** Экспертная подсказка по токену (ключ или propId). */
    fun expert(token: String): String = lookup(token)?.let(::expert) ?: "Неизвестный сигнал ($token)"

    /** Подпись оператора для списка выбора: «больше», «меньше или равно». */
    fun opTitle(op: CmpOp): String = when (op) {
        CmpOp.GT -> "больше"
        CmpOp.GE -> "больше или равно"
        CmpOp.LT -> "меньше"
        CmpOp.LE -> "меньше или равно"
        CmpOp.EQ -> "равно"
        CmpOp.NE -> "не равно"
    }

    /** Тип значения по-русски вместо `DOUBLE`/`INT`/`BOOL`. */
    fun typeTitle(type: SignalType): String = when (type) {
        SignalType.DOUBLE -> "число"
        SignalType.INT -> "целое"
        SignalType.BOOL -> "да/нет"
    }

    /** Уровень риска по-русски вместо `LOW`/`MEDIUM`/`HIGH`. */
    fun riskTitle(risk: Risk): String = when (risk) {
        Risk.LOW -> "низкий"
        Risk.MEDIUM -> "средний"
        Risk.HIGH -> "высокий"
    }

    /** Функция автомобиля со значением: «Обдув стекла: вкл». */
    fun featureText(featureId: String, value: Double): String {
        val f = ScenarioFeatures.byId(featureId) ?: return "неизвестная функция"
        val v = ScenarioFeatures.valueOf(f, value)
        return if (f.selectable && v != null) "${f.title}: ${v.label}" else f.title
    }

    /** Длительность «включить на время»: 0 → «бессрочно», 600000 → «на 10 мин». */
    fun durationText(ms: Long): String = when {
        ms <= 0 -> "бессрочно"
        ms % 60_000L == 0L -> "на ${ms / 60_000L} мин"
        else -> "на ${num(ms / 1000.0)} с"
    }

    /** Действие функции с длительностью: «Подогрев: водитель: 2, на 10 мин, затем выкл». */
    fun featureActionText(a: Action.Feature): String =
        featureText(a.feature, a.value) +
            (if (a.durationMs > 0) ", ${durationText(a.durationMs)}, затем ${ScenarioFeatures.OFF_LABEL}" else "") +
            (a.until?.let { "; ${ScenarioFeatures.OFF_LABEL}, когда ${conditionText(it)}" } ?: "")

    /** Условие по-русски: «Температура в салоне < 18 °C», «селектор в P», «время 06:30–08:00». */
    fun conditionText(c: Condition): String = when (c) {
        is Condition.Compare -> "${title(c.signal)} ${c.op.symbol} ${valueText(c.signal, c.value)}"
        is Condition.Signal -> "${title(c.id)} ${c.op.symbol} ${valueText(c.id, c.value)}"
        is Condition.TimeRange -> "время ${c.from}–${c.to}"
        is Condition.GearP -> "селектор в P"
        is Condition.All -> c.items.joinToString(" и ", "(", ")") { conditionText(it) }
        is Condition.Any -> c.items.joinToString(" или ", "(", ")") { conditionText(it) }
        is Condition.Not -> "не " + conditionText(c.item)
    }

    /** Команда медиаплееру по-русски. */
    fun mediaTitle(command: MediaCommand): String = when (command) {
        MediaCommand.PLAY -> "Играть"
        MediaCommand.PAUSE -> "Пауза"
        MediaCommand.PLAY_PAUSE -> "Играть/пауза"
        MediaCommand.NEXT -> "Следующий"
        MediaCommand.PREV -> "Предыдущий"
        MediaCommand.STOP -> "Стоп"
    }

    private fun lookup(token: String): SignalSpec? =
        SignalCatalog.byKey(token) ?: SignalCatalog.byId(token)

    /** Число без локали и лишних нулей: 17 → «17», 17.5 → «17.5». */
    private fun num(d: Double): String =
        if (d == Math.floor(d) && Math.abs(d) < 1e12) d.toLong().toString() else d.toString()
}

/** Русская подпись сигнала; то же, что `ScenarioLabels.title(spec)`. */
val SignalSpec.label: String get() = ScenarioLabels.title(this)
