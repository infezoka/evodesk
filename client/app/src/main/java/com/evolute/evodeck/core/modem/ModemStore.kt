package com.evolute.evodeck.core.modem

import android.content.Context

/** Хранение настроек USB-модема: глобальный выключатель и профили по ключу модема. */
object ModemStore {

    const val FEATURE_ID = "modem"
    const val SETTINGS_ID = "modem_settings"
    const val MESSAGES_ID = "modem_messages"
    const val ENABLED_KEY = "f_$FEATURE_ID"
    const val FEATURES = "features"
    const val CONFIG_PATH = "/data/local/tmp/evodeck/priv/modem.conf"
    const val PROFILE_DIR = "/data/local/tmp/evodeck/priv/modem-profiles"
    const val STATE_PATH = "/data/local/tmp/evodeck/modem.state"

    fun isEnabled(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(FEATURES, Context.MODE_PRIVATE)
            .getBoolean(ENABLED_KEY, false)

    fun setEnabledPref(ctx: Context, enabled: Boolean) {
        ctx.applicationContext.getSharedPreferences(FEATURES, Context.MODE_PRIVATE)
            .edit().putBoolean(ENABLED_KEY, enabled).apply()
    }

    fun normalizeKey(raw: String?): String =
        raw.orEmpty().trim().lowercase().replace(Regex("[^a-z0-9_.-]"), "_")

    private fun profileName(key: String): String = "modem_profile_$key"

    /** Профиль текущего модема; без ключа или без сохранённого профиля — «Автоматически». */
    fun load(ctx: Context, key: String?): ModemSettings {
        val enabled = isEnabled(ctx)
        val k = normalizeKey(key)
        if (k.isEmpty()) return ModemSettings(enabled = enabled)
        val p = ctx.applicationContext.getSharedPreferences(profileName(k), Context.MODE_PRIVATE)
        if (!p.getBoolean("configured", false)) return ModemSettings(enabled = enabled)
        return ModemSettings(
            enabled = enabled,
            apnMode = ApnMode.fromKey(p.getString("apn_mode", "auto")),
            apn = p.getString("apn", "").orEmpty(),
            user = p.getString("user", "").orEmpty(),
            pass = p.getString("pass", "").orEmpty(),
            dial = p.getString("dial", "*99#").orEmpty().ifEmpty { "*99#" },
            type = ModemType.fromKey(p.getString("type", "auto"))
        ).sanitized()
    }

    fun hasProfile(ctx: Context, key: String?): Boolean {
        val k = normalizeKey(key)
        if (k.isEmpty()) return false
        return ctx.applicationContext.getSharedPreferences(profileName(k), Context.MODE_PRIVATE)
            .getBoolean("configured", false)
    }

    fun clearProfile(ctx: Context, key: String?) {
        val k = normalizeKey(key)
        if (k.isEmpty()) return
        ctx.applicationContext.getSharedPreferences(profileName(k), Context.MODE_PRIVATE)
            .edit().clear().apply()
    }

    /** Сохраняет настройки только для указанного ключа модема. */
    fun save(ctx: Context, key: String?, settings: ModemSettings) {
        val s = settings.sanitized()
        setEnabledPref(ctx, s.enabled)
        val k = normalizeKey(key)
        if (k.isEmpty()) return
        ctx.applicationContext.getSharedPreferences(profileName(k), Context.MODE_PRIVATE)
            .edit()
            .putBoolean("configured", true)
            .putString("apn_mode", s.apnMode.key)
            .putString("apn", s.apn)
            .putString("user", s.user)
            .putString("pass", s.pass)
            .putString("dial", s.dial)
            .putString("type", s.type.key)
            .apply()
    }

    fun toConfigText(settings: ModemSettings): String =
        "enabled=${if (settings.enabled) 1 else 0}\n"

    fun toProfileText(settings: ModemSettings): String {
        val s = settings.sanitized()
        return buildString {
            appendLine("apn_mode=${s.apnMode.key}")
            appendLine("apn=${s.apn}")
            appendLine("user=${s.user}")
            appendLine("pass=${s.pass}")
            appendLine("dial=${s.dial}")
            appendLine("type=${s.type.key}")
        }
    }

    fun profilePath(key: String): String? {
        val k = normalizeKey(key)
        return if (k.isEmpty()) null else "$PROFILE_DIR/$k.conf"
    }

    fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
