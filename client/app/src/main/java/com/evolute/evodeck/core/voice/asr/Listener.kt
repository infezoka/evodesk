package com.evolute.evodeck.core.voice.asr

import com.evolute.evodeck.core.voice.own.Heard
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

sealed interface Listened {
    /** [audioMs] — длина записи. */
    data class Said(val heard: Heard, val audioMs: Long) : Listened
    object Silence : Listened
    object Cancelled : Listened
    data class Failed(val reason: String) : Listened
}

/**
 * Одна запись: микрофон пишет в свой поток, распознаватель читает очередь. Поэтому начало фразы не теряется, пока грузится модель.
 * Звук живёт только в этой очереди и на диск не попадает.
 */
class Listener(private val engine: AsrEngine, private val source: () -> PcmSource) {

    /**
     * Блокирует. [recording] — микрофон включён, можно говорить. [partial] — для экрана. [stop] — причина прервать (звонок); проверяется
     * около 10 раз в секунду.
     */
    fun listen(
        mode: AsrMode,
        end: SpeechEnd,
        cancelled: () -> Boolean,
        recording: () -> Unit = {},
        partial: (String) -> Unit = {},
        stop: () -> String? = { null }
    ): Listened {
        engine.problem()?.let { return Listened.Failed(it) }
        if (cancelled()) return Listened.Cancelled
        val mic = source()
        mic.start()?.let {
            runCatching { mic.close() }
            return Listened.Failed(it)
        }
        recording()
        val queue = LinkedBlockingQueue<ShortArray>()
        val on = AtomicBoolean(true)
        val writer = thread(name = "evodeck-mic", isDaemon = true) {
            val buf = ShortArray(CHUNK)
            while (on.get()) {
                val n = runCatching { mic.read(buf) }.getOrDefault(-1)
                if (n < 0) break
                if (n > 0) queue.put(buf.copyOf(n))
            }
            queue.put(END)
        }
        fun release() {
            on.set(false)
            // Закрытие микрофона разбудит чтение.
            runCatching { mic.close() }
            writer.join(500)
            queue.clear()
        }
        return try {
            engine.open(mode).use { stream -> hear(stream, queue, mic, end, cancelled, partial, stop, ::release) }
        } catch (t: Throwable) {
            Listened.Failed("распознавание не запустилось: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            release()
        }
    }

    private fun hear(
        stream: AsrStream, queue: LinkedBlockingQueue<ShortArray>, mic: PcmSource, end: SpeechEnd,
        cancelled: () -> Boolean, partial: (String) -> Unit, stop: () -> String?, release: () -> Unit
    ): Listened {
        var samples = 0L
        while (true) {
            if (cancelled()) return Listened.Cancelled
            (stop() ?: mic.muted())?.let { return Listened.Failed(it) }
            val pcm = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
            if (pcm !== END) {
                stream.feed(pcm, pcm.size)
                samples += pcm.size
            }
            val ms = samples * 1000 / PcmSource.RATE
            val text = stream.partial()
            if (text.isNotBlank()) partial(text)
            val verdict = when {
                pcm !== END -> end.see(ms, text)
                text.isBlank() -> SpeechEnd.Verdict.SILENCE
                else -> SpeechEnd.Verdict.DONE
            }
            if (verdict == SpeechEnd.Verdict.GOING) continue
            // Микрофон больше не нужен: отпускаем до разбора, а не после.
            release()
            if (verdict == SpeechEnd.Verdict.SILENCE) return Listened.Silence
            val heard = stream.finish()
            return when {
                cancelled() -> Listened.Cancelled
                heard.free.isBlank() && heard.command.isBlank() -> Listened.Silence
                else -> Listened.Said(heard, ms)
            }
        }
    }

    private companion object {
        /** 0,1 с. */
        const val CHUNK = PcmSource.RATE / 10
        val END = ShortArray(0)
    }
}
