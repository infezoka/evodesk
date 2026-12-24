package com.evolute.evodeck.core.wheel

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.Rating
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.evolute.evodeck.core.Applier
import com.evolute.evodeck.core.MediaListenerService
import com.evolute.evodeck.core.wheel.YandexMusicLike.LikeState
import com.evolute.evodeck.core.wheel.YandexMusicLike.Step
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Лайк/дизлайк текущего трека Яндекс Музыки с кнопки руля. Логика выбора — в
 * [YandexMusicLike]; здесь только Android: сессии, отправка, root-откат.
 *
 * Цепочка:
 * 1. медиасессия ЯМ (`getActiveSessions` через `MediaListenerService`, EvoDeck —
 *    доверенный контроллер) → `sendCustomAction` (Lite: `com.korenskoy.yandexmusic.LIKE`/
 *    `.DISLIKE`; полная ЯМ: кнопка из custom actions) или `setRating(thumb)`;
 * 2. лайк перепроверяется через [YandexMusicLike.VERIFY_DELAY_MS]: если сессия всё ещё
 *    показывает «не лайкнут» — root-откат;
 * 3. root-откат (только Lite): `am broadcast -n …/WidgetActionReceiver` под root-ADB,
 *    в фоне ([Dispatchers.IO]) и под `timeout -s KILL`.
 *
 * Результат для журнала возвращается сразу; итог фоновых шагов — строкой в [WheelLog].
 */
class WheelMusicReaction(
    context: Context,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = WheelLog::add
) {
    private val ctx: Context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    fun perform(reaction: MusicReaction): WheelExecutor.Outcome {
        val installed = YandexMusicLike.installedPackage(::isInstalled)
            ?: return out(reaction, false, "Яндекс Музыка не установлена")

        val sessions = activeSessions()
        if (sessions == null) {
            // Нет доступа к сессиям (слушатель уведомлений выключен) — только root-откат.
            return if (YandexMusicLike.hasRootFallback(installed)) {
                rootFallback(installed, reaction, "нет доступа к медиасессиям")
                out(reaction, true, "нет доступа к сессиям, пробую root-broadcast")
            } else {
                out(reaction, false, "нет доступа к медиасессиям (включите доступ к уведомлениям EvoDeck)")
            }
        }

        val infos = sessions.map { it to info(it) }
        val picked = YandexMusicLike.pickSession(infos.map { it.second })
            ?: return out(reaction, false, "Яндекс Музыка не запущена")
        val controller = infos.first { it.second === picked }.first

        return when (val step = YandexMusicLike.plan(reaction, picked)) {
            is Step.Done -> out(reaction, step.ok, step.detail)
            is Step.Custom -> {
                val before = YandexMusicLike.likeState(picked)
                val sent = runCatching {
                    controller.transportControls.sendCustomAction(step.action, Bundle())
                    true
                }.getOrElse {
                    log(YandexMusicLike.logLine(reaction, "сессия: ${it.message ?: it.javaClass.simpleName}"))
                    false
                }
                if (!sent) {
                    if (YandexMusicLike.hasRootFallback(picked.pkg)) {
                        rootFallback(picked.pkg, reaction, "сессия не приняла команду")
                        out(reaction, true, "сессия не приняла, пробую root-broadcast")
                    } else {
                        out(reaction, false, "сессия ЯМ не приняла команду")
                    }
                } else {
                    if (reaction == MusicReaction.LIKE) verifyLater(picked.pkg, before)
                    val note = if (reaction == MusicReaction.LIKE && before == LikeState.UNKNOWN &&
                        YandexMusicLike.isLite(picked.pkg)
                    ) " (состояние лайка неизвестно, команда-переключатель)" else ""
                    out(reaction, true, "сессия ${shortAction(step.action)}$note")
                }
            }
            is Step.Thumb -> {
                val ok = runCatching {
                    controller.transportControls.setRating(Rating.newThumbRating(step.up))
                    true
                }.getOrDefault(false)
                out(reaction, ok, if (ok) "сессия setRating(thumb)" else "setRating не прошёл")
            }
        }
    }

    /**
     * Неудачу журналирует [WheelKeyService] («→ действие: detail»); удачу он пишет без
     * деталей, поэтому способ («сессия LIKE», «root-broadcast») пишем сами.
     */
    private fun out(reaction: MusicReaction, ok: Boolean, detail: String): WheelExecutor.Outcome {
        if (ok) log(YandexMusicLike.logLine(reaction, detail))
        return WheelExecutor.Outcome(ok, detail)
    }

    private fun shortAction(action: String): String = action.substringAfterLast('.')

    /**
     * Через [YandexMusicLike.VERIFY_DELAY_MS] перечитываем сессию. Если лайк точно не
     * встал (было NOT_LIKED и осталось) — команда не дошла (контроллер не доверенный):
     * root-откат. Неизвестное состояние — только запись в журнал, без повтора, чтобы
     * не переключить лайк дважды.
     */
    private fun verifyLater(pkg: String, before: LikeState) {
        main.postDelayed({
            val after = activeSessions()
                ?.map(::info)
                ?.firstOrNull { it.pkg == pkg }
                ?.let(YandexMusicLike::likeState)
                ?: LikeState.UNKNOWN
            when (YandexMusicLike.verifyLike(before, after)) {
                true -> log(YandexMusicLike.logLine(MusicReaction.LIKE, "✓ в «Мне нравится»"))
                false -> if (YandexMusicLike.hasRootFallback(pkg)) {
                    rootFallback(pkg, MusicReaction.LIKE, "сессия не применила")
                } else {
                    log(YandexMusicLike.logLine(MusicReaction.LIKE, "сессия не применила команду"))
                }
                null -> log(YandexMusicLike.logLine(MusicReaction.LIKE, "отправлено, подтверждения в сессии нет"))
            }
        }, YandexMusicLike.VERIFY_DELAY_MS)
    }

    private fun rootFallback(pkg: String, reaction: MusicReaction, why: String) {
        val cmd = YandexMusicLike.rootCommand(pkg, reaction) ?: return
        scope.launch(Dispatchers.IO) {
            val output = runCatching { Applier.shell(ctx, cmd) }
                .getOrElse { "ошибка ADB: ${it.message ?: it.javaClass.simpleName}" }
            val result = YandexMusicLike.parseRoot(output)
            log(YandexMusicLike.logLine(reaction, "$why → ${YandexMusicLike.describeRoot(result)}"))
        }
    }

    /** null — нет доступа к сессиям (слушатель уведомлений выключен). */
    private fun activeSessions(): List<MediaController>? = runCatching {
        val mgr = ctx.getSystemService(MediaSessionManager::class.java) ?: return null
        mgr.getActiveSessions(ComponentName(ctx, MediaListenerService::class.java))
    }.getOrNull()

    private fun info(c: MediaController): YandexMusicLike.SessionInfo {
        val state = runCatching { c.playbackState }.getOrNull()
        val meta = runCatching { c.metadata }.getOrNull()
        val hasTrack = meta != null && (
            !meta.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank() ||
                !meta.getString(MediaMetadata.METADATA_KEY_MEDIA_ID).isNullOrBlank()
            )
        val actions = state?.customActions.orEmpty().map {
            YandexMusicLike.CustomAction(it.action.orEmpty(), it.name?.toString().orEmpty())
        }
        val thumb = runCatching { c.ratingType == Rating.RATING_THUMB_UP_DOWN }.getOrDefault(false)
        return YandexMusicLike.SessionInfo(
            pkg = c.packageName.orEmpty(),
            state = state?.state ?: YandexMusicLike.STATE_NONE,
            hasTrack = hasTrack,
            actions = actions,
            thumbRating = thumb
        )
    }

    private fun isInstalled(pkg: String): Boolean = runCatching {
        ctx.packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)
}
