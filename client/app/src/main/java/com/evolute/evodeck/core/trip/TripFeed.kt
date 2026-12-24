package com.evolute.evodeck.core.trip

import android.content.Context
import com.evolute.evodeck.core.SignalMapStore
import com.evolute.evodeck.core.TripLogger
import java.util.Calendar

/** Сумма по поездкам за день (по `endWall` в календарных сутках устройства). */
data class DayTotals(
    val km: Double = 0.0,
    val battUsedKwh: Double = 0.0,
    val durationMs: Long = 0L,
    val trips: Int = 0
)

/**
 * Снимок для UI (экран «Статистика» и карточка «Поездка»).
 *
 * Текущая запись читается на каждый вызов (`live.stats` — маленький файл), история —
 * не чаще [HISTORY_TTL_MS], **в том числе пустая**: раньше пустая история
 * перечитывала каталог каждую секунду. После «Новой поездки» UI зовёт [invalidate].
 * Возвращает уже решённое [TripPicker.Pick]: либо живая поездка, либо последняя с движением.
 */
object TripFeed {
    const val HISTORY_TTL_MS = 10_000L
    private const val HISTORY_LIMIT = 100

    data class Snapshot(
        val stats: TripStats?,
        val kind: TripPicker.Kind,
        /** Текущая сессия (стоянка/зарядка), если показываем прошлую поездку. */
        val current: TripStats?,
        val day: DayTotals,
        /** Есть ли запись прямо сейчас (в этом или другом процессе). */
        val recording: Boolean,
        /** ID оборотов на этой машине хоть раз показал пуск ДВС. */
        val rpmProven: Boolean = false
    )

    private var history: List<TripStats> = emptyList()
    /** 0 — история ещё не читалась (или сброшена [invalidate]). */
    private var historyAt = 0L
    private var dirKey: String? = null

    /** Перечитать историю при следующем [snapshot] (после ротации файла). */
    @Synchronized
    fun invalidate() {
        historyAt = 0L
    }

    /** Пора ли перечитать историю: ни разу не читали или истёк TTL (пустая — тоже кэш). */
    fun historyDue(now: Long, loadedAt: Long, ttlMs: Long = HISTORY_TTL_MS): Boolean =
        loadedAt == 0L || now - loadedAt >= ttlMs || now < loadedAt

    @Synchronized
    fun snapshot(ctx: Context): Snapshot {
        val now = System.currentTimeMillis()
        if (dirKey != ctx.filesDir.path) {
            history = emptyList()
            historyAt = 0L
            dirKey = ctx.filesDir.path
        }
        val local = runCatching { TripLogger.stats() }.getOrNull()
            ?.takeIf { TripStore.liveFresh(ctx, it, now) }
        val cached = TripStore.readLive(ctx)
        val current = local ?: cached?.takeIf { TripStore.liveFresh(ctx, it, now) }

        if (historyDue(now, historyAt)) {
            history = runCatching { TripStore.history(ctx, HISTORY_LIMIT).map { it.second } }
                .getOrDefault(emptyList())
            historyAt = now
        }
        val lastMoved = history.firstOrNull { TripPicker.isMoved(it) }
        val lastAny = history.firstOrNull { it.endWall > 0L } ?: cached?.takeIf { it.endWall > 0L }
        val pick = TripPicker.pick(current, lastMoved, lastAny)
        return Snapshot(
            stats = pick.stats,
            kind = pick.kind,
            current = pick.current,
            day = dayTotals(dayStart(now), history, current),
            recording = current != null,
            rpmProven = runCatching { SignalMapStore(ctx).engineRpmProven() }.getOrDefault(false)
        )
    }

    /**
     * Сумма за календарные сутки, начиная с [from]; текущая сессия входит, если её
     * ещё нет в истории (её sidecar в истории устаревший — берём живую).
     * Расход — [TripStats.battUsedKwh], та же формула, что на экране.
     */
    fun dayTotals(from: Long, history: List<TripStats>, current: TripStats?): DayTotals {
        val seen = HashSet<Long>()
        var km = 0.0
        var kwh = 0.0
        var ms = 0L
        var trips = 0
        fun add(st: TripStats) {
            if (st.endWall < from) return
            if (st.startWall > 0L && !seen.add(st.startWall)) return
            km += st.distanceKm
            kwh += st.battUsedKwh
            ms += st.durationMs
            trips++
        }
        // Текущая сессия свежее sidecar: не суммируем её дважды.
        val currentStart = current?.startWall?.takeIf { it > 0L } ?: -1L
        history.forEach { st -> if (st.startWall != currentStart) add(st) }
        current?.let(::add)
        return DayTotals(km, kwh, ms, trips)
    }

    fun dayStart(now: Long): Long = Calendar.getInstance().apply {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
}
