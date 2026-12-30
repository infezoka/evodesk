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
        com.evolute.evodeck.core.MuteVoiceBridge.refreshAsync(app)
    }

    /** Удалить сохранённое: следующий [load] вернёт умолчания. */
    fun reset(): WheelMapping {
        prefs.edit().remove(KEY_MAPPING).commit()
        WheelAgentSync.syncAsync(app)
        com.evolute.evodeck.core.MuteVoiceBridge.refreshAsync(app)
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
        val now = load()
        val next = WheelDefaults.seedVoice(now, WheelVoice.target(app))
        prefs.edit().putBoolean(KEY_SEEDED, true)
            .putString(KEY_AUTO, if (next == null) "" else WheelDefaults.seedable(now).joinToString(",") { it.name }).commit()
        if (next == null) return
        save(next)
        WheelLog.add(
            "голос 231: долгое — ${WheelLabels.describe(app, next.binding(WheelKeys.KEY_VOICE, WheelGesture.LONG))}, " +
                "двойное — ${WheelLabels.describe(app, next.binding(WheelKeys.KEY_VOICE, WheelGesture.DOUBLE))}; " +
                "изменить — «Кнопки руля»"
        )
    }

    /**
     * Получателя сменили руками. Голос отдан другому — [seedVoice]; вернули штатному — снять то, что назначил он. После этого
     * смена получателя назначит их снова.
     */
    @Synchronized
    fun targetChanged() {
        if (WheelVoice.target(app) != WheelVoice.TARGET_SYSTEM) return seedVoice()
        if (!prefs.getBoolean(KEY_SEEDED, false)) return
        val next = WheelDefaults.unseedVoice(load(), auto()) ?: return
        prefs.edit().remove(KEY_SEEDED).remove(KEY_AUTO).commit()
        save(next)
        WheelLog.add("голос 231: долгое и двойное, которые EvoDeck назначил сам для другого получателя, сняты — кнопка целиком у штатного помощника; назначить свои — «Кнопки руля»")
    }

    /** Жест назначили в редакторе: даже если действие то же, теперь это выбор человека. */
    @Synchronized
    fun assignedByUser(keyCode: Int, gesture: WheelGesture) {
        if (keyCode != WheelKeys.KEY_VOICE || !prefs.getBoolean(KEY_SEEDED, false)) return
        prefs.edit().putString(KEY_AUTO, (auto() - gesture).joinToString(",") { it.name }).commit()
    }

    /** До 1.138 авторство не записывали: считаем своими оба, [WheelDefaults.unseedVoice] снимет только неизменённые. */
    private fun auto(): Set<WheelGesture> = when (val s = prefs.getString(KEY_AUTO, null)) {
        null -> setOf(WheelGesture.LONG, WheelGesture.DOUBLE)
        else -> WheelGesture.entries.filterTo(LinkedHashSet()) { it.name in s.split(',') }
    }

    companion object {
        const val KEY_MAPPING = "mapping_v1"
        private const val KEY_SEEDED = "voice_gestures_seeded"
        private const val KEY_AUTO = "voice_gestures_auto"
    }
}
