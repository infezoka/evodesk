package com.evolute.evodeck.core

import android.content.Context
import android.os.SystemClock
import com.evolute.evodeck.core.adas.AdasMonitor
import com.evolute.evodeck.core.adas.AdasWarn
import com.evolute.evodeck.core.brakelight.BrakeLightRuntime
import com.evolute.evodeck.core.brakelight.PedalChoice
import com.evolute.evodeck.core.brakelight.PedalChoiceStore
import com.evolute.evodeck.core.brakelight.PedalSource
import com.evolute.evodeck.core.brakelight.PedalTrail
import com.evolute.evodeck.core.compat.CarDump
import com.evolute.evodeck.core.compat.CarIds
import com.evolute.evodeck.core.compat.CompatStore
import com.evolute.evodeck.core.climate.ClimateCalibrationRuntime
import com.evolute.evodeck.core.climate.ClimateLimits
import com.evolute.evodeck.core.fogbrake.FogBrakeRuntime
import com.evolute.evodeck.core.power.Backoff
import com.evolute.evodeck.core.power.PowerGate
import com.evolute.evodeck.core.charge.ChargeState
import com.evolute.evodeck.core.tires.Wheel
import dadb.AdbShellPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Поток данных автомобиля через EvoCar (CarService, root app_process).
 * Только чтение. Белый список сигналов, значения с временем.
 */
object VehicleGateway {

    private const val DIR = "/data/local/tmp/evodeck"
    private const val FILE = "$DIR/vehicle.txt"
    private const val NICE = "evodeck.veh"
    private const val STALL_MS = 5_000L
    private const val FIRST_LINE_MS = 12_000L
    private const val SNAPSHOT_MS = 1_000L

    /**
     * ID, наличие которых в `raw` для `ClusterOverlayService.signal()` означает
     * «сигнал пришёл, значение достоверно». Остальные ID в `raw` не пишутся:
     * файл читает только слой приборки, а он сырые значения больше нигде не берёт.
     */
    private const val SOC_ID = "0x21600102"
    private const val BATTERY_TEMP_ID = "0x216004b0"

    private val IDS = mapOf(
        "0x214028c2" to "speed",
        "0x21600101" to "power",
        // Педаль газа, 0…100 %: до 1.118 считалась мощностью привода.
        "0x21600142" to "accelPos",
        "0x21600102" to "soc",
        "0x2140016c" to "engineRpm",
        "0x21600100" to "voltageHv",
        "0x214028cb" to "clusterChargeVoltage",
        "0x21600123" to "current",
        "0x21600127" to "generatorTorque",
        // Штатный адаптер берёт отсюда «ДВС работает»; значения не проверены, пишем в raw поездки.
        "0x2140016e" to "engineStatus",
        "0x21400434" to "gear",
        // BMS_MAXCELLTEMP; раньше принимали за режим движения.
        "0x2140010a" to "maxCellTemp",
        // Кандидаты передачи (docs/GEAR-SPEED-SIGNALS.md), см. GearMapper.
        GearMapper.SELECTOR_ID to "gearSel",
        GearMapper.REVERSE_ID to "reverse",
        "0x216004b5" to "climate",
        // Климат: статусы режимов (changeMode=ON_CHANGE, нужны карточке для кнопок).
        "0x214004ad" to "climateFan",
        "0x214004ae" to "climateAirflow",
        "0x214004b9" to "climateAuto",
        "0x214004bc" to "climateAc",
        "0x214004b7" to "climateDefrost",
        "0x214004ba" to "climatePower",
        // Обогрев заднего стекла/зеркал и забор воздуха: клавиши 0x21400363/0x21400367,
        // статусы проверены на машине 2026-12-12.
        "0x214004a5" to "climateRearDefrost",
        "0x214004b8" to "climateRecirc",
        "0x214004af" to "climateInCarValid",
        "0x216004b0" to "batteryTemp",
        // Воздух и питание: только показ, значения проверяет ClimateSignals (docs/CLIMATE-CHECKLIST.md).
        "0x216004b3" to "climateLeftZone",
        "0x2160049b" to "outsideTemp",
        "0x2140049c" to "outsideTempValid",
        "0x214004bf" to "pm25Cabin",
        "0x214004c0" to "pm25CabinValid",
        "0x214004c1" to "pm25Outside",
        "0x214004c2" to "pm25OutsideValid",
        "0x214004aa" to "airQuality",
        "0x214004a7" to "acCompressor",
        "0x2140042a" to "powerMode",
        "0x21400145" to "hvState",
        // Масса сидений: DSM_*SEATMASSSTS (access=1). Порог 0/1 — гипотеза, только чтение.
        "0x21400248" to "drSeatMass",
        "0x21400249" to "passSeatMass",
        // Статусы обогрева/вентиляции сидений (read, access=1): карточки сидений
        // синхронизируются по ним (SeatStatusSync), сценарии — условия. Проверено
        // на машине 2026-12-20: запись 0x2140028d/8e/8f/90, 0x214002b4…b7 меняет
        // статус 1:1 (docs/VEHICLE-SIGNALS.md).
        "0x21400244" to "flSeatHeat",
        "0x21400245" to "flSeatVent",
        "0x21400246" to "frSeatHeat",
        "0x21400247" to "frSeatVent",
        "0x2140024c" to "rlSeatHeat",
        "0x2140024d" to "rlSeatVent",
        "0x2140024e" to "rrSeatHeat",
        "0x2140024f" to "rrSeatVent",
        // Обогрев руля (проверено на машине 2026-12-22): статус 4/0 — выкл, 1..3 — ступени;
        // команда 0x214002c1 (1..3, 4 — выкл), см. core/steering/SteeringHeat.kt.
        "0x21400423" to "steerWheelHeat",
        // Люк и окна: положение из BCM (read). Значения не проверены.
        "0x2140044f" to "sunroof",
        "0x21400453" to "winFl",
        "0x21400454" to "winFr",
        "0x21400456" to "winRl",
        "0x21400457" to "winRr",
        // Замок водителя: 2 — на охране, 1 — не заперто (кандидат, docs/DOOR-SIGNALS.md).
        "0x2140045a" to "doorLock",
        "0x21400143" to "brake", // = BRAKE_ID
        "0x21400144" to "brakeValid",
        // Задние ПТФ: команда, фактическое состояние и положение переключателя.
        "0x214002e1" to "fogRequest",
        "0x21402842" to "fogLamp",
        "0x21400440" to "fogStatus",
        "0x21400529" to "fogSwitch",
        "0x2140043c" to "lowBeam",
        "0x2140283f" to "lowBeamLamp",
        "0x21400462" to "autoLight",
        "0x21400446" to "autoLowBeam",
        // EPB/стояночный тормоз: только чтение, для диагностики и логов.
        "0x214001c8" to "epbLamp",
        "0x21400447" to "handbrake",
        "0x214001b8" to "espEmergencyBrake",
        // Состояния для условий сценариев: только чтение, коды разбирает scenario/CarConditions.
        "0x21400148" to "carReady",
        "0x2140015b" to "driveModeState",
        "0x2140015c" to "tractionMode",
        "0x2140015f" to "regenLevel",
        "0x21400461" to "hazard",
        "0x2140043e" to "turnLeft",
        "0x2140043f" to "turnRight",
        "0x21400108" to "chargeCable",
        "0x2140011d" to "acCharging",
        "0x2140011f" to "discharging",
        "0x214001c4" to "epbApplied",
        "0x21400484" to "dark",
        "0x21400452" to "alarmState",
        "0x2140012e" to "lowSoc",
        "0x214001d5" to "dowLeft",
        "0x214001cf" to "dowRight",
        // Штатные помощники: только чтение, для журнала и «Диагностики сигналов».
        AdasWarn.ID to "adasWarn",
        AdasMonitor.FCW_ID to "fcwPrewarning",
        AdasMonitor.AEB_REQ_ID to "aebRequest"
    ) + Wheel.entries.flatMap { w ->
        // Шины: только чтение, разбирает core/tires/TireState.
        listOf(w.pressureId to "tirePressure${w.name}", w.tempId to "tireTemp${w.name}", w.statusId to "tireStatus${w.name}")
    } + listOf(
        // Зарядка: только чтение, разбирает core/charge/ChargeState.
        ChargeState.MODE_ID to "chargeMode",
        ChargeState.DC_PHASE_ID to "dcCharging",
        ChargeState.SOH_ID to "batterySoh",
        ChargeState.CELL_MIN_ID to "minCellTemp",
        ChargeState.REMAIN_H_ID to "chargeRemainHours",
        ChargeState.REMAIN_MIN_ID to "chargeRemainMinutes",
        ChargeState.LOCK_FAULT_ID to "chargeLockFault",
        ChargeState.HEAT_ID to "batteryHeating",
        ChargeState.GRID_V_ID to "gridVoltage",
        ChargeState.NEED_PARK_ID to "chargeNeedPark",
        ChargeState.SCHEDULE_ID to "chargeSchedule",
        ChargeState.ADDED_ID to "chargeAdded",
        ChargeState.ENERGY_ID to "batteryEnergy"
    )

    /** Педаль тормоза: Int 0→1→0 при нажатии (кандидат подтверждён на стенде, не на ходу). */
    const val BRAKE_ID = "0x21400143"

    /**
     * Валидность сигнала педали: 0 — значение достоверно (проверено на машине).
     * Используется только FogBrake (`FogSignals.pedalValid`); карточка тормоза и
     * приборка его не учитывают — открытый вопрос, см. docs/VEHICLE-SIGNALS.md.
     */
    const val BRAKE_VALID_ID = "0x21400144"

    /** Задние ПТФ: команда (write), фактическая лампа и переключатель (read-only). */
    const val FOG_REQUEST_ID = "0x214002e1"
    const val FOG_LAMP_ID = "0x21402842"
    const val FOG_STATUS_ID = "0x21400440"
    const val FOG_SWITCH_ID = "0x21400529"
    const val ENGINE_RPM_ID = "0x2140016c"
    const val MOTOR_CURRENT_ID = "0x21600123"
    const val VOLTAGE_ID = "0x21600100"

    /**
     * `CHARGE_BMS_BATT_VOLT` — напряжение для экрана зарядки приборки: 199–245 В, пока он открыт. Минут через пять приходит
     * 65535, хотя зарядка идёт. До 25.12.2026 отсюда брали вход зарядки; номер оставлен ради правил, где он записан сам.
     */
    const val OLD_CHARGER_VOLTAGE_ID = "0x214028cb"

    /** Напряжение сети на входе зарядки ([ChargeState.GRID_V_ID]); null — кабеля нет или сигнал не прочитан. */
    fun chargerVoltage(raw: Map<String, Double>): Double? = raw[ChargeState.GRID_V_ID]?.takeIf { it in 1.0..1000.0 }
    /** Педаль газа `VCU_ACCELPOS`, 0…100 %. Сигнала мощности привода у нас нет (docs/FIRMWARE-COMPAT.md). */
    const val ACCEL_POS_ID = "0x21600142"

    /** Ближний свет: без него задние ПТФ не включаются (проверено на машине). */
    const val LOW_BEAM_ID = "0x2140043c"
    const val LOW_BEAM_LAMP_ID = "0x2140283f"

    /** Режим AUTO: если свет не включён вручную, достаточно AUTO. */
    const val AUTO_LIGHT_ID = "0x21400462"
    const val AUTO_LOW_BEAM_ID = "0x21400446"

    /**
     * Пороги рекуперации. Явного сигнала нет: считаем рекуперацией отрицательную
     * мощность или ток ВВБ. ТРЕБУЕТ ПРОВЕРКИ НА МАШИНЕ: знак (минус = заряд?),
     * единицы и шум на холостом ходу. При ложных срабатываниях — увеличить по модулю.
     */
    const val REGEN_POWER_KW = -1.0
    const val REGEN_CURRENT_A = -1.0
    /** Порог «ДВС работает» по 0x2140016c, об/мин. */
    const val ENGINE_ON_RPM_HV = 300.0

    /**
     * Машина стоит: зарядка ВВБ — от ДВС или сети, не рекуперация (23.12.2026 16:50: 0 км/ч, −2 кВт, а в
     * vehicle.json было `regen:true`). Скорость неизвестна — false, судим только по мощности.
     */
    fun standing(speedKmh: Int?): Boolean = speedKmh == 0

    /**
     * Рекуперация: ВВБ заряжается, а ДВС точно стоит. [current] (`0x21600123`) — ток сети, на ходу 0, не признак.
     * Обороты неизвестны — false: заряжать может генератор. При работающем ДВС отличить нечем.
     */
    @Suppress("UNUSED_PARAMETER")
    fun isRegen(powerKw: Double?, current: Double?, engineRpm: Double?): Boolean {
        if (engineRpm == null || engineRpm.isNaN() || engineRpm > ENGINE_ON_RPM_HV) return false
        val p = powerKw?.takeIf { !it.isNaN() }
        return p != null && p < REGEN_POWER_KW
    }

    data class State(
        val speedKmh: Int? = null,
        val powerKw: Double? = null,
        val soc: Double? = null,
        /** Напряжение ВВБ, [VOLTAGE_ID]. До 25.12.2026 здесь был вход зарядки ([OLD_CHARGER_VOLTAGE_ID]). */
        val voltage: Double? = null,
        val current: Double? = null,
        val gear: Int? = null,
        val pedal: Double? = null,
        val climate: Double? = null,
        val batteryTemp: Double? = null,
        /** Педаль тормоза ([BRAKE_ID]); null — сигнал не пришёл. */
        val brake: Boolean? = null,
        val ts: Long = 0L,
        /** Все числовые 0xID из строки watch, как пришли (для диагностики). */
        val raw: Map<String, Double> = emptyMap(),
        /** Значение выбранного в [SignalMapStore] кандидата (счётчик, НЕ обороты); обороты — [engineRpm]. */
        val rpm: Double? = null,
        /** Значение выбранного кандидата ОЖ, °C; НЕ подтверждено. */
        val coolant: Double? = null,
        val rpmId: String = EngineSignals.DEFAULT_RPM,
        val coolantId: String = EngineSignals.DEFAULT_COOLANT,
        /** Селектор `0x21400149` (кандидат: P=15, R=13, N=0, D=14); null — не пришёл. */
        val gearSelector: Int? = null,
        /** Признак R `0x21400448` (кандидат: 1 только в R); null — не пришёл. */
        val reverse: Int? = null,
        /** Топливо `FUEL_REMAINING` ([RangeSignals.FUEL_ID]), %; null — не пришло или вне 0…100. */
        val fuel: Double? = null,
        /** Запас хода выбранного набора, км; 0 — валидно, null — нет данных. НЕ подтверждено. */
        val rangeTotal: Int? = null,
        val rangeEv: Int? = null,
        val rangeFuel: Int? = null,
        val rangeSet: RangeSignals.SetId = RangeSignals.DEFAULT,
        /** Двери/багажник/капот/замок по выбранным ID; неизвестное — null (docs/DOOR-SIGNALS.md). */
        val doors: DoorState = DoorState.UNKNOWN,
        val doorMap: DoorSignals.DoorMap = DoorSignals.DEFAULT_MAP,
        /**
         * `SystemClock.elapsedRealtime()` приёма строки, из которой собран снимок;
         * ставится в [parse] на КАЖДОЙ строке потока (не только при смене значений).
         * null — снимок не из потока (пустое начальное состояние, тесты).
         * [_state] при сне/остановке/зависании потока не сбрасывается, поэтому
         * потребители, которым важна актуальность (карточка тормоза), обязаны
         * сравнивать эту метку с текущим временем.
         */
        val receivedAtMs: Long? = null,
        /** Откуда показываем педаль; null — штатный сигнал (снимок не из потока). */
        val pedalSource: PedalSource? = null,
        /** Педаль по [pedalSource]; при штатном источнике совпадает с [brake]. */
        val pedalPressed: Boolean? = null
    ) {
        /**
         * Педаль тормоза для показа: подтверждённый источник ([PedalSource]); null — «нет данных». [brake] — всегда штатный
         * сигнал, по нему работают ПТФ-стоп, dry-run автостопов и запись поездок.
         */
        val brakePedal: Boolean? get() = if (pedalSource == null) brake else pedalPressed

        /** Температура в салоне (AC_INCARTEMP 0x216004b0); историческое имя поля — [batteryTemp]. */
        val cabinTemp: Double? get() = batteryTemp

        val range: RangeSignals.Range get() = RangeSignals.Range(rangeTotal, rangeEv, rangeFuel)

        /** Мощность ВВБ, кВт: `0x21600101` (А) × `0x21600100` (В) / 1000. */
        val battKw: Double?
            get() {
                val p = powerKw?.takeIf { !it.isNaN() } ?: return null
                val u = raw[VOLTAGE_ID]?.takeIf { it in 150.0..500.0 } ?: return null
                return p * u / 1000.0
            }

        /** Выведенная рекуперация, см. [REGEN_POWER_KW]/[REGEN_CURRENT_A]. */
        val regen: Boolean
            get() = !standing(speedKmh) && isRegen(battKw, current, raw[ENGINE_RPM_ID])

        /** rpm > [EngineSignals.ENGINE_ON_RPM]; null — нет данных. */
        val engineOn: Boolean? get() = EngineSignals.engineOn(rpm)

        /** Единственный источник оборотов для приборки и превью — [ENGINE_RPM_ID], см. [EngineRpmCard]. */
        val engineRpm: Double? get() = raw[ENGINE_RPM_ID]

        /** Режим силовой установки для индикатора: EV / ДВС заряжает / ДВС на холостых. */
        val driveMode: String
            get() {
                val r = raw[ENGINE_RPM_ID] ?: return "нет данных"
                if (r <= ENGINE_ON_RPM_HV) return "EV"
                val p = powerKw
                return when {
                    p != null && p < -1.0 -> "ДВС заряжает"
                    speedKmh == 0 -> "ДВС на холостых"
                    else -> "ДВС работает"
                }
            }
    }

    /** Текущий выбор кандидатов; меняется через [restart]. */
    @Volatile private var signalMap = EngineSignals.SignalMap()
    @Volatile private var doorMap = DoorSignals.DEFAULT_MAP

    /** Ручные ID «Ловли оборотов» в watch-списке; меняются через [applyProbeIds]. */
    @Volatile private var probeIds: List<String> = emptyList()

    /**
     * [ENGINE_RPM_ID] на этой машине прошёл цикл «0 → работа → 0» ([EngineRpmProof]).
     * Без этого карточка RPM пишет «0?», а не «выкл»: см. [EngineRpmCard].
     */
    @Volatile private var rpmProven = false
    /** Последний кадр целиком, с ещё не подтверждёнными оборотами: для меток ловли. */
    @Volatile private var lastFull = State()
    private val rpmProof = EngineRpmProof()
    @Volatile private var rpmLog = EngineRpmLog()
    @Volatile private var presence = SignalPresence()

    val engineRpmProven: Boolean get() = rpmProven

    /** Источник педали для показа ([PedalChoiceStore]): перечитывается при каждом подключении потока. */
    @Volatile private var pedalSource = PedalSource.STOCK
    private val pedalTrail = PedalTrail()

    /** Последние переходы педали, новые сверху. */
    fun pedalChanges(): List<PedalTrail.Change> = pedalTrail.list()

    val isRunning: Boolean get() = job?.isActive == true

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private var job: Job? = null
    private var appCtx: Context? = null

    @Volatile private var dexPrepared = false

    /** Откуда запускать EvoCar: shell-домен в Enforcing, а если он на этой прошивке не годится — окно SELinux. */
    @Volatile private var launcher: EvoCarLaunch? = null
    @Volatile private var launchMemory: EvoCarLaunch.Memory? = null

    @Synchronized
    private fun launcher(app: Context): EvoCarLaunch = launcher ?: run {
        val memory = EvoCarLaunch.Memory(
            java.io.File(app.filesDir, EvoCarLaunch.FILE),
            "${android.os.Build.FINGERPRINT}|${com.evolute.evodeck.BuildConfig.VERSION_CODE}"
        )
        launchMemory = memory
        EvoCarLaunch(startWithWindow = memory.needsWindow(System.currentTimeMillis())).also { launcher = it }
    }

    /** Прошлая сессия шла с окном SELinux и успела получить данные. */
    @Volatile private var windowSessionGotData = false
    @Volatile private var lastSnapshotAt = 0L
    @Volatile private var lastSnapshotBrake: Boolean? = null
    /** Пишем в журнал только переход «пишется ↔ не пишется», а не каждый кадр. */
    private var snapshotFailed = false
    /**
     * Закрыватель сессии EvoCar с токеном: [stopInternal] закрывает только актуальную
     * сессию, а `finally` старой сессии снимает регистрацию через compare-and-set и
     * не затирает closer новой. Закрытие идемпотентно.
     */
    private class SessionCloser(val id: Long, private val action: () -> Unit) {
        private val done = AtomicBoolean(false)
        fun close() {
            if (done.compareAndSet(false, true)) runCatching { action() }
        }
    }

    private val sessionSeq = AtomicLong(0L)
    private val activeSession = AtomicReference<SessionCloser?>(null)
    private val stderrTail = StringBuilder()
    private val snapshotLock = Any()

    /**
     * Поток данных может захотеть и UI-процесс (дашборд), и `:cluster` (слой приборки).
     * Два EvoCar watch и два TripLogger одновременно недопустимы, поэтому владение
     * закрепляется файловой блокировкой [FeedLock]: ОС снимает её сама, если процесс умер.
     */
    private var feedLock: FeedLock? = null

    private fun acquireFeed(app: Context): Boolean {
        val l = feedLock ?: FeedLock(app.filesDir).also { feedLock = it }
        val r = l.acquire(processName(app))
        // Ошибка блокировки ≠ «поток принадлежит этому процессу»: иначе оба процесса подняли бы EvoCar.
        // UI-процесс повторит попытку через scheduleFeedRetry.
        if (r == FeedLock.Result.ERROR) Journal.line("vehicle: feed-lock не взят: ${l.error}")
        val now = SystemClock.elapsedRealtime()
        if (r == FeedLock.Result.BUSY) {
            val who = l.leader().ifEmpty { "какой — неизвестно" }
            feedWait.busy(now, who)?.let {
                Journal.line("vehicle: поток данных уже ведёт другой процесс ($who), " + if (wanted) "не отдаёт $it мс" else "но данных от него нет")
            }
        }
        if (r == FeedLock.Result.OWNED) feedWait.owned(now)?.let { Journal.line("vehicle: поток принят от ${it.from} за ${it.ms} мс") }
        return r == FeedLock.Result.OWNED
    }

    private fun releaseFeed() {
        feedLock?.release()
    }

    private fun processName(app: Context): String {
        val name = if (android.os.Build.VERSION.SDK_INT >= 28) runCatching { android.app.Application.getProcessName() }.getOrNull() else null
        return "${(name ?: app.packageName).substringAfterLast('.')} pid=${android.os.Process.myPid()}"
    }

    /** Держатель по умолчанию: экраны и сервисы, которые поток не отпускают (дашборд, голос, сценарии). */
    const val DEFAULT_OWNER = "app"

    /**
     * Держатели потока в этом процессе (`start(persistent = true, owner)`). Поток гаснет
     * по [stop] только когда отпустил последний: уход одного экрана не должен останавливать
     * поток, нужный голосу/дашборду/сценариям. Неизменяемое множество — читается без блокировки.
     * Сон держателей не сбрасывает: при пробуждении поток поднимется сам.
     */
    @Volatile private var owners = FeedOwners()
    private val wanted: Boolean get() = owners.wanted
    @Volatile private var lastSampleAt = 0L
    private var powerJob: Job? = null
    private var feedRetryJob: Job? = null
    /**
     * Маркер `vehicle.ui-wanted` писал этот процесс. Удаляет маркер только писатель:
     * `:cluster` (start без persistent) чужой маркер UI-процесса не трогает.
     */
    @Volatile private var uiMarkerOwned = false
    /** Занятый поток: обычная передача строки о занятости не даёт, затянувшаяся — одну. */
    private val feedWait = FeedWait()
    /** Последний держатель ушёл, поток доживает [FeedHandover.LINGER_MS]. */
    private var lingerJob: Job? = null

    /** Держит ли [owner] поток в этом процессе. */
    fun holds(owner: String): Boolean = owner in owners.names

    private fun uiWantedFile(app: Context) = java.io.File(app.filesDir, "vehicle.ui-wanted")

    private fun writeUiWanted(app: Context) {
        uiMarkerOwned = true
        runCatching { uiWantedFile(app).writeText(System.currentTimeMillis().toString()) }
    }

    /**
     * Продлевает маркер, пока UI-процесс сам ведёт поток (раз в снимок, ~1 Гц): `:cluster`
     * считает маркер живым 10 с и иначе пытался бы забрать поток при каждом остывании
     * vehicle.json. Умерший UI-процесс маркер не продлевает — `:cluster` заберёт поток.
     */
    private fun touchUiWanted(app: Context) {
        if (!wanted || !uiMarkerOwned) return
        runCatching { uiWantedFile(app).setLastModified(System.currentTimeMillis()) }
    }

    private fun deleteUiWanted(app: Context) {
        if (!uiMarkerOwned) return
        uiMarkerOwned = false
        runCatching { uiWantedFile(app).delete() }
    }

    /** UI-процесс ждёт feed-lock: повторим попытку, пока :cluster не отдаст поток. */
    private fun scheduleFeedRetry(app: Context) {
        if (feedRetryJob?.isActive == true) return
        feedRetryJob = CoroutineScope(Dispatchers.Default).launch {
            var attempt = 0
            // Кончается только отменой (поток получен, стоп, сон) либо чужим успехом. По «сейчас сон» не выходим: краткий сон
            // подписчик [watchPower] может не увидеть, и повторять стало бы некому.
            while (isActive && job?.isActive != true) {
                delay(FeedHandover.retryMs(attempt++))
                // Без нового держателя: повтор поднимает поток для уже записанных.
                if (wanted && PowerGate.awake.value) resume(app)
            }
        }
    }

    /**
     * Подписка на [PowerGate]: экран выключен/doze/shutdown → поток и мост ПТФ стоят,
     * root-процесс EvoCar завершается. Экран снова включён → поднимаем, если хотели.
     */
    private fun watchPower(app: Context) {
        if (powerJob != null) return
        PowerGate.speedSource = {
            val at = lastSampleAt
            _state.value.speedKmh?.toDouble() to
                (if (at > 0L) SystemClock.elapsedRealtime() - at else null)
        }
        PowerGate.init(app)
        powerJob = CoroutineScope(Dispatchers.Default).launch {
            PowerGate.awake.collect { awake ->
                if (awake) {
                    if (wanted) resume(app)
                } else {
                    pauseForSleep(app)
                }
            }
        }
    }

    /**
     * Поднять поток. [persistent] = true — держатель [owner] остаётся записанным до
     * [stop] с тем же owner (UI-процесс, маркер `vehicle.ui-wanted`, повторы feed-lock).
     * `persistent = false` — разовый подъём без держателя (`:cluster`).
     */
    @Synchronized
    fun start(ctx: Context, persistent: Boolean = true, owner: String = DEFAULT_OWNER) {
        val app = ctx.applicationContext
        appCtx = app
        if (persistent) {
            owners = owners.add(owner)
            // Вернулись раньше срока: поток не прерывался.
            lingerJob?.cancel()
            lingerJob = null
        }
        resume(app)
    }

    /** Подъём для уже записанных держателей (пробуждение, повтор feed-lock, restart). */
    @Synchronized
    private fun resume(app: Context) {
        appCtx = app
        if (wanted) writeUiWanted(app)
        watchPower(app)
        if (job?.isActive == true) return
        if (!PowerGate.awake.value) {
            Journal.line("vehicle: сон (экран выключен/doze) — поток не поднимаю")
            return
        }
        if (!acquireFeed(app)) {
            if (wanted) scheduleFeedRetry(app)
            return
        }
        feedRetryJob?.cancel()
        feedRetryJob = null
        signalMap = runCatching { SignalMapStore(app).get() }.getOrDefault(EngineSignals.SignalMap())
        doorMap = runCatching { DoorMapStore(app).get() }.getOrDefault(DoorSignals.DEFAULT_MAP)
        loadRpmSettings(app)
        // Стоп-сигналы при рекуперации: только Unavailable/DryRun, в машину не пишет.
        runCatching { BrakeLightRuntime.configure(app) }
        runCatching { ClimateCalibrationRuntime.configure(app) }
        runCatching { FogBrakeRuntime.configure(app) }
        // AVAS и агенты: хранители тумблеров (в :cluster — no-op). docs/FEATURE-PERSISTENCE.md.
        runCatching { com.evolute.evodeck.core.keep.FeatureKeeper.start(app) }
        TripLogger.start(app)
        val started = CoroutineScope(Dispatchers.IO).launch { run(app) }
        job = started
        // Не в самом обработчике: он обязан быть коротким, а здесь файлы и ADB.
        started.invokeOnCompletion {
            if (job === started) CoroutineScope(Dispatchers.Default).launch { onRunEnded(app, started) }
        }
    }

    /**
     * Цикл потока завершился. Через [stopInternal] — [job] уже другой, делать нечего. Сам — ГУ на миг ушло в сон и вернулось
     * раньше, чем это увидел подписчик [watchPower] (StateFlow промежуточные значения пропускает), либо сбой. Раньше
     * блокировка при этом оставалась за процессом без потока: сигналов не было ни у него, ни у `:cluster`.
     */
    @Synchronized
    private fun onRunEnded(app: Context, ended: Job) {
        if (job !== ended) return
        val awake = PowerGate.awake.value
        if (awake) {
            Journal.line("vehicle: поток остановился сам" + if (wanted) ", поднимаю заново" else "")
            if (wanted) stopInternal() else stopNow()
        } else {
            pauseForSleep(app, ended = true)
        }
        when (FeedHandover.afterEnd(wanted, awake)) {
            FeedHandover.AfterEnd.RESUME -> resume(app)
            FeedHandover.AfterEnd.ON_WAKE -> CoroutineScope(Dispatchers.Default).launch {
                PowerGate.awake.first { it }
                if (wanted) resume(app)
            }
            FeedHandover.AfterEnd.NOTHING -> Unit
        }
    }

    /**
     * Применяет новый выбор кандидатов из [SignalMapStore]. Все кандидаты и так
     * в watch-списке, поэтому процесс EvoCar не перезапускается (его pkill мешал бы
     * ручным сессиям из docs/ENGINE-SIGNALS.md): пересчитываем текущий снимок по сырым
     * значениям и переписываем vehicle.json. Если поток не запущен — запускаем.
     * В машину ничего не пишется.
     */
    @Synchronized
    fun restart(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        signalMap = runCatching { SignalMapStore(app).get() }.getOrDefault(EngineSignals.SignalMap())
        doorMap = runCatching { DoorMapStore(app).get() }.getOrDefault(DoorSignals.DEFAULT_MAP)
        loadRpmSettings(app)
        val cur = _state.value
        if (cur.ts > 0L) {
            _state.value = withSignals(cur, signalMap, doorMap)
            writeSnapshot(_state.value)
        }
        // Держателя не добавляем: restart зовёт экран, который уже держит поток.
        if (job?.isActive != true) resume(app)
    }

    /**
     * Отпустить поток держателем [owner]. Останавливает поток, только если держателей
     * в процессе не осталось; в `:cluster` (держателей нет) — останавливает всегда.
     * Маркер `vehicle.ui-wanted` удаляется, только если его писал этот процесс.
     * После последнего держателя поток живёт ещё [FeedHandover.LINGER_MS]: экран часто сразу открывают снова.
     */
    @Synchronized
    fun stop(owner: String = DEFAULT_OWNER) {
        val before = owners
        owners = before.remove(owner)
        val running = job?.isActive == true
        when (FeedHandover.onRelease(before, owners, running, PowerGate.awake.value, lingerJob?.isActive == true)) {
            FeedHandover.Release.KEEP ->
                if (before !== owners) Journal.line("vehicle: $owner отпустил поток; держат ${owners.names.joinToString()}")
            FeedHandover.Release.LINGER -> lingerJob = CoroutineScope(Dispatchers.Default).launch {
                delay(FeedHandover.LINGER_MS)
                lingerOver()
            }
            FeedHandover.Release.STOP -> stopNow()
        }
    }

    /** Срок вышел. Держатель, пришедший в этот же миг, важнее. */
    @Synchronized
    private fun lingerOver() {
        if (wanted) return
        lingerJob = null
        Journal.line("vehicle: поток больше никому не нужен — отпускаю")
        stopNow()
    }

    private fun stopNow() {
        appCtx?.let { deleteUiWanted(it) }
        stopInternal()
    }

    /**
     * ACC off / экран выключен: гасим поток EvoCar, мост ПТФ и тикеры, но [wanted]
     * не трогаем — при пробуждении всё поднимется само.
     */
    @Synchronized
    private fun pauseForSleep(app: Context, ended: Boolean = false) {
        val was = ended || job?.isActive == true
        // Сам решает по uiMarkerOwned: отметку мог оставить и экран, который уже ушёл (отсчёт LINGER_MS).
        deleteUiWanted(app)
        // Мост ПТФ и тикер стоп-сигналов усыпляет stopInternal (общий путь со stop()).
        stopInternal()
        if (!was) return
        Journal.line("vehicle: сон — поток EvoCar остановлен")
        // Закрытие stdin само завершает `EvoCar stream`; legacy watchhz умирает на
        // следующей записи. Добиваем на всякий случай одной командой, без повторов.
        thread(isDaemon = true, name = "vehicle-reap") {
            val adb = Adb(app, socketTimeout = 5_000)
            runCatching {
                adb.connect()
                // ГУ успело проснуться: новый поток сам снял прежний EvoCar, а эта команда убила бы уже его.
                if (!isRunning) adb.shell(
                    "pkill -f '[E]voCar stream' 2>/dev/null; " +
                        "pkill -f '[a]pp_process /system/bin EvoCar watchhz 86400 200 0x214028c2 0x21600101 0x21600102' " +
                        "2>/dev/null"
                )
            }
            runCatching { adb.close() }
        }
    }

    @Synchronized
    private fun stopInternal() {
        // Сначала снимаем ссылку: завершение по отмене не должно выглядеть как «остановился сам».
        val was = job
        job = null
        was?.cancel()
        lingerJob?.cancel()
        lingerJob = null
        feedRetryJob?.cancel()
        feedRetryJob = null
        feedWait.reset()
        // Закрываем сокет: blocking read()/connect/shell в сессии не реагируют на cancel
        // сами по себе. Только актуальную сессию; старая сама снимет себя в finally.
        activeSession.getAndSet(null)?.close()
        // Поток отдан (stop/сон/передача :cluster ↔ UI): мост ПТФ и тикер стоп-сигналов
        // этого процесса не должны жить без данных. Пробуждение — configure() в start().
        runCatching { FogBrakeRuntime.sleep() }
        runCatching { BrakeLightRuntime.sleep() }
        TripLogger.stop()
        // Без потока ловить нечего: закрываем сеанс с итогом, чтобы лог не обрывался.
        if (capture != null) stopRpmCapture("поток остановлен (стоп/сон)")
        releaseFeed()
    }

    private enum class Mode { STREAM, LEGACY }

    private sealed interface End {
        object Usage : End
        data class Fail(val line: String) : End
        data class Exited(val code: Int) : End
        object Stalled : End
        /** `evo.dex` не разложен: EvoCar не запускали, он упал бы с кодом 134. */
        object NoDex : End
        data class Broken(val error: Throwable?) : End
    }

    /**
     * Пауза перед переподключением. Обычная: 0,5 → 1 → 2 … → 30 с, сброс после сессии дольше минуты. Не разложился
     * `evo.dex` — своя, не длиннее [DEX_MAX_MS]: сигналов нет совсем, а разложиться он может с любой попытки.
     */
    internal class Reconnect {
        private val stream = Backoff(500L, 30_000L)
        private val dex = Backoff(1_000L, DEX_MAX_MS)

        fun next(noDex: Boolean, sessionMs: Long): Long {
            if (noDex) {
                // Пока dex не было, EvoCar не падал: его паузу не копим.
                stream.reset()
                return dex.next()
            }
            dex.reset()
            if (sessionMs > 60_000L) stream.reset()
            return stream.next()
        }

        companion object {
            const val DEX_MAX_MS = 5_000L
        }
    }

    private suspend fun run(ctx: Context) {
        val app = ctx.applicationContext
        var mode = Mode.STREAM
        val reconnect = Reconnect()
        var noDexLogged = false
        while (currentCoroutineContext().isActive && PowerGate.awake.value) {
            val started = SystemClock.elapsedRealtime()
            val end = try {
                runSession(app, mode)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                End.Broken(t)
            }
            // Стоп закрыл сокет посреди настройки/чтения: это не обрыв, переподключаться не надо.
            currentCoroutineContext().ensureActive()
            if (end is End.Usage && mode == Mode.STREAM) {
                Journal.line("vehicle: stream не поддерживается dex, перехожу на watchhz")
                mode = Mode.LEGACY
                continue
            }
            // Код 134 — app_process не нашёл EvoCar: файл на устройстве испортили уже после нашей проверки.
            if (end is End.Exited && end.code != 0) dexPrepared = false
            if (end is End.Fail && SelinuxWindowPolicy.binderFail(end.line) && windowSessionGotData) {
                Journal.line(
                    "vehicle: EvoCar упал с binder-отказом ПОСЛЕ возврата Enforcing — SELinux режет каждый " +
                        "вызов, короткое окно не помогает (нужен домен su/sepolicy)"
                )
            }
            windowSessionGotData = false
            val reason = when (end) {
                End.Usage -> "usage"
                is End.Fail -> "fail ${end.line.take(120)}"
                is End.Exited -> "exit ${end.code}"
                End.Stalled -> "stall"
                End.NoDex -> "evo.dex не разложен, EvoCar не запускаю"
                is End.Broken -> "broken ${end.error?.message ?: end.error?.javaClass?.simpleName}"
            }
            if (!PowerGate.awake.value) break
            if (launcher(app).onEnd(launchEnd(end))) {
                Journal.line(
                    "vehicle: из домена shell EvoCar данных не дал (${AdbRootPolicy.summary(AdbRootPolicy.lastProps)}); " +
                        "дальше запуск через короткое окно SELinux"
                )
            }
            val pause = reconnect.next(end == End.NoDex, SystemClock.elapsedRealtime() - started)
            // Причину и каждую двадцатую попытку пишет сам EvoDex.
            if (end != End.NoDex || !noDexLogged) Journal.line("vehicle: $reason; reconnect ${pause}ms")
            noDexLogged = end == End.NoDex
            delay(pause)
        }
    }

    private fun launchEnd(end: End): EvoCarLaunch.End = when (end) {
        is End.Fail -> if (end.line.startsWith(EvoCarLaunch.NO_DOMAIN)) EvoCarLaunch.End.NO_DOMAIN else EvoCarLaunch.End.FAILED
        is End.Exited, End.Stalled -> EvoCarLaunch.End.FAILED
        End.Usage, End.NoDex, is End.Broken -> EvoCarLaunch.End.UNRELATED
    }

    private suspend fun runSession(ctx: Context, mode: Mode): End = withContext(Dispatchers.IO) {
        val adb = Adb(ctx, socketTimeout = 15_000)
        val streamRef = AtomicReference<dadb.AdbShellStream?>(null)
        val closed = AtomicBoolean(false)
        val stalled = AtomicBoolean(false)
        var end: End = End.Exited(-1)
        var window: SelinuxWindow? = null
        val closer = SessionCloser(sessionSeq.incrementAndGet()) {
            closed.set(true)
            runCatching { streamRef.get()?.close() }
            runCatching { adb.close() }
        }
        // Регистрируемся ДО connect: stop()/сон во время настройки закроет сокет и разбудит
        // блокирующий вызов. Устаревшую чужую регистрацию (не должна остаться) закрываем.
        activeSession.getAndSet(closer)?.takeIf { it !== closer }?.close()
        try {
            // stop() мог успеть между запуском корутины и регистрацией.
            ensureActive()
            adb.connect()
            ensureActive()
            // EvoCar нужен uid 0 (домен — отдельно, см. EvoCarLaunch): root-adbd, если прошивка даёт
            // (не чаще AdbRootPolicy; подтверждённый root — без лишних команд).
            runCatching { adb.ensureRoot(Deadline.after(8_000L)) }
            ensureActive()
            if (!dexPrepared) {
                dexPrepared = EvoDex.ensure(ctx, adb)
                ensureActive()
                if (!dexPrepared) return@withContext End.NoDex
            }
            if (CarIds.load(ctx.filesDir)) resetForIds(ctx)
            loadPedalSource(ctx)
            // Состояние AVAS — под номерами этой прошивки, только по имени из её таблицы (AvasStatus).
            val avas = runCatching {
                com.evolute.evodeck.core.avas.AvasKeeper.status.use(CompatStore(ctx.filesDir).names())
            }.getOrDefault(emptyList())
            val ids = (streamIds(CarIds.current, probeIds) + avas + listOfNotNull(pedalSource.choice?.key?.ifEmpty { null })).distinct().joinToString(" ")
            // Процесс этого стрима: stream/watchhz. Точечно, не трогая serve у FogBrake.
            runCatching { adb.shell("pkill -f '[E]voCar stream' 2>/dev/null") }
            ensureActive()
            runCatching {
                adb.shell(
                    "pkill -f '[a]pp_process /system/bin EvoCar watchhz 86400 200 0x214028c2 0x21600101 0x21600102' " +
                        "2>/dev/null"
                )
            }
            ensureActive()
            runCatching { adb.shell("rm -f $FILE") }
            ensureActive()
            // Обычный запуск — из shell-домена, SELinux не трогаем. Окно setenforce 0 — только запасной путь и только
            // на получение binder: Enforcing — после EVOCAR_STREAM/первых данных, по таймеру и в finally.
            val launcher = launcher(ctx)
            launcher.onStart()
            if (launcher.path == EvoCarLaunch.Path.WINDOW) {
                window = SelinuxWindow.open(ctx, SelinuxWindowPolicy.VEHICLE_TAG)
                ensureActive()
            }
            // Окно не открылось (квота, setenforce отклонён) — из su в Enforcing EvoCar не пробуем.
            val cmd = buildCommand(mode, ids, inWindow = window != null)
            val stream = adb.openShell(cmd)
            streamRef.set(stream)
            // Отмена во время openShell: closer мог отработать до streamRef.set —
            // поток закроет finally ниже, читать не начинаем.
            ensureActive()
            if (closed.get()) return@withContext end
            val last = AtomicLong(SystemClock.elapsedRealtime())
            val first = AtomicBoolean(true)
            val watchdog = thread(isDaemon = true, name = "vehicle-watchdog") {
                while (!closed.get()) {
                    try {
                        Thread.sleep(500)
                    } catch (_: InterruptedException) {
                        break
                    }
                    val limit = if (first.get()) FIRST_LINE_MS else STALL_MS
                    if (SystemClock.elapsedRealtime() - last.get() > limit) {
                        stalled.set(true)
                        if (closed.compareAndSet(false, true)) {
                            runCatching { stream.close() }
                            runCatching { adb.close() }
                            Journal.line("vehicle: поток молчит > ${limit}ms, закрываю сессию")
                        }
                        break
                    }
                }
            }
            val assembler = LineAssembler()
            var terminal: End? = null
            try {
                while (!closed.get() && isActive) {
                    val packet = stream.read()
                    when (packet) {
                        is AdbShellPacket.StdOut -> {
                            last.set(SystemClock.elapsedRealtime())
                            first.set(false)
                            assembler.feed(packet.payload) { line ->
                                when {
                                    line.startsWith("EVOCAR_T") -> {
                                        window?.let { w ->
                                            if (!windowSessionGotData) {
                                                windowSessionGotData = true
                                                w.closeAsync("первые данные")
                                                if (EvoCarLaunch.hasValue(line) && SystemClock.elapsedRealtime() > EvoCarLaunch.BOOT_MS) {
                                                    launchMemory?.remember(System.currentTimeMillis())
                                                }
                                            }
                                        }
                                        if (window == null && launcher.onLine(line, SystemClock.elapsedRealtime())) {
                                            Journal.line("vehicle: EvoCar работает из домена shell, окно SELinux не нужно")
                                        }
                                        runCatching { com.evolute.evodeck.core.avas.AvasKeeper.onVehicleLine(line) }
                                        runCatching { parse(line) }
                                            .onFailure { Journal.line("vehicle: parse ${it.message}") }
                                    }
                                    line.startsWith("EVOCAR_USAGE") -> terminal = End.Usage
                                    line.startsWith("EVOCAR_FAIL") || line.startsWith(EvoCarLaunch.NO_DOMAIN) -> terminal = End.Fail(line)
                                    line.startsWith("EVOCAR_STREAM") -> {
                                        // Binder уже получен, чтения идут и в Enforcing: первого опроса не ждём.
                                        window?.closeAsync("EvoCar запущен")
                                        Journal.line("vehicle: $line")
                                    }
                                }
                            }
                            val done = terminal
                            if (done != null) {
                                end = done
                                break
                            }
                        }
                        is AdbShellPacket.StdError -> appendStderr(packet.payload)
                        is AdbShellPacket.Exit -> {
                            val code = packet.payload.firstOrNull()?.toInt()?.and(0xFF) ?: -1
                            end = End.Exited(code)
                            break
                        }
                        else -> Unit
                    }
                }
            } catch (t: Throwable) {
                if (!closed.get()) end = End.Broken(t)
            } finally {
                runCatching { watchdog.interrupt() }
            }
            if (stalled.get()) end = End.Stalled
            end
        } finally {
            // Снимаем только регистрацию: closer новой сессии не трогаем.
            activeSession.compareAndSet(closer, null)
            closer.close()
            // closer мог отработать раньше, чем появился stream (стоп во время openShell),
            // поэтому добиваем напрямую; повторное закрытие безопасно.
            closed.set(true)
            runCatching { streamRef.get()?.close() }
            runCatching { adb.close() }
            // Permissive не оставляем ни при каком исходе сессии.
            window?.let { w -> runCatching { w.close("конец сессии") } }
        }
    }

    /** ID → наше имя: для проверки прошивки ([com.evolute.evodeck.core.compat.CompatCatalog]). */
    internal fun watchedNames(): Map<String, String> = IDS

    /** Watch-список EvoCar: белый список + кандидаты + ручные ID ловли (лишние ERR не мешают). */
    internal fun watchIds(probe: List<String>): List<String> =
        (IDS.keys + EngineSignals.ALL_IDS + RangeSignals.ALL_IDS + DoorSignals.ALL_IDS + probe).distinct()

    /** Что спросить у машины: наши сигналы — номерами её прошивки, ручные ID ловли — как введены. */
    internal fun streamIds(ids: CarIds, probe: List<String>): List<String> =
        (watchIds(emptyList()).mapNotNull(ids::actual) + probe).distinct()

    /** Перевод номеров узнали при уже идущем потоке: переподключить и начать проверки заново. */
    internal fun onIdsChanged() {
        appCtx?.let(::resetForIds)
        if (job?.isActive == true) activeSession.get()?.close()
    }

    /** Выбор педали изменился: новый сигнал спрашиваем со следующего подключения потока. */
    fun applyPedalSource(ctx: Context) {
        val old = pedalSource
        loadPedalSource(ctx.applicationContext)
        if (pedalSource != old && job?.isActive == true) activeSession.get()?.close()
    }

    @Synchronized
    private fun loadPedalSource(app: Context) {
        val next = runCatching {
            val fw = CompatStore(app.filesDir).profile()?.firmware
            PedalSource.resolve(PedalChoiceStore(app.filesDir).get(), fw?.let(PedalChoice::firmwareOf), CarIds.current)
        }.getOrDefault(PedalSource.STOCK)
        if (next == pedalSource) return
        pedalSource = next
        pedalTrail.reset()
        Journal.line("vehicle: педаль на приборке — ${next.text}")
    }

    /** Признак оборотов хранится по номеру в машине: после смены перевода его надо перечитать. */
    private fun resetForIds(app: Context) {
        presence = SignalPresence()
        rpmLog = EngineRpmLog()
        synchronized(rpmProof) { rpmProof.reset() }
        loadRpmSettings(app)
    }

    private fun loadRpmSettings(app: Context) {
        val store = runCatching { SignalMapStore(app) }.getOrNull() ?: return
        probeIds = runCatching { store.probeIds() }.getOrDefault(emptyList())
        rpmProven = runCatching { store.engineRpmProven() }.getOrDefault(false)
    }

    /** Сбросить признак «ID показывает обороты» (неверное доказательство, другой ID). */
    fun resetEngineRpmProven(ctx: Context) {
        SignalMapStore(ctx).resetEngineRpmProven()
        synchronized(rpmProof) {
            rpmProof.reset()
            rpmProven = false
        }
        Journal.line("vehicle: признак оборотов $ENGINE_RPM_ID сброшен вручную")
    }

    /** Цикл «0 → работа → 0» → признак «ID показывает работу ДВС» (один раз, в файл). */
    private fun trackRpmProven(s: State) {
        if (rpmProven) return
        val r = synchronized(rpmProof) {
            if (!rpmProof.feed(s.engineRpm, s.receivedAtMs ?: return)) return
            rpmProven = true
            rpmProof.peak.also { rpmProof.reset() }
        }
        appCtx?.let { runCatching { SignalMapStore(it).markEngineRpmProven(value = r) } }
        Journal.line("vehicle: $ENGINE_RPM_ID показал работу ДВС (${RpmCapture.fmt(r)}), «выкл» теперь достоверен")
        capture?.let { c -> appendCapture(c, listOf(c.tracker.mark(System.currentTimeMillis(), "AUTO $ENGINE_RPM_ID proven=${RpmCapture.fmt(r)}"))) }
    }

    // ── Ловля оборотов (docs/ENGINE-SIGNALS.md) ─────────────────────────────────────────

    /** Состояние ловли для экрана «Диагностика сигналов». */
    data class RpmCaptureStatus(
        val active: Boolean = false,
        val startedAtMs: Long = 0L,
        val lines: Int = 0,
        val bytes: Long = 0L,
        val frames: Int = 0,
        val note: String = "",
        /** Есть ли снимки dump «ДВС выкл» / «ДВС работает» в памяти. */
        val dumpBefore: Int = 0,
        val dumpAfter: Int = 0
    )

    private class CaptureRun(val file: java.io.File, val tracker: RpmCapture.Tracker, val startedAtMs: Long) {
        var bytes: Long = file.length()
        var lines: Int = 0
    }

    private val captureLock = Any()
    @Volatile private var capture: CaptureRun? = null
    @Volatile private var dumpBefore: Map<String, Double>? = null
    @Volatile private var dumpAfter: Map<String, Double>? = null
    private val _rpmCapture = MutableStateFlow(RpmCaptureStatus())
    val rpmCapture: StateFlow<RpmCaptureStatus> = _rpmCapture

    private fun captureFile(app: Context) = java.io.File(app.filesDir, RpmCapture.LOG_NAME)

    /**
     * Включить ловлю: каждое изменение сырых значений потока (кандидаты/ручные ID — без
     * прореживания, остальные — не чаще раза в 2 с) пишется в files/rpm-capture.log.
     * Лимиты: [RpmCapture.MAX_BYTES], [RpmCapture.MAX_SESSION_MS]. В машину не пишет.
     */
    fun startRpmCapture(ctx: Context) {
        val app = ctx.applicationContext
        if (appCtx == null) appCtx = app
        synchronized(captureLock) {
            if (capture != null) return
            val f = captureFile(app)
            // Прошлые сеансы дописываются; почти полный файл уходит в .prev (одна копия).
            if (f.length() > RpmCapture.MAX_BYTES * 3 / 4) {
                runCatching {
                    val prev = java.io.File(app.filesDir, "rpm-capture.prev.log")
                    prev.delete()
                    f.renameTo(prev)
                }
            }
            val now = System.currentTimeMillis()
            val focus = (EngineSignals.RPM_CANDIDATES.map { it.id } + ENGINE_RPM_ID + probeIds).toSet()
            val run = CaptureRun(f, RpmCapture.Tracker(now, focus), now)
            capture = run
            val ver = runCatching {
                @Suppress("DEPRECATION")
                app.packageManager.getPackageInfo(app.packageName, 0).versionName
            }.getOrNull() ?: "?"
            appendCapture(run, listOf(
                "=== rpm-capture start ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(now))} app=$ver",
                "engineRpm=$ENGINE_RPM_ID proven=$rpmProven threshold=${RpmCapture.fmt(ENGINE_ON_RPM_HV)} " +
                    "selected=${signalMap.rpmId} feedOwner=${feedLock != null} stream=${job?.isActive == true}",
                "focus=${focus.joinToString(" ")}",
                "probe=${probeIds.joinToString(" ").ifEmpty { "-" }} watch=${watchIds(probeIds).size}"
            ))
        }
        Journal.line("vehicle: ловля оборотов включена (${RpmCapture.LOG_NAME})")
    }

    /** Метка пользователя («ДВС завёлся» и т.п.) — в лог с текущими значениями фокусных ID. */
    fun markRpmCapture(text: String) {
        val c = capture ?: return
        val s = lastFull
        val now = System.currentTimeMillis()
        val focus = (EngineSignals.RPM_CANDIDATES.map { it.id } + ENGINE_RPM_ID + probeIds).distinct()
            .joinToString(" ") { id -> "$id=${s.raw[id]?.let { RpmCapture.fmt(it) } ?: "-"}" }
        synchronized(captureLock) {
            if (capture !== c) return
            appendCapture(c, listOf(c.tracker.mark(now, text), "${RpmCapture.rel(now, c.startedAtMs)} VALUES $focus"))
        }
    }

    fun stopRpmCapture(reason: String = "вручную") {
        // Снятие сеанса и итог — под тем же замком, что и captureFeed: кадр не допишется после конца.
        synchronized(captureLock) {
            val c = capture ?: return
            capture = null
            val now = System.currentTimeMillis()
            appendCapture(c, listOf("${RpmCapture.rel(now, c.startedAtMs)} STOP $reason frames=${c.tracker.frames}") +
                c.tracker.summary() + "=== rpm-capture end", force = true)
            _rpmCapture.value = _rpmCapture.value.copy(active = false, note = "остановлено: $reason")
        }
        Journal.line("vehicle: ловля оборотов остановлена: $reason")
    }

    private fun captureFeed(c: CaptureRun, s: State) {
        val now = System.currentTimeMillis()
        if (now - c.startedAtMs > RpmCapture.MAX_SESSION_MS) {
            stopRpmCapture("лимит времени ${RpmCapture.MAX_SESSION_MS / 60_000} мин")
            return
        }
        val ctxLine = "speed=${s.speedKmh ?: "-"} battKw=${s.battKw?.let { RpmCapture.fmt(it) } ?: "-"} " +
            "accel=${s.raw[ACCEL_POS_ID]?.let { RpmCapture.fmt(it) } ?: "-"} gearSel=${s.gearSelector ?: "-"} " +
            "engineRpm=${s.raw[ENGINE_RPM_ID]?.let { RpmCapture.fmt(it) } ?: "-"} n=${s.raw.size}"
        synchronized(captureLock) {
            if (capture !== c) return
            val lines = c.tracker.feed(now, s.raw, ctxLine)
            if (lines.isNotEmpty()) appendCapture(c, lines)
            else _rpmCapture.value = _rpmCapture.value.copy(frames = c.tracker.frames)
        }
    }

    /** Дописать строки; при превышении [RpmCapture.MAX_BYTES] ловля останавливается. */
    private fun appendCapture(c: CaptureRun, lines: List<String>, force: Boolean = false) {
        var over = false
        synchronized(captureLock) {
            if (!force && c.bytes >= RpmCapture.MAX_BYTES) {
                over = true
            } else {
                val bytes = lines.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8)
                runCatching {
                    java.io.FileOutputStream(c.file, true).use { it.write(bytes) }
                    c.bytes += bytes.size
                    c.lines += lines.size
                }
            }
            _rpmCapture.value = _rpmCapture.value.copy(
                active = capture === c, startedAtMs = c.startedAtMs, lines = c.lines, bytes = c.bytes,
                frames = c.tracker.frames
            )
        }
        if (over && capture === c) stopRpmCapture("лимит файла ${RpmCapture.MAX_BYTES / 1000} КБ")
    }

    /** Строки в лог вне активной ловли (снимки dump): тот же файл и лимит. */
    private fun appendCaptureLog(app: Context, lines: List<String>) {
        synchronized(captureLock) {
            capture?.let { return appendCapture(it, lines) }
            val f = captureFile(app)
            if (f.length() >= RpmCapture.MAX_BYTES) return
            runCatching {
                java.io.FileOutputStream(f, true).use {
                    it.write(lines.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    /**
     * Ручные ID ловли из [SignalMapStore.probeIds] → в watch-список. Список EvoCar задаётся при
     * запуске, поэтому текущая сессия закрывается и поток переподключается (~1 с).
     * Процесс FogBrake `serve` не трогается. В машину ничего не пишется.
     */
    fun applyProbeIds(ctx: Context) {
        val app = ctx.applicationContext
        val next = runCatching { SignalMapStore(app).probeIds() }.getOrDefault(emptyList())
        if (next == probeIds) return
        probeIds = next
        Journal.line("vehicle: ручные ID ловли: ${next.joinToString(" ").ifEmpty { "нет" }} — переподключаю поток")
        synchronized(captureLock) {
            capture?.let { c -> appendCapture(c, listOf(c.tracker.mark(System.currentTimeMillis(), "probe=${next.joinToString(" ")}"))) }
        }
        // Только текущая сессия: цикл run() сам поднимет новую с новым списком.
        if (job?.isActive == true) activeSession.get()?.close()
    }

    /** Срок снимка и SELinux-окна под него: читается ~1300 свойств, штатных 3 с окна мало. */
    private const val DUMP_TIMEOUT_S = 25

    enum class DumpPhase(val label: String) { BEFORE("ДВС выкл"), AFTER("ДВС работает") }

    /**
     * Снимок ВСЕХ свойств CarService (`EvoCar dump`, только чтение) — так ловится ID, которого нет
     * в watch-списке. Пишется в rpm-capture.log; после снимка AFTER — сравнение с BEFORE
     * (изменившиеся ID, «похожие на обороты» сверху). Возвращает число числовых значений.
     * Обрезанный снимок (нет [RpmCapture.DUMP_END]) отклоняется: в сравнении он дал бы ложные отличия.
     */
    suspend fun captureDump(ctx: Context, phase: DumpPhase): Result<Int> = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        runCatching {
            val adb = Adb(app, socketTimeout = 60_000)
            var window: SelinuxWindow? = null
            try {
                adb.connect()
                runCatching { adb.ensureRoot(Deadline.after(8_000L)) }
                // Не верим прошлой проверке: снимок редкий, а файл могли испортить с тех пор. Причину в журнал пишет onFailure ниже.
                var why = ""
                dexPrepared = EvoDex.ensure(app, adb) { why = it }
                if (!dexPrepared) error(EvoDex.refused("EvoCar", why))
                if (launcher(app).path == EvoCarLaunch.Path.WINDOW) window = SelinuxWindow.open(app, "rpm-dump", DUMP_TIMEOUT_S * 1_000L)
                val r = adb.shell(EvoCarLaunch.command("dump", inWindow = window != null, timeoutS = DUMP_TIMEOUT_S) + " 2>&1")
                val map = RpmCapture.parseCompleteDump(r.output)
                    ?: run {
                        if (CarDump.trouble(r) == CarDump.Trouble.DEX) dexPrepared = false
                        error("dump не сохранён: ${CarDump.explain(r)}")
                    }
                if (map.isEmpty()) error("dump пуст (exit ${r.exitCode}): ${r.output.take(160).replace('\n', ' ')}")
                val now = System.currentTimeMillis()
                val head = "=== dump ${phase.name} «${phase.label}» " +
                    java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(now)) +
                    " n=${map.size}"
                val lines = ArrayList<String>()
                lines += head
                map.forEach { (id, v) -> lines += "DV $id=${RpmCapture.fmt(v)}" }
                if (phase == DumpPhase.BEFORE) dumpBefore = map else dumpAfter = map
                val before = dumpBefore
                if (phase == DumpPhase.AFTER && before != null) {
                    val diff = RpmCapture.diffDumps(before, map)
                    lines += "=== diff BEFORE→AFTER изменилось ${diff.size}; лучшие:"
                    diff.take(60).forEach { lines += RpmCapture.formatDiff(it) }
                }
                appendCaptureLog(app, lines)
                _rpmCapture.value = _rpmCapture.value.copy(
                    dumpBefore = dumpBefore?.size ?: 0, dumpAfter = dumpAfter?.size ?: 0,
                    note = "снимок «${phase.label}»: ${map.size} значений"
                )
                map.size
            } finally {
                window?.let { w -> runCatching { w.close("rpm-dump") } }
                runCatching { adb.close() }
            }
        }.onFailure { t ->
            appendCaptureLog(app, listOf("=== dump ${phase.name} ошибка: ${t.message ?: t.javaClass.simpleName}"))
            Journal.line("vehicle: rpm dump ${phase.name}: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** Лучшие отличия снимков (для экрана); пусто — нет обоих снимков. */
    fun dumpDiff(limit: Int = 12): List<RpmCapture.DumpDiff> {
        val b = dumpBefore ?: return emptyList()
        val a = dumpAfter ?: return emptyList()
        return RpmCapture.diffDumps(b, a).take(limit)
    }

    private fun buildCommand(mode: Mode, ids: String, inWindow: Boolean): String {
        val args = when (mode) {
            Mode.STREAM -> "stream 200 $ids"
            Mode.LEGACY -> "watchhz 86400 200 $ids"
        }
        return EvoCarLaunch.command(args, inWindow)
    }

    private fun appendStderr(payload: ByteArray) {
        synchronized(stderrTail) {
            if (stderrTail.length > 2048) stderrTail.setLength(0)
            stderrTail.append(String(payload, Charsets.UTF_8))
            if (stderrTail.length > 4096) stderrTail.delete(0, stderrTail.length - 4096)
        }
    }

    private fun parse(line: String) {
        val at = SystemClock.elapsedRealtime()
        val ids = CarIds.current
        val source = pedalSource
        val parsed = parseLine(ids.toReference(line, probeIds), signalMap, doorMap)
        // Выбранный сигнал — по исходной строке: его номер в машине может совпасть с нашим номером другого сигнала.
        val full = parsed.copy(receivedAtMs = at, pedalSource = source, pedalPressed = source.pressed(line, parsed.brake))
        pedalTrail.feed(System.currentTimeMillis(), full.brakePedal)
        trackRpmProven(full)
        lastFull = full
        val s = published(full, ids, rpmProven)
        _state.value = s
        lastSampleAt = at
        rpmLog.feed(full.engineRpm, rpmProven)?.let { Journal.line("vehicle: $it") }
        presence.feed(watchIds(probeIds), full.raw)?.let { note ->
            Journal.line("vehicle: $note")
            com.evolute.evodeck.core.compat.CompatRuntime.onLive(presence.present)
        }
        capture?.let { c -> runCatching { captureFeed(c, full) } }
        runCatching { BrakeLightRuntime.onVehicle(s.ts, s.speedKmh, s.battKw, s.brake) }
        maybeSnapshot(s)
        TripLogger.record(s)
        runCatching { AdasMonitor.onVehicle(s) }
    }

    /** Обороты под новым номером до цикла «0 → работа → 0» видят только журнал и ловля, не карточки и поездки. */
    internal fun published(full: State, ids: CarIds, proven: Boolean): State =
        if (proven || ENGINE_RPM_ID !in ids.moved) full else full.copy(raw = full.raw - ENGINE_RPM_ID)

    /** vehicle.json не чаще 1 Гц, но педаль — сразу: приборка не должна отставать. */
    private fun maybeSnapshot(s: State, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        val brakeChanged = s.brakePedal != lastSnapshotBrake
        if (force || brakeChanged || now - lastSnapshotAt >= SNAPSHOT_MS) {
            lastSnapshotAt = now
            lastSnapshotBrake = s.brakePedal
            writeSnapshot(s)
            appCtx?.let { touchUiWanted(it) }
        }
    }

    /** Подставляет rpm/coolant/запас/двери из сырых значений по выбранным ID. Чистая функция. */
    internal fun withSignals(
        s: State,
        map: EngineSignals.SignalMap,
        doors: DoorSignals.DoorMap = s.doorMap
    ): State {
        val r = RangeSignals.read(s.raw, map.rangeSet)
        return s.copy(
            doors = DoorSignals.read(s.raw, doors),
            doorMap = doors,
            rpm = s.raw[map.rpmId],
            coolant = s.raw[map.coolantId],
            rpmId = map.rpmId,
            coolantId = map.coolantId,
            fuel = RangeSignals.fuelPct(s.raw[RangeSignals.FUEL_ID]),
            rangeTotal = r.total,
            rangeEv = r.ev,
            rangeFuel = r.fuel,
            rangeSet = map.rangeSet
        )
    }

    /**
     * Разбор строки EvoCar watch (`0xID=value`) или JSON-дампа (`"0xID": value`).
     * Чистая функция, покрыта unit-тестом.
     */
    internal fun parseLine(
        line: String,
        map: EngineSignals.SignalMap = EngineSignals.SignalMap(),
        doors: DoorSignals.DoorMap = DoorSignals.DEFAULT_MAP
    ): State {
        val t = Regex("t=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val values = HashMap<String, String>()
        Regex("\"?(0x[0-9a-fA-F]+)\"?\\s*[=:]\\s*\"?([^\\s,\"}]+)").findAll(line).forEach { m ->
            values[m.groupValues[1].lowercase()] = m.groupValues[2]
        }
        fun d(key: String): Double? = values[key]?.toDoubleOrNull()
        fun i(key: String): Int? = values[key]?.toDoubleOrNull()?.toInt()
        fun dRange(key: String, min: Double, max: Double): Double? =
            d(key)?.takeIf { it in min..max }
        fun iRange(key: String, min: Int, max: Int): Int? =
            i(key)?.takeIf { it in min..max }
        fun b(key: String): Boolean? = values[key]?.let { raw ->
            when (raw.lowercase()) {
                "true" -> true
                "false" -> false
                else -> raw.toDoubleOrNull()?.let { it != 0.0 }
            }
        }
        val raw = LinkedHashMap<String, Double>()
        values.forEach { (k, v) ->
            val n = when (v.lowercase()) {
                "true" -> 1.0
                "false" -> 0.0
                else -> v.toDoubleOrNull()
            }
            if (n != null && !n.isNaN()) raw[k] = n
        }
        return withSignals(State(
            speedKmh = iRange("0x214028c2", 0, 400),
            powerKw = dRange("0x21600101", -1000.0, 1000.0),
            soc = dRange("0x21600102", 0.0, 100.0),
            voltage = dRange(VOLTAGE_ID, 100.0, 1000.0),
            current = dRange("0x21600123", -1000.0, 1000.0),
            gear = i("0x21400434"),
            // Вне 17…32 — не уставка: на 4WD она в другой зоне, а здесь 0,5.
            climate = dRange("0x216004b5", ClimateLimits.TEMP_MIN, ClimateLimits.TEMP_MAX),
            batteryTemp = dRange("0x216004b0", -50.0, 100.0),
            brake = b(BRAKE_ID),
            ts = t,
            raw = raw,
            gearSelector = i(GearMapper.SELECTOR_ID),
            reverse = i(GearMapper.REVERSE_ID)
        ), map, doors)
    }

    /**
     * Снимок для слоя приборки: только ключи, которые читает
     * `ClusterOverlayService` (см. `updateFromVehicle`/`render` и [com.evolute.evodeck.ui.cluster.BrakeFrame]).
     * Один писатель: процесс с feed-lock, вызовы сериализованы `@Synchronized`.
     */
    @Synchronized
    private fun writeSnapshot(s: State) {
        val ctx = appCtx ?: return
        val f = java.io.File(ctx.filesDir, "vehicle.json")
        val tmp = java.io.File(f.path + ".tmp")
        runCatching {
            val bytes = snapshotJson(s).toString().toByteArray(Charsets.UTF_8)
            // Без `fd.sync()`: кластеру нужен свежий кадр, а не гарантия записи на flash
            // после внезапного сброса — следующий снимок придёт через секунду.
            java.io.FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
            }
            // rename(2) в том же каталоге атомарен: читатель видит старый или новый файл.
            if (!tmp.renameTo(f)) {
                // Крайний случай (чужая ФС/права): копируем, но без fsync.
                tmp.copyTo(f, overwrite = true)
                tmp.delete()
            }
        }.onFailure { t ->
            if (!snapshotFailed) {
                snapshotFailed = true
                Journal.line("vehicle: vehicle.json не пишется: ${t.message}")
            }
        }.onSuccess {
            if (snapshotFailed) {
                snapshotFailed = false
                Journal.line("vehicle: vehicle.json снова пишется")
            }
        }
    }

    private fun snapshotJson(s: State): org.json.JSONObject = org.json.JSONObject().apply {
        put("speed", s.speedKmh ?: -1)
        put("power", s.battKw ?: 0.0)
        put("soc", s.soc ?: -1.0)
        put("voltage", s.voltage ?: -1.0)
        put("current", s.current ?: 0.0)
        put("climate", s.climate ?: -1.0)
        put("batteryTemp", s.batteryTemp ?: -1.0)
        // brake пишется только если сигнал пришёл: отсутствие ключа = «нет данных».
        s.brakePedal?.let { put("brake", if (it) 1 else 0) }
        // Номер, по которому показана педаль: виден в пакете логов.
        s.pedalSource?.let { put("brakeSrc", it.key ?: "нет") }
        put("regen", s.regen)
        val battKw = s.battKw
        s.raw[ENGINE_RPM_ID]?.let { put("engineRpm", it) }
        // false — ID ни разу не показал работу ДВС: «выкл» не доказан, карточка пишет «0?».
        put("engineRpmProven", rpmProven)
        battKw?.let { put("batt", it) }
        // Стопы при рекуперации: кластер читает только подписи и показывает их отдельно от педали. Голое состояние
        // (`autoStop`/`fogBrake`/`fogBrakeReason`/`fogBrakeLog`) не читает никто.
        BrakeLightRuntime.status.value.clusterNote?.let { put("autoStopNote", it) }
        FogBrakeRuntime.status.value.clusterNote?.let { put("fogBrakeNote", it) }
        (s.raw[FOG_STATUS_ID] ?: s.raw[FOG_LAMP_ID])?.let {
            put("fogLamp", it != 0.0)
        }
        // Кандидат ОЖ не подтверждён. Нет значения — нет ключа (overlay покажет «—»). Кандидат
        // оборотов (`rpm`, счётчик) приборке не отдаём: у неё один источник — engineRpm выше.
        s.coolant?.let { put("coolant", it) }
        // Передача (кандидаты): нет значения — нет ключа, карточка покажет «—».
        s.gearSelector?.let { put("gearSel", it) }
        s.reverse?.let { put("reverse", it) }
        // Топливо и запас хода (набор A/B/C из SignalMapStore). Нет значения — нет ключа;
        // 0 км — валидное значение и пишется как 0.
        s.fuel?.let { put("fuel", it) }
        s.rangeTotal?.let { put("rangeTotal", it) }
        s.rangeEv?.let { put("rangeEv", it) }
        s.rangeFuel?.let { put("rangeFuel", it) }
        // Двери: только известные части; пустой объект — «нет данных».
        put("doors", org.json.JSONObject().apply {
            DoorSignals.toKeys(s.doors).forEach { (k, v) -> put(k, v) }
        })
        // `raw` — не диагностика: `ClusterOverlayService.signal()` по наличию ID
        // отличает «нет данных» от значения. Пишем только SOC и температуру салона;
        // отсутствие ID = сигнал не пришёл, ровно как раньше. Пустой объект обязателен:
        // без `raw` старый формат трактуется как «значение достоверно».
        put("raw", org.json.JSONObject().apply {
            s.raw[SOC_ID]?.let { put(SOC_ID, it) }
            s.raw[BATTERY_TEMP_ID]?.let { put(BATTERY_TEMP_ID, it) }
        })
        put("ts", s.ts)
    }
}

/** Собирает строки из произвольных кусков stdout, не смешивая пакеты. */
internal class LineAssembler(private val max: Int = 64 * 1024) {
    private var buf = ByteArray(4096)
    private var n = 0
    private var overflow = false

    fun feed(bytes: ByteArray, emit: (String) -> Unit) {
        for (x in bytes) {
            when {
                x == '\n'.code.toByte() -> {
                    if (!overflow) emit(String(buf, 0, n, Charsets.UTF_8).trimEnd('\r'))
                    n = 0
                    overflow = false
                }
                n >= max -> overflow = true
                else -> {
                    if (n == buf.size) buf = buf.copyOf(buf.size * 2)
                    buf[n++] = x
                }
            }
        }
    }
}
