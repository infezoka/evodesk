package com.evolute.evodeck.core.navi

/**
 * Кнопка голосового поиска/Алисы в окне Яндекс Навигатора.
 *
 * Голый deep link `yandexnavi://ask_alice` не запускает микрофон (проверено по разбору Navigator 29.8.1:
 * он открывает панель Алисы или приложение, но слушание выключается). Рабочий путь — нажать видимый
 * элемент `navi_service_open_voice_search` (карта) или `guidance_open_voice_search` (ведение по маршруту)
 * через AccessibilityService. В версии 31.1.3 id/описание могут отличаться, поэтому ищем также любые
 * id с `voice`+`search`/`alice`/`mic` и описание «Голосовой поиск»/«Алиса»; клик — только по видимому
 * и включённому узлу пакета Навигатора. Описание с «Алиса» внутри другого текста не подходит: так подписаны и места на карте.
 */
object NaviVoiceControl {
    const val PKG = "ru.yandex.yandexnavi"
    val IDS = listOf(
        "control_voice_search_image",
        "navi_service_open_voice_search",
        "guidance_open_voice_search"
    )

    /** Имя ресурса без `pkg:id/` или описание кнопки. */
    fun matches(viewId: String?, contentDescription: String?): Boolean {
        val id = viewId?.trim()?.substringAfterLast('/')?.lowercase().orEmpty()
        if (id in IDS) return true
        if (id.endsWith("_open_voice_search")) return true
        if (id.contains("voice") && (id.contains("search") || id.contains("alice") ||
                id.contains("assist") || id.contains("mic"))) return true
        if (id.contains("alice") && (id.contains("button") || id.contains("btn"))) return true
        val d = contentDescription?.trim()?.lowercase().orEmpty()
        if (d.isEmpty()) return false
        return d == "алиса" || d == "alice" || d in CALL_ALICE || d.contains("голосовой поиск") || d.contains("voice search")
    }

    private val CALL_ALICE = setOf("спросить алису", "позвать алису", "вызвать алису", "открыть алису", "голосовой помощник алиса")

    /** Родитель — та же кнопка с полями, а не панель, в которой она стоит: немного больше значка либо не вытянут и не больше четырёх значков. */
    fun sameButton(w: Int, h: Int, parentW: Int, parentH: Int): Boolean {
        if (w <= 0 || h <= 0 || parentW <= 0 || parentH <= 0) return false
        if (parentW.toLong() * parentH <= 4L * w * h) return true
        return maxOf(parentW, parentH) <= 2 * minOf(parentW, parentH) && parentW <= 4 * w && parentH <= 4 * h
    }
}
