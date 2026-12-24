package com.evolute.sleepfix

import android.content.Context

/**
 * Настройки SleepFix: SharedPreferences("sleepfix"). Одно значение — тумблер
 * «Автозапуск при загрузке».
 *
 * Тумблер управляет только автоматическим выполнением исправления после загрузки головного
 * устройства (отмена задания 808 и обрезка по возрасту). Экран приложение не открывает.
 * По умолчанию включён: исправление работает сразу после установки, без действий
 * пользователя. Выключенный — исправление запускается кнопкой на экране.
 */
class Settings(ctx: Context) {

    private val prefs = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** «Автозапуск при загрузке»: выполнять исправление автоматически после загрузки ГУ. */
    var autostart: Boolean
        get() = autostartFrom(if (prefs.contains(KEY_AUTOSTART)) prefs.getBoolean(KEY_AUTOSTART, DEFAULT_AUTOSTART) else null)
        set(value) = prefs.edit().putBoolean(KEY_AUTOSTART, value).apply()

    companion object {
        const val FILE = "sleepfix"
        const val KEY_AUTOSTART = "autostart"

        /** Нет сохранённого значения (свежая установка) — по умолчанию включено. */
        fun autostartFrom(stored: Boolean?): Boolean = stored ?: DEFAULT_AUTOSTART

        const val DEFAULT_AUTOSTART = true
    }
}
