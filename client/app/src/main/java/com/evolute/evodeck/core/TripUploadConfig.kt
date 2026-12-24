package com.evolute.evodeck.core

import android.content.Context
import java.net.URL

/**
 * Настройки загрузки статистики поездок (CSV + .stats) на сервер.
 *
 * По умолчанию загрузка выключена и адрес пуст: пользователь сам указывает сервер
 * (logsrv `/v1/logs`, HA, любой HTTPS-приёмник multipart/form-data), заголовок
 * и токен. Только https://. Файлы всегда пишутся локально в `files/trips`; загрузка идёт, когда сервер
 * доступен, иначе файл остаётся в очереди до следующей попытки.
 */
data class TripUploadSettings(
    val enabled: Boolean = false,
    val url: String = DEFAULT_URL,
    val authHeader: String = DEFAULT_HEADER,
    val authValue: String = ""
) {
    companion object {
        /** сервера по умолчанию нет — поездки никуда не уходят, пока его не задали. */
        const val DEFAULT_URL: String = ""
        const val URL_HINT = "https://<ваш-сервер>/v1/logs"
        const val DEFAULT_HEADER = "X-Api-Key"
    }
}

object TripUploadStore {
    private const val PREFS = "trip_upload"

    fun load(ctx: Context): TripUploadSettings {
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return TripUploadSettings(
            enabled = p.getBoolean("enabled", false),
            url = p.getString("url", null)?.trim().orEmpty()
                .ifBlank { TripUploadSettings.DEFAULT_URL },
            authHeader = p.getString("header", null)?.trim().orEmpty()
                .ifBlank { TripUploadSettings.DEFAULT_HEADER },
            authValue = p.getString("value", null) ?: ""
        )
    }

    fun save(ctx: Context, s: TripUploadSettings) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", s.enabled)
            .putString("url", s.url.trim())
            .putString("header", s.authHeader.trim())
            .putString("value", s.authValue.trim())
            .apply()
    }

    /**
     * Проверка URL (чистая, JVM-тесты): только https и непустой хост. http:// при
     * targetSdk ≥ 28 без networkSecurityConfig всё равно отклоняется системой
     * (cleartext запрещён), а токен в открытом виде по сети слать нельзя.
     */
    fun validUrl(raw: String): Boolean = runCatching {
        val u = URL(raw.trim())
        u.protocol == "https" && !u.host.isNullOrBlank()
    }.getOrDefault(false)
}
