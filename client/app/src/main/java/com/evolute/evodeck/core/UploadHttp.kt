package com.evolute.evodeck.core

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Почему отправка не удалась — от этого зависит, повторять ли её и когда. */
enum class UploadFault {
    /** Соединения не было: сервер запроса не видел, повтор дубля не даст. */
    NO_CONNECT,
    /** Обрыв или таймаут после начала отправки: сервер мог успеть всё сохранить. */
    BROKEN,
    /** 5xx, 408, 429 или `"ok":false`: сервер жив, но не принял. */
    SERVER,
    /** Адрес, ключ или перенаправление (3xx, 401, 403, 404…): поможет только правка настроек. */
    CONFIG,
    /** Именно эти данные не нужны (400, 413, 415, 422): повтор даст то же самое. */
    REJECTED,
    /** Файл пропал или укоротился у нас. */
    LOCAL
}

class UploadException(
    val fault: UploadFault,
    message: String,
    val code: Int = 0,
    /** `Retry-After` сервера, мс; 0 — не указан. */
    val retryAfterMs: Long = 0L
) : IOException(message)

/** Файл пакета не прочитан: это не ошибка сети. */
internal class LocalFileException(message: String) : IOException(message)

/**
 * Один multipart POST без сторонних библиотек (docs/TRIP-UPLOAD.md).
 *
 * Длина тела известна заранее, поэтому `HttpURLConnection` не копит его в памяти и не повторяет POST сам.
 * У него нет срока на запись: при пропавшей сети она держалась бы до четверти часа. Поэтому на весь запрос
 * есть общий срок ([limitMs]) — по истечении соединение закрывает отдельный поток.
 */
object UploadHttp {
    const val CONNECT_MS = 15_000
    /** Сервер отвечает, когда всё записал на диск. */
    const val READ_MS = 60_000
    private const val BASE_MS = 90_000L
    private const val MIN_BYTES_PER_S = 20_000L
    const val MAX_MS = 10 * 60_000L
    private const val REPLY_MAX = 64 * 1024

    /** Один и тот же набор файлов при повторе идёт с тем же значением: по нему сервер может узнать дубль. */
    const val ID_HEADER = "X-Upload-Id"

    fun limitMs(bytes: Long): Long = (BASE_MS + bytes / MIN_BYTES_PER_S * 1000).coerceAtMost(MAX_MS)

    fun faultOf(code: Int): UploadFault = when (code) {
        400, 413, 415, 422 -> UploadFault.REJECTED
        408, 425, 429 -> UploadFault.SERVER
        in 500..599 -> UploadFault.SERVER
        else -> UploadFault.CONFIG
    }

    /** Код набора: имена, размеры и время файлов. Не зависит от каталога, где они лежат. */
    fun uploadId(scope: String, files: List<File>): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update(scope.toByteArray())
        for (f in files) md.update("\n${f.name}|${f.length()}|${f.lastModified()}".toByteArray())
        return md.digest().take(16).joinToString("") { "%02x".format(it) }
    }

    /** Тело ответа при успехе; иначе [UploadException]. [accepted] решает, подтвердил ли сервер приём. */
    internal fun post(
        url: String,
        headers: Map<String, String>,
        body: Multipart,
        accepted: (Int, String) -> Boolean,
        limitMs: Long = limitMs(body.length()),
        connectMs: Int = CONNECT_MS,
        readMs: Int = READ_MS
    ): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        val done = CountDownLatch(1)
        val expired = AtomicBoolean(false)
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = connectMs
            conn.readTimeout = readMs
            // Ключ чужому адресу не передаём, а POST после перенаправления стал бы GET.
            conn.instanceFollowRedirects = false
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=${body.boundary}")
            conn.setFixedLengthStreamingMode(body.length())
            Thread({
                if (!done.await(limitMs, TimeUnit.MILLISECONDS)) {
                    expired.set(true)
                    runCatching { conn.disconnect() }
                }
            }, "evodeck-upload-limit").apply { isDaemon = true }.start()
            try {
                conn.connect()
            } catch (e: IOException) {
                throw UploadException(UploadFault.NO_CONNECT, "нет связи с сервером: ${why(e)}")
            }
            val code: Int
            val text: String
            try {
                conn.outputStream.use { body.writeTo(it) }
                code = conn.responseCode
                text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.use(::readReply).orEmpty()
            } catch (e: LocalFileException) {
                throw UploadException(UploadFault.LOCAL, e.message.orEmpty())
            } catch (e: IOException) {
                throw UploadException(
                    UploadFault.BROKEN,
                    if (expired.get()) "сервер не принял данные за ${limitMs / 1000} с" else "связь оборвалась: ${why(e)}"
                )
            }
            if (accepted(code, text)) return text
            val fault = if (code in 200..299) UploadFault.SERVER else faultOf(code)
            val after = conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(0L, 24 * 3600L) ?: 0L
            throw UploadException(fault, "HTTP $code: ${text.take(200)}", code, after * 1000)
        } finally {
            done.countDown()
            conn.disconnect()
        }
    }

    private fun why(e: IOException) = e.message?.take(120) ?: e.javaClass.simpleName

    /** Чужая страница ошибки может быть любой длины. */
    private fun readReply(input: InputStream): String {
        val buf = ByteArray(REPLY_MAX)
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return String(buf, 0, n, Charsets.UTF_8)
    }
}

/** Паузы между повторами. Время — по часам: пауза должна пережить перезагрузку. */
object UploadBackoff {
    private val STEPS_MIN = longArrayOf(2, 5, 15, 60, 180, 360)
    const val MAX_MS = 360 * 60_000L
    /** Сети просто нет: попытка почти ничего не стоит, долго ждать незачем. */
    private const val NO_CONNECT_MAX_MS = 15 * 60_000L

    /** [fails] — которая это неудача подряд, с 1. */
    fun pauseMs(fails: Int, e: UploadException?): Long {
        if (e?.fault == UploadFault.CONFIG) return MAX_MS
        val step = STEPS_MIN[(fails - 1).coerceIn(0, STEPS_MIN.size - 1)] * 60_000L
        val pause = if (e?.fault == UploadFault.NO_CONNECT) minOf(step, NO_CONNECT_MAX_MS) else step
        return maxOf(pause, e?.retryAfterMs ?: 0L).coerceAtMost(MAX_MS)
    }

    /** Часы перевели назад — срок «через год» не ждём. */
    fun due(nextAt: Long, now: Long): Boolean = now >= nextAt || nextAt - now > MAX_MS
}
