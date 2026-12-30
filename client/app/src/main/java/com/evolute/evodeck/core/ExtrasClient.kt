package com.evolute.evodeck.core

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Каталог дополнительных APK на logsrv EvoDeck (/v1/extras). */
object ExtrasClient {

    data class Item(
        val name: String,
        val pkg: String,
        val versionName: String,
        val versionCode: Long,
        val file: String,
        val size: Long,
        val sha256: String
    )

    fun latest(): List<Item> {
        val text = get("/v1/extras/latest")
        val apps = JSONObject(text).optJSONArray("apps") ?: return emptyList()
        return (0 until apps.length()).mapNotNull { i ->
            val o = apps.optJSONObject(i) ?: return@mapNotNull null
            Item(
                name = o.optString("name"),
                pkg = o.optString("package"),
                // Идёт в имя файла в cacheDir: «../» и прочее от сервера не пропускаем.
                versionName = safeVersion(o.optString("versionName")),
                versionCode = o.optLong("versionCode"),
                file = o.optString("file"),
                size = o.optLong("size"),
                sha256 = o.optString("sha256")
            )
        }
    }

    fun find(name: String): Item? = latest().firstOrNull { it.name.equals(name, ignoreCase = true) }

    /** versionName для имени файла: только [A-Za-z0-9._-], без «..», не длиннее 40. */
    internal fun safeVersion(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9._-]"), "_").replace("..", "_").take(40).ifBlank { "unknown" }

    /** Метаданные годятся для загрузки: sha256 из 64 hex и размер в разумных пределах. */
    internal fun metaOk(item: Item): Boolean =
        item.sha256.matches(Regex("(?i)[0-9a-f]{64}")) && item.size in 1..MAX_APK

    @Throws(IOException::class)
    fun download(item: Item, dst: File): File {
        if (!LogConfig.ENABLED) throw IOException("сервер не настроен")
        // Без отпечатка и размера нельзя отличить подменённый/обрезанный APK.
        if (!metaOk(item)) throw IOException("сервер не отдал sha256/размер — загрузка отклонена")
        try {
            val encoded = URLEncoder.encode(item.file, "UTF-8")
            val conn = URL(LogConfig.BASE_URL + "/v1/extras/download?file=$encoded")
                .openConnection() as HttpURLConnection
            conn.setRequestProperty("X-Api-Key", LogConfig.API_KEY)
            conn.connectTimeout = 15_000
            conn.readTimeout = 120_000
            try {
                if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode}")
                conn.inputStream.use { input ->
                    dst.outputStream().use { output ->
                        // Не больше объявленного размера: лишнее — уже не тот файл.
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > item.size) throw IOException("файл больше объявленного (${item.size})")
                            output.write(buf, 0, n)
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }
            if (dst.length() != item.size) {
                throw IOException("размер не совпал: ${dst.length()} != ${item.size}")
            }
            if (!InstallVerifier.sha256(dst).equals(item.sha256, ignoreCase = true)) {
                throw IOException("sha256 не совпал")
            }
            return dst
        } catch (t: Throwable) {
            // Любая ошибка — недокачанный/чужой файл в кэше не оставляем.
            runCatching { dst.delete() }
            throw if (t is IOException) t else IOException(t.message ?: t.javaClass.simpleName, t)
        }
    }

    private const val MAX_APK = 300L * 1024 * 1024

    private fun get(path: String): String {
        if (!LogConfig.ENABLED) throw IOException("сервер не настроен")
        val conn = URL(LogConfig.BASE_URL + path).openConnection() as HttpURLConnection
        conn.setRequestProperty("X-Api-Key", LogConfig.API_KEY)
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        return try {
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode}")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
