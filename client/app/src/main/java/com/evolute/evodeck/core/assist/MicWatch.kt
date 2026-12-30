package com.evolute.evodeck.core.assist

import android.content.Context
import android.media.AudioManager
import java.util.concurrent.atomic.AtomicInteger

/**
 * Начал ли кто-нибудь слушать после вызова помощника. `startActivity` об этом не говорит: экран открывается и без прослушивания.
 * Смотрим только список активных записей, сам EvoDeck звук не пишет. Чья запись, Android не сообщает, поэтому сравниваем с тем,
 * что было до вызова (Sera слушает своё слово постоянно).
 */
internal object MicWatch {
    /** От самого вызова. У Навигатора вызов — нажатие его кнопки, а не открытие окна: слежка начинается после нажатия. */
    const val LIMIT_MS = 4_000L
    private const val STEP_MS = 200L
    private val turn = AtomicInteger()

    /** Сеансы записи сейчас; null — узнать нельзя. */
    fun sessions(ctx: Context): Set<Int>? = runCatching {
        (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).activeRecordingConfigurations.map { it.clientAudioSessionId }.toSet()
    }.getOrNull()

    /** Через сколько мс появилась новая запись; null — за [LIMIT_MS] не появилась или нас сменило новое нажатие. */
    internal fun wait(before: Set<Int>, now: () -> Set<Int>?, sleep: (Long) -> Unit, current: () -> Boolean = { true }): Long? {
        var passed = 0L
        while (passed < LIMIT_MS && current()) {
            sleep(STEP_MS)
            passed += STEP_MS
            if ((now() ?: return null).any { it !in before }) return passed
        }
        return null
    }

    internal fun text(name: String, ms: Long?): String =
        if (ms != null) "$name: микрофон открыт через $ms мс, можно говорить"
        else "$name: экран открыт, но за ${LIMIT_MS / 1000} с новой записи с микрофона нет — похоже, не слушает (вход в аккаунт, доступ к микрофону, интернет)"

    /** Навигатор пишет с микрофона и сам, как только открылся (журнал 27.12.2026: «открыт через 400 мс», а кнопка не нажата). */
    internal fun naviText(name: String, ms: Long?): String =
        if (ms != null) text(name, ms)
        else "$name: кнопка нажата, новой записи с микрофона не видно — либо не слушает, либо Навигатор уже писал звук до нажатия"

    /** Новое нажатие: о прежнем вызове больше не докладывать. */
    fun forget() {
        turn.incrementAndGet()
    }

    /** В своём потоке; следит только за последним вызовом. */
    fun start(ctx: Context, name: String, before: Set<Int>?, say: (String, Long?) -> String = ::text, log: (String) -> Unit) {
        val mine = turn.incrementAndGet()
        if (before == null) return
        val app = ctx.applicationContext
        Thread({
            val ms = wait(before, { sessions(app) }, { Thread.sleep(it) }, { turn.get() == mine })
            if (turn.get() == mine) log(say(name, ms))
        }, "evodeck-mic-watch").apply { isDaemon = true }.start()
    }
}
