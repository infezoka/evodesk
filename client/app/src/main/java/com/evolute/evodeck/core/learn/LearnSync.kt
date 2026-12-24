package com.evolute.evodeck.core.learn

import android.content.Context
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.DiagBundle
import com.evolute.evodeck.core.DiagJob
import com.evolute.evodeck.core.InstallId
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.LogConfig
import com.evolute.evodeck.core.LogUploader
import com.evolute.evodeck.core.compat.CompatRuntime
import com.evolute.evodeck.core.compat.Firmware
import com.evolute.evodeck.core.power.PowerGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Обмен привязками с logsrv (docs/FIRMWARE-COMPAT.md). Отправка — только по кнопке. Загрузка — сама, раз в сутки:
 * сервер отдаёт проверенные привязки именно этой прошивки, и действуют они только на чтение.
 */
object LearnSync {
    private const val CHECKED = "learned-server.checked"
    private const val FRESH_MS = 24 * 3_600_000L
    private const val FIRST_MS = 90_000L
    private const val RETRY_MS = 10 * 60_000L
    private const val TRIES = 3

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)
    private val busy = AtomicBoolean(false)

    val enabled: Boolean get() = LogConfig.ENABLED

    /** Из основного процесса; повторный вызов — no-op. */
    fun start(app: Context) {
        if (!enabled || !started.compareAndSet(false, true)) return
        scope.launch {
            val fw = CompatRuntime.profile.filterNotNull().first().firmware
            delay(FIRST_MS)
            repeat(TRIES) {
                if (fresh(app.filesDir, fw, System.currentTimeMillis())) return@launch
                PowerGate.screenOnFlow.first { it }
                if (fetch(app, fw).isSuccess) return@launch
                delay(RETRY_MS)
            }
        }
    }

    /** Для этой прошивки сервер уже спрашивали не позже суток назад. */
    internal fun fresh(dir: File, fw: Firmware, now: Long): Boolean = runCatching {
        val (id, at) = File(dir, CHECKED).readText().trim().split(' ')
        id == fw.shareId() && now - at.toLong() in 0 until FRESH_MS
    }.getOrDefault(false)

    /** Загрузить привязки для [fw]. Успех — число действующих; 0 — на сервере для этой прошивки пока ничего. */
    suspend fun fetch(ctx: Context, fw: Firmware): Result<Int> = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        runCatching {
            val (code, text) = http("GET", "/v1/learned/${fw.shareId()}", null)
            val texts = when (code) {
                200 -> {
                    val book = LearnedBook.parse(text) ?: throw IOException("ответ сервера не разобран")
                    if (book.firmware != fw) throw IOException("сервер ответил про другую прошивку")
                    listOf(text)
                }
                // Для этой прошивки пока ничего или привязки отозваны; старый сервер отвечает иначе.
                404 -> if ("no learned actions" in text) emptyList() else throw IOException("сервер не умеет отдавать привязки — обновите logsrv")
                else -> throw IOException("HTTP $code")
            }
            val n = LearnedStore(app.filesDir).installShared(LearnedStore.SERVER, fw, texts)
            File(app.filesDir, CHECKED).writeText("${fw.shareId()} ${System.currentTimeMillis()}")
            Journal.line("learn: с сервера привязок: $n")
            CompatRuntime.reloadIds(app)
            n
        }.onFailure { Journal.line("learn: сервер привязок — ${(it.message ?: it.javaClass.simpleName).take(160)}") }
    }

    /**
     * По кнопке: проверенные и непроверенные привязки этой машины и журналы EvoDeck. Логи обезличены как в
     * «Отправить разработчику»; системный журнал не нужен и не берётся. Успех — строка для экрана.
     */
    suspend fun upload(ctx: Context, fw: Firmware): Result<String> = withContext(Dispatchers.IO) {
        if (!enabled) return@withContext Result.failure(IOException("в этой сборке не задан сервер"))
        if (!busy.compareAndSet(false, true)) return@withContext Result.failure(IOException("отправка уже идёт"))
        val app = ctx.applicationContext
        try {
            val book = LearnedStore(app.filesDir).book(fw)
            if (book.bindings.isEmpty()) return@withContext Result.failure(IOException("пока нечего отправлять"))
            val device = InstallId.get(app.filesDir)
            // Сначала логи: если сервер ещё старый, разработчик всё равно получит файл привязок.
            DiagJob.run(File(app.cacheDir, "learn-upload")) { dir ->
                val ids = vehicleIds(app) ?: throw IOException("нет связи с ADB: VIN не прочитан, скрыть его в логах нечем")
                val files = DiagBundle.prepare(app.filesDir, dir, ids, device)
                LogUploader.uploadFiles(device, "learned", files, "learned ${fw.shareId()}")
                files.size
            }.mapCatching { n ->
                val (code, text) = http("POST", "/v1/learned?device=$device", book.copy(bindings = book.bindings.mapValues { it.value.withoutCommand() }).toJson())
                val ok = book.bindings.values.count { it.verified }
                val tail = "логов $n файл(ов), код машины $device"
                when (code) {
                    200 -> "Отправлено: привязок ${book.bindings.size}, из них проверено $ok; $tail"
                    404, 405 -> "Логи отправлены ($tail), но сервер ещё не умеет сопоставлять прошивки — обновите logsrv"
                    else -> throw IOException("логи отправлены, привязки — нет: HTTP $code ${text.take(120)}")
                }
            }.onSuccess { Journal.line("learn: $it") }
                .onFailure { Journal.line("learn: отправка не удалась — ${(it.message ?: it.javaClass.simpleName).take(200)}") }
        } finally {
            busy.set(false)
        }
    }

    private fun vehicleIds(app: Context): List<String>? {
        val adb = Adb(app, socketTimeout = 8_000)
        return try {
            adb.connect()
            DiagBundle.parseIds(adb.shell(DiagBundle.IDS_CMD).output)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { adb.close() }
        }
    }

    private fun http(method: String, path: String, body: String?): Pair<Int, String> {
        val conn = URL(LogConfig.BASE_URL + path).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("X-Api-Key", LogConfig.API_KEY)
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.use { readLimited(it) } ?: ""
            code to text
        } finally {
            conn.disconnect()
        }
    }

    private fun readLimited(input: java.io.InputStream): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > LearnedBook.MAX_CHARS * 2) throw IOException("ответ сервера слишком большой")
        }
        return out.toString("UTF-8")
    }
}
