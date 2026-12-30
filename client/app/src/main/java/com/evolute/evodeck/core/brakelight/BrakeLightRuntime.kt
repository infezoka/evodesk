package com.evolute.evodeck.core.brakelight

import android.content.Context
import android.os.SystemClock
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.compat.CompatStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Настройки стоп-сигналов при рекуперации, SharedPreferences `evodeck_brakelight`. */
class BrakeLightSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(): BrakeLightSettings = BrakeLightSettings.decode(prefs.getString(KEY, null))

    fun set(s: BrakeLightSettings) {
        prefs.edit().putString(KEY, BrakeLightSettings.encode(s)).apply()
    }

    companion object {
        const val PREFS = "evodeck_brakelight"
        private const val KEY = "settings"
    }
}

/**
 * Поток данных VehicleGateway → [RegenBrakeLightController] → актуатор.
 *
 * Актуатор здесь только [UnavailableActuator] (по умолчанию) или [DryRunActuator].
 * Реального актуатора в сборке нет, и этот класс его не создаёт ни при каких настройках.
 *
 * `actuator=unavailable` — не поломка и не следствие потока, прав или SELinux: команды для стоп-сигналов в машине нет
 * ([StopLampCommand]), и так на обеих известных прошивках. Дополнительный сигнал сзади даёт только автоматика задних ПТФ (`core/fogbrake`).
 *
 * Поток идёт раз в 200 мс, а окно оценки замедления — 500 мс: точек впритык, для работы по-настоящему нужны 10–20 Гц
 * (docs/BRAKE-LIGHTS.md, 1.4).
 */
object BrakeLightRuntime {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val log = DecisionLog(500)

    private val _status = MutableStateFlow(BrakeLightStatus.DISABLED)
    val status: StateFlow<BrakeLightStatus> = _status

    private val _snapshot = MutableStateFlow<BrakeLightSnapshot?>(null)
    val snapshot: StateFlow<BrakeLightSnapshot?> = _snapshot

    private var controller: RegenBrakeLightController? = null
    private var ticker: Job? = null
    private var lastTs = 0L
    @Volatile private var why = StopLampCommand.BASE
    private var logged = ""

    /** Читает настройки и пересоздаёт контроллер. Старый отпускает лампу (kill). */
    fun configure(ctx: Context) {
        val s = runCatching { BrakeLightSettingsStore(ctx).get() }.getOrDefault(BrakeLightSettings())
        start(s)
        // Таблица машины — файл: читаем не в потоке вызова, строка журнала пишется уже с точной причиной.
        val files = ctx.applicationContext.filesDir
        scope.launch {
            why = runCatching { CompatStore(files).let { StopLampCommand.why(it.names(), it.access()) } }.getOrDefault(StopLampCommand.BASE)
            note()
        }
    }

    /** Настройки сменили на экране. */
    fun apply(s: BrakeLightSettings) {
        start(s)
        note()
    }

    /** Одна строка на перемену: пробуждение и перезапуск потока с теми же настройками журнал не засоряют. */
    @Synchronized
    private fun note() {
        publish()
        val text = controller?.let { describe(it.snapshot()) } ?: return
        if (text == logged) return
        logged = text
        Journal.line(text)
    }

    internal fun describe(s: BrakeLightSnapshot): String =
        "${BrakeLightStatus.PREFIX}: ${if (s.master) "включены" else "выключены"}, " +
            (s.unavailable?.let { "лампами не управляем — $it" } ?: if (s.actuatorReal) "лампами управляем" else "проверка без ламп") +
            " [master=${s.master} actuator=${s.actuatorId} policy=${s.policy.name}]"

    @Synchronized
    private fun start(s: BrakeLightSettings) {
        val now = SystemClock.elapsedRealtime()
        controller?.kill(now, "перенастройка")
        ticker?.cancel()
        ticker = null
        val actuator: BrakeLightActuator = if (s.dryRun) DryRunActuator() else UnavailableActuator { why }
        controller = RegenBrakeLightController(s, actuator, log)
        lastTs = 0L
        publish()
        if (s.master) {
            ticker = scope.launch {
                while (isActive) {
                    delay(TICK_MS)
                    tick()
                }
            }
        }
    }

    /**
     * Новый снимок VehicleGateway. Повтор той же строки EvoCar (тот же ts) свежими данными
     * не считается: иначе устаревшая скорость выглядела бы живой.
     */
    @Synchronized
    fun onVehicle(ts: Long, speedKmh: Int?, powerKw: Double?, brake: Boolean?) {
        val c = controller ?: return
        if (ts <= 0L || ts == lastTs) return
        lastTs = ts
        c.onSample(speedKmh?.toDouble(), powerKw, brake, SystemClock.elapsedRealtime())
        publish()
    }

    /** Сон ГУ (см. PowerGate): тикер 10 Гц стоит, контроллер отпускает лампу. Пробуждение — [configure]. */
    @Synchronized
    fun sleep() {
        if (ticker == null) return
        controller?.kill(SystemClock.elapsedRealtime(), "сон")
        ticker?.cancel()
        ticker = null
        publish()
    }

    @Synchronized
    fun resetFault() {
        controller?.resetFault(SystemClock.elapsedRealtime())
        publish()
    }

    fun recentDecisions(n: Int = 12): List<String> = log.last(n)

    @Synchronized
    private fun tick() {
        val c = controller ?: return
        c.onTick(SystemClock.elapsedRealtime())
        publish()
    }

    private fun publish() {
        val snap = controller?.snapshot()
        _snapshot.value = snap
        _status.value = snap?.let { BrakeLightStatus.of(it) } ?: BrakeLightStatus.DISABLED
    }

    private const val TICK_MS = 100L
}
