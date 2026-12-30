package com.evolute.evodeck.core.climate

import com.evolute.evodeck.core.compat.WriteGate
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * Климат F515: модель, чтение из CarProperty и чистая логика команд.
 * Источник таблиц — docs/HOME-CARDS.md §Климат (разбор com.seres.hvac и
 * com.seres.publicadapter с ГУ, project=66 → платформа «F515», не 4WD);
 * клавиши и длительности проверены на машине 2026-12-12.
 * Здесь нет ни одной записи в машину: только расчёты и проверки.
 */

/**
 * Режим распределения воздуха («обдув»). [adapterValue] — значение ключа ID_HVAC_BLOWER_MODE
 * в команде EvoDeck. [keyCode] — что писать в `0x21400362` (IVI_AIRDISMODEKEY), null — режим
 * с ГУ не выставляется.
 *
 * Проверено на машине 2026-12-19: `0x21400362` — **не** клавиша-«листалка», а код целевого
 * режима: 1 → лицо (статус 0), 3 → лицо+ноги (1), 5 → ноги (2), 7 → стекло (3); чётные и
 * 9…17 игнорируются. Старое «нажатие» (запись 1) поэтому всегда возвращало «в лицо».
 * «Ноги+стекло» (статус 4) ни одним кодом 1…17 не включился. Статус 5 — режим разморозки
 * (включён обдув стекла `0x214004b7`=1), после её выключения режим возвращается.
 */
enum class Airflow(val adapterValue: Int, val label: String, val settable: Boolean, val keyCode: Int?) {
    FACE(1, "лицо", true, 1),
    FACE_FOOT(4, "лицо и ноги", true, 3),
    FOOT(2, "ноги", true, 5),
    /** Статус 4 бывает в readback, но с ГУ не выставляется (проверено 2026-12-19). */
    FOOT_WINDOW(5, "ноги и стекло", false, null),
    /**
     * Только стекло: статус 3 (и 5 — разморозка) показываем как «стекло». Код 7 его
     * включал, но штатной кнопки «только стекло» нет — обдув стекла отдельной кнопкой
     * DEFROST, поэтому режим с ГУ не выставляется ([settable] = false).
     */
    WINDOW(3, "обдув стекла", false, null);

    /** Следующий режим по кругу (лицо → лицо+ноги → ноги → лицо); вне цикла — лицо. */
    fun next(): Airflow {
        val cycle = CYCLE
        val i = cycle.indexOf(this)
        return if (i < 0) FACE else cycle[(i + 1) % cycle.size]
    }

    companion object {
        // Штатный цикл обдува: лицо → лицо+ноги → ноги (обдув стекла — отдельной кнопкой).
        val CYCLE = listOf(FACE, FACE_FOOT, FOOT)

        /** Сырое значение 0x214004ae при включённой разморозке (обдув стекла). */
        const val RAW_DEFROST = 5

        /**
         * Сырое AC_AIRDISTRBUTEMODE (0x214004ae) → режим. 0 лицо, 1 лицо+ноги, 2 ноги,
         * 3 стекло, 4 ноги+стекло, 5 — разморозка (воздух на стекло) → WINDOW.
         * Неизвестное — null («нет данных»), а не «лицо»: иначе карточка врала бы.
         */
        fun fromRaw(raw: Int?): Airflow? = when (raw) {
            null -> null
            0 -> FACE
            1 -> FACE_FOOT
            2 -> FOOT
            3 -> WINDOW
            4 -> FOOT_WINDOW
            RAW_DEFROST -> WINDOW
            else -> null
        }

        fun fromAdapter(v: Int): Airflow? = entries.firstOrNull { it.adapterValue == v }
    }
}

/** Обобщённый режим для подписи карточки. */
enum class ClimateMode(val label: String) {
    OFF("выкл"), AUTO("авто"), COOL("охлаждение"), FAN("вентиляция"), UNKNOWN("—")
}

/**
 * Снимок климата. null — значение не пришло (или флаг валидности «нет»).
 * [receivedAt] — время получения снимка на стороне EvoDeck (мс, часы устройства).
 */
data class ClimateState(
    /** Температура в салоне, °C (AC_INCARTEMP 0x216004b0 при флаге 0x214004af == 0). */
    val currentTemp: Double? = null,
    /** Уставка водителя, °C (AC_RIGHTZONETEMP 0x216004b5 — так адаптер читает ID_HVAC_TEMP_FL на F515). */
    val targetTemp: Double? = null,
    /** Скорость вентилятора в единицах адаптера (сырое AC_BLOWERSPEEDLEVEL + 1). */
    val fan: Int? = null,
    val airflow: Airflow? = null,
    /** Индикатор A/C (AC_ACINDICATOR 0x214004bc). */
    val ac: Boolean? = null,
    /** AUTO (AC_AUTOMODE 0x214004b9). */
    val auto: Boolean? = null,
    /** Обдув лобового стекла (AC_DEFROSTMODE 0x214004b7). */
    val defrost: Boolean? = null,
    /** Климат включён (AC_ONOFFSTATE 0x214004ba). */
    val power: Boolean? = null,
    /** Обогрев заднего стекла и зеркал (0x214004a5, проверено 2026-12-12). */
    val rearDefrost: Boolean? = null,
    /** Забор воздуха: рециркуляция (0x214004b8, проверено 2026-12-12). */
    val recirc: Boolean? = null,
    val receivedAt: Long = 0L,
    /** Улица, °C (AC_OUTSIDEAMBIENTTEMP). */
    val outsideTemp: Double? = null,
    /** PM2.5 в салоне и на улице, мкг/м³ (AC_PM25INCAR, AC_PM25OUTCAR). */
    val pm25In: Int? = null,
    val pm25Out: Int? = null,
    /** Качество воздуха снаружи (AC_AQSAIRQUALITYLEVEL); шкала не проверена. */
    val airQuality: Int? = null,
    /** Компрессор работает (AC_AC_RUNST); смысл по имени, на машине не проверен. */
    val compressor: Boolean? = null,
    /** Уставка стоит в левой зоне, а в нашей её нет: так устроен F515 4WD. */
    val otherZone: Boolean = false,
    /** Машина запущена — по тому же правилу, что у штатного климата ([ClimateSignals.ready]). */
    val ready: Boolean? = null
) {
    val mode: ClimateMode
        get() = when {
            power == false -> ClimateMode.OFF
            auto == true -> ClimateMode.AUTO
            ac == true -> ClimateMode.COOL
            power == true -> ClimateMode.FAN
            else -> ClimateMode.UNKNOWN
        }

    val hasData: Boolean get() = targetTemp != null || currentTemp != null || power != null
}

/** Чтение климата из сырых значений EvoCar watch. Только CarProperty с access=1 (READ). */
object ClimateSignals {
    const val TARGET_FL = "0x216004b5"
    const val IN_CAR = "0x216004b0"
    const val IN_CAR_VALID = "0x214004af"
    const val BLOWER_RAW = "0x214004ad"
    const val AIRFLOW_RAW = "0x214004ae"
    const val AC_IND = "0x214004bc"
    const val AUTO = "0x214004b9"
    const val DEFROST = "0x214004b7"
    const val POWER = "0x214004ba"
    /** AC_REARDEFROSTSTATUS: 1 — обогрев заднего стекла/зеркал включён (проверено 2026-12-12). */
    const val REAR_DEFROST = "0x214004a5"
    /** AC_AIRLETSTATUS: 1 — забор воздуха из салона (рециркуляция), 0 — с улицы. */
    const val RECIRC = "0x214004b8"

    /** Ниже — только показ; номера на другой прошивке находятся по имени (ReferenceNames.READ_ONLY). */
    const val OUTSIDE = "0x2160049b"
    const val OUTSIDE_VALID = "0x2140049c"
    const val PM25_IN = "0x214004bf"
    const val PM25_IN_VALID = "0x214004c0"
    const val PM25_OUT = "0x214004c1"
    const val PM25_OUT_VALID = "0x214004c2"
    const val AIR_QUALITY = "0x214004aa"
    const val COMPRESSOR = "0x214004a7"
    const val LEFT_ZONE = "0x216004b3"
    const val POWER_MODE = "0x2140042a"
    const val HV_STATE = "0x21400145"

    /** −40 — «нет датчика» у многих блоков, поэтому не включаем. */
    private val OUTSIDE_RANGE = -39.5..60.0
    /** 1023 и выше у штатного адаптера — «нет данных». */
    private val PM25_RANGE = 0.0..999.0
    private val AIR_QUALITY_RANGE = 0.0..10.0
    private val SETPOINT_RANGE = ClimateLimits.TEMP_MIN..ClimateLimits.TEMP_MAX

    /** Добавляются в watch-список VehicleGateway (только чтение). */
    val ALL_IDS = listOf(
        TARGET_FL, IN_CAR, IN_CAR_VALID, BLOWER_RAW, AIRFLOW_RAW, AC_IND, AUTO, DEFROST, POWER,
        REAR_DEFROST, RECIRC, OUTSIDE, OUTSIDE_VALID, PM25_IN, PM25_IN_VALID, PM25_OUT, PM25_OUT_VALID,
        AIR_QUALITY, COMPRESSOR, LEFT_ZONE, POWER_MODE
    )

    /** Значение с флагом: флаг обязан прийти и быть 0 (у штатного адаптера 0 — верно), число — лежать в диапазоне. */
    private fun checked(raw: Map<String, Double>, id: String, valid: String, range: ClosedFloatingPointRange<Double>): Double? =
        raw[id]?.takeIf { raw[valid] == 0.0 && it in range }

    fun outside(raw: Map<String, Double>): Double? = checked(raw, OUTSIDE, OUTSIDE_VALID, OUTSIDE_RANGE)
    fun pm25In(raw: Map<String, Double>): Double? = checked(raw, PM25_IN, PM25_IN_VALID, PM25_RANGE)

    /** 0 на улице — скорее «датчика нет», чем чистый воздух: у тестера 24.12.2026 в салоне 6, снаружи 0 (гипотеза). */
    fun pm25Out(raw: Map<String, Double>): Double? = checked(raw, PM25_OUT, PM25_OUT_VALID, PM25_RANGE)?.takeIf { it > 0.0 }

    /** Уставка водителя — в левой зоне: ставит только [com.evolute.evodeck.core.learn.LearnedCommands.refreshZone]. */
    @Volatile var driverLeft = false

    fun setpoint(raw: Map<String, Double>): Double? = raw[if (driverLeft) LEFT_ZONE else TARGET_FL]?.takeIf { it in SETPOINT_RANGE }

    /** Нашей уставки нет, а в левой зоне похожее на уставку число. */
    fun otherZone(raw: Map<String, Double>): Boolean =
        setpoint(raw) == null && raw[LEFT_ZONE]?.let { it in SETPOINT_RANGE } == true

    /**
     * Почему уставку писать нельзя; null — можно. Чтение и запись идут в одну зону: раз прочитать нечего, неизвестно
     * и куда попадёт запись.
     */
    fun setpointRefusal(raw: Map<String, Double>): String? = when {
        // Номер из кода пишет в свою зону, где бы ни читала карточка.
        raw[TARGET_FL]?.let { it in SETPOINT_RANGE } == true -> null
        driverLeft || otherZone(raw) -> OTHER_ZONE
        else -> NO_SETPOINT
    }

    const val NO_SETPOINT = "нет данных об уставке"
    const val OTHER_ZONE = "уставка в другой зоне (полный привод?), управление не проверено"

    /**
     * Запущена ли машина: штатный климат при `PEPS_POWERMODE` 3 и 4 работает, при 0…2 просит запустить
     * автомобиль (PepsPowerModeFun для F515 и f.java:45 в SeresHvac). Прочее — не знаем.
     */
    fun ready(raw: Map<String, Double>): Boolean? = when (raw[POWER_MODE]) {
        3.0, 4.0 -> true
        0.0, 1.0, 2.0 -> false
        else -> null
    }

    /** Высокое напряжение подано: без него штатно не включаются подогрев и вентиляция сидений (VCU_HV_STATE = 1). */
    fun highVoltage(raw: Map<String, Double>): Boolean? = raw[HV_STATE]?.let { it == 1.0 }

    /**
     * Строка для журнала: какие сигналы климата машина отдаёт, а каких нет. 23.12.2026 на машине
     * тестера CarService ответил «propId is not in config list» на уставку и температуру салона.
     * null — потока ещё нет.
     */
    fun report(raw: Map<String, Double>): String? {
        if (raw.isEmpty()) return null
        val (have, missing) = NAMES.entries.partition { (id, _) -> raw[id]?.isNaN() == false }
        return "есть " + have.joinToString(" ") { (id, n) -> "$n=${fmt(raw.getValue(id))}" }.ifEmpty { "ничего" } +
            "; нет " + missing.joinToString(" ") { (id, n) -> "$n($id)" }.ifEmpty { "ничего" }
    }

    /**
     * Что должно измениться, чтобы написать [report] снова: состав сигналов или режим климата — по этим
     * строкам видно, сработала ли команда. Вентилятор — только без AUTO: там он ходит сам.
     */
    fun reportKey(raw: Map<String, Double>): String =
        NAMES.keys.filter { raw[it]?.isNaN() == false }.joinToString(",") + "/" +
            listOf(POWER, AUTO, AC_IND, AIRFLOW_RAW, DEFROST, REAR_DEFROST, RECIRC).joinToString(",") { "${raw[it]}" } +
            "/" + if (raw[AUTO] == 1.0) "auto" else "${raw[BLOWER_RAW]}"

    private fun fmt(v: Double) = if (v == Math.rint(v)) v.toLong().toString() else v.toString()

    private val NAMES = linkedMapOf(
        TARGET_FL to "уставка", IN_CAR to "салон", IN_CAR_VALID to "салон_флаг", POWER to "питание", AUTO to "auto",
        BLOWER_RAW to "вентилятор", AIRFLOW_RAW to "обдув", AC_IND to "ac", DEFROST to "стекло",
        REAR_DEFROST to "заднее", RECIRC to "забор", LEFT_ZONE to "левая_зона",
        OUTSIDE to "улица", OUTSIDE_VALID to "улица_флаг", PM25_IN to "pm25", PM25_IN_VALID to "pm25_флаг",
        PM25_OUT to "pm25_улица", PM25_OUT_VALID to "pm25_улица_флаг", AIR_QUALITY to "aqs",
        COMPRESSOR to "компрессор", POWER_MODE to "режим_питания"
    )

    /**
     * Время приёма снимка по часам устройства; 0 — снимок не из потока. [receivedAtMs] и [elapsedNow] — `elapsedRealtime`. Поток встал —
     * последний снимок остаётся в памяти, и «пришло только что» при каждом открытии экрана выдавало его за свежий.
     */
    fun receivedWallAt(receivedAtMs: Long?, elapsedNow: Long, wallNow: Long): Long =
        if (receivedAtMs == null) 0L else wallNow - (elapsedNow - receivedAtMs).coerceAtLeast(0L)

    fun fromRaw(raw: Map<String, Double>, receivedAt: Long): ClimateState {
        fun i(id: String): Int? = raw[id]?.takeIf { !it.isNaN() }?.roundToInt()
        fun b(id: String): Boolean? = i(id)?.let { it != 0 }
        val valid = i(IN_CAR_VALID)
        return ClimateState(
            currentTemp = raw[IN_CAR]?.takeIf { valid == null || valid == 0 }
                ?.takeIf { it in -40.0..85.0 },
            targetTemp = setpoint(raw),
            fan = i(BLOWER_RAW)?.let { it + 1 }?.takeIf { it in 0..ClimateLimits.FAN_MAX },
            airflow = Airflow.fromRaw(i(AIRFLOW_RAW)),
            ac = b(AC_IND),
            auto = b(AUTO),
            defrost = b(DEFROST),
            power = b(POWER),
            rearDefrost = b(REAR_DEFROST),
            recirc = b(RECIRC),
            receivedAt = receivedAt,
            outsideTemp = outside(raw),
            pm25In = pm25In(raw)?.roundToInt(),
            pm25Out = pm25Out(raw)?.roundToInt(),
            airQuality = raw[AIR_QUALITY]?.takeIf { it in AIR_QUALITY_RANGE }?.roundToInt(),
            compressor = raw[COMPRESSOR]?.takeIf { it == 0.0 || it == 1.0 }?.let { it == 1.0 },
            otherZone = otherZone(raw),
            ready = ready(raw)
        )
    }
}

/** Пределы. Температура: адаптер сам зажимает в 17…32 (i5.g.a), штатный UI показывает 17 как LO, 32 как HI. */
object ClimateLimits {
    const val TEMP_MIN = 17.0
    const val TEMP_MAX = 32.0
    const val TEMP_STEP = 0.5
    /** Вентилятор в единицах адаптера: BlowerLevelSetFunF515 принимает 1…9 (сырое 0…8). Кандидат. */
    const val FAN_MIN = 1
    const val FAN_MAX = 9

    /** Снимок старше — считаем «нет данных» и ничего не шлём. */
    const val STALE_MS = 3_000L
    /** Таймаут одной записи (app_process + адаптер). */
    const val WRITE_TIMEOUT_MS = 6_000L
    /** Минимальный интервал между записями. */
    const val MIN_INTERVAL_MS = 400L
}

object ClimateMath {
    /** Привязка к сетке 0.5 °C. */
    fun snap(t: Double): Double = (t / ClimateLimits.TEMP_STEP).roundToInt() * ClimateLimits.TEMP_STEP

    fun onGrid(t: Double): Boolean = abs(t - snap(t)) < 1e-6

    fun inRange(t: Double): Boolean = t >= ClimateLimits.TEMP_MIN - 1e-9 && t <= ClimateLimits.TEMP_MAX + 1e-9

    /**
     * Шаг уставки: [steps] = +1/−1 (по 0.5 °C). Без известной уставки — null (шагать не от чего).
     * Результат зажат в [ClimateLimits.TEMP_MIN]…[ClimateLimits.TEMP_MAX].
     */
    fun step(current: Double?, steps: Int): Double? {
        if (current == null || current.isNaN()) return null
        val next = snap(current) + steps * ClimateLimits.TEMP_STEP
        return next.coerceIn(ClimateLimits.TEMP_MIN, ClimateLimits.TEMP_MAX)
    }

    /** Можно ли ещё шагнуть в эту сторону. */
    fun canStep(current: Double?, steps: Int): Boolean {
        val n = step(current, steps) ?: return false
        return abs(n - snap(current!!)) > 1e-6
    }

    /** Подпись уставки как у штатного HVAC: LO/HI на краях. */
    fun label(t: Double?): String = when {
        t == null -> "—"
        t <= ClimateLimits.TEMP_MIN + 1e-6 -> "LO"
        t >= ClimateLimits.TEMP_MAX - 1e-6 -> "HI"
        onGrid(t) && abs(t - t.roundToInt()) < 1e-6 -> String.format(Locale.ROOT, "%.0f", t)
        else -> String.format(Locale.ROOT, "%.1f", t)
    }

    /** Формат значения для адаптера — как у штатного HVAC (String.format("%.5f")). */
    fun adapterTemp(t: Double): String = String.format(Locale.ROOT, "%.5f", t)
}

/** Элементы управления карточки. [adapterKey] == null — команды для F515 нет. */
enum class ClimateControl(val id: String, val adapterKey: String?, val label: String) {
    TEMP("temp", "ID_HVAC_TEMP_FL", "температура"),
    FAN("fan", "ID_HVAC_BLOWER_LEVEL", "вентилятор"),
    AUTO("auto", "ID_HVAC_AUTO_ON", "авто"),
    AC("ac", "ID_HVAC_AC_ON", "охлаждение"),
    /** На F515 у адаптера нет реализации ID_HVAC_HEAT_PTC_ON / ID_HVAC_HEAT_MAX. */
    HEAT("heat", null, "обогрев"),
    /** Код режима в `0x21400362` ([Airflow.keyCode]), не «нажатие». */
    AIRFLOW("airflow", "ID_HVAC_BLOWER_MODE", "обдув"),
    /**
     * Обдув (разморозка) лобового стекла: клавиша-тумблер `0x21400366 IVI_DEFROSTKEY`
     * (фронт 0→1 переключает, 300 мс хватает), статус `0x214004b7`. Прямая запись 1/0
     * не работает как уровень: `s 0` не выключает (проверено 2026-12-19).
     */
    DEFROST("defrost", "ID_HVAC_DEFROST_NOW", "обдув стекла"),
    /**
     * Питание климата целиком: клавиша `0x21400364 IVI_OFFKEY` (держать 1 с, проверено
     * 2026-12-12), статус `0x214004ba`. Клавиша-тумблер — команда уходит всегда,
     * желаемое состояние выражается только повтором нажатия.
     */
    POWER("power", "ID_HVAC_POWER_ON", "питание климата"),
    /**
     * Обогрев заднего стекла и зеркал — одна штатная кнопка, включает оба сразу:
     * клавиша `0x21400363 IVI_REARDEFROSTKEY` (1 с), статус `0x214004a5`. Работает и
     * при выключенном климате (проверено 2026-12-19). В dex такого ключа нет — ключ введён EvoDeck.
     */
    REAR_DEFROST("rear_defrost", "ID_HVAC_REAR_DEFROST", "обогрев заднего стекла и зеркал"),
    /** Забор воздуха: клавиша `0x21400367 IVI_AIRLETKEY` (1 с), статус `0x214004b8`. */
    RECIRC("recirc", "ID_HVAC_RECIRCLE", "забор воздуха");

    companion object {
        fun byId(id: String): ClimateControl? = entries.firstOrNull { it.id == id.trim().lowercase(Locale.ROOT) }
    }
}

/** Команда адаптеру. Создаётся только через [ClimateCommands] (проверенные значения). */
data class ClimateCommand internal constructor(
    val control: ClimateControl,
    val key: String,
    val value: String
)

/**
 * Построение команд. Возвращает null, если команда не нужна или небезопасна:
 * значение вне диапазона, неизвестное текущее состояние для «кнопочных» ключей
 * (на F515 AC/AUTO/обдув стекла — эмуляция нажатия, т. е. переключатель) и т. п.
 */
object ClimateCommands {
    /** Белый список ключей. Всё прочее контроллер отклоняет. */
    val ALLOWED_KEYS: Set<String> = ClimateControl.entries.mapNotNull { it.adapterKey }.toSet()

    fun temp(target: Double): ClimateCommand? {
        if (target.isNaN() || !ClimateMath.inRange(target) || !ClimateMath.onGrid(target)) return null
        return ClimateCommand(ClimateControl.TEMP, ClimateControl.TEMP.adapterKey!!, ClimateMath.adapterTemp(target))
    }

    fun fan(level: Int): ClimateCommand? {
        if (level !in ClimateLimits.FAN_MIN..ClimateLimits.FAN_MAX) return null
        return ClimateCommand(ClimateControl.FAN, ClimateControl.FAN.adapterKey!!, level.toString())
    }

    /** Следующая ступень вентилятора по кругу; без известного уровня — null. */
    fun nextFan(current: Int?): Int? = when {
        current == null -> null
        current < ClimateLimits.FAN_MIN -> ClimateLimits.FAN_MIN
        current >= ClimateLimits.FAN_MAX -> ClimateLimits.FAN_MIN
        else -> current + 1
    }

    /**
     * AUTO на F515 — нажатие клавиши, которая только включает: при включённом AUTO
     * статус остаётся 1 (машина, 2026-12-22); гасит его шаг вентилятора.
     * Раньше при `auto == true` команда не строилась, и кнопка на карточке
     * блокировалась замком — «AUTO не работает из карточки».
     */
    @Suppress("UNUSED_PARAMETER")
    fun autoOn(state: ClimateState): ClimateCommand? =
        ClimateCommand(ClimateControl.AUTO, ClimateControl.AUTO.adapterKey!!, "1")

    /**
     * Питание климата — тумблер `0x21400364` (клавиша IVI_OFFKEY). Нажатие включает
     * или выключает климат целиком, поэтому команда строится **всегда**: желаемое
     * состояние выражается самим нажатием, а не значением. `value` — маркер нажатия.
     */
    @Suppress("UNUSED_PARAMETER")
    fun power(state: ClimateState): ClimateCommand =
        ClimateCommand(ClimateControl.POWER, ClimateControl.POWER.adapterKey!!, "1")

    /** Переключатель: шлём только если текущее состояние известно и отличается. */
    fun ac(state: ClimateState, on: Boolean): ClimateCommand? =
        toggle(state.ac, ClimateControl.AC, on)

    fun defrost(state: ClimateState, on: Boolean): ClimateCommand? =
        toggle(state.defrost, ClimateControl.DEFROST, on)

    /**
     * Обогрев заднего стекла/зеркал — клавиша-тумблер `0x21400363`, статус `0x214004a5`.
     * Исключение из правила «без слепых команд»: при неизвестном статусе команда
     * строится (первое нажатие включает) — осознанный компромисс карточки.
     */
    fun rearDefrost(state: ClimateState, on: Boolean): ClimateCommand? {
        if (state.rearDefrost == on) return null
        return ClimateCommand(ClimateControl.REAR_DEFROST, ClimateControl.REAR_DEFROST.adapterKey!!, if (on) "1" else "0")
    }

    /** Забор воздуха — клавиша-тумблер `0x21400367`, статус `0x214004b8`. */
    fun recirc(state: ClimateState, on: Boolean): ClimateCommand? =
        toggle(state.recirc, ClimateControl.RECIRC, on)

    // «Слепой» команды 0/1 без сверки с состоянием нет намеренно (кроме rearDefrost при
    // неизвестном статусе, см. выше): на F515 все переключатели — эмуляция нажатия
    // клавиши (тумблер), значение 0/1 машина не различает, и такая команда могла бы
    // сделать обратное. Пресеты строят команды через ac/defrost/rearDefrost/recirc(state, on).

    private fun toggle(current: Boolean?, control: ClimateControl, on: Boolean): ClimateCommand? {
        if (current == null || current == on) return null
        return ClimateCommand(control, control.adapterKey!!, if (on) "1" else "0")
    }

    fun airflow(target: Airflow): ClimateCommand? {
        if (!target.settable) return null
        return ClimateCommand(ClimateControl.AIRFLOW, ClimateControl.AIRFLOW.adapterKey!!, target.adapterValue.toString())
    }

    /** Повторная проверка команды перед отправкой (ключ, формат, диапазон). */
    fun validate(cmd: ClimateCommand): String? {
        if (cmd.key !in ALLOWED_KEYS) return "ключ не в белом списке: ${cmd.key}"
        if (cmd.control.adapterKey != cmd.key) return "ключ не соответствует элементу"
        return when (cmd.control) {
            ClimateControl.TEMP -> {
                val t = cmd.value.toDoubleOrNull()
                if (t == null || !ClimateMath.inRange(t) || !ClimateMath.onGrid(t)) "температура вне диапазона" else null
            }
            ClimateControl.FAN -> {
                val l = cmd.value.toIntOrNull()
                if (l == null || l !in ClimateLimits.FAN_MIN..ClimateLimits.FAN_MAX) "вентилятор вне диапазона" else null
            }
            ClimateControl.AUTO -> if (cmd.value != "1") "AUTO можно только включить" else null
            ClimateControl.AC, ClimateControl.DEFROST, ClimateControl.REAR_DEFROST,
            ClimateControl.RECIRC, ClimateControl.POWER -> if (cmd.value != "0" && cmd.value != "1") "ожидается 0/1" else null
            ClimateControl.AIRFLOW -> {
                val a = cmd.value.toIntOrNull()?.let { Airflow.fromAdapter(it) }
                if (a == null || !a.settable) "недопустимый режим обдува" else null
            }
            ClimateControl.HEAT -> "нет команды для F515"
        }
    }
}

/**
 * Откуда у карточки данные. С управлением не связано: показ идёт из потока машины, а не от демона, и работает при закрытой записи.
 * [label] — что написать, null — всё в порядке.
 */
enum class ClimateFeed(val label: String?) {
    /** С запуска EvoDeck не пришло ни одной строки. */
    NONE("нет потока данных машины"),
    STALE("данные машины устарели"),
    /** Поток идёт, но сигналов климата в нём нет. */
    NO_CLIMATE("машина не передаёт климат"),
    LIVE(null);

    companion object {
        fun of(state: ClimateState, now: Long): ClimateFeed = when {
            state.receivedAt <= 0L -> NONE
            now - state.receivedAt > ClimateLimits.STALE_MS -> STALE
            !state.hasData -> NO_CLIMATE
            else -> LIVE
        }
    }
}

/**
 * Предохранитель записи глазами карточки. Только объясняет: пускать ли команду, решают [WriteGate] в `HvacDaemonClient.send` и проверка
 * выученной команды. [learned] — функции, чья команда проверена обучением: они работают и при закрытом [WriteGate].
 */
data class ClimateGate(val refusal: String? = null, val learned: Set<ClimateControl> = emptySet()) {
    fun allows(control: ClimateControl): Boolean = refusal == null || control in learned

    /** Управлять можно хоть чем-то: иначе и разрешение владельца ничего не изменит. */
    val anyOpen: Boolean get() = refusal == null || learned.isNotEmpty()

    val label: String? get() = when (refusal) {
        null -> null
        WriteGate.UNKNOWN -> "управление закрыто: прошивка ещё не проверена"
        else -> "управление закрыто: другая прошивка"
    }

    companion object {
        val OPEN = ClimateGate()
    }
}

/** Доступность элемента: [enabled] = можно нажимать; иначе [reason] для подписи/журнала. */
data class ClimateAvailability(val enabled: Boolean, val reason: String?) {
    companion object {
        val OK = ClimateAvailability(true, null)
        const val NO_CONTROL = "управление недоступно"
        /** У F515 нет подтверждённого ID/команды для этого элемента. */
        const val NO_COMMAND = "нет подтверждённой команды F515"
    }
}

object ClimatePolicy {
    /**
     * Решение «можно ли нажимать». Порядок проверок важен для подписи:
     * нет команды → нет канала → закрыто предохранителем → не подтверждено владельцем → нет свежих данных.
     */
    fun availability(
        control: ClimateControl,
        transportReady: Boolean,
        confirmed: Set<ClimateControl>,
        state: ClimateState,
        now: Long,
        gate: ClimateGate = ClimateGate.OPEN
    ): ClimateAvailability {
        if (control.adapterKey == null) return ClimateAvailability(false, ClimateAvailability.NO_COMMAND)
        if (!transportReady) return ClimateAvailability(false, ClimateAvailability.NO_CONTROL)
        if (!gate.allows(control)) return ClimateAvailability(false, gate.label)
        if (control !in confirmed) return ClimateAvailability(false, ClimateAvailability.NO_CONTROL)
        val feed = ClimateFeed.of(state, now)
        if (feed == ClimateFeed.NONE || feed == ClimateFeed.STALE) return ClimateAvailability(false, feed.label)
        // При выключенном климате доступны POWER/AUTO (включают его) и то, что машина
        // принимает без питания климата: обогрев стекла+зеркал и забор воздуха
        // (проверено 2026-12-19: статусы 0x214004a5/0x214004b8 меняются при 0x214004ba=0).
        if (state.power == false && control !in WORKS_WHEN_OFF) {
            return ClimateAvailability(false, "климат выключен")
        }
        if (control == ClimateControl.TEMP && state.targetTemp == null) {
            return ClimateAvailability(false, if (state.otherZone) ClimateSignals.OTHER_ZONE else ClimateSignals.NO_SETPOINT)
        }
        return ClimateAvailability.OK
    }

    /** Элементы, которые работают при выключенном климате. */
    val WORKS_WHEN_OFF: Set<ClimateControl> = setOf(
        ClimateControl.AUTO, ClimateControl.POWER, ClimateControl.REAR_DEFROST, ClimateControl.RECIRC
    )

    /** Есть ли хоть один рабочий элемент (иначе карточка целиком в режиме «управление недоступно»). */
    fun anyEnabled(transportReady: Boolean, confirmed: Set<ClimateControl>, state: ClimateState, now: Long): Boolean =
        ClimateControl.entries.any { availability(it, transportReady, confirmed, state, now).enabled }

    /**
     * Разбор файла подтверждений (`/data/local/tmp/evodeck/climate-confirmed`): слова
     * через пробел/запятую/перевод строки, `#` — комментарий. Неизвестные слова игнорируются.
     */
    fun parseConfirmed(text: String?): Set<ClimateControl> {
        if (text.isNullOrBlank()) return emptySet()
        return text.lineSequence()
            .map { it.substringBefore('#') }
            .flatMap { it.split(' ', ',', ';', '\t').asSequence() }
            .mapNotNull { ClimateControl.byId(it) }
            .filter { it.adapterKey != null }
            .toSet()
    }
}
