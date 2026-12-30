package com.evolute.evodeck.core.voice.asr

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.voice.own.CommandBook
import com.evolute.evodeck.core.voice.own.Heard
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import kotlin.concurrent.thread

/** Ответы Vosk — маленький JSON известного вида; разбираем сами, чтобы проверять без Android. */
object VoskJson {
    private val CONF = Regex("\"conf\"\\s*:\\s*([0-9.]+)")

    fun text(json: String, key: String = "text"): String =
        Regex("\"$key\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(json)?.groupValues?.get(1).orEmpty().trim()

    /** Уверенность самого слабого слова; слов нет — null. */
    fun confidence(json: String): Float? = CONF.findAll(json).mapNotNull { it.groupValues[1].toFloatOrNull() }.minOrNull()

    fun grammar(phrases: List<String>): String = (phrases + "[unk]").joinToString(",", "[", "]") { "\"$it\"" }
}

/**
 * Офлайн-распознавание Vosk (Apache 2.0): `libvosk.so` из зависимости и русская модель с диска ([AsrModel]). Сети и ключей нет.
 * Два распознавателя на одной модели: свободный и по словарю ([CommandBook]); зачем — [com.evolute.evodeck.core.voice.own.Understanding].
 */
class VoskEngine private constructor(private val app: Context) : AsrEngine {

    override val name = "Vosk, ${AsrModel.NAME}"

    override fun problem(): String? = AsrModel.problem(app)

    private val main = Handler(Looper.getMainLooper())
    private var model: Model? = null
    private var users = 0
    private val unload = Runnable { thread(name = "evodeck-asr-unload") { release() } }

    /** Модель занимает десятки мегабайт памяти: держим её [KEEP_MS] после фразы, чтобы следующая началась сразу. */
    @Synchronized
    private fun acquire(): Model {
        main.removeCallbacks(unload)
        val m = model ?: load().also { model = it }
        users++
        return m
    }

    private fun load(): Model {
        val at = SystemClock.elapsedRealtime()
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        val m = Model(AsrModel.dir(app).path)
        Journal.line("голос EvoDeck: модель распознавания загружена за ${SystemClock.elapsedRealtime() - at} мс")
        return m
    }

    @Synchronized
    private fun done() {
        users--
        main.removeCallbacks(unload)
        main.postDelayed(unload, KEEP_MS)
    }

    /** Освободить память: по сроку и перед удалением модели. false — идёт распознавание. */
    @Synchronized
    fun release(): Boolean {
        if (users > 0) return false
        model?.let { runCatching { it.close() } }
        model = null
        return true
    }

    override fun open(mode: AsrMode): AsrStream {
        val m = acquire()
        var free: Recognizer? = null
        return runCatching {
            free = Recognizer(m, PcmSource.RATE.toFloat())
            val words = if (mode == AsrMode.CONFIRM) CommandBook.confirmGrammar() else CommandBook.grammar()
            val book = Recognizer(m, PcmSource.RATE.toFloat(), VoskJson.grammar(words)).apply { setWords(true) }
            Stream(free!!, book)
        }.getOrElse {
            runCatching { free?.close() }
            done()
            throw it
        }
    }

    private inner class Stream(private val free: Recognizer, private val book: Recognizer) : AsrStream {
        private val text = StringBuilder()
        private val command = StringBuilder()
        private var confidence: Float? = null
        private var closed = false

        override fun feed(pcm: ShortArray, size: Int) {
            if (free.acceptWaveForm(pcm, size)) addFree(free.result)
            if (book.acceptWaveForm(pcm, size)) addCommand(book.result)
        }

        private fun addFree(json: String) {
            VoskJson.text(json).takeIf { it.isNotEmpty() }?.let { text.append(it).append(' ') }
        }

        private fun addCommand(json: String) {
            val t = VoskJson.text(json).takeIf { it.isNotEmpty() } ?: return
            command.append(t).append(' ')
            val c = VoskJson.confidence(json) ?: 0f
            confidence = minOf(confidence ?: c, c)
        }

        override fun partial(): String = (text.toString() + VoskJson.text(free.partialResult, "partial")).trim()

        override fun finish(): Heard {
            addFree(free.finalResult)
            addCommand(book.finalResult)
            return Heard(text.toString().trim(), command.toString().trim(), confidence ?: 0f)
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching { free.close() }
            runCatching { book.close() }
            done()
        }
    }

    companion object {
        private const val KEEP_MS = 180_000L

        @Volatile private var shared: VoskEngine? = null

        fun shared(ctx: Context): VoskEngine =
            shared ?: synchronized(this) { shared ?: VoskEngine(ctx.applicationContext).also { shared = it } }
    }
}
