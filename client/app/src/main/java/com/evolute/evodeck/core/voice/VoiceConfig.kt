package com.evolute.evodeck.core.voice

import android.content.Context

data class VoiceSettings(
    val enabled: Boolean = false,
    val baseUrl: String = "",
    val siteId: String = "",
    val deviceToken: String = "",
    /** Second local lock for CONFIRM commands (open windows/sunroof). */
    val allowOpen: Boolean = false
)

/**
 * Per-install voice-bridge settings. Every car/HA pair is its own site on the
 * relay server, so two users never share tokens or queues.
 */
object VoiceConfig {
    private const val PREFS = "voice_bridge"
    private const val K_ENABLED = "enabled"
    private const val K_BASE = "base_url"
    private const val K_SITE = "site_id"
    private const val K_TOKEN = "device_token"
    private const val K_ALLOW_OPEN = "allow_open"

    fun load(ctx: Context): VoiceSettings {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return VoiceSettings(
            enabled = p.getBoolean(K_ENABLED, false),
            baseUrl = p.getString(K_BASE, "") ?: "",
            siteId = p.getString(K_SITE, "") ?: "",
            deviceToken = p.getString(K_TOKEN, "") ?: "",
            allowOpen = p.getBoolean(K_ALLOW_OPEN, false)
        )
    }

    fun save(ctx: Context, value: VoiceSettings) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(K_ENABLED, value.enabled)
            .putString(K_BASE, value.baseUrl.trim())
            .putString(K_SITE, value.siteId.trim())
            .putString(K_TOKEN, value.deviceToken.trim())
            .putBoolean(K_ALLOW_OPEN, value.allowOpen)
            .apply()
    }

    fun effectiveBaseUrl(value: VoiceSettings): String =
        value.baseUrl.trim().trimEnd('/')

    fun isConfigured(ctx: Context): Boolean {
        val s = load(ctx)
        // сервер обязателен: дефолтного адреса нет.
        return s.enabled && s.baseUrl.trim().startsWith("http") &&
            s.siteId.isNotBlank() && s.deviceToken.isNotBlank()
    }
}
