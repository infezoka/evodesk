package com.evolute.evodeck.core.modem

import android.content.Context

/** Хранение общих настроек USB-модема и формирование shell-команд конфига/состояния. */
object ModemStore {

    const val FEATURE_ID = "modem"
    const val SETTINGS_ID = "modem_settings"
    const val MESSAGES_ID = "modem_messages"
    const val ENABLED_KEY = "f_$FEATURE_ID"
    const val PREFS = "modem"
    const val FEATURES = "features"
    const val CONFIG_PATH = "/data/local/tmp/evodeck/run/modem.conf"
    const val STATE_PATH = "/data/local/tmp/evodeck/modem.state"

    fun isEnabled(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(FEATURES, Context.MODE_PRIVATE)
            .getBoolean(ENABLED_KEY, false)

    fun setEnabledPref(ctx: Context, enabled: Boolean) {
        ctx.applicationContext.getSharedPreferences(FEATURES, Context.MODE_PRIVATE)
            .edit().putBoolean(ENABLED_KEY, enabled).apply()
    }

    fun load(ctx: Context): ModemSettings {
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ModemSettings(
            enabled = isEnabled(ctx),
            apnMode = ApnMode.fromKey(p.getString("apn_mode", "auto")),
            apn = p.getString("apn", "").orEmpty(),
            user = p.getString("user", "").orEmpty(),
            pass = p.getString("pass", "").orEmpty(),
            dial = p.getString("dial", "*99#").orEmpty().ifEmpty { "*99#" },
            type = ModemType.fromKey(p.getString("type", "auto"))
        ).sanitized()
    }

    fun save(ctx: Context, settings: ModemSettings) {
        val s = settings.sanitized()
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("apn_mode", s.apnMode.key)
            .putString("apn", s.apn)
            .putString("user", s.user)
            .putString("pass", s.pass)
            .putString("dial", s.dial)
            .putString("type", s.type.key)
            .apply()
        setEnabledPref(ctx, s.enabled)
    }

    fun toConfigText(settings: ModemSettings): String {
        val s = settings.sanitized()
        return buildString {
            appendLine("enabled=${if (s.enabled) 1 else 0}")
            appendLine("apn_mode=${s.apnMode.key}")
            appendLine("apn=${s.apn}")
            appendLine("user=${s.user}")
            appendLine("pass=${s.pass}")
            appendLine("dial=${s.dial}")
            appendLine("type=${s.type.key}")
        }
    }

    fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** Запись конфига в /data/local/tmp/evodeck/run/modem.conf с правами 600 (там логин/пароль). */
    fun writeConfigCommand(settings: ModemSettings): String {
        val s = settings.sanitized()
        val pairs = listOf(
            "enabled" to (if (s.enabled) "1" else "0"),
            "apn_mode" to s.apnMode.key,
            "apn" to s.apn,
            "user" to s.user,
            "pass" to s.pass,
            "dial" to s.dial,
            "type" to s.type.key
        )
        val body = pairs.joinToString(" ") { "${shellQuote(it.first)}=${shellQuote(it.second)}" }
        return "mkdir -p /data/local/tmp/evodeck/run; " +
            "t=\$(mktemp /data/local/tmp/evodeck/run/.modem.conf.XXXXXX) || exit 1; " +
            "umask 077; printf '%s\\n' $body > \"\$t\" && chmod 600 \"\$t\" && mv -f \"\$t\" $CONFIG_PATH"
    }
}
