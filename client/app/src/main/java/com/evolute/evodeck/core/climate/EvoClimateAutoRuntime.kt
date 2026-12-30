package com.evolute.evodeck.core.climate

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.VehicleGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * «Авто EvoDeck» в процессе приложения, а не на экране. Пока тумблер включён, держит поток данных машины и раз
 * в секунду спрашивает [EvoClimateAutoSession]; пишет только обдув и только через [ClimateController].
 * Выключили — перестаёт вмешиваться, в машине ничего не меняет.
 */
object EvoClimateAutoRuntime {
    private const val PREFS = "features"
    const val PREF_KEY = "evodeck_climate_auto"
    private const val FEED_OWNER = "climate-auto"
    private const val TICK_MS = 1_000L
    /** До этого времени после загрузки поток не поднимаем — как хранитель в EvoApplication. */
    private const val BOOT_QUIET_MS = 120_000L
    private const val CONFIRM_RETRY_MS = 60_000L
    /** Кто-то только что писал в климат: состояние машины может ещё не дойти. */
    private const val QUIET_AFTER_WRITE_MS = 3_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val session = EvoClimateAutoSession()
    private var job: Job? = null

    private val _view = MutableStateFlow(EvoAutoView())
    val view: StateFlow<EvoAutoView> = _view

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean(PREF_KEY, false)

    private fun log(text: String) = Journal.line("Климат EvoAuto: $text")

    /** При старте процесса: продолжить, если тумблер был включён. В `:cluster` — ничего. */
    fun start(ctx: Context) {
        if (isMainProcess(ctx) && enabled(ctx)) launch(ctx.applicationContext)
    }

    fun setEnabled(ctx: Context, on: Boolean) {
        val app = ctx.applicationContext
        if (enabled(app) == on && (job?.isActive == true) == on) return
        prefs(app).edit().putBoolean(PREF_KEY, on).apply()
        log(if (on) "включено" else "выключено, обдув не меняю")
        if (on) launch(app) else stop()
    }

    @Synchronized
    private fun launch(app: Context) {
        if (job?.isActive == true) return
        _view.value = EvoAutoView(true, EvoClimateAuto.Status.NO_DATA, reason = "нет данных климата")
        job = scope.launch {
            synchronized(session) { session.setEnabled(true) }
            val wait = BOOT_QUIET_MS - SystemClock.uptimeMillis()
            if (wait > 0) delay(wait)
            runCatching { VehicleGateway.start(app, owner = FEED_OWNER) }
                .onFailure { log("поток данных не поднялся: ${it.message}") }
            while (isActive) {
                try {
                    run(app)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("сбой: ${e.message ?: e.javaClass.simpleName}; продолжу через минуту")
                    delay(60_000)
                }
            }
        }
    }

    /** Выключили, пока шёл расчёт, — карточка не должна снова показать «включено». */
    @Synchronized
    private fun publish(owner: Job?, v: EvoAutoView) {
        if (owner?.isActive == true) _view.value = v
    }

    @Synchronized
    private fun stop() {
        job?.cancel()
        job = null
        synchronized(session) { session.setEnabled(false) }
        _view.value = EvoAutoView()
        runCatching { VehicleGateway.stop(FEED_OWNER) }
    }

    private class Snap(val state: VehicleGateway.State, val wallAt: Long)

    private suspend fun run(app: Context) = kotlinx.coroutines.coroutineScope {
        var snap: Snap? = null
        // Первое значение StateFlow может быть старым (поток стоял) — ждём следующего.
        launch { VehicleGateway.state.drop(1).collect { snap = Snap(it, System.currentTimeMillis()) } }
        val controller = ClimateRuntime.controller(app)
        var askedAt = 0L
        while (isActive) {
            delay(TICK_MS)
            val now = SystemClock.elapsedRealtime()
            if (ClimateControl.AIRFLOW !in controller.confirmed && (askedAt == 0L || now - askedAt > CONFIRM_RETRY_MS)) {
                askedAt = now
                launch { runCatching { ClimateRuntime.refresh(app) } }
            }
            val s = snap
            val wall = System.currentTimeMillis()
            val fresh = s != null && s.state.raw.isNotEmpty() && wall - s.wallAt in 0..ClimateLimits.STALE_MS
            val state = if (s == null) ClimateState() else ClimateSignals.fromRaw(s.state.raw, s.wallAt)
            val step = synchronized(session) {
                session.step(
                    state, fresh, ClimateControl.AIRFLOW in controller.confirmed,
                    setpointC = state.targetTemp?.let { ClimateSetpoint.load(app).display(it) },
                    cabinC = cabin(state, wall), now = now
                )
            }
            step.events.forEach(::log)
            publish(
                coroutineContext[Job],
                EvoAutoView(
                    true, step.decision.status, step.decision.phase, step.decision.reason,
                    step.pausedUntil?.let { ((it - now + 59_999) / 60_000).toInt().coerceAtLeast(0) } ?: 0
                )
            )
            val target = step.decision.target ?: continue
            // Запись закрыта: не повторяем заведомый отказ, а называем причину.
            ClimateRuntime.refreshGate(app)
            val gate = ClimateRuntime.gateNow()
            if (!gate.allows(ClimateControl.AIRFLOW)) {
                publish(coroutineContext[Job], EvoAutoView(true, EvoClimateAuto.Status.NOT_ALLOWED, step.decision.phase, gate.label.orEmpty()))
                continue
            }
            // Чужая команда в пути — ждём её результата, а не перебиваем.
            if (!controller.quiet(QUIET_AFTER_WRITE_MS)) continue
            val cmd = ClimateCommands.airflow(target)?.takeIf { ClimateCommands.validate(it) == null } ?: continue
            log("обдув ${state.airflow?.label} → ${target.label} — ${step.decision.reason}")
            synchronized(session) { session.onSend(target, now) }
            when (controller.execute(cmd, state)) {
                is ClimateResult.Sent, is ClimateResult.Unknown -> Unit
                is ClimateResult.Rejected, is ClimateResult.Failed ->
                    synchronized(session) { session.onSendFailed(SystemClock.elapsedRealtime()) }.forEach(::log)
            }
        }
    }

    /** Салон — только с действующей и не приблизительной поправкой: сырому датчику верить нельзя. */
    private fun cabin(state: ClimateState, wall: Long): Double? {
        val c = ClimateCalibrationRuntime.calibration.value
        return trustedCabin(state.currentTemp, c.display(nowMs = wall))
    }

    internal fun trustedCabin(raw: Double?, d: DisplayCorrection): Double? =
        if (raw != null && d.applied && !d.approximate) raw - d.errorC else null

    private fun isMainProcess(ctx: Context): Boolean {
        val name = if (Build.VERSION.SDK_INT >= 28) runCatching { Application.getProcessName() }.getOrNull() else null
        return name == null || name == ctx.packageName
    }
}
