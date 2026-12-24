package com.evolute.evodeck.core.cluster

import android.content.Context
import android.os.SystemClock
import com.evolute.evodeck.core.CarModeBridge
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.PlatformAdapterClient
import com.evolute.evodeck.core.power.PowerGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Возвращает выбранную в EvoDeck яркость приборки после смены режима езды ([ClusterDimGuard]).
 *
 * Опрос адаптера (binder, без ADB) — раз в [POLL_MS] и только пока приборка затемнена и ГУ не
 * спит. События — в `journal.log`, они же и снимок для пакета логов — в `carmode-bridge.log`.
 */
object ClusterDimKeeper {
    private const val POLL_MS = 2_000L
    private const val PENDING_MS = 500L
    private const val IDLE_MS = 10_000L

    /** Режим езды, его контрольный ключ и режим тяги: какой из них меняет «Снег», не проверено. */
    private val MODE_KEYS = listOf("ID_SETTING_DRIVE_MODE", "ID_SETTING_CHECK_DRIVE_MODE", "ID_VCH_POWER_MODE")

    private val started = AtomicBoolean(false)
    @Volatile private var app: Context? = null

    /** Идемпотентно; звать только из основного процесса. */
    fun start(ctx: Context) {
        app = ctx.applicationContext
        if (!started.compareAndSet(false, true)) return
        val c = ctx.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            while (true) {
                runCatching { session(c) }.onFailure { Journal.err("ClusterDim: сторож режима", it) }
                delay(IDLE_MS)
            }
        }
    }

    /** Пока приборка затемнена и ГУ не спит. Новая сессия начинает с текущего режима. */
    private suspend fun session(c: Context) {
        PowerGate.awake.first { it }
        val guard = ClusterDimGuard()
        var mode: String? = null
        while (PowerGate.awake.value) {
            val goal = ClusterDim.target(c) ?: return
            val next = ClusterDimGuard.signature(mode, MODE_KEYS.map { PlatformAdapterClient.get(c, it) })
            // Ключ, молчавший при старте, ответил впервые — это не переключение.
            val firstAnswer = mode != null && next != null && next != mode && ClusterDimGuard.sameMode(mode, next)
            mode = next
            if (!firstAnswer) run(c, guard, guard.tick(SystemClock.elapsedRealtime(), next, bright(c), goal), next)
            else guard.rebase(next)
            delay(if (guard.pending) PENDING_MS else POLL_MS)
        }
    }

    private fun bright(c: Context): Int? =
        PlatformAdapterClient.get(c, KEY)?.trim()?.toIntOrNull()?.takeIf { it in 0..100 }

    private fun run(c: Context, guard: ClusterDimGuard, a: ClusterDimGuard.Action, mode: String?) {
        when (a) {
            ClusterDimGuard.Action.None -> Unit
            is ClusterDimGuard.Action.ModeChanged ->
                note(c, "режим ${a.from} → ${a.to}, яркость ${a.bright ?: "?"}%, цель ${ClusterDim.load(c)}%")
            is ClusterDimGuard.Action.Apply -> synchronized(ClusterDim.lock) {
                // Пока ждали, пользователь мог выбрать другое — его значение новее.
                if (ClusterDim.target(c) != a.target) return
                if (a.nudge) CarModeBridge.send(c, "cluster ${if (a.target > 0) a.target - 1 else 1}")
                val out = CarModeBridge.send(c, "cluster ${a.target}")
                note(c, "режим $mode → яркость ${a.before ?: "?"}% → ${a.target}%, попытка ${a.attempt}" +
                    (if (a.nudge) ", с толчком" else "") + (if (out.startsWith("APPLY_OK")) "" else ": ${out.take(80)}"))
            }
            is ClusterDimGuard.Action.Done -> note(c, "режим $mode → яркость ${a.target}% подтверждена, попыток ${a.attempts}")
            is ClusterDimGuard.Action.GiveUp -> note(c, "режим $mode → яркость не вернулась: ${a.actual ?: "?"}% вместо ${a.target}%")
            is ClusterDimGuard.Action.Adopt -> synchronized(ClusterDim.lock) {
                if (ClusterDim.target(c) != a.old) return
                ClusterDim.save(c, a.value)
                note(c, "яркость изменена вне EvoDeck: ${a.old}% → ${a.value}%, это новая цель")
            }
        }
    }

    /** Снимок «сейчас» перед сбором пакета логов. */
    fun refreshForLogs() {
        val c = app ?: return
        val mode = MODE_KEYS.joinToString(" ") { "$it=${PlatformAdapterClient.get(c, it) ?: "—"}" }
        CarModeBridge.note(c, "снимок: $mode $KEY=${bright(c) ?: "—"} цель=${ClusterDim.target(c) ?: "нет"}")
    }

    private fun note(c: Context, text: String) {
        Journal.line("ClusterDim: $text")
        CarModeBridge.note(c, "ClusterDim: $text")
    }

    private const val KEY = "ID_IC_BRIGHTNESS"
}
