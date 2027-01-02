package com.evolute.evodeck.core

import com.evolute.evodeck.BuildConfig
import com.evolute.evodeck.core.trip.TripCsv
import com.evolute.evodeck.core.trip.TripMetrics
import com.evolute.evodeck.core.trip.TripStatsCodec
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** Настройки отправки логов на сервер (logsrv). */
object LogConfig {
    /**
     * Адрес logsrv. Берётся из BuildConfig (client/keystore.properties `logBaseUrl`
     * или env EVODECK_LOG_BASE_URL); по умолчанию — плейсхолдер.
     */
    val BASE_URL: String = BuildConfig.LOG_BASE_URL.trimEnd('/')
    // Тот же LOG_API_KEY, что в .env сервера (ключ приёма, X-Api-Key).
    // В git не хранится: `logApiKey` в client/keystore.properties или env EVODECK_LOG_API_KEY.
    val API_KEY: String = BuildConfig.LOG_API_KEY
    /** Сеть (логи, OTA, extras) работает, только если задан сервер и ключ. */
    val ENABLED: Boolean = API_KEY.isNotBlank() && BASE_URL.isNotBlank() && "example.com" !in BASE_URL
}

/**
 * Загрузка файлов на сервер логов: multipart POST /v1/logs частями по [LogDelivery.BATCH_BYTES].
 * Не принятый сервером пакет `diag` не пропадает: он ложится в [LogOutbox] и уходит сам, пока жив основной процесс.
 */
object LogUploader {
    private const val KEPT_KIND = "diag"
    private const val FIRST_CHECK_MS = 60_000L
    private const val CHECK_MS = 5 * 60_000L
    private val OK_TRUE = Regex("\"ok\"\\s*:\\s*true")

    @Volatile private var app: android.content.Context? = null
    @Volatile private var kick = false
    private val working = java.util.concurrent.atomic.AtomicBoolean(false)

    /** При старте основного процесса: дослать то, что не ушло раньше. Пустая очередь ничего не запускает. */
    fun attach(ctx: android.content.Context) {
        if (!LogConfig.ENABLED) return
        app = ctx.applicationContext
        resend()
    }

    private fun outbox(): LogOutbox? = app?.let { LogOutbox(File(it.filesDir, LogOutbox.DIR)) }

    /**
     * Звать не из главного потока: сбои сервера повторяются до двух раз (паузы 3 и 10 с). Не вышло — исключение
     * с причиной; в тексте сказано, сохранён ли пакет.
     */
    @Throws(IOException::class)
    fun uploadFiles(
        device: String,
        kind: String,
        files: List<File>,
        note: String? = null
    ): String {
        if (!LogConfig.ENABLED) return "logs disabled"
        if (files.isEmpty()) return "no files"
        var reply = ""
        val r = LogDelivery.deliver(files) { part -> reply = LogDelivery.withRetry { post(device, kind, note, part) } }
        val why = r.error
        if (why == null || r.left.isEmpty() && r.sent.isNotEmpty()) {
            if (r.rejected.isNotEmpty()) Journal.line("logs: сервер не принял ${r.rejected.joinToString { it.name }}: ${why?.message}")
            // Сервер ответил — самое время дослать отложенное.
            resend(now = true)
            return reply
        }
        val kept = if (kind == KEPT_KIND && r.left.isNotEmpty()) outbox()?.put(r.left, device, kind, note, why) ?: 0 else 0
        if (kept > 0) resend()
        val done = if (r.sent.isNotEmpty()) "Отправлено файлов: ${r.sent.size} из ${files.size}. " else ""
        val later = if (kept > 0) "Сохранено файлов: $kept, EvoDeck дошлёт их сам. " else ""
        throw UploadException(why.fault, done + later + why.message, why.code, why.retryAfterMs)
    }

    private fun post(device: String, kind: String, note: String?, files: List<File>): String =
        send(LogConfig.BASE_URL + "/v1/logs", LogConfig.API_KEY, device, kind, note, files)

    /** Успех — только явное `"ok":true`: страница прокси или точки Wi-Fi с кодом 200 приёмом не считается. */
    internal fun send(url: String, key: String, device: String, kind: String, note: String?, files: List<File>): String {
        val body = Multipart("----evodeck" + System.currentTimeMillis()).apply {
            field("device", device)
            field("kind", kind)
            if (!note.isNullOrBlank()) field("note", note)
            for (f in files) file("files", f)
        }
        val headers = mapOf("X-Api-Key" to key, UploadHttp.ID_HEADER to UploadHttp.uploadId("$device|$kind", files))
        return UploadHttp.post(url, headers, body, { code, text -> code in 200..299 && OK_TRUE.containsMatchIn(text) })
    }

    /** Один поток на процесс, живёт, только пока есть что слать. [now] — не ждать срока повтора. */
    private fun resend(now: Boolean = false) {
        val ctx = app ?: return
        val box = outbox() ?: return
        if (now) kick = true
        if (!working.compareAndSet(false, true)) return
        Thread({
            try {
                if (!kick && !box.isEmpty()) Thread.sleep(FIRST_CHECK_MS)
                while (!box.isEmpty()) {
                    if (TripUploader.hasInternet(ctx)) {
                        val force = kick
                        kick = false
                        box.flush(force) { m, part -> post(m.device, m.kind, m.note, part) }
                    }
                    if (box.isEmpty()) break
                    Thread.sleep(CHECK_MS)
                }
            } catch (t: Throwable) {
                Journal.line("logs: досылка остановлена — ${t.message ?: t.javaClass.simpleName}")
            } finally {
                kick = false
                working.set(false)
            }
        }, "evodeck-log-outbox").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }
}

/**
 * Код установки EvoDeck для сервера логов: случайный, с машиной не связан. Хэш VIN для этого не
 * годится — VIN перебирается по известной маске. Хранится в `files/`, меняется при переустановке.
 */
object InstallId {
    private const val FILE = "install-id"
    private val FORMAT = Regex("dev-[0-9a-f]{16}")

    @Synchronized
    fun get(dir: File): String {
        val f = File(dir, FILE)
        runCatching { f.readText().trim() }.getOrNull()?.takeIf(FORMAT::matches)?.let { return it }
        val bytes = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }
        val id = "dev-" + bytes.joinToString("") { "%02x".format(it) }
        // Не записалось — код разовый: логи не сгруппируются, но и ничего не раскроют.
        runCatching { f.writeText(id) }
        return id
    }
}

/**
 * Сбор и отправка пакета во временном каталоге: любая ошибка (нет места, обрыв ADB, сеть) —
 * [Result.failure] для показа, каталог удаляется при любом исходе.
 */
object DiagJob {
    fun <T> run(workDir: File, block: (File) -> T): Result<T> = try {
        if (!workDir.isDirectory && !workDir.mkdirs()) throw IOException("не создан каталог пакета ${workDir.name}")
        Result.success(block(workDir))
    } catch (e: Exception) {
        Result.failure(e)
    } catch (e: OutOfMemoryError) {
        // Большой снимок или журнал: пакет не собран, но приложение живёт.
        Result.failure(IOException("не хватило памяти на сбор пакета"))
    } finally {
        runCatching { workDir.deleteRecursively() }
    }

    /** Остатки прошлых версий и убитого процесса: снимок экрана и журналы на диске не нужны. */
    fun cleanLeftovers(workRoot: File, oldDir: File?) {
        runCatching { workRoot.deleteRecursively() }
        runCatching {
            oldDir?.listFiles { f -> f.name.startsWith("evodeck-diag-") || f.name.startsWith("evodeck-screen-") }
                ?.forEach { it.delete() }
        }
    }
}

/**
 * Диагностические пакеты («Логи → Отправить» и «Диагностика»): локальные журналы EvoDeck
 * из `files/` и системный журнал. Без Android — покрыто unit-тестами.
 *
 * Файлы не отправляются как есть: каждый копируется в отдельный каталог пакета, большие
 * обрезаются до хвоста [MAX_FILE_BYTES], VIN и серийный номер заменяются кодом [InstallId].
 */
object DiagBundle {
    /** Что берём из `files/` (нет файла или пустой — пропуск). Порядок = порядок в пакете. */
    val FILES = listOf(
        "compat-profile.txt", "compat-props.txt", "compat-names.txt", "compat-values.txt", "compat-symbols.txt",
        "compat-props.prev.txt", "compat-names.prev.txt",
        "learned-session.txt", "learned-bundled.json", "learned-server.json",
        "journal.log", "journal.log.1",
        "boots.log",
        "keeper.log", "keeper.log.1",
        "cover-bridge.log", "installallow-bridge.log", "logfix-bridge.log",
        "carmode-bridge.log", "mute-voice.log", "car-voice.log", "avas.log",
        "speedup-keep.log",
        "power.log", "power.log.1",
        "hvac.log", "platform-adapter.log", "media-start.log",
        "dialplus.log", "dialplus.log.1",
        "call-resume.log", "call-resume.log.1",
        "last-crash.txt",
        "rpm-capture.log", "rpm-capture.prev.log",
        "engine-rpm-proven-0x2140016c",
        "climate_calibration.txt",
        "pedal-catch.txt", "pedal-signal.txt", "navi-map.txt",
        "vehicle.json"
    )

    /** Больше — только хвост (свежие строки важнее): сервер и мобильная сеть не резиновые. */
    const val MAX_FILE_BYTES = 1_000_000L

    /** Короче — не считаем VIN/серийником (иначе «замена» побьёт обычные слова/числа). */
    const val MIN_RAW_LEN = 6

    /**
     * Одной командой все идентификаторы машины. Последняя строка — [IDS_OK]: без неё список неполный,
     * и системный журнал отправлять нельзя (маскировать нечем).
     */
    const val IDS_CMD = "getprop seres.vehicle.config.vin; getprop ro.serialno; getprop ro.boot.serialno; echo evo-ids-ok"
    private const val IDS_OK = "evo-ids-ok"

    /** Идентификаторы из вывода [IDS_CMD]; null — команда не выполнилась до конца. */
    fun parseIds(output: String): List<String>? {
        val lines = output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.lastOrNull() != IDS_OK) return null
        return lines.dropLast(1).filter { it.length >= MIN_RAW_LEN && !it.equals("unknown", ignoreCase = true) }.distinct()
    }

    /** `androidboot.serialno=…` (dmesg), `[ro.serialno]: [...]` (getprop) и USB `SerialNumber:`. */
    private val SERIAL_KEY = Regex("(serialno(?:=|\\]:\\s*\\[))[^\\s\\],\"]+")
    private val USB_SERIAL_KEY = Regex("(?i)(SerialNumber:\\s*)[^\\s,;]+")
    private val SERIAL_LABEL = Regex("(?i)(\\bSerial(?: Number)?\\s*[:=]\\s*)[^\\s,;]+")
    private val IMEI_LABEL = Regex("(?i)(\\b(?:IMEI|IMEISV|MEID)\\s*[:=]\\s*)[0-9A-Fa-f-]{6,20}")

    private val VIN_KEY = Regex("(\"(?:vin|VIN|Vin)\"\\s*:\\s*)\"[^\"]*\"")
    private val IMEI_LIKE = Regex("(?<!\\d)\\d{15}(?!\\d)")

    /** 17 знаков VIN (без I/O/Q), хотя бы одна буква и одна цифра; только верхний регистр. */
    private val VIN_LIKE = Regex("(?<![A-Z0-9])(?=[A-HJ-NPR-Z0-9]*[A-HJ-NPR-Z])(?=[A-HJ-NPR-Z0-9]*[0-9])[A-HJ-NPR-Z0-9]{17}(?![A-Z0-9])")

    /** Существующие непустые файлы пакета из [dir]. */
    fun select(dir: File): List<File> {
        val proven = runCatching {
            dir.listFiles { f -> f.isFile && f.name.startsWith("engine-rpm-proven-") }
                ?.sortedBy { it.name } ?: emptyList()
        }.getOrDefault(emptyList())
        // Подтверждённые привязки «Обучения действиям», по файлу на прошивку.
        val learned = runCatching {
            dir.listFiles { f -> f.isFile && f.name.startsWith("learned-actions-") && f.name.endsWith(".json") }
                ?.sortedBy { it.name } ?: emptyList()
        }.getOrDefault(emptyList())
        return (FILES.map { File(dir, it) } + proven + learned + tripStats(dir))
            .distinctBy { it.name }
            .filter { it.isFile && it.length() > 0 }
    }

    /** Итоги поездок: текущая и [TRIP_STATS] последних (сотни байт каждая). Сами CSV в пакет не идут. */
    private fun tripStats(dir: File): List<File> {
        val trips = File(dir, "trips")
        val last = trips.listFiles { f -> f.isFile && f.name.startsWith("trip_") && f.name.endsWith(".stats") }
            ?.sortedByDescending { it.name }?.take(TRIP_STATS) ?: emptyList()
        return listOf(File(trips, "live.stats")) + last
    }

    /** Список записей поездок: имя, размер, время, чем закрыта. null — записей нет. */
    fun tripsMeta(dir: File): String? {
        val csv = File(dir, "trips").listFiles { f -> f.isFile && f.name.startsWith("trip_") && f.name.endsWith(".csv") }
            ?.sortedByDescending { it.name }?.takeIf { it.isNotEmpty() } ?: return null
        return csv.take(TRIPS_META).joinToString("\n", "записей: ${csv.size}\n", "\n") { f ->
            val base = f.nameWithoutExtension
            fun has(ext: String) = File(f.parentFile, "$base.$ext").isFile
            "${f.name} ${f.length()} Б mtime=${f.lastModified()}" +
                (if (has("stats")) " stats" else " БЕЗ stats") + (if (has("closed")) " closed" else "")
        }
    }

    /**
     * Выжимка поездок: строка на минуту, `мин..макс` по ДВС, батарее и скорости. Сам CSV (десятки МБ) в
     * пакет не идёт, а без него не видно, работал ли ДВС, когда сигнал оборотов молчал. Берутся
     * [DIGEST_LATEST] последних записей и ещё [DIGEST_DOUBT], где топливный запас упал при нуле моточасов:
     * такая запись после первой же ночи перестаёт быть последней.
     */
    fun tripDigest(dir: File): String? {
        val all = File(dir, "trips").listFiles { f -> f.isFile && f.name.startsWith("trip_") && f.name.endsWith(".csv") }
            ?.sortedByDescending { it.name } ?: return null
        val doubt = all.drop(DIGEST_LATEST).filter { f ->
            val st = runCatching { TripStatsCodec.decode(File(f.parentFile, f.nameWithoutExtension + ".stats").readText()) }.getOrNull()
            st != null && st.engineMs == 0L && (TripMetrics.fuelRangeDropKm(st) ?: 0) >= TripMetrics.MIN_RANGE_DROP_KM
        }.take(DIGEST_DOUBT)
        // Одна нечитаемая запись не отнимает остальные.
        return (all.take(DIGEST_LATEST) + doubt).mapNotNull { f -> runCatching { digest(f) }.getOrNull() }
            .takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    private fun digest(csv: File): String? {
        val rows = ArrayDeque<String>()
        csv.bufferedReader().use { r ->
            val head = TripCsv.header(r.readLine() ?: return null)
            val need = (DIGEST_SPAN + DIGEST_LAST + "wall_time").mapNotNull { head[it] }.maxOrNull() ?: return null
            var minute = ""
            val span = LinkedHashMap<String, ClosedFloatingPointRange<Double>>()
            val last = LinkedHashMap<String, String>()
            fun flush() {
                if (minute.isEmpty()) return
                rows += minute + DIGEST_SPAN.joinToString("") { c ->
                    " $c=" + (span[c]?.let { if (it.start == it.endInclusive) num(it.start) else "${num(it.start)}..${num(it.endInclusive)}" } ?: "-")
                } + DIGEST_LAST.joinToString("") { " $it=${last[it] ?: "-"}" }
                if (rows.size > DIGEST_ROWS) rows.removeFirst()
                span.clear()
                last.clear()
            }
            r.lineSequence().forEach { line ->
                val c = TripCsv.split(line, need + 1)
                fun at(n: String) = head[n]?.let(c::getOrNull).orEmpty()
                val m = at("wall_time").take(16)
                // После обрыва питания в файле бывают нули и куски строк.
                if (!DIGEST_TIME.matches(m)) return@forEach
                if (m != minute) { flush(); minute = m }
                for (n in DIGEST_SPAN) {
                    val v = at(n).toDoubleOrNull()?.takeIf { it.isFinite() } ?: continue
                    val o = span[n]
                    span[n] = if (o == null) v..v else minOf(o.start, v)..maxOf(o.endInclusive, v)
                }
                for (n in DIGEST_LAST) at(n).takeIf { it.isNotEmpty() }?.let { last[n] = it }
            }
            flush()
        }
        return if (rows.isEmpty()) null else rows.joinToString("\n", "${csv.name}\n", "\n")
    }

    private fun num(v: Double) = if (v == Math.rint(v)) v.toLong().toString() else "%.1f".format(java.util.Locale.US, v)
    private val DIGEST_SPAN = listOf("speed", "engine_rpm", "engine_load", "batt_kw")
    private val DIGEST_LAST = listOf("soc", "range_ev", "range_fuel")
    private const val DIGEST_ROWS = 600
    private const val DIGEST_LATEST = 2
    private const val DIGEST_DOUBT = 2
    private val DIGEST_TIME = Regex("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d")

    const val TRIP_STATS = 5
    private const val TRIPS_META = 40

    /** Все [ids] → [masked]: точные значения, ключи `"vin"`/`serialno` и всё похожее на VIN. */
    fun redact(text: String, ids: List<String>, masked: String): String {
        var s = text
        // Длинные первыми: короткий может быть частью длинного.
        for (raw in ids.filter { it.length >= MIN_RAW_LEN }.sortedByDescending { it.length }) {
            s = s.replace(raw, masked, ignoreCase = true)
        }
        s = SERIAL_KEY.replace(s) { it.groupValues[1] + masked }
        s = USB_SERIAL_KEY.replace(s) { it.groupValues[1] + masked }
        s = SERIAL_LABEL.replace(s) { it.groupValues[1] + masked }
        s = IMEI_LABEL.replace(s) { it.groupValues[1] + masked }
        s = IMEI_LIKE.replace(s) { if (luhn(it.value)) masked else it.value }
        s = VIN_KEY.replace(s) { "${it.groupValues[1]}\"$masked\"" }
        s = VIN_LIKE.replace(s, masked)
        return s
    }

    /** IMEI — 15 цифр с контрольной суммой Луна; обычные длинные числа не трогаем. */
    internal fun luhn(digits: String): Boolean {
        var sum = 0
        var double = false
        for (c in digits.reversed()) {
            var d = c - '0'
            if (d !in 0..9) return false
            if (double) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
            double = !double
        }
        return sum % 10 == 0
    }

    /** Готовый текст → файл пакета, сразу обезличенный; у «Диагностики» — со сводкой [ScreenDiag] в начале. Ошибка записи — наружу. */
    fun writeText(outDir: File, name: String, text: String, ids: List<String>, masked: String): File =
        File(outDir, name).apply { writeText(redact(ScreenDiag.head(name, text), ids, masked)) }

    /** Хвост файла не длиннее [max] байт (с начала обрезанного куска — до первого `\n`). */
    fun readTail(f: File, max: Long = MAX_FILE_BYTES): String {
        val len = f.length()
        if (len <= max) return f.readText(Charsets.UTF_8)
        java.io.RandomAccessFile(f, "r").use { raf ->
            raf.seek(len - max)
            val buf = ByteArray(max.toInt())
            raf.readFully(buf)
            val text = String(buf, Charsets.UTF_8)
            val nl = text.indexOf('\n')
            val body = if (nl in 0 until text.length - 1) text.substring(nl + 1) else text
            return "… обрезано: ${len - max} байт из $len в начале …\n$body"
        }
    }

    /**
     * Копии файлов [select] из [srcDir] в [outDir] (создаётся), обезличенные и обрезанные.
     * Нечитаемый файл пропускается; ошибка записи (нет места) — исключение, а не пустой пакет. [extra] — уже готовые файлы (снимок logcat), их
     * текст тоже обезличивается.
     */
    fun prepare(srcDir: File, outDir: File, ids: List<String>, masked: String, extra: List<File> = emptyList()): List<File> {
        outDir.mkdirs()
        val out = ArrayList<File>()
        val extraLive = extra.filter { it.isFile && it.length() > 0 }.associateBy { it.name }.toMutableMap()
        if ("live.stats" !in extraLive) {
            runCatching { com.evolute.evodeck.core.trip.TripStore.readLiveFromBus(300L) }
                .getOrNull()
                ?.takeIf { com.evolute.evodeck.core.trip.TripStore.isFresh(it, System.currentTimeMillis()) }
                ?.let { st ->
                    val f = File(outDir, "live.stats")
                    if (runCatching { f.writeText(com.evolute.evodeck.core.trip.TripStatsCodec.fileText(st)) }.isSuccess) {
                        extraLive["live.stats"] = f
                    }
                }
        }
        val merged = ArrayList<File>()
        val src = select(srcDir)
        for (f in src) merged += extraLive[f.name] ?: f
        for (f in extraLive.values) if (merged.none { it.name == f.name }) merged += f
        for (f in merged) {
            // Текст читается целиком до записи: dst == f (extra уже в outDir) безопасно.
            val text = runCatching { readTail(f) }.getOrNull() ?: continue
            out += writeText(outDir, f.name, text, ids, masked)
        }
        if (out.isEmpty()) throw IOException("пакет пуст: журналы не прочитаны")
        runCatching { tripsMeta(srcDir) }.getOrNull()?.let { out += writeText(outDir, "trips-meta.txt", it, ids, masked) }
        runCatching { tripDigest(srcDir) }.getOrNull()?.let { out += writeText(outDir, "trip-minutes.txt", it, ids, masked) }
        return out
    }

    /** Короткая сводка для журнала/диалога: имена и размеры. */
    fun describe(files: List<File>): String =
        "${files.size} файл(ов), ${files.sumOf { it.length() } / 1024} КБ: " +
            files.joinToString(", ") { it.name }.take(300)
}

/**
 * multipart/form-data с заранее посчитанной длиной: [UploadHttp] включает
 * fixed-length streaming, и HttpURLConnection не буферизует всё тело (логи/CSV)
 * в памяти. Длина файла фиксируется при добавлении; пишется ровно столько байт —
 * дописанный во время отправки хвост уйдёт следующей загрузкой, а усечённый файл
 * даёт IOException (заголовок длины уже отправлен).
 */
internal class Multipart(val boundary: String) {
    private class Part(val head: ByteArray, val value: ByteArray?, val file: File?, val fileLen: Long)

    private val parts = ArrayList<Part>()

    fun field(name: String, value: String) {
        val head = "--$boundary\r\nContent-Disposition: form-data; name=\"${safe(name)}\"\r\n\r\n"
        parts += Part(head.toByteArray(Charsets.UTF_8), value.toByteArray(Charsets.UTF_8), null, 0L)
    }

    fun file(name: String, file: File) {
        val head = "--$boundary\r\nContent-Disposition: form-data; name=\"${safe(name)}\"; " +
            "filename=\"${safe(file.name)}\"\r\nContent-Type: application/octet-stream\r\n\r\n"
        parts += Part(head.toByteArray(Charsets.UTF_8), null, file, file.length())
    }

    private val tail get() = "--$boundary--\r\n".toByteArray(Charsets.UTF_8)

    /** Полная длина тела в байтах. */
    fun length(): Long =
        parts.sumOf { it.head.size.toLong() + (it.value?.size?.toLong() ?: it.fileLen) + 2L } + tail.size

    fun writeTo(out: OutputStream) {
        val crlf = "\r\n".toByteArray(Charsets.UTF_8)
        for (p in parts) {
            out.write(p.head)
            if (p.value != null) {
                out.write(p.value)
            } else if (p.file != null) {
                copyExactly(p.file, p.fileLen, out)
            }
            out.write(crlf)
        }
        out.write(tail)
    }

    private fun copyExactly(f: File, len: Long, out: OutputStream) {
        val file = runCatching { f.inputStream() }.getOrElse { throw LocalFileException("${f.name}: файл не читается") }
        file.use { input ->
            val buf = ByteArray(64 * 1024)
            var left = len
            while (left > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) throw LocalFileException("${f.name}: файл укоротился во время отправки")
                out.write(buf, 0, n)
                left -= n
            }
        }
    }

    /** Кавычки и переводы строк в имени сломали бы заголовок части. */
    private fun safe(s: String): String = s.replace(Regex("[\"\\r\\n]"), "_")
}
