package com.evolute.evodeck.scenario

/** Тип значения сигнала. Внутри движка все значения передаются как Double. */
enum class SignalType { DOUBLE, INT, BOOL }

/** Уровень риска сигнала: насколько опасно на него реагировать или (в будущем) писать. */
enum class Risk { LOW, MEDIUM, HIGH }

/**
 * Описание сигнала из белого списка.
 *
 * @param id propId CarProperty (строка вида `0x214028c2`).
 * @param key короткий ключ, которым сигнал адресуется в правилах и в карте значений движка.
 * @param writable запись разрешена; по умолчанию запрещена для всех сигналов.
 */
data class SignalSpec(
    val id: String,
    val key: String,
    val type: SignalType,
    val unit: String,
    val min: Double,
    val max: Double,
    val writable: Boolean = false,
    val risk: Risk = Risk.LOW
) {
    /** Значение лежит в допустимом диапазоне и соответствует типу. */
    fun accepts(v: Double): Boolean {
        if (v.isNaN() || v < min || v > max) return false
        return when (type) {
            SignalType.DOUBLE -> true
            SignalType.INT -> v == Math.floor(v)
            SignalType.BOOL -> v == 0.0 || v == 1.0
        }
    }
}

/**
 * Белый список сигналов, подтверждённых в docs/VEHICLE-SIGNALS.md.
 * Сигналы с пометкой «?» в документации имеют риск MEDIUM: семантика не подтверждена.
 * Статусы климата и обороты ДВС добавлены как чтения из уже подписанного `VehicleGateway.IDS`;
 * их значения на машине ещё не сверялись, поэтому риск MEDIUM (docs/SCENARIOS.md).
 * 12 В батарея не включена: в документации у неё тот же propId, что у SOC (0x21600102).
 */
object SignalCatalog {

    val ALL: List<SignalSpec> = listOf(
        SignalSpec("0x214028c2", "speed", SignalType.INT, "km/h", 0.0, 250.0),
        SignalSpec("0x21600101", "power", SignalType.DOUBLE, "kW", -300.0, 300.0),
        SignalSpec("0x21600142", "accelPos", SignalType.DOUBLE, "%", 0.0, 101.0, risk = Risk.MEDIUM),
        SignalSpec("0x21600102", "soc", SignalType.DOUBLE, "%", 0.0, 100.0),
        // Температура в салоне (AC_INCARTEMP). Ключ назван batteryTemp исторически и
        // переименованию не подлежит (на него ссылаются правила), но это не ВВБ;
        // см. docs/VEHICLE-SIGNALS.md.
        SignalSpec("0x216004b0", "batteryTemp", SignalType.DOUBLE, "°C", -40.0, 90.0),
        SignalSpec("0x214028c3", "fuel", SignalType.INT, "%", 0.0, 100.0, risk = Risk.MEDIUM),
        SignalSpec("0x21400124", "voltage", SignalType.INT, "V", 0.0, 1000.0),
        SignalSpec("0x21600123", "current", SignalType.DOUBLE, "A", -500.0, 500.0),
        SignalSpec("0x21400434", "gear", SignalType.INT, "", 0.0, 15.0, risk = Risk.MEDIUM),
        SignalSpec("0x216004b5", "climate", SignalType.DOUBLE, "°C", 10.0, 35.0),
        SignalSpec("0x21400149", "gearSel", SignalType.INT, "", 0.0, 15.0, risk = Risk.MEDIUM),
        SignalSpec("0x21400143", "brake", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),

        // --- ДВС и ВВБ: чтения уже подписаны в VehicleGateway (IDS), значения идут в raw ---
        // Обороты 0x2140016c — тот же порог, что у «ДВС работает» в VehicleGateway.
        SignalSpec("0x2140016c", "engineRpm", SignalType.INT, "rpm", 0.0, 10_000.0, risk = Risk.MEDIUM),
        SignalSpec("0x21600100", "voltageHv", SignalType.DOUBLE, "V", 0.0, 1_000.0, risk = Risk.MEDIUM),

        // --- Статусы климата: чтения IDS, нужны для условий «A/C выключен»,
        //     «AUTO включён», «вентилятор на ступени N», «обдув стекла».
        SignalSpec("0x214004ad", "climateFan", SignalType.INT, "", 0.0, 8.0, risk = Risk.MEDIUM),
        SignalSpec("0x214004ae", "climateAirflow", SignalType.INT, "", 0.0, 8.0, risk = Risk.MEDIUM),
        SignalSpec("0x214004b9", "climateAuto", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),
        SignalSpec("0x214004bc", "climateAc", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),
        SignalSpec("0x214004b7", "climateDefrost", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),
        SignalSpec("0x214004ba", "climatePower", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),

        // --- дополнительные сигналы первичной разведки, только чтение ---
        // Обогрев заднего стекла: статус проверен 2026-12-12.
        SignalSpec("0x214004a5", "rearDefrost", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),

        // Воздух: в правила идут только проверенные флагом значения (ScenarioRuntime.signalValues).
        SignalSpec("0x2160049b", "outsideTemp", SignalType.DOUBLE, "°C", -40.0, 60.0, risk = Risk.MEDIUM),
        SignalSpec("0x214004bf", "pm25Cabin", SignalType.INT, "ug/m3", 0.0, 999.0, risk = Risk.MEDIUM),

        // --- новые сигналы для условий (только чтение, подтверждены частично) ---
        // Масса сиденья: DSM_*SEATMASSSTS, access=1. Значение по дампам 0; порог 0/1 — гипотеза.
        SignalSpec("0x21400248", "drSeatMass", SignalType.INT, "", 0.0, 10.0, risk = Risk.MEDIUM),
        SignalSpec("0x21400249", "passSeatMass", SignalType.INT, "", 0.0, 10.0, risk = Risk.MEDIUM),
        // Статусы обогрева/вентиляции сидений (read, уровень 0…3), проверено на машине.
        SignalSpec("0x21400244", "flSeatHeat", SignalType.INT, "", 0.0, 10.0, risk = Risk.MEDIUM),
        SignalSpec("0x21400245", "flSeatVent", SignalType.INT, "", 0.0, 10.0, risk = Risk.MEDIUM),
        SignalSpec("0x21400246", "frSeatHeat", SignalType.INT, "", 0.0, 10.0, risk = Risk.MEDIUM),
        SignalSpec("0x21400247", "frSeatVent", SignalType.INT, "", 0.0, 10.0, risk = Risk.MEDIUM),
        SignalSpec("0x2140024c", "rlSeatHeat", SignalType.INT, "", 0.0, 10.0, risk = Risk.MEDIUM),
        SignalSpec("0x2140024d", "rlSeatVent", SignalType.INT, "", 0.0, 10.0, risk = Risk.MEDIUM),
        SignalSpec("0x2140024e", "rrSeatHeat", SignalType.INT, "", 0.0, 10.0, risk = Risk.MEDIUM),
        SignalSpec("0x2140024f", "rrSeatVent", SignalType.INT, "", 0.0, 10.0, risk = Risk.MEDIUM),
        // Обогрев руля: статус 0x21400423 (4/0 — выкл, 1..3 — ступени; проверено 2026-12-22).
        SignalSpec("0x21400423", "steerWheelHeat", SignalType.INT, "", 0.0, 4.0, risk = Risk.MEDIUM),
        // Замок водителя: 2 — на охране, 1 — после посадки (кандидат, docs/DOOR-SIGNALS.md).
        SignalSpec("0x2140045a", "doorLock", SignalType.INT, "", 0.0, 2.0, risk = Risk.MEDIUM),
        // Положение люка и окон (read): значения не проверены, диапазон взят с запасом.
        SignalSpec("0x2140044f", "sunroof", SignalType.INT, "", 0.0, 10.0, risk = Risk.HIGH),
        SignalSpec("0x21400453", "winFl", SignalType.INT, "", 0.0, 10.0, risk = Risk.HIGH),
        SignalSpec("0x21400454", "winFr", SignalType.INT, "", 0.0, 10.0, risk = Risk.HIGH),
        SignalSpec("0x21400456", "winRl", SignalType.INT, "", 0.0, 10.0, risk = Risk.HIGH),
        SignalSpec("0x21400457", "winRr", SignalType.INT, "", 0.0, 10.0, risk = Risk.HIGH),

        // --- состояния машины для условий: только чтение, значения разбирает CarConditions ---
        SignalSpec("0x21400148", "carReady", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),
        SignalSpec("0x2140015b", "driveModeState", SignalType.INT, "", 0.0, 4.0, risk = Risk.MEDIUM),
        SignalSpec("0x2140015c", "tractionMode", SignalType.INT, "", 0.0, 4.0, risk = Risk.MEDIUM),
        SignalSpec("0x2140015f", "regenLevel", SignalType.INT, "", 0.0, 2.0, risk = Risk.MEDIUM),
        SignalSpec("0x21400461", "hazard", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),
        SignalSpec("0x2140043e", "turnLeft", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),
        SignalSpec("0x2140043f", "turnRight", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),
        SignalSpec("0x21400108", "chargeCable", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),
        SignalSpec("0x2140011d", "acCharging", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),
        SignalSpec("0x2140011f", "discharging", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),
        SignalSpec("0x214001c4", "epbApplied", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),
        SignalSpec("0x21400484", "dark", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),
        SignalSpec("0x21400452", "alarmState", SignalType.INT, "", 0.0, 15.0, risk = Risk.MEDIUM),
        SignalSpec("0x2140012e", "lowSoc", SignalType.BOOL, "", 0.0, 1.0, risk = Risk.MEDIUM),
        SignalSpec("0x214001d5", "dowLeft", SignalType.INT, "", 0.0, 15.0, risk = Risk.MEDIUM),
        SignalSpec("0x214001cf", "dowRight", SignalType.INT, "", 0.0, 15.0, risk = Risk.MEDIUM)
    )

    /** `0x21400149` VCU_GEAR: P=15, R=13, N=0, D=14. */
    const val GEAR_SELECTOR_ID = "0x21400149"

    private val byKey: Map<String, SignalSpec> = ALL.associateBy { it.key }
    private val byId: Map<String, SignalSpec> = ALL.associateBy { it.id.lowercase() }

    /** Сигнал по ключу или null, если его нет в белом списке. */
    fun byKey(key: String): SignalSpec? = byKey[key]

    /** Сигнал по propId (`0x21400248`), регистр не важен. */
    fun byId(id: String): SignalSpec? = byId[id.lowercase()]

    fun contains(key: String): Boolean = key in byKey

    /** Ключ или propId из белого списка. */
    fun known(token: String): Boolean = contains(token) || byId.containsKey(token.lowercase())

    /** Все написания сигнала: короткий ключ и propId. */
    fun tokens(token: String): List<String> {
        val spec = byKey[token] ?: byId(token.lowercase()) ?: return listOf(token)
        return listOf(spec.key, spec.id)
    }

    /** Писать можно только в сигнал из белого списка с явным writable=true. */
    fun isWritable(key: String): Boolean = byKey[key]?.writable == true
}
