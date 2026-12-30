package com.evolute.evodeck.core.wheel

import com.evolute.evodeck.core.MusicPackages
import com.evolute.evodeck.core.wheel.YandexMusicLike.CustomAction
import com.evolute.evodeck.core.wheel.YandexMusicLike.LikeState
import com.evolute.evodeck.core.wheel.YandexMusicLike.RootResult
import com.evolute.evodeck.core.wheel.YandexMusicLike.SessionInfo
import com.evolute.evodeck.core.wheel.YandexMusicLike.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Лайк/дизлайк Яндекс Музыки: выбор сессии, план, root-команда, разбор ответа, токены. */
class YandexMusicLikeTest {

    private val lite = MusicPackages.YANDEX_MUSIC_LITE
    private val full = MusicPackages.YANDEX_MUSIC

    private fun session(
        pkg: String = lite,
        state: Int = YandexMusicLike.STATE_PLAYING,
        hasTrack: Boolean = true,
        actions: List<CustomAction> = emptyList(),
        thumb: Boolean = false
    ) = SessionInfo(pkg, state, hasTrack, actions, thumb)

    // ------------------------------------------------------------ токены и модель

    @Test
    fun actionsAreAssignableMediaWithStableTokens() {
        for (a in listOf(WheelAction.MUSIC_LIKE, WheelAction.MUSIC_DISLIKE)) {
            assertEquals(WheelActionGroup.MEDIA, a.group)
            assertTrue(a.confirmed)
            assertFalse(a.needsArg)
            assertTrue(a in WheelAction.assignable)
            assertEquals(a, WheelAction.byToken(a.name))
        }
        assertEquals(WheelAction.MUSIC_LIKE, WheelAction.byToken(" music_like "))
    }

    @Test
    fun mappingRoundTripKeepsReactions() {
        val m = WheelMapping()
            .withBinding(502, WheelGesture.SINGLE, WheelBinding(WheelAction.MUSIC_LIKE))
            .withBinding(502, WheelGesture.LONG, WheelBinding(WheelAction.MUSIC_DISLIKE))
        val back = WheelMappingCodec.decode(WheelMappingCodec.encode(m))
        assertEquals(WheelBinding(WheelAction.MUSIC_LIKE), back.binding(502, WheelGesture.SINGLE))
        assertEquals(WheelBinding(WheelAction.MUSIC_DISLIKE), back.binding(502, WheelGesture.LONG))
        // Умолчания не изменились: 87 не назначена (штатно), 231 — голос.
        assertTrue(back.binding(WheelKeys.KEY_NEXT, WheelGesture.SINGLE).isNone)
        assertEquals(WheelBinding(WheelAction.VOICE), back.binding(WheelKeys.KEY_VOICE, WheelGesture.SINGLE))
    }

    // ------------------------------------------------------------ пакет и сессия

    @Test
    fun installedPrefersLiteThenFull() {
        assertEquals(lite, YandexMusicLike.installedPackage { true })
        assertEquals(full, YandexMusicLike.installedPackage { it == full })
        assertNull(YandexMusicLike.installedPackage { false })
        assertNull(YandexMusicLike.installedPackage { throw SecurityException() })
    }

    @Test
    fun pickSessionOnlyYandexPlayingFirst() {
        val bt = session(pkg = "com.android.bluetooth")
        val paused = session(pkg = full, state = YandexMusicLike.STATE_PAUSED)
        val playing = session(pkg = lite)
        assertEquals(playing, YandexMusicLike.pickSession(listOf(bt, paused, playing)))
        assertEquals(paused, YandexMusicLike.pickSession(listOf(bt, paused)))
        assertNull(YandexMusicLike.pickSession(listOf(bt)))
        assertNull(YandexMusicLike.pickSession(emptyList()))
    }

    // ------------------------------------------------------------ состояние лайка

    @Test
    fun liteHeartButtonsGiveLikeState() {
        assertEquals(
            LikeState.NOT_LIKED,
            YandexMusicLike.likeState(session(actions = listOf(
                CustomAction(YandexMusicLike.LITE_LIKE), CustomAction(YandexMusicLike.LITE_DISLIKE)
            )))
        )
        assertEquals(
            LikeState.LIKED,
            YandexMusicLike.likeState(session(actions = listOf(CustomAction(YandexMusicLike.LITE_LIKED))))
        )
        assertEquals(LikeState.UNKNOWN, YandexMusicLike.likeState(session()))
    }

    @Test
    fun genericMatchingByActionAndName() {
        assertTrue(YandexMusicLike.isDislike(CustomAction("x.DISLIKE")))
        assertTrue(YandexMusicLike.isDislike(CustomAction("a1", "Не нравится")))
        assertFalse(YandexMusicLike.isLike(CustomAction("x.DISLIKE")))
        assertTrue(YandexMusicLike.isLike(CustomAction("a2", "Нравится")))
        // «Мне нравится» содержит «не нравится» подстрокой — это всё равно лайк.
        assertFalse(YandexMusicLike.isDislike(CustomAction("a4", "Мне нравится")))
        assertTrue(YandexMusicLike.isLike(CustomAction("a4", "Мне нравится")))
        assertTrue(YandexMusicLike.isLike(CustomAction("ru.yandex.music.LIKE")))
        assertTrue(YandexMusicLike.isLikedMarker(CustomAction("ru.yandex.music.UNLIKE")))
        assertTrue(YandexMusicLike.isLikedMarker(CustomAction("a3", "Убрать из «Мне нравится»")))
        assertFalse(YandexMusicLike.isLike(CustomAction("ru.yandex.music.UNLIKE")))
        assertFalse(YandexMusicLike.isLike(CustomAction("shuffle", "Перемешать")))
    }

    // ------------------------------------------------------------ план

    @Test
    fun liteUsesKnownSessionCommands() {
        assertEquals(Step.Custom(YandexMusicLike.LITE_LIKE), YandexMusicLike.plan(MusicReaction.LIKE, session()))
        assertEquals(Step.Custom(YandexMusicLike.LITE_DISLIKE), YandexMusicLike.plan(MusicReaction.DISLIKE, session()))
    }

    @Test
    fun likeIsIdempotentWhenAlreadyLiked() {
        val liked = session(actions = listOf(CustomAction(YandexMusicLike.LITE_LIKED)))
        val step = YandexMusicLike.plan(MusicReaction.LIKE, liked)
        assertTrue(step is Step.Done && step.ok)
        // Дизлайк лайкнутому треку всё равно отправляется.
        assertEquals(Step.Custom(YandexMusicLike.LITE_DISLIKE), YandexMusicLike.plan(MusicReaction.DISLIKE, liked))
    }

    @Test
    fun noTrackOrStoppedFails() {
        val a = YandexMusicLike.plan(MusicReaction.LIKE, session(hasTrack = false))
        assertTrue(a is Step.Done && !a.ok && a.detail == "трек не играет")
        val b = YandexMusicLike.plan(MusicReaction.DISLIKE, session(state = YandexMusicLike.STATE_STOPPED))
        assertTrue(b is Step.Done && !b.ok)
        // Пауза с треком — можно.
        assertEquals(
            Step.Custom(YandexMusicLike.LITE_LIKE),
            YandexMusicLike.plan(MusicReaction.LIKE, session(state = YandexMusicLike.STATE_PAUSED))
        )
    }

    @Test
    fun fullAppUsesFoundActionThenThumbThenFails() {
        val withButtons = session(pkg = full, actions = listOf(
            CustomAction("ru.yandex.music.action.LIKE", "Нравится"),
            CustomAction("ru.yandex.music.action.DISLIKE", "Не нравится")
        ))
        assertEquals(Step.Custom("ru.yandex.music.action.LIKE"), YandexMusicLike.plan(MusicReaction.LIKE, withButtons))
        assertEquals(Step.Custom("ru.yandex.music.action.DISLIKE"), YandexMusicLike.plan(MusicReaction.DISLIKE, withButtons))

        val thumb = session(pkg = full, thumb = true)
        assertEquals(Step.Thumb(true), YandexMusicLike.plan(MusicReaction.LIKE, thumb))
        assertEquals(Step.Thumb(false), YandexMusicLike.plan(MusicReaction.DISLIKE, thumb))

        val none = YandexMusicLike.plan(MusicReaction.LIKE, session(pkg = full))
        assertTrue(none is Step.Done && !none.ok)
    }

    @Test
    fun verifyLike() {
        assertEquals(true, YandexMusicLike.verifyLike(LikeState.NOT_LIKED, LikeState.LIKED))
        assertEquals(true, YandexMusicLike.verifyLike(LikeState.UNKNOWN, LikeState.LIKED))
        assertEquals(false, YandexMusicLike.verifyLike(LikeState.NOT_LIKED, LikeState.NOT_LIKED))
        assertNull(YandexMusicLike.verifyLike(LikeState.UNKNOWN, LikeState.UNKNOWN))
        assertNull(YandexMusicLike.verifyLike(LikeState.NOT_LIKED, LikeState.UNKNOWN))
    }

    // ------------------------------------------------------------ root-откат

    @Test
    fun rootCommandOnlyForLite() {
        assertNull(YandexMusicLike.rootCommand(full, MusicReaction.LIKE))
        val like = YandexMusicLike.rootCommand(lite, MusicReaction.LIKE)
        assertNotNull(like)
        like!!
        assertTrue(like.contains("timeout -s KILL ${YandexMusicLike.ROOT_TIMEOUT_S} \$_b cmd activity broadcast"))
        assertTrue(like.contains("-n $lite/${YandexMusicLike.LITE_WIDGET_RECEIVER}"))
        assertTrue(like.contains("-a ${YandexMusicLike.LITE_WIDGET_LIKE}"))
        assertTrue(like.contains("id -u"))
        assertTrue(like.contains(YandexMusicLike.NO_ROOT_MARK))
        val dislike = YandexMusicLike.rootCommand(lite, MusicReaction.DISLIKE)!!
        assertTrue(dislike.contains("-a ${YandexMusicLike.LITE_WIDGET_DISLIKE}"))
    }

    @Test
    fun parseRootOutputs() {
        val ok = "Broadcasting: Intent { act=YandexMusicLite.widget.LIKE flg=0x400000 }\n" +
            "Broadcast completed: result=0\nEVO_RC=0\n"
        assertEquals(RootResult.Ok, YandexMusicLike.parseRoot(ok))
        assertEquals(RootResult.NoRoot, YandexMusicLike.parseRoot("EVO_NOROOT\n"))
        assertEquals(RootResult.Timeout, YandexMusicLike.parseRoot("Broadcasting: Intent {}\nEVO_RC=137"))
        val err = YandexMusicLike.parseRoot("Error: Bad component name\nEVO_RC=255")
        assertTrue(err is RootResult.Error && err.detail.contains("Bad component"))
        val empty = YandexMusicLike.parseRoot("")
        assertTrue(empty is RootResult.Error && empty.detail == "нет ответа")
        assertTrue(YandexMusicLike.parseRoot(null) is RootResult.Error)
    }

    @Test
    fun logLineFormat() {
        assertEquals(
            "Яндекс Музыка: лайк — сессия LIKE",
            YandexMusicLike.logLine(MusicReaction.LIKE, "сессия LIKE")
        )
    }
}
