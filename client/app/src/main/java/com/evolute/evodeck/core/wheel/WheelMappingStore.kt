package com.evolute.evodeck.core.wheel

import android.content.Context

/**
 * Хранение мапинга в SharedPreferences (`evodeck_wheel`, тот же файл, что и
 * настройка голоса). Формат — [WheelMappingCodec], поэтому логика проверяется
 * на JVM без Android.
 */
class WheelMappingStore(context: Context) {

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(WheelVoice.PREFS, Context.MODE_PRIVATE)

    /** Сохранённые переопределения поверх умолчаний. */
    fun load(): WheelMapping {
        val text = prefs.getString(KEY_MAPPING, null)
        return if (text.isNullOrBlank()) WheelDefaults.mapping()
        else WheelMappingCodec.decode(text)
    }

    /** Сохранить и обновить список перехватываемых кодов у агента (в фоне). */
    fun save(mapping: WheelMapping) {
        prefs.edit().putString(KEY_MAPPING, WheelMappingCodec.encode(mapping)).commit()
        WheelAgentSync.syncAsync(app)
    }

    /** Удалить сохранённое: следующий [load] вернёт умолчания. */
    fun reset(): WheelMapping {
        prefs.edit().remove(KEY_MAPPING).commit()
        WheelAgentSync.syncAsync(app)
        return WheelDefaults.mapping()
    }

    fun isDefault(): Boolean = load().isDefault()

    /**
     * Один раз назначить долгое и двойное на кнопку голоса ([WheelDefaults.seedVoice]). Пока голос у
     * штатного помощника, ничего не происходит и попытка не тратится: сработает при смене получателя.
     */
    @Synchronized
    fun seedVoice() {
        if (prefs.getBoolean(KEY_SEEDED, false) || WheelVoice.target(app) == WheelVoice.TARGET_SYSTEM) return
        val next = WheelDefaults.seedVoice(load(), WheelVoice.target(app))
        prefs.edit().putBoolean(KEY_SEEDED, true).commit()
        if (next == null) return
        save(next)
        WheelLog.add(
            "голос 231: долгое — ${WheelLabels.describe(app, next.binding(WheelKeys.KEY_VOICE, WheelGesture.LONG))}, " +
                "двойное — ${WheelLabels.describe(app, next.binding(WheelKeys.KEY_VOICE, WheelGesture.DOUBLE))}; " +
                "изменить — «Кнопки руля»"
        )
    }

    companion object {
        const val KEY_MAPPING = "mapping_v1"
        private const val KEY_SEEDED = "voice_gestures_seeded"
    }
}
