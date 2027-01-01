package com.evolute.evodeck.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.evolute.evodeck.core.trip.TripStore
import com.evolute.evodeck.core.trip.TripUploadPlan
import com.evolute.evodeck.core.trip.TripUploadQueue
import java.io.File
import java.util.concurrent.locks.ReentrantLock

/**
 * Загрузка статистики поездок на настраиваемый сервер (multipart/form-data POST).
 *
 * Локально CSV/.stats пишет [TripLogger] в `files/trips`; здесь — отправка закрытых
 * поездок из очереди: файл считается отправленным, когда рядом лежит `<csv>.uploaded`
 * с ключом `url|size|mtime` (сменился сервер/файл — отправится снова). Если сервер
 * недоступен или интернета нет, файл остаётся на месте и отправится при следующей
 * попытке ([TripLogger] раз в 2 мин, после остановки поездки, «Отправить сейчас»);
 * после ошибок паузы растут ([TripUploadQueue]).
 * Пишущаяся поездка не отправляется (раньше её CSV целиком уходил каждые 2 мин —
 * см. [TripUploadPlan]).
 */
object TripUploader {

    /** Один отправитель в процессе; между процессами (UI и `:cluster`) — FileLock. */
    private val lock = ReentrantLock()

    fun settings(ctx: Context): TripUploadSettings = TripUploadStore.load(ctx)

    /**
     * Пишущаяся сейчас поездка: в этом процессе — [TripLogger.currentFile]; в другом
     * (`:cluster`) — самый свежий CSV при свежей RAM-статистике. Её не отправляем, пока
     * пишется: иначе каждый раз уходит весь растущий файл.
     */
    fun activeFile(ctx: Context): File? {
        TripLogger.currentFile()?.let { return it }
        val app = ctx.applicationContext
        if (!TripStore.liveFresh(app, TripStore.readLive(app, 300L), System.currentTimeMillis())) return null
        return TripUploadPlan.tripFiles(TripStore.dir(app)).lastOrNull()
    }

    fun hasInternet(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    /** CSV-файлы поездок (не .stats, не .uploaded). */
    fun tripFiles(ctx: Context): List<File> = TripUploadPlan.tripFiles(TripStore.dir(ctx))

    /** Ожидающие отправки (с учётом текущих настроек), без пишущейся поездки. */
    fun pending(ctx: Context, s: TripUploadSettings = settings(ctx), active: File? = activeFile(ctx)): List<File> =
        if (!s.enabled) emptyList() else TripUploadPlan.pending(TripStore.dir(ctx), s.url, active)

    /**
     * Отправить до [maxFiles] ожидающих поездок; правила повторов — [TripUploadQueue]. Возвращает число отправленных.
     * Пишущаяся поездка ([skip] или [activeFile]) не отправляется.
     *
     * [manual] — по кнопке: паузы не действуют, занятого отправителя ждём. Сама очередь занятого не ждёт.
     */
    fun flushPending(ctx: Context, maxFiles: Int = 2, skip: File? = null, manual: Boolean = true): Int {
        val app = ctx.applicationContext
        val s = settings(app)
        if (!s.enabled) return 0
        if (!hasInternet(app)) {
            if (manual) Journal.line("trip upload: нет интернета, поездки остались в очереди")
            return 0
        }
        if (!TripUploadStore.validUrl(s.url)) {
            if (manual) Journal.line("trip upload: неверный адрес сервера")
            return 0
        }
        val active = skip ?: activeFile(app)
        if (TripUploadPlan.pending(TripStore.dir(app), s.url, active).isEmpty()) return 0
        return withUploadLock(app, wait = manual) {
            val q = queue ?: TripUploadQueue(TripStore.dir(app), log = Journal::line).also { queue = it }
            q.flush(s.url, target(s), active, maxFiles, manual) { post(s, it, "trip log") }
        } ?: 0
    }

    /** Под [lock]. */
    private var queue: TripUploadQueue? = null

    /** Отпечаток настроек: сам токен в файл состояния не пишем. */
    private fun target(s: TripUploadSettings): String =
        Integer.toHexString("${s.url.trim()}|${s.authHeader}|${s.authValue}".hashCode())

    /** Монитор процесса + межпроцессный замок `trips/.upload.lock`. null — занято, а ждать не велено. */
    private fun <T : Any> withUploadLock(ctx: Context, wait: Boolean, block: () -> T): T? {
        if (wait) lock.lock() else if (!lock.tryLock()) return null
        try {
            val raf = runCatching { java.io.RandomAccessFile(File(TripStore.dir(ctx), ".upload.lock"), "rw") }.getOrNull()
                ?: return block()
            raf.use {
                val fl = runCatching { if (wait) raf.channel.lock() else raf.channel.tryLock() }
                // tryLock: null — держит другой процесс. Ошибка — замков нет вовсе, отправляем без него.
                if (fl.isSuccess && fl.getOrNull() == null) return null
                try {
                    return block()
                } finally {
                    runCatching { fl.getOrNull()?.release() }
                }
            }
        } finally {
            lock.unlock()
        }
    }

    /** multipart/form-data POST на произвольный URL из настроек. */
    private fun post(s: TripUploadSettings, files: List<File>, note: String): String {
        val body = Multipart("----evodeck" + System.currentTimeMillis()).apply {
            field("device", Build.MODEL ?: "evolute-f515")
            field("kind", "trip")
            field("note", note)
            for (f in files) file("files", f)
        }
        val headers = HashMap<String, String>()
        if (s.authHeader.isNotBlank() && s.authValue.isNotBlank()) headers[s.authHeader.trim()] = s.authValue.trim()
        headers[UploadHttp.ID_HEADER] = UploadHttp.uploadId("trip", files.take(1))
        return UploadHttp.post(s.url.trim(), headers, body, TripUploadPlan::replyOk)
    }
}
