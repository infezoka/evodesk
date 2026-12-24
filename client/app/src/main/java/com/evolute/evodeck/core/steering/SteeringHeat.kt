package com.evolute.evodeck.core.steering

import android.content.Context
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.climate.HvacDaemon
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Обогрев руля F515 (проверено на машине 2026-12-22):
 *  - статус `0x21400423`, Int read-only: 4 (и 0) — выкл, 1/2/3 — ступени;
 *  - команда `0x214002c1`, Int write-only: 1/2/3 — ступени, 4 — выкл.
 *
 * Вендорский ключ `ID_STEER_WHEEL_HEAT` через `EvoAdapter` не работает
 * (`support=false`, readback 0), поэтому используется прямой CarProperty,
 * как у сидений (`SeatZone`). Чистая логика — без Android, покрыта JVM-тестами.
 */
object SteeringHeat {
    const val STATUS_ID = "0x21400423"
    const val COMMAND_ID = "0x214002c1"
    /** Сырое значение «выкл» для статуса и команды. */
    const val OFF_RAW = 4
    const val MAX_LEVEL = 3

    /** Сырое значение статуса → уровень 0..3; null — нет данных/неизвестно. */
    fun decode(raw: Double?): Int? {
        if (raw == null || raw.isNaN() || raw.isInfinite()) return null
        return when (val v = raw.roundToInt()) {
            0, OFF_RAW -> 0
            in 1..MAX_LEVEL -> v
            else -> null
        }
    }

    /** Уровень 0..3 → сырое значение команды: 0 (выкл) пишется как [OFF_RAW]. */
    fun rawFor(level: Int): Int = if (level <= 0) OFF_RAW else level.coerceIn(1, MAX_LEVEL)

    /** Строка для FIFO/TCP демона климата: `s <id> 0 int <raw>`. */
    fun commandLine(level: Int): String = "s $COMMAND_ID 0 int ${rawFor(level)}"

    /**
     * Куда ставит тап по ступени [tapped] (1..3): повторный тап по активной
     * верхней ступени выключает обогрев (0). При неизвестном уровне первая
     * запись всегда уходит в машину.
     */
    fun barTarget(current: Int, known: Boolean, tapped: Int): Int {
        val t = tapped.coerceIn(1, MAX_LEVEL)
        val cur = current.coerceIn(0, MAX_LEVEL)
        return if (known && cur == t) 0 else t
    }

    fun shouldSend(next: Int, current: Int, known: Boolean): Boolean =
        !known || next != current

    fun label(level: Int, known: Boolean): String = when {
        !known -> "?"
        level <= 0 || level >= OFF_RAW -> "выкл"
        else -> level.coerceIn(1, MAX_LEVEL).toString()
    }

    fun stateDescription(level: Int, known: Boolean): String = when {
        !known -> "состояние неизвестно"
        level <= 0 || level >= OFF_RAW -> "выключен"
        else -> "ступень ${level.coerceIn(1, MAX_LEVEL)} из $MAX_LEVEL"
    }
}

/** Состояние карточки/функции обогрева руля. */
data class SteeringHeatState(
    val level: Int = 0,
    val known: Boolean = false
)

/**
 * Общее состояние для карточки «Обогрев руля» и синхронизации со статусом
 * `0x21400423`. Пока идёт запись и [HOLD_MS] после неё, зеркальные значения
 * статуса из машины не перетирают оптимистичный уровень (как у сидений).
 */
object SteeringHeatRuntime {
    const val HOLD_MS = 1_500L
    const val STALE_MS = 3_000L

    private val _state = MutableStateFlow(SteeringHeatState())
    val state: StateFlow<SteeringHeatState> = _state.asStateFlow()

    private val busy = AtomicInteger(0)
    @Volatile
    private var lastLocalMs = 0L

    private fun monoMs(): Long = System.nanoTime() / 1_000_000L

    private fun holding(now: Long): Boolean =
        busy.get() > 0 || (lastLocalMs > 0L && now - lastLocalMs < HOLD_MS)

    /** Свежесть снимка: как [com.evolute.evodeck.core.seat.SeatStatusSync]. */
    fun fresh(receivedAtMs: Long?, nowMs: Long): Boolean =
        receivedAtMs != null && nowMs - receivedAtMs in 0..STALE_MS

    /** Учесть статус `0x21400423` из свежего потока [VehicleGateway]. */
    fun onVehicle(s: VehicleGateway.State) {
        val at = s.receivedAtMs ?: return
        if (!fresh(at, android.os.SystemClock.elapsedRealtime())) return
        val now = monoMs()
        if (holding(now)) return
        val raw = s.raw[SteeringHeat.STATUS_ID] ?: return
        val level = SteeringHeat.decode(raw) ?: return
        val next = SteeringHeatState(level, true)
        if (_state.value != next) _state.value = next
    }

    /** Отметить начало/окончание локальной записи (для удержания optimistic-state). */
    fun hold(active: Boolean) {
        lastLocalMs = monoMs()
        if (active) busy.incrementAndGet() else busy.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    fun set(state: SteeringHeatState) {
        _state.value = state
    }

    /** Сброс для тестов/повторного старта процесса. */
    fun reset() {
        busy.set(0)
        lastLocalMs = 0L
        _state.value = SteeringHeatState()
    }
}

/**
 * Отправка уровня обогрева руля через демон климата (`HvacDaemon.shared().send`).
 * Очередь из [Mutex]: быстрые тапы не обгоняют друг друга; при ошибке
 * оптимистичный уровень откатывается к состоянию до записи.
 */
object SteeringHeatCommands {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    /** Результат отправки: null — успех, иначе текст для карточки. */
    suspend fun apply(ctx: Context, tapped: Int, io: CoroutineDispatcher = Dispatchers.IO): String? =
        mutex.withLock {
            val app = ctx.applicationContext
            val before = SteeringHeatRuntime.state.value
            val target = SteeringHeat.barTarget(before.level, before.known, tapped)
            if (!SteeringHeat.shouldSend(target, before.level, before.known)) return@withLock null
            val line = SteeringHeat.commandLine(target)
            SteeringHeatRuntime.hold(true)
            SteeringHeatRuntime.set(SteeringHeatState(target, true))
            try {
                val reply = withContext(io) { HvacDaemon.shared(app).send(line) }
                if (reply.ok) {
                    Journal.line("steering heat: $line ok level=$target")
                    null
                } else {
                    SteeringHeatRuntime.set(before)
                    val detail = reply.detail.ifBlank { "не удалось" }
                    Journal.line("steering heat: $line FAIL ${reply.detail}")
                    "Обогрев руля: $detail"
                }
            } catch (t: Throwable) {
                SteeringHeatRuntime.set(before)
                val msg = t.message ?: t.javaClass.simpleName
                Journal.line("steering heat: $line ERROR $msg")
                "Обогрев руля: $msg"
            } finally {
                SteeringHeatRuntime.hold(false)
            }
        }

    fun submit(ctx: Context, tapped: Int, onDone: (String) -> Unit = {}) {
        val app = ctx.applicationContext
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val err = runCatching { apply(app, tapped) }.getOrElse { it.message ?: "ошибка" }
            if (err != null) runCatching { withContext(Dispatchers.Main) { onDone(err) } }
        }
    }
}
