package com.evolute.evodeck.core.wheel

import com.evolute.evodeck.core.BinderCmd
import com.evolute.evodeck.core.MusicPackages

/** Реакция на текущий трек Яндекс Музыки с кнопки руля. */
enum class MusicReaction(val title: String) {
    LIKE("лайк"),
    DISLIKE("дизлайк")
}

/**
 * Чистая логика лайка/дизлайка Яндекс Музыки (без android.*, проверяется на JVM).
 * Android-часть — [WheelMusicReaction].
 *
 * Что известно (статический разбор `YandexMusicLite.KorenskoyR` 1.17.4, vc71, dexdump):
 * * сессия media3 `MusicService`: `onCustomCommand` — `com.korenskoy.yandexmusic.LIKE`
 *   или `.LIKED` → `TrackReactions.toggleLike(текущий трек)`, `.DISLIKE` → `dislike`;
 *   без текущего трека — отказ. `onConnect` даёт эти команды только «доверенным»
 *   контроллерам (`isTrusted`: системный/слушатель уведомлений/MEDIA_CONTENT_CONTROL),
 *   пакету и разрешённым car-хостам; остальным — пустой набор команд.
 *   Кнопка сердца в сессии: `LIKE` — трек не лайкнут, `LIKED` — уже лайкнут.
 * * `com.korenskoy.yandexmusic.widget.WidgetActionReceiver` (exported=false):
 *   `YandexMusicLite.widget.LIKE` → `toggleLike`, `.DISLIKE` → `dislike` текущего
 *   трека. Снаружи доступен только от root/system (`am broadcast -n` под root-ADB).
 * * `KEYCODE_THUMBS_UP/DOWN` (286/287, API 33+) media3 в Lite не обрабатывает.
 *
 * Полная `ru.yandex.music` не разобрана (APK нет): для неё — поиск кнопки лайка среди
 * custom actions сессии по имени/действию и `setRating(thumb)`, если сессия объявляет
 * `RATING_THUMB_UP_DOWN`. Это гипотеза, на машине не проверено.
 */
object YandexMusicLike {
    const val LITE_LIKE = "com.korenskoy.yandexmusic.LIKE"
    const val LITE_LIKED = "com.korenskoy.yandexmusic.LIKED"
    const val LITE_DISLIKE = "com.korenskoy.yandexmusic.DISLIKE"

    const val LITE_WIDGET_RECEIVER = "com.korenskoy.yandexmusic.widget.WidgetActionReceiver"
    const val LITE_WIDGET_LIKE = "YandexMusicLite.widget.LIKE"
    const val LITE_WIDGET_DISLIKE = "YandexMusicLite.widget.DISLIKE"

    /** Значения `android.media.session.PlaybackState.STATE_*` (чтобы не тянуть android.*). */
    const val STATE_NONE = 0
    const val STATE_STOPPED = 1
    const val STATE_PAUSED = 2
    const val STATE_PLAYING = 3
    const val STATE_BUFFERING = 6
    const val STATE_ERROR = 7

    /** Таймаут root-команды (`timeout -s KILL`), с. */
    const val ROOT_TIMEOUT_S = 6

    /** Через сколько перечитать сессию, чтобы убедиться, что лайк встал. */
    const val VERIFY_DELAY_MS = 1_500L

    const val NO_ROOT_MARK = "EVO_NOROOT"
    const val RC_MARK = "EVO_RC="

    data class CustomAction(val action: String, val name: String = "")

    /** Снимок медиасессии, достаточный для решения. */
    data class SessionInfo(
        val pkg: String,
        val state: Int,
        val hasTrack: Boolean,
        val actions: List<CustomAction> = emptyList(),
        val thumbRating: Boolean = false
    )

    enum class LikeState { LIKED, NOT_LIKED, UNKNOWN }

    sealed interface Step {
        /** `TransportControls.sendCustomAction(action)`. */
        data class Custom(val action: String) : Step

        /** `TransportControls.setRating(Rating.newThumbRating(up))`. */
        data class Thumb(val up: Boolean) : Step

        /** Ничего не отправляем, сразу результат. */
        data class Done(val ok: Boolean, val detail: String) : Step
    }

    sealed interface RootResult {
        object Ok : RootResult
        object NoRoot : RootResult
        object Timeout : RootResult
        data class Error(val detail: String) : RootResult
    }

    fun isLite(pkg: String?): Boolean = pkg == MusicPackages.YANDEX_MUSIC_LITE

    /** Установленная ЯМ: Lite (выбор пользователя), затем полная; null — нет ни одной. */
    fun installedPackage(installed: (String) -> Boolean): String? =
        MusicPackages.YANDEX_FAMILY.firstOrNull { runCatching { installed(it) }.getOrDefault(false) }

    /**
     * Сессия ЯМ для реакции: играющая, затем с треком (пауза), затем любая. Чужие
     * плееры не трогаем — лайк уходит только в Яндекс Музыку.
     */
    fun pickSession(sessions: List<SessionInfo>): SessionInfo? {
        val ym = sessions.filter { MusicPackages.isYandex(it.pkg) }
        return ym.firstOrNull { it.state == STATE_PLAYING }
            ?: ym.firstOrNull { it.hasTrack && it.state != STATE_STOPPED && it.state != STATE_ERROR }
            ?: ym.firstOrNull()
    }

    private fun text(a: CustomAction): String = (a.action + " " + a.name).lowercase()

    /** «не нравится» отдельным словом: «мНЕ нравится» — это лайк, не дизлайк. */
    private val NOT_LIKE_RU = Regex("(^|[^а-яё])не нравится")

    fun isDislike(a: CustomAction): Boolean {
        val t = text(a)
        return "dislike" in t || NOT_LIKE_RU.containsMatchIn(t) || "дизлайк" in t ||
            "thumb_down" in t || "thumbs_down" in t
    }

    /** Кнопка «уже лайкнут» (нажатие снимет лайк): `…LIKED`, `…UNLIKE`, «убрать…». */
    fun isLikedMarker(a: CustomAction): Boolean {
        if (isDislike(a)) return false
        val act = a.action.lowercase()
        val t = text(a)
        return act.endsWith("liked") || "unlike" in t || "remove_like" in t ||
            ("убрать" in t && "нрав" in t)
    }

    /** Кнопка «поставить лайк». */
    fun isLike(a: CustomAction): Boolean {
        if (isDislike(a) || isLikedMarker(a)) return false
        val t = text(a)
        return "like" in t || "нравится" in t || "лайк" in t ||
            "thumb_up" in t || "thumbs_up" in t
    }

    fun likeState(s: SessionInfo): LikeState = when {
        s.actions.any(::isLikedMarker) -> LikeState.LIKED
        s.actions.any(::isLike) -> LikeState.NOT_LIKED
        else -> LikeState.UNKNOWN
    }

    /**
     * Что отправить в сессию. Лайк идемпотентен: если сессия показывает, что трек уже
     * в «Мне нравится», повторно не жмём (у Lite LIKE — переключатель и снял бы лайк).
     */
    fun plan(reaction: MusicReaction, s: SessionInfo): Step {
        if (!s.hasTrack || s.state == STATE_NONE || s.state == STATE_STOPPED) {
            return Step.Done(false, "трек не играет")
        }
        val state = likeState(s)
        if (reaction == MusicReaction.LIKE && state == LikeState.LIKED) {
            return Step.Done(true, "уже в «Мне нравится»")
        }
        if (isLite(s.pkg)) {
            return Step.Custom(if (reaction == MusicReaction.LIKE) LITE_LIKE else LITE_DISLIKE)
        }
        val found = when (reaction) {
            MusicReaction.LIKE -> s.actions.firstOrNull(::isLike)
            MusicReaction.DISLIKE -> s.actions.firstOrNull(::isDislike)
        }
        if (found != null) return Step.Custom(found.action)
        if (s.thumbRating) return Step.Thumb(reaction == MusicReaction.LIKE)
        return Step.Done(false, "в сессии ЯМ нет кнопки «${reaction.title}»")
    }

    /**
     * Проверка лайка после отправки. true — встал, false — точно не встал (было
     * NOT_LIKED и осталось), null — проверить нельзя.
     */
    fun verifyLike(before: LikeState, after: LikeState): Boolean? = when {
        after == LikeState.LIKED -> true
        before == LikeState.NOT_LIKED && after == LikeState.NOT_LIKED -> false
        else -> null
    }

    /** Root-откат есть только у Lite (неэкспортированный receiver виджета). */
    fun hasRootFallback(pkg: String?): Boolean = isLite(pkg)

    /**
     * Команда для root-ADB. uid проверяется в той же команде: от shell (2000) AMS не
     * доставит broadcast в exported=false receiver, а `am` всё равно скажет
     * «Broadcast completed». `timeout -s KILL` — `am` на F515 может зависнуть.
     */
    fun rootCommand(pkg: String, reaction: MusicReaction): String? {
        if (!hasRootFallback(pkg)) return null
        val action = if (reaction == MusicReaction.LIKE) LITE_WIDGET_LIKE else LITE_WIDGET_DISLIKE
        return "if [ \"\$(id -u)\" != \"0\" ]; then echo $NO_ROOT_MARK; else " +
            "${BinderCmd.line("am broadcast -n $pkg/$LITE_WIDGET_RECEIVER -a $action", ROOT_TIMEOUT_S)}; " +
            "echo \"$RC_MARK\$?\"; fi"
    }

    fun parseRoot(output: String?): RootResult {
        val text = output.orEmpty()
        if (NO_ROOT_MARK in text) return RootResult.NoRoot
        val rc = Regex("${RC_MARK}(\\d+)").findAll(text).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
        if (rc == 137 || rc == 124) return RootResult.Timeout
        if (rc == 0 && "Broadcast completed" in text && "Exception" !in text && "Error" !in text) {
            return RootResult.Ok
        }
        val tail = text.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith(RC_MARK) }
            .lastOrNull().orEmpty().take(120)
        return RootResult.Error(tail.ifEmpty { if (rc == null) "нет ответа" else "код $rc" })
    }

    fun describeRoot(r: RootResult): String = when (r) {
        RootResult.Ok -> "root-broadcast OK"
        RootResult.NoRoot -> "нет root-ADB"
        RootResult.Timeout -> "am broadcast завис (убит по таймауту)"
        is RootResult.Error -> "root-broadcast: ${r.detail}"
    }

    /** Строка журнала: «Яндекс Музыка: лайк — сессия OK». */
    fun logLine(reaction: MusicReaction, detail: String): String =
        "Яндекс Музыка: ${reaction.title} — $detail"
}
