package com.evolute.evodeck.core.trip

import java.io.File

/**
 * Продолжение поездки после сна/перезапуска записи (без Android — JVM-тесты).
 *
 * VehicleGateway останавливает запись при каждом сне ГУ (PowerGate) и при
 * передержке потока; раньше каждый [com.evolute.evodeck.core.TripLogger.start]
 * открывал новый CSV — одна поездка дробилась на куски. Теперь, если самая
 * свежая поездка закончилась не раньше [WINDOW_MS] назад, запись продолжает
 * тот же CSV, а накопитель восстанавливается через [TripAccumulator.restore]
 * (пауза учитывается как разрыв `gapMs`).
 */
object TripResume {

    /** Пауза дольше этого — новая поездка (10 мин: заправка/магазин — та же поездка). */
    const val WINDOW_MS = 10 * 60_000L

    /**
     * Пауза без кадров при НЕостановленной записи: ГУ уснуло раньше, чем PowerGate закрыл поток
     * (23.12.2026: 12:31–13:41 легли в одну поездку). Время — `elapsedRealtime`: оно идёт во сне и не
     * прыгает при синхронизации часов.
     */
    fun pauseEndsTrip(lastFrameAt: Long, frameAt: Long, windowMs: Long = WINDOW_MS): Boolean =
        lastFrameAt > 0L && frameAt - lastFrameAt > windowMs

    /** Запись только началась и ничего не накопила: повторная «Новая поездка» лишняя. */
    fun justStarted(s: TripStats): Boolean = s.durationMs + s.gapMs < 10_000L && s.distanceKm < 0.01

    data class Candidate(val csv: File, val stats: TripStats)

    /**
     * Чистое решение. [sidecar] — итог `trip_*.stats` самого свежего CSV,
     * [live] — `live.stats` (переживает падение процесса, свежее sidecar на ≤10 с);
     * live берётся, только если это та же поездка (тот же `startWall`).
     */
    fun choose(
        newestCsv: File?,
        sidecar: TripStats?,
        live: TripStats?,
        nowWall: Long,
        windowMs: Long = WINDOW_MS
    ): Candidate? {
        if (newestCsv == null || !newestCsv.isFile) return null
        val liveSame = live?.takeIf { sidecar == null || it.startWall == sidecar.startWall }
        val best = listOfNotNull(sidecar, liveSame).maxByOrNull { it.endWall } ?: return null
        if (best.startWall <= 0L || best.endWall <= 0L) return null
        if (nowWall - best.endWall !in 0..windowMs) return null
        return Candidate(newestCsv, best)
    }

    /** Маркер «поездка завершена вручную» («Новая поездка»): такую не продолжаем. */
    fun closedMarker(csv: File): File = File(csv.parentFile, csv.nameWithoutExtension + ".closed")

    fun markClosed(csv: File) {
        runCatching { closedMarker(csv).writeText(System.currentTimeMillis().toString()) }
    }

    /** Ищет кандидата в каталоге `trips/`. */
    fun find(dir: File, nowWall: Long, windowMs: Long = WINDOW_MS): Candidate? = runCatching {
        val newest = dir.listFiles { f -> f.isFile && f.name.startsWith("trip_") && f.name.endsWith(".csv") }
            ?.maxByOrNull { it.lastModified() }
            ?: return null
        if (closedMarker(newest).exists()) return null
        val side = File(newest.parentFile, newest.nameWithoutExtension + ".stats")
        val sidecar = side.takeIf { it.isFile }?.let { TripStatsCodec.decode(runCatching { it.readText() }.getOrNull()) }
        val live = File(dir, "live.stats").takeIf { it.isFile }
            ?.let { TripStatsCodec.decode(runCatching { it.readText() }.getOrNull()) }
        choose(newest, sidecar, live, nowWall, windowMs)
    }.getOrNull()
}
