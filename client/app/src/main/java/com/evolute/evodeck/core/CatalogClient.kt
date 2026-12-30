package com.evolute.evodeck.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class CatalogSource(val name: String, val url: String)

data class CatalogApp(
    val name: String,
    val pkg: String,
    val version: String,
    val url: String,
    val desc: String,
    val about: String,
    val whatsNew: String,
    val updated: String,
    val company: String
)

data class CatalogInfo(val name: String, val apps: List<CatalogApp>)

/** Фильтр списка каталога: всё, только установленное, только доступные обновления. */
enum class CatalogFilter(val label: String) {
    ALL("Все"),
    INSTALLED("Установленные"),
    UPDATES("Обновления")
}

/**
 * Чистый фильтр каталога. [installed] — версия на ГУ (`null` — пакет не установлен).
 * UPDATES: пакет установлен, версия в каталоге новее; INSTALLED: пакет есть.
 */
fun filter(apps: List<CatalogApp>, installed: Map<String, String?>, filter: CatalogFilter): List<CatalogApp> =
    when (filter) {
        CatalogFilter.ALL -> apps
        CatalogFilter.INSTALLED -> apps.filter { installed[it.pkg] != null }
        CatalogFilter.UPDATES -> apps.filter { app ->
            val current = installed[app.pkg]
            current != null && app.version.isNotBlank() && versionCompare(app.version, current) > 0
        }
    }

/** Числовое сравнение версий по сегментам; нечисловые хвосты игнорируются. */
fun versionCompare(a: String, b: String): Int {
    fun parts(v: String): List<Long> =
        v.split(Regex("[^0-9]+")).mapNotNull { it.toLongOrNull() }
    val pa = parts(a)
    val pb = parts(b)
    val n = maxOf(pa.size, pb.size)
    for (i in 0 until n) {
        val x = pa.getOrElse(i) { 0L }
        val y = pb.getOrElse(i) { 0L }
        if (x != y) return if (x > y) 1 else -1
    }
    return 0
}

/**
 * Кэш свежий: возраст в пределах [ttlMs]. Файл «из будущего» (часы ГУ ушли назад после
 * синхронизации) — не свежий: зажатый в 0 возраст держал бы старый каталог до тех пор,
 * пока часы не догонят mtime, а принудительного обновления в UI нет.
 */
internal fun cacheFresh(ageMs: Long?, ttlMs: Long): Boolean = ageMs != null && ageMs in 0L..ttlMs

/** Прочитать поток не больше [max] байт; null — данных больше лимита. */
internal fun readLimited(input: java.io.InputStream, max: Int): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    while (true) {
        val n = input.read(buf)
        if (n < 0) return out.toByteArray()
        if (out.size() + n > max) return null
        out.write(buf, 0, n)
    }
}

/**
 * Каталог приложений: индекс каталогов + JSON приложений (формат — docs/CATALOG.md).
 * Ничего не устанавливает сам — только отдаёт данные, установка идёт через
 * существующий InstallVerifier + AdbShell.installApk.
 */
object CatalogClient {

    /** Встроенного индекса нет: каталоги добавляет пользователь (ссылка https://). */
    const val INDEX = ""

    /** Свежий кэш читается без сети: каталог обновляется нечасто, лишний трафик не нужен. */
    const val CACHE_TTL_MS = 6 * 60 * 60 * 1000L
    /** Насколько старый кэш ещё можно показать, если сеть недоступна. */
    const val STALE_MAX_MS = 24 * 60 * 60 * 1000L

    private const val PREFS = "evodeck_catalogs"
    private const val KEY_URLS = "urls"
    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val MAX_APPS = 500
    private const val CACHE_PREFIX = "catalog-"
    private const val CACHE_EXT = ".json"

    /** Одобренный индекс + каталоги, добавленные пользователем. */
    fun sources(ctx: Context): List<CatalogSource> {
        val builtin = if (INDEX.isBlank()) emptyList<CatalogSource>() else runCatching {
            val arr = JSONArray(fetch(INDEX))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val url = o.optString("url").trim()
                if (!url.startsWith("https://")) return@mapNotNull null
                CatalogSource(o.optString("name").ifBlank { url }, url)
            }
        }.getOrDefault(emptyList())
        return (builtin + loadUser(ctx)).distinctBy { it.url }
    }

    /** Проверяет JSON и сохраняет пользовательский каталог. */
    fun addSource(ctx: Context, url: String): CatalogSource {
        val clean = url.trim()
        if (!clean.startsWith("https://")) throw IOException("нужна ссылка https://")
        val info = catalog(ctx, clean)
        val source = CatalogSource(info.name, clean)
        val list = (loadUser(ctx).filter { it.url != clean } + source)
        saveUser(ctx, list)
        return source
    }

    fun removeSource(ctx: Context, url: String) {
        saveUser(ctx, loadUser(ctx).filter { it.url != url })
    }

    private fun loadUser(ctx: Context): List<CatalogSource> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_URLS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val url = o.optString("url").trim()
                if (!url.startsWith("https://")) return@mapNotNull null
                CatalogSource(o.optString("name").ifBlank { url }, url)
            }
        }.getOrDefault(emptyList())
    }

    private fun saveUser(ctx: Context, list: List<CatalogSource>) {
        val arr = JSONArray()
        list.distinctBy { it.url }.forEach { s ->
            arr.put(JSONObject().put("name", s.name).put("url", s.url))
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_URLS, arr.toString()).apply()
    }

    fun catalog(ctx: Context, url: String, force: Boolean = false): CatalogInfo {
        val text = fetchCached(ctx, url, force)
        val o = JSONObject(text)
        val arr = o.optJSONArray("apps") ?: JSONArray()
        val apps = (0 until minOf(arr.length(), MAX_APPS)).mapNotNull { i ->
            val a = arr.optJSONObject(i) ?: return@mapNotNull null
            val apk = a.optString("url").trim()
            if (!apk.startsWith("https://")) return@mapNotNull null
            CatalogApp(
                name = a.optString("name").ifBlank { a.optString("pkg") },
                pkg = a.optString("pkg"),
                version = a.optString("version"),
                url = apk,
                desc = a.optString("desc"),
                about = a.optString("about").ifBlank { a.optString("desc") },
                whatsNew = a.optString("whatsNew"),
                updated = a.optString("updated"),
                company = a.optString("company")
            )
        }
        return CatalogInfo(o.optString("name").ifBlank { "Каталог" }, apps)
    }

    fun installedVersion(ctx: Context, pkg: String): String? =
        if (pkg.isBlank()) null
        else runCatching { ctx.packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull()

    /** Возраст кэша каталога в миллисекундах; `null` — кэша нет. */
    fun ageMs(ctx: Context, url: String): Long? {
        val file = cacheFile(ctx, url)
        if (!file.exists()) return null
        return (System.currentTimeMillis() - file.lastModified()).coerceAtLeast(0L)
    }

    /** Удаляет кэш одного каталога или всех сразу (`url = null`). */
    fun clearCache(ctx: Context, url: String? = null) {
        if (url != null) {
            runCatching { cacheFile(ctx, url).delete() }
            return
        }
        runCatching {
            ctx.filesDir.listFiles { f -> f.name.startsWith(CACHE_PREFIX) && f.name.endsWith(CACHE_EXT) }
                ?.forEach { it.delete() }
        }
    }

    /**
     * Сеть с запасным вариантом: свежий кэш (до [CACHE_TTL_MS]) читается без запроса,
     * при `force` — всегда сеть. Если сеть упала, показываем кэш не старше
     * [STALE_MAX_MS], иначе пробрасываем ошибку.
     */
    private fun fetchCached(ctx: Context, url: String, force: Boolean): String {
        val file = cacheFile(ctx, url)
        if (!force) {
            val cached = readCache(file)
            // Сырой возраст, без зажима в 0, как у ageMs(): метка «из будущего» не свежая.
            val age = if (file.exists()) System.currentTimeMillis() - file.lastModified() else null
            if (cached != null && cacheFresh(age, CACHE_TTL_MS)) return cached
        }
        return try {
            val text = fetch(url)
            // Не кэшируем HTML captive portal/битый JSON: иначе 6 часов отдаём мусор.
            JSONObject(text)
            val tmp = File(file.path + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
            text
        } catch (e: IOException) {
            val cached = readCache(file)
            val age = ageMs(ctx, url)
            if (cached != null && age != null && age <= STALE_MAX_MS) cached else throw e
        }
    }

    private fun readCache(file: File): String? =
        runCatching { file.takeIf { it.exists() }?.readText() }.getOrNull()
            ?.takeIf { it.isNotBlank() && runCatching { JSONObject(it) }.isSuccess }

    private fun cacheFile(ctx: Context, url: String): File =
        File(ctx.filesDir, "$CACHE_PREFIX${Integer.toHexString(url.hashCode())}$CACHE_EXT")

    private fun fetch(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 20_000
        conn.instanceFollowRedirects = true
        try {
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode}")
            if (conn.contentLengthLong > MAX_BYTES) throw IOException("каталог больше 2 МБ")
            // Читаем не больше лимита: readBytes() целиком тянул бы в память ответ любого размера.
            val bytes = conn.inputStream.use { readLimited(it, MAX_BYTES) }
                ?: throw IOException("каталог больше 2 МБ")
            return String(bytes, Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }
}
