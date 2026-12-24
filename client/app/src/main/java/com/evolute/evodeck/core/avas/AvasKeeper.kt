package com.evolute.evodeck.core.avas

import android.content.Context
import android.os.SystemClock
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.avas.AvasPlan.Trigger
import com.evolute.evodeck.core.power.PowerGate
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Держит AVAS выключенным, пока включён тумблер (docs/AVAS.md). Свой цикл, а не [com.evolute.evodeck.core.keep.FeatureKeeper]:
 * там реакция ждала шага до 60 с и чужих проверок (загрузка хуков — до 45 с).
 *
 * Спит до события: чужая запись ключей, пробуждение, снятие с P, перемена состояния усилителя, ручной тумблер.
 * По времени повторяет только на ходу или когда о машине ничего не известно. Во сне — ничего.
 */
object AvasKeeper {

    private class Event(val trigger: Trigger, val detail: String)

    private val started = AtomicBoolean(false)
    private val events = Channel<Event>(32, BufferOverflow.DROP_OLDEST)
    private const val DEADLINE_MS = 30_000L
    /** Стоим в P и ждать нечего: просто перепроверить, не пропал ли поток машины. */
    private const val IDLE_MS = 5 * 60_000L
    /** Перемена состояния сразу после нашей команды — её же следствие. */
    private const val ECHO_MS = 5_000L

    val status = AvasStatus()
    @Volatile private var lastApplyAt = 0L
    private var shell: AdbShell? = null

    /** Идемпотентно; зовут только из основного процесса. */
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        runCatching { PowerGate.init(app) }
        AvasBridge.watchVendorKeys(app)
        if (!started.compareAndSet(false, true)) {
            // Открыли экран EvoDeck: заодно две строки настроек — вдруг событие потерялось.
            AvasBridge.checkKeys(app)
            return
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch { PowerGate.awake.drop(1).collect { poke(if (it) Trigger.WAKE else Trigger.TICK) } }
        // Экран погас и зажёгся внутри grace: awake не менялся.
        scope.launch { PowerGate.screenOnFlow.drop(1).collect { if (it) poke(Trigger.WAKE, "screen") } }
        scope.launch {
            var prev: Boolean? = null
            VehicleGateway.state.map { driving(it) }.distinctUntilChanged().collect { now ->
                // null→true бывает на каждом трогании, если передачу машина не отдаёт: тогда хватит страховки по времени.
                poke(if (now == true && prev == false) Trigger.DRIVE else Trigger.TICK)
                if (now != null) prev = now
            }
        }
        scope.launch {
            while (isActive) {
                runCatching { loop(app) }.onFailure { Journal.err("AVAS: цикл удержания, перезапуск через 30 с", it) }
                delay(30_000L)
            }
        }
    }

    fun poke(trigger: Trigger, detail: String = "") {
        events.trySend(Event(trigger, detail))
    }

    /** Строка потока машины: состояние AVAS сменилось не по нашей команде. */
    fun onVehicleLine(line: String) {
        val change = status.feed(line) ?: return
        val own = SystemClock.elapsedRealtime() - lastApplyAt < ECHO_MS
        poke(if (own) Trigger.TICK else Trigger.STATUS, change)
    }

    private fun driving(s: VehicleGateway.State): Boolean? =
        AvasPlan.driving(s.speedKmh, s.gearSelector, s.receivedAtMs?.let { SystemClock.elapsedRealtime() - it })

    private suspend fun loop(app: Context) {
        val plan = AvasSchedule()
        var detail = ""
        var logged = ""
        fun accept(e: Event) {
            // Событие лежало в очереди, пока мы уже ответили на него; опоздавшую запись накроет подтверждающий повтор.
            if (e.trigger == Trigger.VENDOR && AvasBridge.keysMuted(app)) return
            if (!plan.on(e.trigger, SystemClock.elapsedRealtime()) || e.detail.isEmpty() || !AvasBridge.wanted(app)) return
            if (e.trigger == Trigger.VENDOR || e.trigger == Trigger.STATUS) detail = e.detail
            AvasBridge.log(app, "${e.trigger.label}: ${e.detail}")
        }
        plan.on(Trigger.START, SystemClock.elapsedRealtime())
        while (true) {
            if (!PowerGate.awake.value) {
                close()
                PowerGate.awake.first { it }
                continue
            }
            if (!AvasBridge.wanted(app)) {
                close()
                accept(events.receive())
                continue
            }
            val at = plan.nextAt(driving(VehicleGateway.state.value), AvasBridge.observed(app))
            val wait = at?.let { it - SystemClock.elapsedRealtime() } ?: IDLE_MS
            if (wait > 0L) {
                withTimeoutOrNull(minOf(wait, IDLE_MS)) { events.receive() }?.let(::accept)
                continue
            }
            val trigger = plan.take(SystemClock.elapsedRealtime())
            val src = AvasPlan.source(trigger, if (trigger == Trigger.VENDOR || trigger == Trigger.STATUS) detail else "")
            val sh = shell ?: AdbShell(app).also { shell = it }
            val out = AvasBridge.reapply(app, sh, Deadline.after(DEADLINE_MS), src, foreign = trigger == Trigger.VENDOR) ?: continue
            lastApplyAt = SystemClock.elapsedRealtime()
            val ok = AvasPlan.applied(out)
            plan.result(ok, out.contains("APPLY_SKIP"), lastApplyAt)
            // Плановые удачные повторы в журнал не идут: они есть в avas-trace.log на ГУ.
            val state = if (ok) "ok" else out.take(80)
            if (state != logged || trigger == Trigger.VENDOR || trigger == Trigger.STATUS) {
                logged = state
                val msg = "$src — ${out.take(120)}" + (if (plan.storm) "; возвращают постоянно, отвечаю раз в минуту" else "") +
                    status.describe().let { if (it.isEmpty()) "" else "; $it" }
                AvasBridge.log(app, msg)
                Journal.line("AVAS: $msg")
            }
        }
    }

    private fun close() {
        runCatching { shell?.close() }
        shell = null
    }
}
