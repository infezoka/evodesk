package com.evolute.evodeck.core.learn

import android.content.Context
import android.os.SystemClock
import com.evolute.evodeck.BuildConfig
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.RpmCapture
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.compat.CarIds
import com.evolute.evodeck.core.compat.CompatRuntime
import com.evolute.evodeck.core.compat.CompatStore
import com.evolute.evodeck.core.compat.Firmware
import com.evolute.evodeck.core.compat.WriteGate
import com.evolute.evodeck.core.power.PowerGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Сеанс обучения. Живёт в процессе, а не на экране: между снимками человек уходит в штатный интерфейс.
 * Только чтение (процесс [LearnReader] и рабочий поток); функцию включает человек, EvoDeck команд не шлёт.
 *
 * Процесс чтения поднимается первым снимком и один на весь сеанс, включая повторную проверку; в обходе он переходит к
 * следующей функции. Закрывается при отмене, завершении, погасшем экране и простое дольше [READER_IDLE_MS].
 */
object LearnRuntime {

    enum class Stage(val busy: Boolean = false) {
        IDLE, BASELINE(true),
        /** Ждём первое положение. */
        WAIT_ON,
        /** Одно положение снято: ждём следующее или возврат к исходному. */
        WAIT_OFF, READING(true), REVIEW,
        /** Привязка сохранена, идёт повторная проверка. */
        VERIFY, VERIFY_READ(true)
    }

    data class State(
        val stage: Stage = Stage.IDLE,
        val action: LearnAction? = null,
        val error: String? = null,
        /** Подписи уже снятых положений. */
        val done: List<String> = emptyList(),
        val report: LearnReport? = null,
        val verify: LearnVerify.Step? = null,
        val verifyNote: String = "",
        /** Итог для экрана. */
        val saved: String? = null
    )

    /** Обход всех функций: [index] — текущая. */
    data class Tour(val queue: List<LearnAction>, val index: Int) {
        val current: LearnAction? get() = queue.getOrNull(index)
    }

    private class Session(val action: LearnAction, val firmware: Firmware, val names: Map<String, String>) {
        val idle = ArrayList<LearnSnapshot>()
        val labels = ArrayList<String>()
        val on = ArrayList<LearnSnapshot>()
        var off: LearnSnapshot? = null
        val live = LiveTracker()
        var verify: LearnVerify? = null
    }

    private const val OWNER = "learn"
    /** Между снимками покоя: успевают проявиться часы и медленные счётчики. */
    private const val IDLE_GAP_MS = 4_000L
    /** Последний снимок прошлой функции годится первым снимком покоя для следующей. */
    private const val CARRY_MS = 10 * 60_000L
    private const val PROFILE_WAIT_MS = 15_000L
    /** Человек ушёл и не вернулся: поток машины не держим. */
    private const val MAX_WAIT_MS = 20 * 60_000L
    /** Столько без чтений root-процесс не держим. Состояние остаётся, следующий снимок поднимет новый. */
    private const val READER_IDLE_MS = 10 * 60_000L
    /** Старше — новой функции обхода даём новый процесс: срок самого процесса [LearnProtocol.LIMIT_S] выйдет посреди неё. */
    private const val READER_FRESH_MS = 15 * 60_000L
    /** Проверка затянулась: меняем процесс сами, пока его не оборвал собственный срок. */
    private const val READER_MAX_MS = LearnProtocol.LIMIT_S * 1_000L - 5 * 60_000L

    private val APP = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private val _tour = MutableStateFlow<Tour?>(null)
    val tour: StateFlow<Tour?> = _tour

    private var session: Session? = null
    private var carry: Pair<Firmware, LearnSnapshot>? = null
    private var work: Job? = null
    private var liveJob: Job? = null
    private var timeout: Job? = null
    private var feedHeld = false
    private var reader: LearnReader? = null
    private var readerAtMs = 0L
    private var readerLimit: Job? = null

    // ── Обход ───────────────────────────────────────────────────────────────────────────

    /** Все функции с сигналом чтения, которые ещё не проверены и не отмечены отсутствующими. */
    @Synchronized
    fun startTour(ctx: Context, firmware: Firmware) {
        val book = LearnedStore(ctx.filesDir).book(firmware)
        val blocked = LearnCatalog.blocked(CompatStore(ctx.filesDir).names())
        val queue = LearnCatalog.ALL.filter { book.bindings[it.id]?.verified != true && it.id !in book.absent && it.id !in blocked }
        _tour.value = Tour(queue, 0)
        Journal.line("learn: обход, функций ${queue.size}, без сигнала чтения ${blocked.size}")
    }

    @Synchronized
    fun stopTour() {
        _tour.value = null
        if (_state.value.stage == Stage.IDLE) stopReader("обход закончен")
    }

    /** Следующая функция обхода; текущая остаётся как есть. */
    @Synchronized
    fun skip() {
        val t = _tour.value?.let { it.copy(index = it.index + 1) } ?: return
        _tour.value = t
        if (t.current == null && _state.value.stage == Stage.IDLE) stopReader("обход закончен")
    }

    fun markAbsent(ctx: Context, firmware: Firmware, action: LearnAction) {
        runCatching { LearnedStore(ctx.filesDir).setAbsent(firmware, action.id, true, System.currentTimeMillis()) }
            .onFailure { Journal.err("learn", it) }
        skip()
    }

    // ── Обучение ────────────────────────────────────────────────────────────────────────

    @Synchronized
    fun start(ctx: Context, action: LearnAction) {
        val app = ctx.applicationContext
        if (_state.value.stage.busy || CommandCheck.active) return
        close(keepReader = true)
        // Снимки такую функцию не увидят: не ищем молча то, чего нет.
        action.blocked(CompatStore(app.filesDir).names())?.let {
            _state.value = State(error = "Обучать нечему: $it")
            return
        }
        if (moving()) {
            stopReader("машина едет")
            _state.value = State(error = MOVING)
            return
        }
        _state.value = State(Stage.BASELINE, action)
        hold(app)
        work = scope.launch {
            step(State()) {
                val s = Session(action, firmware(app), CompatStore(app.filesDir).names())
                val old = synchronized(this@LearnRuntime) { carry }
                    ?.takeIf { it.first == s.firmware && System.currentTimeMillis() - it.second.atMs in 0..CARRY_MS }?.second
                s.idle += old ?: read(app).also { delay(IDLE_GAP_MS) }
                s.idle += read(app)
                currentCoroutineContext().ensureActive()
                begin(s)
            }
        }
    }

    @Synchronized
    private fun begin(s: Session) {
        if (_state.value.stage != Stage.BASELINE) return
        session = s
        liveJob = scope.launch {
            // В потоке — номера проверенной прошивки, в снимках — номера машины.
            VehicleGateway.state.collect { v ->
                if (v.receivedAtMs == null) return@collect
                val ids = CarIds.current
                s.live.feed(System.currentTimeMillis(), v.raw.mapNotNull { (id, x) -> ids.actual(id)?.let { it to x } }.toMap())
            }
        }
        _state.value = State(Stage.WAIT_ON, s.action)
        Journal.line("learn: ${s.action.id} — машина прочитана, жду штатную кнопку")
    }

    /** Функция поставлена штатной кнопкой в положение [label] — снять снимок. */
    @Synchronized
    fun position(ctx: Context, label: String) {
        val from = _state.value.stage
        if (from != Stage.WAIT_ON && from != Stage.WAIT_OFF) return
        shot(ctx) { s, shot ->
            s.on += shot
            s.labels += label.trim().take(40).ifEmpty { s.action.label(s.labels.size) }
            _state.value = State(Stage.WAIT_OFF, s.action, done = s.labels.toList())
        }
    }

    /** Всё возвращено как было — последний снимок и сравнение. */
    @Synchronized
    fun returned(ctx: Context) {
        val app = ctx.applicationContext
        if (_state.value.stage != Stage.WAIT_OFF) return
        shot(ctx) { s, shot ->
            s.off = shot
            carry = s.firmware to shot
            review(app, s)
        }
    }

    private fun shot(ctx: Context, done: (Session, LearnSnapshot) -> Unit) {
        val s = session ?: return
        val back = _state.value
        val app = ctx.applicationContext
        _state.value = back.copy(stage = Stage.READING, error = null)
        work = scope.launch {
            step(back) {
                val shot = read(app)
                currentCoroutineContext().ensureActive()
                synchronized(this@LearnRuntime) { if (session === s) done(s, shot) }
            }
        }
    }

    private fun review(app: Context, s: Session) {
        val r = LearnDiff.compare(s.action, s.idle, s.on, s.off, s.names, s.live.snapshot())
        release()
        runCatching { LearnedStore(app.filesDir).saveSession(r.toText(s.action, s.firmware.key)) }
            .onFailure { Journal.err("learn", it) }
        Journal.line("learn: ${s.action.id} — кандидатов ${r.candidates.size}, скрыто ${r.noise.size}" + (r.expectedNote?.let { "; $it" } ?: ""))
        _state.value = State(Stage.REVIEW, s.action, done = s.labels.toList(), report = r)
    }

    /** Человек выбрал [c]: сохранить и перейти к повторной проверке. Записи в машину это не открывает. */
    @Synchronized
    fun confirm(ctx: Context, c: LearnCandidate) {
        val s = session ?: return
        val st = _state.value
        val report = st.report ?: return
        if (st.stage != Stage.REVIEW || c !in report.candidates) return
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        runCatching {
            val access = s.idle.last().access + s.on.last().access
            val write = WriteCandidate.of(s.action, s.names, access, report.changed, WriteGate.refusal())
            // Увиденные команды — только список для отдельной проверки ([CommandCheck]); писать по ним нельзя.
            val observed = WriteRules.observe(s.action, s.names, s.idle, s.on, s.off)
            LearnedBinding.of(s.action, c, s.labels, report.candidates, write, APP, now, observed)
                .also { LearnedStore(app.filesDir).save(s.firmware, it, now) }
        }.onSuccess { b ->
            Journal.line("learn: ${s.action.id} = ${c.line} ${c.name ?: "без имени"} ${c.evidence.name}")
            // Прежняя проверенная привязка заменена непроверенной: чтение по ней больше не идёт.
            reload(app)
            beginVerify(s, b)
        }.onFailure {
            Journal.err("learn", it)
            _state.value = st.copy(error = "Не сохранено: ${it.message ?: it.javaClass.simpleName}")
        }
    }

    // ── Проверка ────────────────────────────────────────────────────────────────────────

    /** Проверить уже сохранённую привязку. */
    @Synchronized
    fun verify(ctx: Context, firmware: Firmware, action: LearnAction, b: LearnedBinding) {
        if (_state.value.stage.busy || CommandCheck.active) return
        close(keepReader = true)
        if (moving()) {
            stopReader("машина едет")
            _state.value = State(error = MOVING)
            return
        }
        beginVerify(Session(action, firmware, emptyMap()), b)
    }

    private fun beginVerify(s: Session, b: LearnedBinding) {
        val v = LearnVerify(b)
        s.verify = v
        session = s
        _state.value = State(Stage.VERIFY, s.action, verify = v.current, verifyNote = "сохранено: ${b.readKey}")
    }

    /** Функция в положении, которое просит [State.verify], — прочитать сигнал и сверить. */
    @Synchronized
    fun check(ctx: Context) {
        val s = session ?: return
        val v = s.verify ?: return
        val back = _state.value
        if (back.stage != Stage.VERIFY) return
        val app = ctx.applicationContext
        _state.value = back.copy(stage = Stage.VERIFY_READ, error = null)
        work = scope.launch {
            step(back) {
                val value = readValue(app, v.binding.readKey)
                currentCoroutineContext().ensureActive()
                synchronized(this@LearnRuntime) { if (session === s) checked(app, s, v, value) }
            }
        }
    }

    private fun checked(app: Context, s: Session, v: LearnVerify, value: Double?) {
        val want = v.current ?: return
        val got = value?.let { RpmCapture.fmt(it) } ?: "нет значения"
        val line = "${v.binding.readKey} «${want.label}»: ждали ${RpmCapture.fmt(want.value)}, машина ответила $got"
        Journal.line("learn: проверка ${s.action.id} — $line")
        if (!v.feed(value)) {
            _state.value = State(Stage.VERIFY, s.action, error = "Не совпало. $line", verify = want)
            return
        }
        val now = System.currentTimeMillis()
        val done = v.result(now)
        if (done == null) {
            _state.value = State(Stage.VERIFY, s.action, verify = v.current, verifyNote = "совпало: $line")
            return
        }
        runCatching { LearnedStore(app.filesDir).save(s.firmware, done, now) }.onSuccess {
            Journal.line("learn: ${s.action.id} проверено")
            // В обходе процесс чтения остаётся следующей функции; последняя закроет его в skip().
            val inTour = _tour.value?.current?.id == s.action.id
            close(keepReader = inTour)
            _state.value = State(saved = "«${s.action.title}» — ${done.readKey}, проверено")
            if (inTour) skip()
            reload(app)
        }.onFailure {
            Journal.err("learn", it)
            _state.value = State(Stage.VERIFY, s.action, error = "Не сохранено: ${it.message}", verify = want)
        }
    }

    private suspend fun readValue(app: Context, key: String): Double? {
        val text = reader(app).get(PropId.base(key), PropId.area(key))
        text.lineSequence().firstOrNull { it.startsWith("EVOCAR_FAIL") }?.let { error(it.take(160)) }
        return RpmCapture.parseDump(text)[key]
    }

    // ── Общее ───────────────────────────────────────────────────────────────────────────

    fun forget(ctx: Context, firmware: Firmware, action: LearnAction) {
        val app = ctx.applicationContext
        runCatching {
            val store = LearnedStore(app.filesDir)
            val now = System.currentTimeMillis()
            store.remove(firmware, action.id, now)
            store.setAbsent(firmware, action.id, false, now)
        }.onSuccess { Journal.line("learn: ${action.id} — привязка удалена") }
            .onFailure { Journal.err("learn", it) }
        reload(app)
    }

    /** Прервать сеанс. Сохранённая, но не проверенная привязка остаётся в файле и на чтение не влияет. */
    @Synchronized
    fun cancel() {
        close()
        _state.value = State()
    }

    private fun reload(app: Context) {
        scope.launch(Dispatchers.IO) { runCatching { CompatRuntime.reloadIds(app) }.onFailure { Journal.err("learn", it) } }
    }

    private suspend fun firmware(app: Context): Firmware {
        CompatRuntime.start(app)
        return withTimeoutOrNull(PROFILE_WAIT_MS) { CompatRuntime.profile.filterNotNull().first() }?.firmware
            ?: error("прошивка ещё не определена, повторите через минуту")
    }

    private suspend fun read(app: Context): LearnSnapshot {
        val text = reader(app).dump()
        return LearnSnapshot.parse(text, System.currentTimeMillis())
    }

    /** Процесс чтения этого сеанса; каждый вызов отодвигает срок простоя. */
    private suspend fun reader(app: Context): LearnReader {
        val job = currentCoroutineContext().job
        return synchronized(this) {
            // close() отменяет работу под этим же замком: отменённая не поднимет процесс, который некому закрыть.
            job.ensureActive()
            if (reader != null && SystemClock.elapsedRealtime() - readerAtMs > READER_MAX_MS) stopReader("вышел срок")
            readerLimit?.cancel()
            readerLimit = scope.launch {
                withTimeoutOrNull(READER_IDLE_MS) { PowerGate.screenOnFlow.first { !it } }
                synchronized(this@LearnRuntime) {
                    ensureActive()
                    stopReader("простой или погас экран")
                }
            }
            reader ?: LearnReader(AdbLearnPort(app)).also {
                reader = it
                readerAtMs = SystemClock.elapsedRealtime()
            }
        }
    }

    @Synchronized
    private fun stopReader(why: String) {
        readerLimit?.cancel()
        readerLimit = null
        reader?.close(why)
        reader = null
    }

    /** Чтение не вышло — возвращаемся в [back] с причиной: уже снятое не теряется. */
    private suspend fun step(back: State, block: suspend () -> Unit) {
        try {
            block()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            val why = (t.message ?: t.javaClass.simpleName).take(200)
            currentCoroutineContext().ensureActive()
            Journal.line("learn: машина не прочитана — $why")
            synchronized(this) {
                if (back.stage == Stage.IDLE) close()
                _state.value = back.copy(error = "Машина не прочитана: $why")
            }
        }
    }

    private fun hold(app: Context) {
        feedHeld = true
        VehicleGateway.start(app, owner = OWNER)
        timeout = scope.launch {
            delay(MAX_WAIT_MS)
            timedOut()
        }
    }

    @Synchronized
    private fun timedOut() {
        if (!feedHeld) return
        close()
        _state.value = State(error = "Обучение остановлено: прошло ${MAX_WAIT_MS / 60_000} минут")
    }

    /** [keepReader] — сеанс продолжается следующей функцией или проверкой, процесс чтения ещё нужен. */
    private fun close(keepReader: Boolean = false) {
        work?.cancel()
        work = null
        session = null
        release()
        if (!keepReader || SystemClock.elapsedRealtime() - readerAtMs > READER_FRESH_MS) stopReader("сеанс закончен")
    }

    /** Поток машины нужен только между снимками. */
    private fun release() {
        timeout?.cancel()
        timeout = null
        liveJob?.cancel()
        liveJob = null
        if (feedHeld) {
            feedHeld = false
            VehicleGateway.stop(OWNER)
        }
    }

    private const val MOVING = "Машина едет. Обучение — только на стоянке, в P"

    private fun moving(): Boolean {
        val v = VehicleGateway.state.value
        val at = v.receivedAtMs ?: return false
        return SystemClock.elapsedRealtime() - at < 5_000L && (v.speedKmh ?: 0) > 0
    }
}
