package com.evolute.evodeck.core.trip

import java.io.File

/**
 * Чистая логика очереди загрузки поездок (без Android — JVM-тесты).
 *
 * Файл считается отправленным, когда рядом лежит `<csv>.uploaded` с ключом
 * `url|size|mtime`. Активную (пишущуюся) поездку очередь не трогает: раньше
 * [com.evolute.evodeck.core.TripLogger] каждые 2 мин отправлял её CSV целиком
 * (рост ≥64 КБ хватало через 2 мин), и сервер получал одну и ту же поездку
 * десятки раз за вечер (журнал 20.12.2026: `trip log uploaded: trip_20261220_205452.csv`
 * каждые ~2 мин). Теперь поездка уходит один раз — после stop/rotate (или из
 * очереди, если ГУ выключилась без stop).
 */
object TripUploadPlan {

    const val MARK_SUFFIX = ".uploaded"
    /** Сервер отказался от этого файла: «когда» и ключ. */
    const val REJECT_SUFFIX = ".rejected"
    /** Отказ пересматриваем: на сервере могли поднять предел. */
    const val REJECT_MS = 7 * 24 * 3600_000L

    fun marker(csv: File): File = File(csv.parentFile, csv.name + MARK_SUFFIX)

    fun key(url: String, size: Long, mtime: Long): String = "${url.trim()}|$size|$mtime"

    fun key(url: String, csv: File): String = key(url, csv.length(), csv.lastModified())

    /** Маркер совпадает с текущим состоянием файла и сервером. */
    fun isUploaded(markerText: String?, key: String): Boolean =
        markerText != null && markerText.trim() == key

    fun isUploaded(url: String, csv: File): Boolean {
        val m = marker(csv)
        if (!m.isFile) return false
        return isUploaded(runCatching { m.readText() }.getOrNull(), key(url, csv))
    }

    /** CSV поездок (не .stats/.uploaded/.closed), старые первыми. */
    fun tripFiles(dir: File): List<File> =
        dir.listFiles { f -> f.isFile && f.name.startsWith("trip_") && f.name.endsWith(".csv") }
            ?.sortedBy { it.lastModified() }
            ?: emptyList()

    /**
     * Очередь отправки: не отправленные на [url] файлы, кроме активного [active]
     * и пустых (<512 Б — заголовок без кадров, их удалит prune), старые первыми.
     */
    fun pending(dir: File, url: String, active: File? = null): List<File> =
        tripFiles(dir).filter { f ->
            f.absolutePath != active?.absolutePath && f.length() >= MIN_BYTES && !isUploaded(url, f)
        }

    /** Пустая сессия: только заголовок CSV. */
    const val MIN_BYTES = 512L

    /**
     * Ответ сервера считается успехом при 2xx, если тело не говорит явно
     * `"ok":false` (logsrv отвечает `{"ok":true,...}`; чужой сервер может вернуть
     * пустое тело или текст — это тоже успех).
     */
    fun replyOk(code: Int, body: String?): Boolean {
        if (code !in 200..299) return false
        val b = body ?: return true
        return !OK_FALSE.containsMatchIn(b)
    }

    private val OK_FALSE = Regex("\"ok\"\\s*:\\s*false")

    fun rejectMark(csv: File): File = File(csv.parentFile, csv.name + REJECT_SUFFIX)

    fun isRejected(csv: File, key: String, now: Long): Boolean {
        val t = runCatching { rejectMark(csv).readText() }.getOrNull() ?: return false
        val at = t.substringBefore('\n').toLongOrNull() ?: return false
        return t.substringAfter('\n').trim() == key && now - at in 0..REJECT_MS
    }

    /**
     * Поездку ещё могут продолжить после короткой стоянки ([TripResume]): отправить её сейчас — значит отправить
     * ещё раз, целиком, после продолжения.
     */
    fun mayResume(dir: File, csv: File, now: Long): Boolean =
        now - csv.lastModified() in 0..TripResume.WINDOW_MS &&
            !TripResume.closedMarker(csv).exists() &&
            tripFiles(dir).lastOrNull()?.absolutePath == csv.absolutePath

    /** Удалить маркер вместе с CSV (prune/удаление из UI) — сироты не копятся. */
    fun deleteMarker(csv: File) {
        runCatching { marker(csv).delete() }
        runCatching { rejectMark(csv).delete() }
    }
}
