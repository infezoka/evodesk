package com.evolute.evodeck.core.trip

import android.content.Context
import java.io.File

/**
 * Итоговые файлы: `trips/trip_*.stats` и CSV; текущая поездка передаётся через
 * RAM-канал [TripLiveBus]. `trips/live.stats` больше не пишется (старый файл
 * удаляется при старте записи).
 */
object TripStore {
    private const val DIR = "trips"
    private const val LIVE = "live.stats"
    private const val ROTATE = "rotate.req"

    fun dir(ctx: Context): File = File(ctx.filesDir, DIR).apply { mkdirs() }

    fun liveFile(ctx: Context): File = File(dir(ctx), LIVE)

    fun readLive(ctx: Context, waitMs: Long = 0L): TripStats? {
        readLiveFromBus(waitMs)?.let { return it }
        return TripStatsCodec.decode(runCatching { liveFile(ctx).readText() }.getOrNull())
    }

    /** Живой снимок из RAM-канала; файл на флэше не участвует. */
    fun readLiveFromBus(waitMs: Long = 0L): TripStats? =
        TripStatsCodec.decode(TripLiveBus.latestText(waitMs))

    /** `false` — запись не идёт: данные не обновлялись больше [staleMs]. */
    fun liveFresh(ctx: Context, stats: TripStats?, now: Long, staleMs: Long = 5_000L): Boolean =
        isFresh(stats, now, staleMs)

    fun isFresh(stats: TripStats?, now: Long, staleMs: Long = 5_000L): Boolean =
        stats != null && stats.endWall > 0 && now - stats.endWall in 0..staleMs

    fun clearLive(ctx: Context) {
        runCatching { liveFile(ctx).delete() }
    }

    /**
     * «Новая поездка» из процесса, который не ведёт запись: владелец feed
     * подхватит файл-запрос в ближайшую секунду. Иначе UI молча ничего не делал.
     */
    fun requestRotate(ctx: Context): Boolean = requestRotate(dir(ctx))

    /** true — файл-запрос записан (и читается обратно). */
    fun requestRotate(dir: File): Boolean = runCatching {
        val f = File(dir, ROTATE)
        f.writeText(System.currentTimeMillis().toString())
        f.isFile
    }.getOrDefault(false)

    /** Снять запрос: true — только тому, кто реально удалил файл (ровно один ротатор). */
    fun takeRotateRequest(ctx: Context): Boolean = takeRotateRequest(dir(ctx))

    fun takeRotateRequest(dir: File): Boolean {
        val f = File(dir, ROTATE)
        if (!f.isFile) return false
        return runCatching { f.delete() }.getOrDefault(false)
    }

    /** Запрос ещё лежит — владелец записи его не забрал. */
    fun rotatePending(ctx: Context): Boolean = rotatePending(dir(ctx))

    fun rotatePending(dir: File): Boolean = File(dir, ROTATE).isFile

    fun clearRotateRequest(ctx: Context) = clearRotateRequest(dir(ctx))

    fun clearRotateRequest(dir: File) {
        runCatching { File(dir, ROTATE).delete() }
    }

    fun sidecar(csv: File): File = File(csv.parentFile, csv.nameWithoutExtension + ".stats")

    /** Читает `.stats`; если нет — один раз пересчитывает CSV и сохраняет sidecar. */
    fun ensureSidecar(csv: File): TripStats? {
        val side = sidecar(csv)
        if (side.isFile) TripStatsCodec.decode(runCatching { side.readText() }.getOrNull())?.let { return it }
        if (!csv.isFile) return null
        val stats = runCatching {
            csv.bufferedReader(Charsets.UTF_8).useLines { lines -> TripCsv.replay(lines) }
        }.getOrNull() ?: return null
        writeAtomic(side, TripStatsCodec.fileText(stats))
        return stats
    }

    /**
     * История: пары (csv, stats), новые сверху. Для [replay] самых свежих файлов
     * допускаем пересчёт CSV (sidecar ещё не успел появиться); остальные читаем
     * только из готового `.stats` — иначе первый показ истории на слабой ГУ
     * перечитывал бы десятки мегабайт CSV.
     */
    fun history(ctx: Context, limit: Int = 20, replay: Int = 3): List<Pair<File, TripStats>> {
        val activePath = activeCsvNoWait(ctx)?.path
        val files = dir(ctx).listFiles { f -> f.isFile && f.name.startsWith("trip_") && f.name.endsWith(".csv") }
            ?.filter { it.path != activePath }
            ?.sortedByDescending { it.lastModified() }
            ?.take(limit)
            ?: return emptyList()
        val live = HashSet<String>()
        val out = files.withIndex().mapNotNull { (i, csv) ->
            live.add(csv.path)
            val stats = cachedStats(csv, i < replay)
            stats?.takeIf { it.endWall > 0L }?.let { csv to it }
        }
        synchronized(cache) { cache.keys.retainAll(live) }
        return out
    }

    /**
     * Кэш итогов по `(csv.len, csv.mtime, sidecar.len, sidecar.mtime)`: TripFeed зовёт
     * [history] раз в 10 с, и без кэша это до 100 чтений/разборов `.stats` (и повторный
     * разбор многомегабайтного CSV, если sidecar не получился) на каждый вызов.
     */
    private data class CacheEntry(val sig: String, val stats: TripStats?)

    private val cache = HashMap<String, CacheEntry>()

    private fun cachedStats(csv: File, allowReplay: Boolean): TripStats? {
        val side = sidecar(csv)
        val sig = "${csv.length()}|${csv.lastModified()}|${side.length()}|${side.lastModified()}|$allowReplay"
        synchronized(cache) { cache[csv.path]?.takeIf { it.sig == sig }?.let { return it.stats } }
        val stats = if (allowReplay) ensureSidecar(csv) else sidecarStats(csv)
        // Подпись после чтения: ensureSidecar мог только что создать sidecar.
        val sigAfter = "${csv.length()}|${csv.lastModified()}|${side.length()}|${side.lastModified()}|$allowReplay"
        synchronized(cache) { cache[csv.path] = CacheEntry(sigAfter, stats) }
        return stats
    }

    private fun sidecarStats(csv: File): TripStats? {
        val side = sidecar(csv)
        if (!side.isFile) return null
        return TripStatsCodec.decode(runCatching { side.readText() }.getOrNull())
    }

    fun writeAtomic(f: File, text: String) {
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) {
                f.writeText(text)
                tmp.delete()
            }
        }
    }

    private fun activeCsvNoWait(ctx: Context): File? {
        runCatching { com.evolute.evodeck.core.TripLogger.currentFile() }.getOrNull()?.let { return it }
        val now = System.currentTimeMillis()
        TripStatsCodec.decode(TripLiveBus.cachedText())?.let {
            if (liveFresh(ctx, it, now)) {
                return dir(ctx).listFiles { f ->
                    f.isFile && f.name.startsWith("trip_") && f.name.endsWith(".csv")
                }?.maxByOrNull { it.lastModified() }
            }
        }
        val newest = dir(ctx).listFiles { f ->
            f.isFile && f.name.startsWith("trip_") && f.name.endsWith(".csv")
        }?.maxByOrNull { it.lastModified() } ?: return null
        return newest.takeIf { looksActive(it, now) }
    }

    /** Без sidecar свежий CSV может быть недописанной активной поездкой; старый — уже упавшая запись. */
    internal fun looksActive(csv: File, now: Long): Boolean =
        !sidecar(csv).isFile && now - csv.lastModified() in 0..ACTIVE_GRACE_MS

    /** Читает до [keep] sidecar — звать только из фонового потока (см. TripLogger.start). */
    fun prune(ctx: Context, keep: Int = 20) = pruneDir(dir(ctx), keep)

    /** Предел на все CSV: сотня длинных поездок заняла бы гигабайт. */
    const val MAX_BYTES = 500_000_000L
    /** Свежий newest без sidecar считаем активным не дольше этого (буфер 64КБ успевает сброситься). */
    internal const val ACTIVE_GRACE_MS = 120_000L
    /** Последние поездки не удаляем и сверх предела. */
    private const val PROTECTED = 10

    /** @return имена удалённых поездок, которые так и не были отправлены */
    fun pruneDir(dir: File, keep: Int, maxBytes: Long = MAX_BYTES, cancel: () -> Boolean = { false }): List<String> {
        val unsent = ArrayList<String>()
        runCatching { pruneFiles(dir, keep, maxBytes, unsent, cancel) }
        return unsent
    }

    private fun pruneFiles(dir: File, keep: Int, maxBytes: Long, unsent: MutableList<String>, cancel: () -> Boolean) {
        val all = dir.listFiles { f -> f.isFile && f.name.startsWith("trip_") && f.name.endsWith(".csv") }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        // Пустые сессии (без кадров) удаляем первыми и не считаем в лимите.
        all.filter { f ->
            val st = sidecarStats(f)
            (st != null && st.endWall <= 0L) || (st == null && f.length() < 512L)
        }.forEach { csv -> if (!cancel()) deleteTrip(csv) }
        // Лишние: сначала отправленные, потом остальные; внутри — старые первыми.
        val left = all.filter { it.isFile }
        var count = left.size
        var bytes = left.sumOf { it.length() }
        val spare = left.drop(minOf(keep, PROTECTED)).asReversed()
        val (sent, waiting) = spare.partition { TripUploadPlan.marker(it).isFile }
        for (csv in sent + waiting) {
            if (cancel()) break
            if (count <= keep && bytes <= maxBytes) break
            count--
            bytes -= csv.length()
            if (!TripUploadPlan.marker(csv).isFile) unsent += csv.name
            deleteTrip(csv)
        }
        if (cancel()) return
        // Недописанные временные файлы: процесс закрыли между записью и переименованием.
        val hourAgo = System.currentTimeMillis() - 3600_000L
        dir.listFiles { f -> f.isFile && f.name.endsWith(".tmp") && f.lastModified() < hourAgo }?.forEach { it.delete() }
        // Сироты `.uploaded`/`.closed`/`.stats` без CSV (CSV удалён вручную/старой версией).
        dir.listFiles { f ->
            f.isFile && f.name.startsWith("trip_") &&
                (f.name.endsWith(TripUploadPlan.MARK_SUFFIX) || f.name.endsWith(TripUploadPlan.REJECT_SUFFIX) ||
                    f.name.endsWith(".closed") || f.name.endsWith(".stats"))
        }?.forEach { side ->
            val base = when {
                side.name.endsWith(TripUploadPlan.MARK_SUFFIX) -> side.name.removeSuffix(TripUploadPlan.MARK_SUFFIX)
                side.name.endsWith(TripUploadPlan.REJECT_SUFFIX) -> side.name.removeSuffix(TripUploadPlan.REJECT_SUFFIX)
                side.name.endsWith(".closed") -> side.name.removeSuffix(".closed") + ".csv"
                else -> side.name.removeSuffix(".stats") + ".csv"
            }
            if (!File(dir, base).exists()) side.delete()
        }
    }

    private fun deleteTrip(csv: File) {
        sidecar(csv).delete()
        TripResume.closedMarker(csv).delete()
        TripUploadPlan.deleteMarker(csv)
        csv.delete()
    }
}
