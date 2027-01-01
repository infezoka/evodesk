package com.evolute.evodeck.core

import android.content.Context
import android.os.SystemClock
import com.evolute.evodeck.core.trip.BattPower
import com.evolute.evodeck.core.trip.PowerUnit
import com.evolute.evodeck.core.trip.TripAccumulator
import com.evolute.evodeck.core.trip.TripCsv
import com.evolute.evodeck.core.trip.TripLiveBus
import com.evolute.evodeck.core.trip.TripMetrics
import com.evolute.evodeck.core.trip.TripResume
import com.evolute.evodeck.core.trip.TripSample
import com.evolute.evodeck.core.trip.TripStats
import com.evolute.evodeck.core.trip.TripStatsCodec
import com.evolute.evodeck.core.trip.TripStore
import com.evolute.evodeck.core.trip.TripUploadPlan
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Запись поездки в CSV (1 Гц) + интегралы через [TripAccumulator]. Текущая
 * статистика публикуется в RAM-канал [TripLiveBus] (без записи на флэш), итог —
 * в `trip_*.stats` при сбросе буфера CSV (~64 КБ) и на stop/rotate.
 *
 * Один писатель: [start] вызывается только после `VehicleGateway.acquireFeed()`,
 * поэтому UI-процесс без feed-лока не открывает второй файл. «Новая поездка» из
 * другого процесса идёт файлом-запросом `trips/rotate.req` ([requestRotate]).
 *
 * Ничего не пишет в машину.
 */
object TripLogger {

    private const val UPLOAD_EVERY_MS = 120_000L
    private const val CSV_FLUSH_BYTES = 64 * 1024
    private const val KEEP_FILES = 100
    internal const val CSV_FLUSH_THRESHOLD = CSV_FLUSH_BYTES
    internal fun shouldFlushCsv(pendingBytes: Int): Boolean = pendingBytes >= CSV_FLUSH_THRESHOLD

    private val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
    private val nameFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    private var file: File? = null
    private var out: OutputStream? = null
    private val pending = StringBuilder()
    private var acc: TripAccumulator? = null
    private var pendingBytes = 0
    private var job: Job? = null
    private var startJob: Job? = null
    /** Отправка после остановки: ждёт, пока поездку уже нельзя продолжить. */
    private var tail: Job? = null
    private var appCtx: Context? = null
    private var lastRowTs = 0L
    /** `elapsedRealtime` прошлого кадра; 0 — в этой сессии кадров ещё не было. */
    private var lastFrameAt = 0L
    private var faultLogged = false

    /** Идёт фоновое открытие сессии ([start]); [startGen] отменяет его при [stop]. */
    private var starting = false
    private var startGen = 0

    /**
     * Начать (или продолжить) запись. Зовётся из VehicleGateway.start() в главном
     * потоке, поэтому весь диск — prune (до сотни sidecar), поиск продолжения,
     * открытие CSV — уходит в IO; кадры до открытия не пишутся (миллисекунды).
     *
     * [resume] = true: если самая свежая поездка закончилась не раньше
     * [TripResume.WINDOW_MS] назад (сон ГУ, передержка потока), дописываем тот же
     * CSV и продолжаем счёт через [TripAccumulator.restore]. «Новая поездка» — false.
     */
    @Synchronized
    fun start(ctx: Context, resume: Boolean = true) {
        if (file != null || starting) return
        tail?.cancel()
        tail = null
        val app = ctx.applicationContext
        appCtx = app
        starting = true
        val gen = ++startGen
        startJob = CoroutineScope(Dispatchers.IO).launch {
            if (gen != startGen || !starting) return@launch
            val dir = TripStore.dir(app)
            // prune ДО открытия нового файла: иначе он удалит только что созданный заголовок (<512 Б).
            val lost = TripStore.pruneDir(dir, KEEP_FILES) { gen != startGen || !starting }
            if (lost.isNotEmpty() && TripUploader.settings(app).enabled) {
                Journal.line("trip log: место кончилось, удалены неотправленные: ${lost.joinToString().take(200)}")
            }
            if (gen != startGen || !starting) return@launch
            val cont = if (resume) TripResume.find(dir, System.currentTimeMillis()) else null
            if (gen != startGen || !starting) return@launch
            runCatching { TripStore.liveFile(app).delete() }
            synchronized(this@TripLogger) {
                if (gen != startGen || !starting) return@launch // stop() успел раньше
                starting = false
                openSession(app, dir, cont)
            }
        }
    }

    private fun openSession(app: Context, dir: File, cont: TripResume.Candidate?) {
        if (file != null) return
        closeWriter()
        if (cont != null) {
            val w = runCatching { openAppend(cont.csv) }.getOrNull()
            if (w != null) {
                out = w
                file = cont.csv
                acc = TripAccumulator.restore(cont.stats)
                // Маркер .uploaded перестанет совпадать (size/mtime) — после stop
                // дополненная поездка уйдёт ещё раз, целиком и один раз.
                resetCounters(app)
                Journal.line("trip log: продолжение ${cont.csv.name}")
                return
            }
            Journal.line("trip log: не продолжить ${cont.csv.name} — новый файл")
        }
        val base = "trip_${nameFmt.format(Date())}"
        var f = File(dir, "$base.csv")
        var n = 2
        while (f.exists()) {
            f = File(dir, "${base}_$n.csv")
            n++
        }
        val w = runCatching { open(f) }.getOrElse {
            Journal.line("trip log: не открыть ${f.name}: ${it.message}")
            return
        }
        out = w
        file = f
        acc = TripAccumulator()
        resetCounters(app)
        Journal.line("trip log: ${f.name}")
    }

    private fun resetCounters(app: Context) {
        lastRowTs = 0L
        lastFrameAt = 0L
        pending.setLength(0)
        pendingBytes = 0
        faultLogged = false
        TripStore.clearRotateRequest(app)
        job?.cancel()
        // Раз в 2 мин — только очередь ЗАКРЫТЫХ поездок (не ушедших из-за сети).
        // Текущий CSV здесь не отправляем: раньше он уходил целиком при каждом
        // приросте ≥64 КБ, т.е. каждые ~2 мин (повторы на сервере 20.12.2026).
        job = CoroutineScope(Dispatchers.IO).launch {
            while (isActive) {
                delay(UPLOAD_EVERY_MS)
                val cur = currentFile() ?: break
                runCatching { TripUploader.flushPending(app, 1, skip = cur, manual = false) }
            }
        }
    }

    /** Дописывает существующий CSV без повторного заголовка. */
    private fun openAppend(f: File): OutputStream {
        require(f.isFile) { "нет файла ${f.name}" }
        return FileOutputStream(f, true)
    }

    /** Открывает файл с заголовком; ошибка — на совести вызывающего. */
    private fun open(f: File): OutputStream {
        val o = FileOutputStream(f, false)
        try {
            o.write((TripCsv.HEADER + "\n").toByteArray(Charsets.UTF_8))
            o.flush()
            return o
        } catch (t: Throwable) {
            runCatching { o.close() }
            throw t
        }
    }

    private fun closeWriter() {
        val o = out ?: return
        out = null
        val data = if (pending.isNotEmpty()) pending.toString().toByteArray(Charsets.UTF_8) else null
        pending.setLength(0)
        pendingBytes = 0
        runCatching {
            if (data != null) o.write(data)
            o.flush()
        }
        runCatching { o.close() }
    }

    @Synchronized
    fun record(s: VehicleGateway.State) {
        val a = acc ?: return
        val w = out
        runCatching {
            val frameAt = s.receivedAtMs ?: 0L
            if (TripResume.pauseEndsTrip(lastFrameAt, frameAt)) {
                Journal.line("trip log: пауза ${(frameAt - lastFrameAt) / 60_000} мин — новая поездка")
                rotate()
                return
            }
            if (frameAt > 0L) lastFrameAt = frameAt
            a.feed(TripSample.of(s))
            val stats = a.stats()
            TripLiveBus.publish(TripStatsCodec.fileText(stats))
            val ctx = appCtx
            if (ctx != null && TripStore.takeRotateRequest(ctx) && !TripResume.justStarted(stats)) {
                rotate()
                return
            }
            if (w != null && (lastRowTs == 0L || s.ts - lastRowTs >= 1_000L || s.ts < lastRowTs)) {
                lastRowTs = s.ts
                val line = row(s, a) + "\n"
                pending.append(line)
                pendingBytes += line.toByteArray(Charsets.UTF_8).size
                if (shouldFlushCsv(pendingBytes)) {
                    w.write(pending.toString().toByteArray(Charsets.UTF_8))
                    w.flush()
                    pending.setLength(0)
                    pendingBytes = 0
                    writeSidecar()
                }
            }
        }.onFailure { t ->
            if (t is IOException) {
                closeWriter()
                Journal.line("trip log: запись остановлена: ${t.message}")
            } else if (!faultLogged) {
                faultLogged = true
                Journal.line("trip log: кадр не записан: ${t.message}")
            }
        }
    }

    /** Короткая сводка текущей поездки для диалога логов (в т.ч. из другого процесса). */
    @Synchronized
    fun summary(ctx: Context? = appCtx): String {
        val f = file
        val st = acc?.stats() ?: ctx?.let { c ->
            TripStore.readLive(c)?.takeIf { TripStore.liveFresh(c, it, System.currentTimeMillis()) }
        }
        return buildString {
            append("ПОЕЗДКА\n")
            if (st == null) {
                append("запись не идёт\n")
            } else {
                if (f != null) append("Файл: ").append(f.name).append('\n')
                append("Старт: ").append(java.text.SimpleDateFormat("HH:mm", Locale.US).format(Date(st.startWall))).append('\n')
                appendStats(st)
            }
        }
    }

    /** Текущие накопленные значения поездки; null — запись не идёт. */
    @Synchronized
    fun stats(): TripStats? {
        acc?.stats()?.let { return it }
        val now = System.currentTimeMillis()
        TripStore.readLiveFromBus()?.takeIf { TripStore.isFresh(it, now) }?.let { return it }
        val ctx = appCtx ?: return null
        val live = TripStore.readLive(ctx) ?: return null
        return live.takeIf { TripStore.isFresh(it, now) }
    }

    private fun StringBuilder.appendStats(s: TripStats) {
        append("Пробег: %.1f км (EV %.1f / ДВС %.1f)\n".format(s.distanceKm, s.distanceEvKm, s.distanceIceKm))
        append("В ВВБ: %.2f кВт·ч (рекуп %.2f, ген %.2f, сеть %.2f)\n".format(s.battInKwh, s.regenKwh, s.generatorKwh, s.gridKwh))
        append("Из ВВБ: %.2f кВт·ч\n".format(s.battUsedKwh))
        append("Расход: %s кВт·ч/100 км\n".format(TripMetrics.one(TripMetrics.per100(s.battUsedKwh, s.distanceKm))))
        append("ДВС: %s, пусков %d, в движении %s / стоянка %s\n".format(
            if (s.engineKnownMs > 0L) TripStats.formatKnown(s.engineMs) else "нет сигнала оборотов", s.engineStarts,
            TripStats.formatKnown(s.engineMovingMs), TripStats.formatKnown(s.engineParkedMs)
        ))
        if (s.gapMs > 0) append("Разрывы записи: %s\n".format(TripStats.formatDuration(s.gapMs)))
    }

    /** Итог «Новой поездки» — UI показывает его строкой, а не молчит. */
    enum class RotateResult {
        /** Запись в этом процессе: новый файл открыт. */
        ROTATED,
        /** Запись в другом процессе: запрос передан файлом `rotate.req`. */
        REQUESTED,
        /** Запись нигде не идёт (RAM-статистика не свежая): запрос не создаём. */
        NOT_RECORDING,
        /** Файл-запрос не записался. */
        FAILED
    }

    /** Завершить поездку и открыть новый файл (кнопка «Новая поездка»). */
    @Synchronized
    fun requestRotate(ctx: Context): RotateResult {
        if (file != null) {
            // 23.12.2026 17:07:07 и 17:07:10: второе нажатие закрыло поездку длиной 3 с. Она и так новая.
            val st = acc?.stats()
            if (st != null && TripResume.justStarted(st)) return RotateResult.ROTATED
            rotate()
            return RotateResult.ROTATED
        }
        val app = ctx.applicationContext
        // Без свежей RAM-статистики запрос никто не заберёт — он «повис» бы до
        // следующего старта записи и тихо сработал бы не тогда.
        if (!TripStore.liveFresh(app, TripStore.readLive(app, 300L), System.currentTimeMillis())) {
            return RotateResult.NOT_RECORDING
        }
        // Запись ведёт другой процесс (`:cluster`) — передаём запрос файлом.
        return if (TripStore.requestRotate(app)) RotateResult.REQUESTED else RotateResult.FAILED
    }

    /** Завершить поездку и открыть новый файл (кнопка «Новая поездка»). */
    @Synchronized
    fun rotate() {
        val ctx = appCtx ?: return
        val old = file
        job?.cancel()
        job = null
        finalizeCurrent()
        file = null
        acc = null
        TripStore.clearLive(ctx)
        // Завершена вручную: после сна её не продолжаем, даже если новая ещё пуста.
        if (old != null && old.isFile) {
            TripResume.markClosed(old)
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { TripUploader.flushPending(ctx, 2, skip = currentFile(), manual = false) }
            }
        }
        start(ctx, resume = false)
    }

    private fun writeSidecar() {
        val f = file ?: return
        val st = acc?.stats() ?: return
        TripStore.writeAtomic(TripStore.sidecar(f), TripStatsCodec.fileText(st))
    }

    private fun finalizeCurrent() {
        val f = file
        val st = acc?.stats()
        val hasFrames = st != null && st.endWall > 0L
        val hadLocal = f != null || out != null || acc != null
        if (!hadLocal) return
        // Сначала обязательно сбросить/закрыть CSV, затем sidecar: иначе sidecar опередит CSV.
        closeWriter()
        if (f != null && hasFrames) writeSidecar()
        if (f != null && !hasFrames) {
            runCatching { f.delete() }
            runCatching { TripStore.sidecar(f).delete() }
        }
        pending.setLength(0)
        pendingBytes = 0
        runCatching { TripLiveBus.publish(null) }
        appCtx?.let { TripStore.clearLive(it) }
    }

    /** Последние файлы поездок, новые сверху. */
    fun trips(ctx: Context? = appCtx): List<File> {
        val app = ctx ?: return emptyList()
        return TripStore.dir(app).listFiles { f -> f.isFile && f.name.startsWith("trip_") && f.name.endsWith(".csv") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    @Synchronized
    fun delete(f: File): Boolean {
        // Текущий файл пишется прямо сейчас — не даём удалить его из UI.
        if (f == file) return false
        // Запись может вести другой процесс (:cluster): свежая RAM-статистика + самый свежий CSV.
        val dir = f.parentFile
        if (dir != null) {
            val live = TripStore.readLiveFromBus(300L) ?: runCatching {
                TripStatsCodec.decode(File(dir, "live.stats").takeIf { it.isFile }?.readText())
            }.getOrNull()
            val newest = dir.listFiles { c -> c.isFile && c.name.startsWith("trip_") && c.name.endsWith(".csv") }
                ?.maxByOrNull { it.lastModified() }
            if (live != null && System.currentTimeMillis() - live.endWall in 0..5_000L) {
                if (newest?.absolutePath == f.absolutePath) return false
            } else if (newest?.absolutePath == f.absolutePath &&
                TripStore.looksActive(f, System.currentTimeMillis())) {
                return false
            }
        }
        return runCatching {
            TripStore.sidecar(f).delete()
            TripUploadPlan.deleteMarker(f)
            TripResume.closedMarker(f).delete()
            f.delete()
        }.getOrDefault(false)
    }

    /** Сводка по сохранённому CSV (sidecar, без повторного разбора при наличии). */
    fun summarize(f: File): String {
        val st = TripStore.ensureSidecar(f)
        return buildString {
            append(f.name).append('\n')
            append("Размер: ").append(f.length() / 1024).append(" КБ\n")
            append("Изменён: ").append(java.text.SimpleDateFormat("dd.MM HH:mm", Locale.US).format(Date(f.lastModified()))).append("\n\n")
            if (st == null) append("Не удалось прочитать CSV\n") else appendStats(st)
        }
    }

    @Synchronized
    fun stop() {
        // Отменяем ещё не завершённое фоновое открытие (start → stop подряд).
        val hadLocal = file != null || out != null || acc != null
        starting = false
        startGen++
        startJob?.cancel()
        startJob = null
        job?.cancel()
        job = null
        val f = file
        finalizeCurrent()
        file = null
        acc = null
        if (hadLocal) runCatching { TripLiveBus.stopServer() }
        val app = appCtx
        if (f != null && f.isFile && app != null) {
            // Сразу не шлём: после короткой стоянки поездка продолжится в том же файле, и он ушёл бы дважды.
            // ГУ уснуло раньше — файл уйдёт из очереди при следующей записи.
            tail?.cancel()
            tail = CoroutineScope(Dispatchers.IO).launch {
                delay(TripResume.WINDOW_MS + 30_000L)
                runCatching { TripUploader.flushPending(app, 2, skip = currentFile(), manual = false) }
            }
        }
    }

    private fun row(s: VehicleGateway.State, a: TripAccumulator): String {
        val raw = s.raw.entries.sortedBy { it.key }
            .joinToString(",") { "${it.key}=${it.value}" }
        val hvU = s.raw[VehicleGateway.VOLTAGE_ID]
        val battKw = BattPower.kw(s.powerKw, hvU, PowerUnit.AMP, null)
        return listOf(
            iso.format(Date()),
            s.ts,
            s.speedKmh,
            s.powerKw,
            s.soc,
            // Колонка `voltage` исторически — вход зарядки; напряжение ВВБ пишется в `hv_voltage`.
            VehicleGateway.chargerVoltage(s.raw),
            s.current,
            hvU,
            null, // battery_current: там был GCU_TORQUEEST, он есть в raw
            s.raw[VehicleGateway.MOTOR_CURRENT_ID],
            s.raw[VehicleGateway.ENGINE_RPM_ID],
            null, // engine_load: такого сигнала в прошивке нет
            battKw,
            a.engineState.name,
            s.gear,
            s.gearSelector,
            s.reverse,
            s.brake,
            s.fuel,
            s.rangeTotal,
            s.rangeEv,
            s.rangeFuel,
            s.rpm,
            s.coolant,
            s.climate,
            s.batteryTemp,
            raw
        ).joinToString(",") { q(it) }
    }

    private fun q(v: Any?): String =
        "\"" + (v?.toString() ?: "").replace("\"", "\"\"") + "\""

    /** Файл, который пишется сейчас в этом процессе (null — запись не идёт). */
    @Synchronized
    fun currentFile(): File? = file
}
