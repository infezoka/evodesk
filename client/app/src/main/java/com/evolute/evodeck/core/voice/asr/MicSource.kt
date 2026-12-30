package com.evolute.evodeck.core.voice.asr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import com.evolute.evodeck.core.Journal

/**
 * Микрофон машины. Источник `VOICE_RECOGNITION`: прошивка не портит голос обработкой для звонков. Не открылся (так бывает на автомобильных
 * сборках) — обычный `MIC`.
 *
 * Android 11 пишет вместо голоса нули, если у приложения нет права «при использовании» или запись отдана другому. Ошибки при этом нет, поэтому
 * тишину ловим сами ([muted]).
 */
class MicSource(private val app: Context) : PcmSource {

    private var record: AudioRecord? = null
    private var suppressor: NoiseSuppressor? = null
    private val lock = Any()
    @Volatile private var closed = false
    @Volatile private var zeros = 0L
    @Volatile private var total = 0L
    @Volatile private var checkedAt = 0L
    @Volatile private var silenced = false

    @SuppressLint("MissingPermission")
    override fun start(): String? {
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return NO_PERMISSION
        val min = AudioRecord.getMinBufferSize(PcmSource.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return "микрофон не умеет 16 кГц"
        // 2 с запаса: на холодном старте распознаватель и чтение делят процессор с загрузкой модели.
        val bytes = maxOf(min, PcmSource.RATE * 2 * 2)
        var why = ""
        for (source in listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
            val r = runCatching {
                AudioRecord(source, PcmSource.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bytes)
            }.getOrElse { why = it.message ?: it.javaClass.simpleName; null } ?: continue
            if (r.state == AudioRecord.STATE_INITIALIZED) {
                val started = runCatching { r.startRecording(); r.recordingState == AudioRecord.RECORDSTATE_RECORDING }.getOrElse { why = it.message.orEmpty(); false }
                if (started) {
                    record = r
                    suppressor = runCatching {
                        if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(r.audioSessionId)?.apply { enabled = true } else null
                    }.getOrNull()
                    Journal.line(
                        "голос EvoDeck: микрофон открыт (${if (source == MediaRecorder.AudioSource.MIC) "MIC" else "VOICE_RECOGNITION"}, " +
                            "шумоподавление ${if (suppressor == null) "нет" else "есть"})"
                    )
                    return null
                }
            }
            runCatching { r.release() }
        }
        return "микрофон занят или недоступен" + if (why.isBlank()) "" else " (${why.take(80)})"
    }

    override fun read(buf: ShortArray): Int = synchronized(lock) {
        val r = record
        if (closed || r == null) return -1
        val n = r.read(buf, 0, buf.size)
        if (closed || n < 0) return -1
        total += n
        zeros = if ((0 until n).all { buf[it].toInt() == 0 }) zeros + n else 0
        if (total - checkedAt >= PcmSource.RATE / 2) {
            checkedAt = total
            silenced = isSilenced(r)
        }
        n
    }

    private fun isSilenced(r: AudioRecord): Boolean = Build.VERSION.SDK_INT >= 29 && runCatching {
        app.getSystemService(AudioManager::class.java).activeRecordingConfigurations
            .any { it.clientAudioSessionId == r.audioSessionId && it.isClientSilenced }
    }.getOrDefault(false)

    /** Живой микрофон не даёт ровных нулей даже в тишине. */
    override fun muted(): String? = when {
        silenced -> SILENCED
        zeros >= PcmSource.RATE * 3 / 2 -> ZEROS
        else -> null
    }

    override fun close() {
        if (closed) return
        closed = true
        // stop() прерывает ждущее чтение, иначе release() встал бы за ним.
        runCatching { record?.stop() }
        synchronized(lock) {
            runCatching { suppressor?.release() }
            runCatching { record?.release() }
            record = null
        }
    }

    companion object {
        const val NO_PERMISSION = "нет доступа к микрофону: «Звук и голос» → «Голос EvoDeck» → «Микрофон»"
        const val SILENCED = "система не пускает к микрофону в фоне или отдала его другому приложению"
        const val ZEROS = "микрофон отдаёт тишину"
    }
}
