package com.evolute.evodeck.core

import android.content.Context
import com.evolute.evodeck.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Самообновление: метаданные последнего APK + надёжная загрузка (докачка с
 * возобновлением на разрыв связи) + установка через AdbShell.installApk (которая
 * сама поднимает обход установщика на F515). runUpdate() — весь цикл целиком,
 * его дёргает экран обновления.
 */
object Updater {

    data class Latest(
        val versionCode: Int,
        val versionName: String,
        val sha256: String,
        val size: Long
    )

    fun latest(): Latest? {
        if (!LogConfig.ENABLED) return null
        val text = get("/v1/app/latest?channel=" + BuildConfig.CHANNEL) ?: return null
        val o = JSONObject(text)
        val vc = o.optInt("versionCode", -1)
        if (vc < 0) return null
        return Latest(vc, o.optString("versionName", "?"), o.optString("sha256", ""), o.optLong("size", 0))
    }

    /** Полный цикл обновления. Возвращает краткий статус или кидает IOException. */
    /**
     * Удаляет локальные копии `update-<vc>.apk` текущей или более старой версии.
     * Самообновление убивает процесс при замене пакета до `finally` в AdbShell.installApk,
     * поэтому такие файлы могли оставаться в cacheDir навсегда.
     */
    fun cleanupOld(cacheDir: File, currentVersionCode: Int = BuildConfig.VERSION_CODE): Int {
        var removed = 0
        val files = runCatching { cacheDir.listFiles() }.getOrNull() ?: return 0
        for (f in files) {
            if (!f.isFile) continue
            // .etag — валидатор докачки (If-Range) рядом с APK.
            val m = Regex("""^update-(\d+)\.apk(\.etag)?$""").matchEntire(f.name) ?: continue
            val vc = m.groupValues[1].toIntOrNull() ?: continue
            if (vc <= currentVersionCode && runCatching { f.delete() }.getOrDefault(false)) removed++
        }
        return removed
    }

    @Throws(IOException::class)
    fun runUpdate(
        adbShell: AdbShell,
        cacheDir: File,
        ctx: Context? = null,
        onLatest: ((Latest) -> Unit)? = null,
        onProgress: ((stage: String, done: Long, total: Long) -> Unit)? = null
    ): String {
        if (!LogConfig.ENABLED) throw IOException("сервер обновлений не настроен")
        val info = latest() ?: throw IOException("сервер недоступен")
        if (info.versionCode <= BuildConfig.VERSION_CODE)
            return "уже последняя версия (${BuildConfig.VERSION_NAME})"
        onLatest?.invoke(info)
        val apk = File(cacheDir, "update-${info.versionCode}.apk")
        // На любом канале отпечаток и размер обязательны: без них нельзя отличить
        // подменённый или недокачанный APK (раньше требовалось только для release).
        metaProblem(info)?.let { throw IOException("$it — обновление отклонено") }
        onProgress?.invoke("download", if (apk.exists()) apk.length() else 0L, info.size)
        download(apk, info.size, onProgress, info.versionCode)
        onProgress?.invoke("verify", 0L, 0L)
        if (!sha256(apk).equals(info.sha256, ignoreCase = true)) {
            deleteWithMeta(apk)
            throw IOException("sha256 не сошёлся — обновление отклонено")
        }
        // Файл должен быть именно нашим пакетом той версии, что объявил сервер.
        if (ctx != null) {
            val got = InstallVerifier.inspectLocal(ctx, apk)
            val why = when {
                got == null -> "APK не читается"
                got.pkg != ctx.packageName -> "в APK чужой пакет ${got.pkg}"
                got.versionCode != info.versionCode.toLong() ->
                    "в APK versionCode ${got.versionCode}, сервер объявил ${info.versionCode}"
                got.signer == null -> "подпись APK не прочитана"
                else -> null
            }
            if (why != null) {
                deleteWithMeta(apk)
                throw IOException("$why — обновление отклонено")
            }
        }
        onProgress?.invoke("install", 0L, 0L)
        val out = try {
            adbShell.installApk(apk)
        } catch (e: InstallUnavailable) {
            // APK проверен, не хватило ADB или подтверждения: оставляем, чтобы повтор не качал заново.
            throw e
        } catch (e: IOException) {
            // Отклонённый/несостоявшийся APK не держим в кэше: следующая попытка качает заново.
            deleteWithMeta(apk)
            throw e
        }
        return "установлено ${info.versionName}: ${out.trim().take(80)}"
    }

    /** Что не так с метаданными сервера; null — годятся (sha256 из 64 hex и размер > 0). */
    internal fun metaProblem(info: Latest): String? = when {
        !info.sha256.matches(Regex("(?i)[0-9a-f]{64}")) -> "сервер не отдал sha256"
        info.size <= 0L -> "сервер не отдал размер"
        else -> null
    }

    /**
     * Повторять ли загрузку после HTTP-ответа [code]. 401/403/404/410 — ключ/канал/файл
     * неверны: 12 повторов ничего не изменят, только держат экран обновления.
     */
    internal fun retryable(code: Int): Boolean = code !in setOf(400, 401, 403, 404, 410)

    /** URL загрузки: канал и конкретный versionCode (сервер без поддержки параметра его игнорирует). */
    internal fun downloadUrl(base: String, channel: String, versionCode: Int): String {
        val ch = java.net.URLEncoder.encode(channel, "UTF-8")
        return "$base/v1/app/download?channel=$ch" + if (versionCode > 0) "&versionCode=$versionCode" else ""
    }

    /** Файл-спутник с ETag/Last-Modified докачиваемого APK — для If-Range. */
    private fun metaFile(dst: File) = File(dst.path + ".etag")

    private fun deleteWithMeta(dst: File) {
        runCatching { dst.delete() }
        runCatching { metaFile(dst).delete() }
    }

    /** Окончательный отказ загрузки: недокачанный файл не оставляем. */
    private class FatalDownload(msg: String) : IOException(msg)

    /**
     * Надёжная загрузка: при известном размере докачивает файл по кускам
     * (HTTP Range) и переживает обрывы связи — именно это чинит провал OTA
     * на большом APK ("Software caused connection abort").
     */
    @Throws(IOException::class)
    fun download(
        dst: File,
        expectedSize: Long = -1,
        onProgress: ((String, Long, Long) -> Unit)? = null,
        versionCode: Int = -1
    ) {
        try {
            downloadInner(dst, expectedSize, onProgress, versionCode)
        } catch (e: IOException) {
            // Окончательная ошибка: недокачанный/чужой файл не оставляем в кэше.
            deleteWithMeta(dst)
            throw e
        }
    }

    private fun downloadInner(
        dst: File,
        expectedSize: Long,
        onProgress: ((String, Long, Long) -> Unit)?,
        versionCode: Int
    ) {
        if (!LogConfig.ENABLED) throw IOException("сервер обновлений не настроен")
        val url = downloadUrl(LogConfig.BASE_URL, BuildConfig.CHANNEL, versionCode)
        val meta = metaFile(dst)
        var attempt = 0
        val maxAttempts = 12
        var lastReport = 0L
        while (true) {
            if (expectedSize > 0 && dst.exists() && dst.length() == expectedSize) {
                onProgress?.invoke("download", expectedSize, expectedSize)
                return
            }
            attempt++
            val existing = if (dst.exists()) dst.length() else 0L
            var have = resumeOffset(existing, expectedSize)
            // Остаток больше ожидаемого (сервер пересобрал APK той же версии и т.п.):
            // Range за концом файла дал бы HTTP 416 на все 12 попыток — качаем заново.
            if (have == 0L && existing > 0L) deleteWithMeta(dst)
            // Докачка только с валидатором (ETag/Last-Modified) прошлого ответа: иначе
            // сервер мог поменять файл, и склейка дала бы битый APK.
            val validator = if (have > 0) runCatching { meta.readText().trim() }.getOrNull().orEmpty() else ""
            if (have > 0 && validator.isEmpty()) {
                deleteWithMeta(dst)
                have = 0L
            }
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.setRequestProperty("X-Api-Key", LogConfig.API_KEY)
            if (have > 0) {
                conn.setRequestProperty("Range", "bytes=$have-")
                conn.setRequestProperty("If-Range", validator)
            }
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            try {
                val code = conn.responseCode
                val append: Boolean = when {
                    code == 206 -> true                         // докачка
                    code in 200..299 -> false                   // весь файл — начинаем заново
                    code == 416 && have > 0 -> {
                        // Сервер не принял диапазон: остаток не годится — следующая попытка с нуля.
                        deleteWithMeta(dst)
                        throw IOException("HTTP 416")
                    }
                    !retryable(code) -> throw FatalDownload("HTTP $code")
                    else -> throw IOException("HTTP $code")
                }
                // Валидатор этого ответа — для If-Range следующей докачки.
                val v = conn.getHeaderField("ETag")?.takeIf { it.isNotBlank() && !it.startsWith("W/") }
                    ?: conn.getHeaderField("Last-Modified")
                if (!append) {
                    if (v.isNullOrBlank()) runCatching { meta.delete() } else runCatching { meta.writeText(v) }
                }
                val range = if (code == 206) ContentRange.parse(conn.getHeaderField("Content-Range")) else null
                // 206 не с того байта — склейка дала бы битый APK: качаем заново.
                if (append && range != null && range.start != have) {
                    dst.delete()
                    throw IOException("Content-Range ${range.start} != $have")
                }
                // Размер для процента: с сервера метаданных, иначе из заголовков ответа.
                val total = progressTotal(expectedSize, code, range?.total ?: -1L, conn.contentLengthLong, have)
                if (!append && have > 0) dst.delete()
                var written = if (append) have else 0L
                FileOutputStream(dst, append).use { out ->
                    conn.inputStream.use { input ->
                        val buf = ByteArray(64 * 1024)
                        var n = input.read(buf)
                        while (n >= 0) {
                            out.write(buf, 0, n)
                            written += n
                            val now = System.currentTimeMillis()
                            if (now - lastReport >= 200) {
                                lastReport = now
                                onProgress?.invoke("download", written, total)
                            }
                            n = input.read(buf)
                        }
                    }
                }
                onProgress?.invoke("download", written, total)
            } catch (e: FatalDownload) {
                throw IOException("загрузка отклонена сервером: ${e.message}")
            } catch (e: IOException) {
                if (attempt >= maxAttempts) throw IOException("загрузка не удалась ($attempt попыток): ${e.message}")
                Thread.sleep(1500)
                continue                                         // обрыв — повторяем (докачиваем с have)
            } finally {
                conn.disconnect()
            }
            if (expectedSize <= 0) return                        // размер неизвестен — считаем, что скачали
            when {
                dst.length() == expectedSize -> return
                dst.length() > expectedSize -> {
                    dst.delete()
                    if (attempt >= maxAttempts) throw IOException("размер больше ожидаемого")
                }
                else -> {
                    if (attempt >= maxAttempts) throw IOException("недокачано: ${dst.length()}/$expectedSize")
                    Thread.sleep(1000)
                }
            }
        }
    }

    /**
     * С какого байта докачивать: уже скачанное [existing], если оно не больше известного
     * размера [expected]; иначе 0 (файл испорчен/от другой сборки — качать заново).
     */
    internal fun resumeOffset(existing: Long, expected: Long): Long = when {
        existing <= 0L -> 0L
        expected > 0L && existing > expected -> 0L
        else -> existing
    }

    /**
     * Полный размер файла для прогресса: [expected] с сервера, иначе total из
     * Content-Range (206), иначе have + Content-Length (206) / Content-Length (200).
     * -1 — неизвестно (UI покажет indeterminate).
     */
    internal fun progressTotal(expected: Long, code: Int, rangeTotal: Long, contentLength: Long, have: Long): Long = when {
        expected > 0L -> expected
        code == 206 && rangeTotal > 0L -> rangeTotal
        code == 206 && contentLength > 0L -> have + contentLength
        code in 200..299 && code != 206 && contentLength > 0L -> contentLength
        else -> -1L
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            var n = input.read(buf)
            while (n >= 0) { md.update(buf, 0, n); n = input.read(buf) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun get(path: String): String? {
        val conn = URL(LogConfig.BASE_URL + path).openConnection() as HttpURLConnection
        conn.setRequestProperty("X-Api-Key", LogConfig.API_KEY)
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        return try {
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            conn.disconnect()
        }
    }
}
