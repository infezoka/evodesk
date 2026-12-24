package com.evolute.evodeck.core.brakelight

import android.content.Context
import android.os.SystemClock
import com.evolute.evodeck.core.Journal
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
 * Ограничение источника: VehicleGateway опрашивает EvoCar раз в 1 с, а окно оценки
 * замедления — 500 мс и свежесть — 300 мс. Поэтому сейчас контроллер почти всегда
 * в ARMED с причиной «нет данных/мало точек». Это ожидаемо и безопасно: для работы
 * нужна подписка 10–20 Гц (docs/BRAKE-LIGHTS.md, 1.4).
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

    /** Читает настройки и пересоздаёт контроллер. Старый отпускает лампу (kill). */
    fun configure(ctx: Context) {
        val s = runCatching { BrakeLightSettingsStore(ctx).get() }.getOrDefault(BrakeLightSettings())
        apply(s)
    }

    @Synchronized
    fun apply(s: BrakeLightSettings) {
        val now = SystemClock.elapsedRealtime()
        controller?.kill(now, "перенастройка")
        ticker?.cancel()
        ticker = null
        val actuator: BrakeLightActuator = if (s.dryRun) DryRunActuator() else UnavailableActuator()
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
        Journal.line(
            "Стопы при рекуперации: master=${s.master} actuator=${actuator.id} policy=${s.policy.name}"
        )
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
