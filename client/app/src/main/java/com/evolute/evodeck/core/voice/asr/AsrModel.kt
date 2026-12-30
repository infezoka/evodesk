package com.evolute.evodeck.core.voice.asr

import android.content.Context
import android.os.Environment
import com.evolute.evodeck.core.Applier
import com.evolute.evodeck.core.Journal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/**
 * Русская модель Vosk: 44 МБ в архиве, 87 МБ на диске, Apache 2.0. В APK и в git её нет: обновление EvoDeck не должно тащить её каждый раз.
 * Ставится один раз — с сайта автора или из файла, который положили на машину. Архив принимаем только с известной суммой SHA-256.
 */
object AsrModel {

    const val NAME = "vosk-model-small-ru-0.22"
    const val ZIP = "$NAME.zip"
    const val URL_ZIP = "https://alphacephei.com/vosk/models/$ZIP"
    const val ZIP_BYTES = 46_236_750L
    const val SHA256 = "961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4"
    /** Распаковано 91 МБ плюс архив и запас. */
    const val NEED_FREE = 160L * 1024 * 1024
    private const val UNPACKED_MAX = 120L * 1024 * 1024
    private const val READY = "evodeck-ready"
    private val MUST_HAVE = listOf("am/final.mdl", "conf/model.conf", "graph/HCLr.fst", "graph/Gr.fst", "ivector/final.ie")

    sealed interface State {
        object Missing : State
        object Ready : State
        data class Busy(val text: String) : State
        data class Failed(val reason: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Missing)
    val state: StateFlow<State> = _state
    private val busy = AtomicBoolean()
    private val stop = AtomicBoolean()

    fun dir(ctx: Context): File = File(File(ctx.filesDir, "asr"), NAME)

    fun ready(dir: File): Boolean = File(dir, READY).isFile && MUST_HAVE.all { File(dir, it).length() > 0 }

    fun problem(ctx: Context): String? = when {
        ready(dir(ctx)) -> null
        busy.get() -> "модель распознавания ещё устанавливается"
        else -> "нет модели распознавания: «Звук и голос» → «Голос EvoDeck» → «Скачать модель»"
    }

    fun refresh(ctx: Context): State {
        if (!busy.get()) {
            val now = _state.value
            _state.value = if (ready(dir(ctx))) State.Ready else (now as? State.Failed) ?: State.Missing
        }
        return _state.value
    }

    fun cancel() = stop.set(true)

    /** Поставить модель: сначала файл на машине, потом сайт. Сразу возвращается; ход — в [state]. */
    fun install(ctx: Context) {
        if (!busy.compareAndSet(false, true)) return
        stop.set(false)
        val app = ctx.applicationContext
        _state.value = State.Busy("ищу файл на машине")
        thread(name = "evodeck-asr-model") {
            val result = runCatching { installNow(app) }.fold({ State.Ready }, {
                State.Failed(if (stop.get()) "установка отменена" else it.message ?: it.javaClass.simpleName)
            })
            busy.set(false)
            _state.value = result
            Journal.line("голос EvoDeck: модель " + if (result is State.Failed) "не установлена — ${result.reason}" else "установлена")
        }
    }

    fun remove(ctx: Context): Boolean {
        if (busy.get() || !VoskEngine.shared(ctx).release()) return false
        val ok = dir(ctx).deleteRecursively()
        _state.value = if (ready(dir(ctx))) State.Ready else State.Missing
        return ok
    }

    private fun installNow(app: Context) {
        val root = File(app.filesDir, "asr").apply { mkdirs() }
        if (root.usableSpace < NEED_FREE) error("мало места: нужно ${NEED_FREE / 1024 / 1024} МБ, свободно ${root.usableSpace / 1024 / 1024} МБ")
        val zip = File(root, "$ZIP.part")
        try {
            val local = local(app)
            if (local != null) {
                Journal.line("голос EvoDeck: модель из файла ${local.path}")
                local.inputStream().use { save(it, zip, "копирую") }
            } else {
                download(zip)
            }
            unpack(zip, root)
        } finally {
            zip.delete()
        }
    }

    /** Куда можно положить архив без интернета. Из «Загрузок» приложению читать нельзя — копируем через root ADB. */
    private fun local(app: Context): File? {
        val own = app.getExternalFilesDir(null)?.let { File(it, ZIP) }
        @Suppress("DEPRECATION")
        val downloads = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), ZIP)
        fun ok(f: File?) = f != null && f.canRead() && f.length() == ZIP_BYTES
        if (ok(own)) return own
        if (ok(downloads)) return downloads
        if (own == null) return null
        runCatching { Applier.shell(app, "[ -f '${downloads.path}' ] && cp '${downloads.path}' '${own.path}' && chmod 644 '${own.path}'; true") }
        return own.takeIf { ok(it) }
    }

    private fun download(to: File) {
        _state.value = State.Busy("соединяюсь с alphacephei.com")
        val c = URL(URL_ZIP).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        try {
            val code = runCatching { c.responseCode }.getOrElse { error("нет связи с alphacephei.com: ${it.message ?: it.javaClass.simpleName}") }
            if (code != 200) error("сайт модели ответил $code")
            c.inputStream.use { save(it, to, "скачиваю") }
        } finally {
            c.disconnect()
        }
    }

    private fun save(from: InputStream, to: File, what: String) {
        val sum = MessageDigest.getInstance("SHA-256")
        var total = 0L
        var shown = -1L
        to.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                if (stop.get()) error("отменено")
                val n = from.read(buf)
                if (n < 0) break
                total += n
                if (total > ZIP_BYTES) error("файл больше, чем должен быть")
                sum.update(buf, 0, n)
                out.write(buf, 0, n)
                val percent = total * 100 / ZIP_BYTES
                if (percent != shown) {
                    shown = percent
                    _state.value = State.Busy("$what модель: $percent %")
                }
            }
        }
        if (total != ZIP_BYTES) error("файл не дошёл целиком: $total из $ZIP_BYTES байт")
        val hex = sum.digest().joinToString("") { "%02x".format(it) }
        if (hex != SHA256) error("сумма файла не совпала — это другой файл")
    }

    /** Распаковать рядом и переименовать: прерванная установка не выглядит готовой. */
    internal fun unpack(zip: File, root: File) {
        _state.value = State.Busy("распаковываю модель")
        val tmp = File(root, "unpack").apply { deleteRecursively(); mkdirs() }
        try {
            extract(zip, tmp)
            val got = File(tmp, NAME)
            MUST_HAVE.firstOrNull { File(got, it).length() == 0L }?.let { error("в архиве нет $it") }
            File(got, READY).writeText(SHA256)
            val dir = File(root, NAME)
            dir.deleteRecursively()
            if (!got.renameTo(dir)) error("не удалось поставить модель на место")
        } finally {
            tmp.deleteRecursively()
        }
    }

    internal fun extract(zip: File, to: File) {
        val base = to.canonicalPath + File.separator
        var total = 0L
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val f = File(to, e.name)
                if (!(f.canonicalPath + File.separator).startsWith(base)) error("недопустимый путь в архиве")
                if (e.isDirectory) {
                    f.mkdirs()
                    continue
                }
                f.parentFile?.mkdirs()
                f.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = z.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > UNPACKED_MAX) error("архив распаковывается слишком большим")
                        out.write(buf, 0, n)
                    }
                }
            }
        }
    }
}
