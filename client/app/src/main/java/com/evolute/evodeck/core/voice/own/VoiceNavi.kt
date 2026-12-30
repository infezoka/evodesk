package com.evolute.evodeck.core.voice.own

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import com.evolute.evodeck.core.MediaStarter
import com.evolute.evodeck.core.assist.VoiceEntry
import java.util.Locale

/**
 * Яндекс Навигатор. Ссылки — из документации Яндекса (`map_search`, `build_route_on_map`); приняла ли их установленная версия, видно только
 * по экрану, поэтому итог сверяем с окном Навигатора. Не приняла — ищем руками: кнопка «Поиск», текст в поле.
 */
class VoiceNavi(private val app: Context, private val stop: () -> Boolean, private val log: (String) -> Unit) {

    companion object {
        const val PKG = VoiceEntry.PKG_NAVI
        private const val LINK_MS = 6_000L
        private const val STEP_MS = 5_000L
        /** Только надпись целиком: «Маршрут» на карточке места. «Поехали» остаётся за водителем. */
        val ROUTE_LABELS = setOf("маршрут", "построить маршрут", "проложить маршрут", "маршруты")

        fun searchUri(query: String): String = "yandexnavi://map_search?text=" + java.net.URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        fun routeUri(p: Pair<Double, Double>): String =
            String.format(Locale.ROOT, "yandexnavi://build_route_on_map?lat_to=%.6f&lon_to=%.6f", p.first, p.second)
    }

    private val hand = ScreenHand(PKG, stop)

    private fun missing(): Outcome? =
        if (MediaStarter.isInstalled(app, PKG)) null else Outcome(false, "Яндекс Навигатор не установлен")

    private fun start(i: Intent?): String? {
        i ?: return "нет экрана запуска"
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { app.startActivity(i) }.exceptionOrNull()?.let { it.javaClass.simpleName }
    }

    private fun link(uri: String): String? = start(Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(PKG))

    fun open(): Outcome = missing() ?: start(app.packageManager.getLaunchIntentForPackage(PKG)).let { why ->
        when {
            why != null -> Outcome(false, "Навигатор не открылся ($why)")
            !ScreenHand.ready || hand.shown(STEP_MS) -> Outcome(true, "Навигатор открыт")
            else -> Outcome(false, "Навигатор не появился на экране")
        }
    }

    fun search(query: String, route: Boolean): Outcome {
        missing()?.let { return it }
        val refused = link(searchUri(query))
        if (!ScreenHand.ready) {
            return if (refused != null) Outcome(false, "Навигатор не открылся ($refused)")
            else Outcome(true, "Навигатор: $query", "ссылка поиска отправлена; проверить нельзя — ${ScreenHand.NO_ACCESS}")
        }
        fun visible(ms: Long) = hand.wait(ms) { root -> hand.nodes(root).firstOrNull { ScreenPick.matches(hand.label(it), query) } } != null
        var how = "ссылкой"
        var found = refused == null && visible(LINK_MS)
        if (!found && !stop()) {
            log("Навигатор: ссылка поиска не сработала${refused?.let { " ($it)" } ?: ""} — ищу через экран")
            how = "через экран"
            found = openSearch() && hand.search(query, STEP_MS) && visible(STEP_MS)
        }
        if (stop()) return Outcome(false, "Отменено")
        if (!found) return Outcome(false, "Навигатор открыт, но запрос «$query» он не показал", "запрос на экране не появился ни ссылкой, ни через поле поиска")
        if (!route) return Outcome(true, "Навигатор: $query", "поиск открыт $how")
        val pressed = hand.wait(STEP_MS) { root ->
            hand.nodes(root).firstOrNull { VoiceClassifier.normalize(hand.label(it)) in ROUTE_LABELS }?.let { if (hand.click(it)) true else null }
        } == true
        return if (pressed) Outcome(true, "Навигатор: маршрут — $query", "поиск открыт $how, «Маршрут» нажат")
        else Outcome(true, "Навигатор: $query\nВыберите место на экране", "поиск открыт $how, кнопки «Маршрут» на экране нет — выбирает водитель")
    }

    /** Открыть строку поиска в уже видимом окне; её может быть видно и так. */
    private fun openSearch(): Boolean {
        if (!hand.shown(1_000L)) {
            start(app.packageManager.getLaunchIntentForPackage(PKG))?.let { return false }
            if (!hand.shown(STEP_MS)) return false
        }
        return hand.wait(STEP_MS) { root ->
            val all = hand.nodes(root)
            if (all.any { it.isEditable }) true
            else all.firstOrNull { ScreenPick.isSearchButton(it.viewIdResourceName, it.contentDescription?.toString() ?: it.text?.toString()) }
                ?.let { if (hand.click(it)) true else null }
        } == true
    }

    fun place(place: VoiceAction.Place, saved: String): Outcome {
        missing()?.let { return it }
        OwnVoiceSettings.point(saved)?.let { p ->
            link(routeUri(p))?.let { return Outcome(false, "Навигатор не открылся ($it)") }
            return when {
                !ScreenHand.ready -> Outcome(true, "Навигатор: ${place.title}", "ссылка маршрута отправлена; проверить нельзя — ${ScreenHand.NO_ACCESS}")
                hand.shown(LINK_MS) -> Outcome(true, "Навигатор: ${place.title}", "ссылка маршрута отправлена, Навигатор на экране")
                else -> Outcome(false, "Навигатор не появился на экране")
            }
        }
        if (saved.isNotBlank()) return search(VoiceClassifier.address(saved).text.ifEmpty { saved.trim() }, route = true)
        val noAddress = Outcome(
            false, "Не знаю адреса. «Голос EvoDeck» → «${if (place == VoiceAction.Place.HOME) "Адрес дома" else "Адрес работы"}»",
            "адрес в настройках пуст, закладки на экране Навигатора нет"
        )
        if (!ScreenHand.ready || !openSearch()) return noAddress
        val pressed = hand.wait(STEP_MS) { root ->
            hand.nodes(root).firstOrNull { VoiceClassifier.normalize(hand.label(it)) in place.words }?.let { if (hand.click(it)) true else null }
        } == true
        return if (pressed) Outcome(true, "Навигатор: ${place.title}", "нажата закладка в поиске Навигатора") else noAddress
    }

    /** Кнопка музыки на экране Навигатора. */
    fun pressMusic(): Boolean {
        if (!ScreenHand.ready) return false
        if (!hand.shown(1_000L) && (start(app.packageManager.getLaunchIntentForPackage(PKG)) != null || !hand.shown(STEP_MS))) return false
        val done = hand.wait(STEP_MS) { root ->
            hand.nodes(root).firstOrNull {
                val id = it.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
                "music" in id || VoiceClassifier.normalize(hand.label(it)) in setOf("музыка", "яндекс музыка")
            }?.let { if (hand.click(it)) true else null }
        }
        SystemClock.sleep(300)
        return done == true
    }

    /** Просьба Алисе текстом. В документации Яндекса этой ссылки нет: сработала ли, решает только заигравшая музыка. */
    fun askAlice(text: String): String? = link("yandexnavi://ask_alice?text=" + Uri.encode(text))
}
