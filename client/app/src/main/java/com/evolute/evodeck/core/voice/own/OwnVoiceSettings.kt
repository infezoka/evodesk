package com.evolute.evodeck.core.voice.own

import android.content.Context
import com.evolute.evodeck.core.MediaStarter
import com.evolute.evodeck.core.MusicPackages
import com.evolute.evodeck.core.assist.VoiceEntry
import com.evolute.evodeck.core.wheel.WheelLabels

/**
 * Настройки голоса EvoDeck. Разрешение открывать окна, люк и шторку — прежнее `VoiceConfig.allowOpen`: замок один на все входы, второго,
 * послабее, нет.
 */
data class OwnVoiceSettings(
    /** [MUSIC_YANDEX], [MUSIC_NAVI] или пакет приложения. */
    val music: String = MUSIC_YANDEX,
    /** Адрес словами или «широта, долгота»; пусто — «Дом»/«Работа» из самого Навигатора. */
    val home: String = "",
    val work: String = "",
    /** Сколько ближайших фраз записать в журнал текстом. 0 — фразы в журнал не пишутся. */
    val debugPhrases: Int = 0
) {
    companion object {
        const val MUSIC_YANDEX = "music"
        const val MUSIC_NAVI = "navi"
        const val DEBUG_PHRASES = 10

        private val POINT = Regex("^\\s*(-?\\d{1,2}[.,]\\d+)\\s*[,; ]\\s*(-?\\d{1,3}[.,]\\d+)\\s*$")

        /** «55.75, 37.61» → широта и долгота; прочее — адрес словами. */
        fun point(s: String): Pair<Double, Double>? {
            val m = POINT.find(s) ?: return null
            val lat = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
            val lon = m.groupValues[2].replace(',', '.').toDoubleOrNull() ?: return null
            return if (lat in -90.0..90.0 && lon in -180.0..180.0) lat to lon else null
        }

        /** Пакет, в котором включать музыку. «В навигаторе» важнее настройки. */
        fun musicPackage(setting: String, inNavi: Boolean, yandex: String): String = when {
            inNavi || setting == MUSIC_NAVI -> VoiceEntry.PKG_NAVI
            setting == MUSIC_YANDEX || setting.isBlank() -> yandex
            else -> setting
        }
    }
}

object OwnVoiceStore {
    private const val PREFS = "evodeck_voice_router"
    /** Ключ и значения `music`/`navi` — от прежнего моста: выбор музыки сохраняется. */
    private const val K_MUSIC = "music_target"
    private const val K_HOME = "home"
    private const val K_WORK = "work"
    private const val K_DEBUG = "debug_phrases"
    /** Кто выполняет системные команды: выбирать больше не из кого. */
    private const val K_OLD_SYSTEM = "system_target"

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(ctx: Context): OwnVoiceSettings = prefs(ctx).let {
        OwnVoiceSettings(
            it.getString(K_MUSIC, null)?.takeIf { v -> v.isNotBlank() } ?: OwnVoiceSettings.MUSIC_YANDEX,
            it.getString(K_HOME, "").orEmpty(), it.getString(K_WORK, "").orEmpty(), it.getInt(K_DEBUG, 0)
        )
    }

    fun save(ctx: Context, s: OwnVoiceSettings) = prefs(ctx).edit()
        .putString(K_MUSIC, s.music).putString(K_HOME, s.home.trim()).putString(K_WORK, s.work.trim())
        .putInt(K_DEBUG, s.debugPhrases.coerceAtLeast(0)).remove(K_OLD_SYSTEM).apply()

    fun musicLabel(ctx: Context, music: String): String = when (music) {
        OwnVoiceSettings.MUSIC_YANDEX -> "Яндекс Музыка"
        OwnVoiceSettings.MUSIC_NAVI -> "Яндекс Навигатор"
        else -> WheelLabels.appLabel(ctx, music)
    }

    /** Установленная Яндекс Музыка (Lite первой); ничего нет — имя полной версии, чтобы сказать, чего не хватает. */
    fun yandexPackage(ctx: Context): String =
        MusicPackages.YANDEX_FAMILY.firstOrNull { MediaStarter.isInstalled(ctx, it) } ?: MusicPackages.YANDEX_MUSIC
}
