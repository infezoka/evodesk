package com.evolute.fogbrake

import android.content.Context
import com.evolute.fogbrake.engine.FogBrakeSettings

class Settings(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(): FogBrakeSettings = FogBrakeSettings.decode(prefs.getString(KEY_SETTINGS, null))

    fun set(s: FogBrakeSettings) {
        prefs.edit().putString(KEY_SETTINGS, FogBrakeSettings.encode(s)).apply()
    }

    /**
     * Согласие с текущей редакцией соглашения.
     *
     * Версия хранится числом: когда текст меняется (например, добавлено предупреждение
     * о принудительном ближнем свете), [EULA_VERSION] поднимается и соглашение
     * показывается заново — иначе новые риски остались бы непринятыми молча.
     */
    var eulaAccepted: Boolean
        get() = prefs.getInt(KEY_EULA_VERSION, 0) >= EULA_VERSION
        set(value) = prefs.edit()
            .putInt(KEY_EULA_VERSION, if (value) EULA_VERSION else 0)
            .apply()

    var lastCommandOn: Boolean
        get() = prefs.getBoolean(KEY_LAST_ON, false)
        set(value) = prefs.edit().putBoolean(KEY_LAST_ON, value).apply()

    /**
     * Режим света, который принудительный ближний подменил и который нужно вернуть
     * (1 = OFF, 3 = AUTO); 0 — ничего не должны.
     *
     * Хранится на диск намеренно: если процесс упадёт или ГУ перезагрузится посреди
     * поездки, автоматика после старта узнает про долг и вернёт прежний режим.
     */
    var beamRestoreMode: Int
        get() = prefs.getInt(KEY_BEAM_RESTORE, 0)
        set(value) = prefs.edit().putInt(KEY_BEAM_RESTORE, value).apply()

    /** true, если поездка, начатая прошлым запуском, ещё не закончилась. */
    var tripActive: Boolean
        get() = prefs.getBoolean(KEY_TRIP_ACTIVE, false)
        set(value) = prefs.edit().putBoolean(KEY_TRIP_ACTIVE, value).apply()

    var lastCommandAt: Long
        get() = prefs.getLong(KEY_LAST_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_AT, value).apply()

    /** Длительность теста лампы, 1…30 с. */
    var testPulseSec: Int
        get() = prefs.getInt(KEY_TEST_SEC, 1).coerceIn(1, 30)
        set(value) = prefs.edit().putInt(KEY_TEST_SEC, value.coerceIn(1, 30)).apply()

    /**
     * Поднимать автоматику после перезагрузки ГУ.
     *
     * Default changed to true in 1.2.8: a missing key used to mean "off", so a
     * reboot silently left the service down until MainActivity was opened.
     * An explicit user choice (false) is still respected.
     */
    var autostart: Boolean
        get() = prefs.getBoolean(KEY_AUTOSTART, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTOSTART, value).apply()

    companion object {
        const val PREFS = "fogbrake"

        /** Текущая редакция соглашения. Поднимайте при изменении текста рисков. */
        const val EULA_VERSION = 2

        private const val KEY_SETTINGS = "settings"
        private const val KEY_EULA_VERSION = "eula_version"
        private const val KEY_LAST_ON = "last_command_on"
        private const val KEY_LAST_AT = "last_command_at"
        private const val KEY_BEAM_RESTORE = "beam_restore_mode"
        private const val KEY_TRIP_ACTIVE = "trip_active"
        private const val KEY_TEST_SEC = "test_pulse_sec"
        private const val KEY_AUTOSTART = "autostart"
    }
}
