package com.evolute.evodeck.core.weather

import android.content.Context
import com.evolute.evodeck.scenario.MiniJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Погода без API-ключа: Open-Meteo (`/v1/forecast`) отдаёт текущие условия по координатам.
 *
 * Координаты лежат в `SharedPreferences("weather")` (`lat`, `lon`); по умолчанию Москва.
 * Ответ кэшируется там же на [CACHE_TTL_MS]: пока кэш свежий, сеть не трогаем, а если
 * сеть упала — показываем последний удачный снимок, иначе состояние с текстом ошибки.
 * Разрешения не нужны, кроме обычного INTERNET у приложения.
 */
data class State(
    val tempC: Double?,
    val feelsC: Double?,
    val windKmh: Double?,
    val code: Int?,
    val updatedAt: Long,
    val error: String? = null
)

/** Расшифровка WMO-кода: короткий текст и символ для карточки. */
data class Look(val text: String, val icon: String)

object WeatherClient {

    /** Москва по умолчанию: без геолокации и без разрешений. */
    const val DEFAULT_LAT = 55.75
    const val DEFAULT_LON = 37.62

    /** Свежий кэш читается без сети; 15 минут — компромисс между точностью и трафиком. */
    const val CACHE_TTL_MS = 15 * 60 * 1000L

    private const val PREFS = "weather"
    private const val KEY_LAT = "lat"
    private const val KEY_LON = "lon"
    private const val KEY_CACHE = "cache"
    private const val KEY_CACHE_AT = "cache_at"

    // ---------------------------------------------------------------- координаты

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun lat(ctx: Context): Double =
        prefs(ctx).getString(KEY_LAT, null)?.toDoubleOrNull()?.coerceIn(-90.0, 90.0) ?: DEFAULT_LAT

    fun lon(ctx: Context): Double =
        prefs(ctx).getString(KEY_LON, null)?.toDoubleOrNull()?.coerceIn(-180.0, 180.0) ?: DEFAULT_LON

    /**
     * Меняет точку прогноза. Кэш сбрасывается: данные другого места показывать нельзя.
     * Некорректные координаты зажимаются в допустимый диапазон, а не роняют вызов.
     */
    fun setLocation(ctx: Context, lat: Double, lon: Double) {
        if (lat.isNaN() || lon.isNaN()) return
        prefs(ctx).edit()
            .putString(KEY_LAT, lat.coerceIn(-90.0, 90.0).toString())
            .putString(KEY_LON, lon.coerceIn(-180.0, 180.0).toString())
            .remove(KEY_CACHE)
            .remove(KEY_CACHE_AT)
            .apply()
    }

    /** Адрес запроса: чистый, чтобы его можно было проверить тестом. */
    fun url(lat: Double, lon: Double): String = String.format(
        Locale.US,
        "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f" +
            "&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m&timezone=auto",
        lat,
        lon
    )

    // ---------------------------------------------------------------- разбор

    /**
     * Разбор ответа Open-Meteo. `null` — не JSON, нет блока `current` или нет температуры:
     * такой ответ нельзя ни показать, ни положить в кэш.
     *
     * Разбор идёт [MiniJson]: он без Android-зависимостей, поэтому функция чистая
     * и проверяется обычными JVM-тестами (org.json в unit-тестах — заглушка).
     */
    fun parse(json: String, at: Long = 0L): State? {
        val root = runCatching { MiniJson.parse(json) }.getOrNull() as? Map<*, *> ?: return null
        val cur = root["current"] as? Map<*, *> ?: return null
        val temp = number(cur["temperature_2m"]) ?: return null
        return State(
            tempC = temp,
            feelsC = number(cur["apparent_temperature"]),
            windKmh = number(cur["wind_speed_10m"]),
            code = (cur["weather_code"] as? Number)?.toInt(),
            updatedAt = at,
            error = null
        )
    }

    private fun number(v: Any?): Double? {
        val d = (v as? Number)?.toDouble() ?: return null
        return if (d.isNaN() || d.isInfinite()) null else d
    }

    /** WMO weather code → текст и символ. Неизвестный код показываем как есть. */
    fun describe(code: Int?): Look = when (code) {
        null -> Look("нет данных", "·")
        0 -> Look("Ясно", "☀")
        1 -> Look("Преимущественно ясно", "☀")
        2 -> Look("Переменная облачность", "⛅")
        3 -> Look("Пасмурно", "☁")
        45, 48 -> Look("Туман", "≋")
        51, 53, 55 -> Look("Морось", "☂")
        56, 57 -> Look("Ледяная морось", "☂")
        61, 63, 65 -> Look("Дождь", "☂")
        66, 67 -> Look("Ледяной дождь", "☂")
        71, 73, 75 -> Look("Снег", "❄")
        77 -> Look("Снежная крупа", "❄")
        80, 81, 82 -> Look("Ливень", "☂")
        85, 86 -> Look("Снегопад", "❄")
        95 -> Look("Гроза", "⚡")
        96, 99 -> Look("Гроза с градом", "⚡")
        else -> Look("Код $code", "·")
    }

    /** «+21°» / «-4°» / «0°»: плюс только у положительных; −0.4 даёт «0°», а не «-0°». */
    fun tempText(v: Double): String {
        val r = String.format(Locale.US, "%.0f", v).toLongOrNull() ?: return "—"
        return if (r > 0L) "+$r°" else "$r°"
    }

    /**
     * Снимок свежий: возраст в пределах [ttlMs]. Метка «из будущего» (часы ГУ ушли назад,
     * время синхронизировалось после старта) — не свежая: иначе кэш считался бы свежим,
     * пока часы не догонят метку, и погода не обновлялась бы.
     */
    fun isFresh(updatedAt: Long, now: Long, ttlMs: Long = CACHE_TTL_MS): Boolean =
        updatedAt > 0L && now - updatedAt in 0L..ttlMs

    /** Повтор после ошибки сети/разбора. */
    const val RETRY_MS = 2 * 60_000L

    /** Нижняя граница паузы: не долбить сеть, если снимок вот-вот протухнет. */
    private const val MIN_REFRESH_MS = 30_000L

    /**
     * Через сколько живой карточке перечитать погоду: к концу TTL снимка,
     * после ошибки или без свежего снимка — через [RETRY_MS].
     */
    fun refreshDelayMs(state: State?, now: Long): Long {
        if (state == null || state.error != null || state.tempC == null) return RETRY_MS
        if (!isFresh(state.updatedAt, now)) return RETRY_MS
        return (CACHE_TTL_MS - (now - state.updatedAt)).coerceIn(MIN_REFRESH_MS, CACHE_TTL_MS)
    }

    /** Возраст снимка для подписи «обновлено …». */
    fun ageText(ageMs: Long): String {
        val ms = ageMs.coerceAtLeast(0L)
        val min = ms / 60_000L
        return when {
            ms < 60_000L -> "только что"
            min < 60 -> "$min мин назад"
            min < 24 * 60 -> "${min / 60} ч назад"
            else -> "давно"
        }
    }

    // ---------------------------------------------------------------- кэш + сеть

    /** Последний удачный снимок из prefs; `null` — кэша нет или он битый. */
    fun cached(ctx: Context): State? {
        val p = prefs(ctx)
        val raw = p.getString(KEY_CACHE, null)?.takeIf { it.isNotBlank() } ?: return null
        val at = p.getLong(KEY_CACHE_AT, 0L)
        return parse(raw, at)
    }

    fun clearCache(ctx: Context) {
        prefs(ctx).edit().remove(KEY_CACHE).remove(KEY_CACHE_AT).apply()
    }

    /**
     * Состояние для виджета: IO-поток, сеть с таймаутами, кэш на 15 минут.
     * При ошибке сети отдаём кэш (с пометкой в [State.error]), иначе — пустое состояние с ошибкой.
     */
    suspend fun load(ctx: Context, force: Boolean = false): State = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val hit = cached(ctx)
        if (!force && hit != null && isFresh(hit.updatedAt, now)) return@withContext hit

        try {
            val text = fetch(url(lat(ctx), lon(ctx)))
            val parsed = parse(text, now) ?: throw IOException("непонятный ответ Open-Meteo")
            prefs(ctx).edit()
                .putString(KEY_CACHE, text)
                .putLong(KEY_CACHE_AT, now)
                .apply()
            parsed
        } catch (e: Exception) {
            val reason = e.message?.takeIf { it.isNotBlank() } ?: "нет сети"
            hit?.copy(error = reason) ?: State(
                tempC = null,
                feelsC = null,
                windKmh = null,
                code = null,
                updatedAt = now,
                error = "Погода недоступна: $reason"
            )
        }
    }

    private fun fetch(address: String): String {
        val conn = URL(address).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Accept", "application/json")
        try {
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode}")
            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.size > MAX_BYTES) throw IOException("ответ больше 512 КБ")
            return String(bytes, Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }

    private const val MAX_BYTES = 512 * 1024
}
