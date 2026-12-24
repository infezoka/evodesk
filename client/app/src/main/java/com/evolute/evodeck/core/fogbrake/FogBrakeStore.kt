package com.evolute.evodeck.core.fogbrake

import android.content.Context
import android.content.Intent
import android.os.Process

/**
 * Настройки и служебное состояние «стоп-сигнала из задних ПТФ».
 * EULA хранится отдельно: без явного согласия автоматика не включается.
 *
 * Хранение — файлы в `filesDir` ([FogBrakeFiles]), общие для UI и `:cluster`
 * (раньше SharedPreferences: раздельные кэши процессов возвращали выключенный
 * пользователем `master`). Любая смена настроек/EULA рассылает
 * [ACTION_CHANGED] внутри пакета — [FogBrakeRuntime] в другом процессе
 * перечитывает файл и применяет (вызывать что-то дополнительно не нужно).
 */
class FogBrakeStore(context: Context) {
    private val app = context.applicationContext
    private val files = FogBrakeFiles(app.filesDir)

    init {
        migrateOnce()
    }

    fun get(): FogBrakeSettings = files.settings()

    fun set(s: FogBrakeSettings) {
        files.setSettings(s)
        notifyChanged()
    }

    var eulaAccepted: Boolean
        get() = files.eulaAccepted()
        set(value) {
            files.setEulaAccepted(value)
            notifyChanged()
        }

    /** Последняя команда, которую отправила автоматика (для возврата после сбоя). */
    var lastCommandOn: Boolean
        get() = files.lastCommandOn()
        set(value) = files.setLastCommand(on = value)

    var lastCommandAt: Long
        get() = files.lastCommandAt()
        set(value) = files.setLastCommand(at = value)

    private fun migrateOnce() {
        if (files.hasSettings()) return
        runCatching {
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            files.migrateIfMissing(
                prefs.getString(KEY_SETTINGS, null),
                prefs.getBoolean(KEY_EULA, false),
                prefs.getBoolean(KEY_LAST_ON, false),
                prefs.getLong(KEY_LAST_AT, 0L)
            )
        }
    }

    private fun notifyChanged() {
        runCatching {
            app.sendBroadcast(
                Intent(ACTION_CHANGED)
                    .setPackage(app.packageName)
                    .putExtra(EXTRA_PID, Process.myPid())
            )
        }
    }

    companion object {
        /** Старое имя SharedPreferences — только для однократной миграции. */
        const val PREFS = "evodeck_fogbrake"
        const val ACTION_CHANGED = "com.evolute.evodeck.action.FOGBRAKE_SETTINGS_CHANGED"
        const val EXTRA_PID = "pid"
        private const val KEY_SETTINGS = "settings"
        private const val KEY_EULA = "eula_accepted"
        private const val KEY_LAST_ON = "last_command_on"
        private const val KEY_LAST_AT = "last_command_at"
    }
}
