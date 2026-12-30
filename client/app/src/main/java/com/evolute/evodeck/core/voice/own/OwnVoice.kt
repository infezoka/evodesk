package com.evolute.evodeck.core.voice.own

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.provider.Settings
import com.evolute.evodeck.core.CallResume
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.power.PowerGate
import com.evolute.evodeck.core.voice.asr.AsrEngine
import com.evolute.evodeck.core.voice.asr.AsrMode
import com.evolute.evodeck.core.voice.asr.AsrModel
import com.evolute.evodeck.core.voice.asr.Listened
import com.evolute.evodeck.core.voice.asr.Listener
import com.evolute.evodeck.core.voice.asr.MicSource
import com.evolute.evodeck.core.voice.asr.SpeechEnd
import com.evolute.evodeck.core.voice.asr.VoskEngine
import kotlin.concurrent.thread

/**
 * Голос EvoDeck по кнопке 231: своя запись с микрофона, своё распознавание, свой разбор фразы. Штатный помощник прошивки не участвует: его не
 * будим, не читаем и на него не откатываемся (docs/VOICE-OWN.md).
 *
 * Микрофон открыт только от нажатия до конца фразы. Звук на диск не пишется. В журнале — вид команды и итог; сами фразы — только если
 * владелец включил запись нескольких ближайших.
 */
object OwnVoice {

    private const val TAG = "голос EvoDeck"

    /** Последняя сессия для диагностики: без текста фразы. */
    @Volatile var lastLine: String = ""
        private set

    @Volatile private var made: VoiceFlow? = null

    private fun flow(ctx: Context): VoiceFlow = made ?: synchronized(this) {
        made ?: AndroidPorts(ctx.applicationContext).let { p -> VoiceFlow(p).also { p.flow = it; made = it } }
    }

    /** Нажатие кнопки: начать слушать или отменить. С любого потока, сразу возвращается. */
    fun press(ctx: Context): VoiceFlow.Press = flow(ctx).press()

    fun engine(ctx: Context): AsrEngine = VoskEngine.shared(ctx)

    /** Чего не хватает, чтобы слушать; null — всё есть. Для экранов выбора и отказа до записи. */
    fun problem(ctx: Context): String? = engine(ctx).problem()
        ?: MicSource.NO_PERMISSION.takeIf { ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED }

    private fun note(line: String) {
        lastLine = line
        Journal.line("$TAG: $line")
    }

    private fun inCall(ctx: Context): Boolean = CallResume.inCall || runCatching {
        ctx.getSystemService(AudioManager::class.java).mode in CALL_MODES
    }.getOrDefault(false)

    private val CALL_MODES = setOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)
    private const val IN_CALL = "идёт звонок — микрофон не трогаю"

    /** Сколько ждать продолжения: готовая команда — меньше, оборванная на предлоге — больше. */
    internal fun settle(text: String): Long {
        val n = VoiceClassifier.normalize(text)
        return when {
            n in CommandBook.phrases && n !in LONGER -> SpeechEnd.SETTLE_COMMAND_MS
            n.substringAfterLast(' ') in UNFINISHED -> SpeechEnd.SETTLE_UNFINISHED_MS
            else -> SpeechEnd.SETTLE_MS
        }
    }

    /** Команды, у которых бывает продолжение: «включи музыку… в навигаторе», «следующая… песня». */
    private val LONGER = setOf("включи музыку", "поставь музыку", "назад", "дальше", "моя волна", "включи мою волну")
    private val UNFINISHED = setOf(
        "до", "на", "в", "к", "по", "маршрут", "поехали", "проложи", "построй", "включи", "поставь", "найди", "открой", "закрой", "песню", "группу",
        "улица", "улицу", "улицы", "проспект", "дом", "где", "сделай", "адрес", "отвези", "меня"
    )

    private class AndroidPorts(private val app: Context) : VoiceFlow.Ports {
        lateinit var flow: VoiceFlow
        private val overlay = VoiceOverlay(app, cancel = { flow.cancel() }, answer = { flow.answer(it) })
        private val audio = app.getSystemService(AudioManager::class.java)
        private var focus: AudioFocusRequest? = null
        private var before: Map<String, Track> = emptyMap()
        private var rooted = false

        override fun run(block: () -> Unit) {
            thread(name = "evodeck-voice", isDaemon = true) { block() }
        }

        override fun refusal(): String? = when {
            !PowerGate.awake.value || !PowerGate.screenOnFlow.value -> "экран выключен — не слушаю"
            inCall(app) -> IN_CALL
            else -> problem(app)
        }

        override fun begin(): String? {
            before = runCatching { VoiceMusic.snapshot(app) }.getOrDefault(emptyMap())
            note("слушаю (${engine(app).name}; играло: ${before.filter { it.value.playing }.keys.joinToString().ifEmpty { "ничего" }})")
            val window = overlay.open()
            rooted = !window
            if (!window) note("окно «Слушаю» не показать (нет доступа «поверх других окон») — микрофон через root ADB")
            (if (window) VoiceListenService.begin(app) else VoiceListenService.beginAsRoot(app))?.let { return it }
            hush()
            return null
        }

        /** Плеер на время записи замолкает сам и сам же продолжит. Не дали — слушаем поверх музыки. */
        private fun hush() {
            val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            ).setOnAudioFocusChangeListener { }.build()
            val got = runCatching { audio.requestAudioFocus(r) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            if (got == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) focus = r else note("звук не приглушить (ответ $got) — слушаю поверх музыки")
        }

        private fun unhush() {
            focus?.let { runCatching { audio.abandonAudioFocusRequest(it) } }
            focus = null
        }

        override fun listen(mode: AsrMode, cancelled: () -> Boolean, partial: (String) -> Unit): Listened {
            val first = listenOnce(mode, cancelled, partial)
            // Окно было, а голоса система не дала: та же служба, поднятая от root, право получает.
            if (first !is Listened.Failed || first.reason != MicSource.SILENCED || rooted) return first
            note("${MicSource.SILENCED} — поднимаю службу через root ADB")
            rooted = true
            VoiceListenService.end(app)
            VoiceListenService.beginAsRoot(app)?.let { return Listened.Failed(it) }
            return listenOnce(mode, cancelled, partial)
        }

        private fun listenOnce(mode: AsrMode, cancelled: () -> Boolean, partial: (String) -> Unit): Listened {
            val end = if (mode == AsrMode.CONFIRM) SpeechEnd(maxMs = 5_000, silenceMs = 5_000) { 700 } else SpeechEnd(settleMs = ::settle)
            return Listener(engine(app)) { MicSource(app) }.listen(mode, end, cancelled, partial = partial, stop = { IN_CALL.takeIf { inCall(app) } })
        }

        override fun show(stage: VoiceFlow.Stage, text: String) {
            overlay.show(stage, text)
            if (stage == VoiceFlow.Stage.HEARD) debug(text)
        }

        private fun debug(phrase: String) {
            val s = OwnVoiceStore.load(app)
            if (s.debugPhrases <= 0) return
            OwnVoiceStore.save(app, s.copy(debugPhrases = s.debugPhrases - 1))
            Journal.line("$TAG: фраза (отладка, осталось ${s.debugPhrases - 1}): «${phrase.take(120)}»")
        }

        override fun question(action: VoiceAction): String? = VoiceCar.question(action)
        override fun blocked(action: VoiceAction): Outcome? = VoiceCar(app).blocked(action)

        override fun perform(action: VoiceAction, cancelled: () -> Boolean): Outcome {
            val log = { line: String -> note(line) }
            val navi = VoiceNavi(app, cancelled, log)
            val music = VoiceMusic(app, navi, cancelled, before, log)
            if (action is VoiceAction.Playback) return music.control(action.what, ::unhush)
            unhush()
            val s = OwnVoiceStore.load(app)
            return when (action) {
                is VoiceAction.Navi -> navi.search(action.query, action.route)
                is VoiceAction.NaviPlace -> navi.place(action.place, if (action.place == VoiceAction.Place.HOME) s.home else s.work)
                VoiceAction.NaviOpen -> navi.open()
                is VoiceAction.Music -> music.play(action, s.music)
                else -> VoiceCar(app).perform(action)
            }
        }

        override fun note(line: String) = OwnVoice.note(line)

        override fun end() {
            unhush()
            VoiceListenService.end(app)
        }
    }

    /** Состояние для экрана настроек. */
    fun diagnostics(ctx: Context): List<Pair<String, String>> = listOf(
        "Движок" to "${engine(ctx).name}, без интернета",
        "Модель" to if (AsrModel.ready(AsrModel.dir(ctx))) "установлена" else "не установлена",
        "Микрофон" to if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) "доступ есть" else "доступа нет",
        "Окно «Слушаю»" to if (Settings.canDrawOverlays(ctx)) "доступ есть" else "нет доступа «поверх других окон»",
        "Чужие экраны" to if (ScreenHand.ready) "служба включена" else "служба выключена — поиск в Навигаторе и Музыке не проверить",
        "Последняя фраза" to lastLine.ifEmpty { "ещё не было" }
    )
}
