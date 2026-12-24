package com.evolute.evodeck.core.fullscreen

import android.content.Context
import com.evolute.evodeck.core.Applier
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.power.PowerGate
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Скрытие полос SeresSystemUI (`TopCarSystemBar`/`BottomCarSystemBar`) хуком `evo-bardimhook*.so`
 * через `evo-barhide-apply.sh`. Отдельный файл `bar.hide`; затемнение (`bar.dim`) не затрагивается.
 *
 * Полосы скрыты не «навсегда», а на [LEASE_S]: пока они нужны скрытыми, срок продлевается раз в
 * [RENEW_MS]. Упал EvoDeck или ADB — хук вернёт полосы сам, без навигации машина не останется.
 * Продление заодно поднимает хук заново после перезапуска SystemUI.
 */
object BarHide {
    const val SCRIPT = "evo-barhide-apply.sh"
    const val LEASE_S = 180
    const val RENEW_MS = 60_000L
    private const val SETTLE_MS = 300L
    private const val SCRIPT_TIMEOUT_MS = 60_000L

    /** Итог скрипта: [ok] — хук подтвердил; [text] — для журнала. */
    data class Result(val ok: Boolean, val text: String)

    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "evodeck-barhide").apply { isDaemon = true }
    }
    private var pending: ScheduledFuture<*>? = null
    private var generation = 0
    private var fails = 0

    /** Последнее подтверждённое состояние; null — в этом процессе ещё не выясняли. */
    @Volatile
    private var hidden: Boolean? = null

    /** Скрывали и возврат ещё не подтверждён. */
    val mayBeHidden: Boolean get() = hidden == true

    /** Почему последний вызов не удался; null — удался. */
    @Volatile
    var lastError: String? = null
        private set

    /**
     * Нужны ли полосы скрытыми: «Полный экран EvoDeck» — только пока экран EvoDeck впереди (в других
     * приложениях полосы нужны); «Полный экран карт» держит их сам.
     */
    fun wanted(evoActive: Boolean, evoVisible: Boolean, mapsActive: Boolean): Boolean =
        mapsActive || (evoActive && evoVisible)

    internal fun args(hide: Boolean): List<String> =
        if (hide) listOf("hide", LEASE_S.toString()) else listOf("show")

    /** Успех — только `APPLY_OK` своего скрипта: `APPLY_SKIP`, пустой ответ и чужие строки — отказ. */
    internal fun parse(out: String?): Result {
        val line = out.orEmpty().lineSequence().map { it.trim() }.lastOrNull { it.startsWith("APPLY_") }
            ?: return Result(false, "скрипт не ответил")
        return Result(line.startsWith("APPLY_OK evo-barhide "), line.take(160))
    }

    /**
     * Когда повторить: скрыто — продлить срок; не вышло — реже и реже; возврат после
     * [MAX_SHOW_TRIES] попыток бросаем: файл уже `0` или срок истёк, хук вернёт полосы сам.
     */
    internal fun nextDelayMs(want: Boolean, ok: Boolean, fails: Int): Long? = when {
        ok -> if (want) RENEW_MS else null
        !want && fails >= MAX_SHOW_TRIES -> null
        else -> (10_000L shl (fails - 1).coerceIn(0, 5)).coerceAtMost(300_000L)
    }

    private const val MAX_SHOW_TRIES = 6

    /** Скрыть/вернуть сейчас, с подтверждением хука. Блокирует — только с рабочего потока. */
    @Synchronized
    fun set(ctx: Context, hide: Boolean): Boolean {
        val r = runCatching {
            parse(Applier.applyScript(ctx.applicationContext, SCRIPT, Deadline.after(SCRIPT_TIMEOUT_MS), *args(hide).toTypedArray()))
        }.getOrElse { Result(false, it.message ?: it.javaClass.simpleName) }
        // Не подтвердился возврат — считаем, что полосы ещё скрыты: [tick] повторит.
        val now = if (r.ok) hide else if (hide) hidden else true
        val error = r.text.takeUnless { r.ok }
        if (now != hidden || error != lastError) {
            Journal.line(
                "Полосы SystemUI: ${if (hide) "скрыть" else "вернуть"} — ${if (r.ok) "готово" else "не вышло"} (${r.text})"
            )
        }
        hidden = now
        lastError = error
        return r.ok
    }

    /** Привести полосы к нужному состоянию в фоне; новый вызов заменяет ещё не начатый. */
    fun request(ctx: Context, delayMs: Long = SETTLE_MS) {
        val app = ctx.applicationContext
        synchronized(executor) {
            pending?.cancel(false)
            val id = ++generation
            pending = executor.schedule({ runCatching { tick(app, id) } }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private val waiting = AtomicBoolean(false)

    /**
     * Экран погашен: полос никто не видит, а продление «Полного экрана карт» раз в минуту ходило бы в root ADB, пока ГУ
     * засыпает (docs/SLEEP-FIX.md). Ждём экрана; срок у хука тем временем выйдет, и он вернёт полосы сам.
     */
    private fun resumeWithScreen(app: Context) {
        if (!waiting.compareAndSet(false, true)) return
        CoroutineScope(Dispatchers.Default).launch {
            PowerGate.screenOnFlow.first { it }
            waiting.set(false)
            request(app)
        }
    }

    private fun tick(app: Context, id: Int) {
        if (!PowerGate.screenOnFlow.value) return resumeWithScreen(app)
        val want: Boolean
        val ok: Boolean
        // Решаем под тем же замком, что и [set]: пока ждали чужой скрипт, режим могли выключить или уйти с экрана.
        synchronized(this) {
            want = EvoFullscreen.barsWanted(app)
            // Не скрывали — возвращать нечего; ADB ради этого не трогаем.
            if (!want && hidden != true) return
            ok = set(app, want)
        }
        fails = if (ok) 0 else fails + 1
        val next = nextDelayMs(want, ok, fails)
        if (next == null) fails = 0
        synchronized(executor) {
            // Пока скрипт работал, пришёл новый запрос — он уже в очереди.
            if (id == generation && next != null) request(app, next)
        }
    }
}
