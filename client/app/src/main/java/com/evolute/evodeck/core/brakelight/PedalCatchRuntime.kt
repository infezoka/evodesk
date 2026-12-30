package com.evolute.evodeck.core.brakelight

import android.content.Context
import android.os.SystemClock
import com.evolute.evodeck.BuildConfig
import com.evolute.evodeck.core.GearMapper
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.RpmCapture
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.compat.CarIds
import com.evolute.evodeck.core.compat.CompatStore
import com.evolute.evodeck.core.learn.AdbLearnPort
import com.evolute.evodeck.core.learn.CommandCheck
import com.evolute.evodeck.core.learn.LearnReader
import com.evolute.evodeck.core.learn.LearnRuntime
import com.evolute.evodeck.core.learn.LearnSnapshot
import com.evolute.evodeck.core.learn.PropId
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Сеанс «Поймать сигнал педали» ([PedalCatch]). Только чтение, на P: процесс [LearnReader] с командами `dump` и `get`, тот же, что
 * у «Обучения действиям», и те же правила окна SELinux. В машину ничего не пишет и ламп не включает.
 */
object PedalCatchRuntime {
    /** Итог последней ловли, идёт в пакет логов. */
    const val FILE = "pedal-catch.txt"

    enum class Stage(val busy: Boolean = false) { IDLE, BASELINE(true), WAIT_PRESS, READ_PRESS(true), WAIT_RELEASE, READ_RELEASE(true), DONE }

    data class State(
        val stage: Stage = Stage.IDLE,
        /** Номер нажатия, с 1. */
        val press: Int = 0,
        val report: PedalCatch.Report? = null,
        val error: String? = null,
        val note: String? = null
    )

    private class Session(val firmware: String, val names: Map<String, String>, val stockKey: String?) {
        val idle = ArrayList<Map<String, Double>>()
        val presses = ArrayList<PedalCatch.Press>()
        var on: Map<String, Double>? = null
        var short: List<PedalCatch.Candidate> = emptyList()
        var timing: PedalTiming? = null
    }

    private const val IDLE_GAP_MS = 1_500L
    private const val MAX_MS = 5 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private var session: Session? = null
    private var reader: LearnReader? = null
    private var work: Job? = null
    private var poll: Job? = null
    private var limit: Job? = null

    private fun refusal(): String? {
        val v = VehicleGateway.state.value
        return PedalCatch.refusal(
            GearMapper.map(v.gearSelector, v.reverse), v.speedKmh, v.receivedAtMs?.let { SystemClock.elapsedRealtime() - it }
        )
    }

    @Synchronized
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        if (_state.value.stage.busy) return
        val no = refusal() ?: if (LearnRuntime.state.value.stage != LearnRuntime.Stage.IDLE || CommandCheck.active)
            "Сначала закончите «Обучение действиям»" else null
        if (no != null) {
            _state.value = State(error = no)
            return
        }
        close("новая ловля")
        val r = LearnReader(AdbLearnPort(app)).also { reader = it }
        _state.value = State(Stage.BASELINE)
        limit = scope.launch {
            delay(MAX_MS)
            abort("прошло ${MAX_MS / 60_000} минут")
        }
        launchWork {
            val store = CompatStore(app.filesDir)
            val fw = store.profile()?.firmware ?: error("прошивка ещё не определена, повторите через минуту")
            val s = Session(PedalChoice.firmwareOf(fw), store.names(), PedalSource.resolve(null, null, CarIds.current).key)
            s.idle += snap(r)
            delay(IDLE_GAP_MS)
            s.idle += snap(r)
            step { session = s; _state.value = State(Stage.WAIT_PRESS, 1) }
            Journal.line("педаль: ловля начата, свойств ${s.idle.last().size}")
        }
    }

    /** Человек держит педаль. */
    @Synchronized
    fun pressed() {
        val s = session ?: return
        val r = reader ?: return
        val now = _state.value
        if (now.stage != Stage.WAIT_PRESS) return
        _state.value = now.copy(stage = Stage.READ_PRESS)
        launchWork {
            poll?.cancelAndJoin()
            val shot = snap(r)
            step { s.on = shot; _state.value = now.copy(stage = Stage.WAIT_RELEASE) }
        }
    }

    /** Педаль отпущена. */
    @Synchronized
    fun released(ctx: Context) {
        val app = ctx.applicationContext
        val s = session ?: return
        val r = reader ?: return
        val now = _state.value
        if (now.stage != Stage.WAIT_RELEASE) return
        _state.value = now.copy(stage = Stage.READ_RELEASE)
        launchWork {
            val shot = snap(r)
            step {
                s.presses += PedalCatch.Press(s.on!!, shot)
                if (s.presses.size >= PedalCatch.PRESSES) finish(app, s) else {
                    if (s.presses.size == 1) {
                        s.short = PedalCatch.shortlist(s.idle, s.presses[0], s.names, s.stockKey)
                        s.timing = PedalTiming(s.short.associate { it.key to it.pressed })
                    }
                    _state.value = State(Stage.WAIT_PRESS, now.press + 1)
                    poll(r, s)
                }
            }
        }
    }

    /** Следующее нажатие ловим опросом: снимок всех свойств идёт секунды и задержки не покажет. */
    private fun poll(r: LearnReader, s: Session) {
        val t = s.timing ?: return
        if (s.short.isEmpty()) return
        t.begin()
        poll = scope.launch {
            try {
                while (isActive) {
                    val from = SystemClock.elapsedRealtime()
                    for (c in s.short) {
                        val v = RpmCapture.parseDump(r.get(PropId.base(c.key), PropId.area(c.key)))[c.key]
                        t.see(SystemClock.elapsedRealtime(), c.key, v)
                    }
                    val took = SystemClock.elapsedRealtime() - from
                    t.step(took)
                    // Чтение пошло отдельными запусками: задержку так не измерить, а машину зря грузить незачем.
                    if (took > PedalCatch.POLL_STEP_MAX_MS) break
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                Journal.line("педаль: опрос задержки остановлен — ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /** Под замком. */
    private fun finish(app: Context, s: Session) {
        val t = s.timing
        val report = PedalCatch.compare(s.idle, s.presses, s.names, s.stockKey, t?.delays().orEmpty())
        save(app, PedalCatch.toText(report, head(s.firmware), t?.stepMs()))
        Journal.line("педаль: ловля закончена — ${report.stockNote}; подходящих сигналов ${report.candidates.count { it.selectable }}")
        var note: String? = null
        if (report.stockBroken) {
            // Показывать «свободна» по молчащему сигналу нельзя. Замену выбирает человек.
            put(app, PedalChoice.rejected(s.firmware, report.stockNote, System.currentTimeMillis()))
            note = "До выбора приборка показывает «нет данных»: ${report.stockNote}"
        }
        stopReading("ловля закончена")
        _state.value = State(Stage.DONE, PedalCatch.PRESSES, report, note = note)
    }

    /** Человек подтвердил [c]. Штатный исправен — прежний выбор просто снимается. */
    @Synchronized
    fun choose(ctx: Context, c: PedalCatch.Candidate) {
        val s = session ?: return
        val st = _state.value
        val r = st.report ?: return
        if (st.stage != Stage.DONE || !c.selectable || c !in r.candidates) return
        val app = ctx.applicationContext
        if (c.stock) {
            useStock(app, r.stockNote)
            return
        }
        put(app, PedalChoice(s.firmware, c.key, c.name, c.released, c.pressed, c.delayMs, r.stockNote, System.currentTimeMillis()))
        _state.value = st.copy(note = "Источник педали — ${c.key} ${c.name ?: "без имени"}")
    }

    /** Ничего не подошло, а штатный сигнал неверен: приборка пишет «нет данных». */
    @Synchronized
    fun rejectStock(ctx: Context) {
        val s = session ?: return
        val st = _state.value
        val r = st.report ?: return
        if (st.stage != Stage.DONE || r.stock.ok) return
        put(ctx.applicationContext, PedalChoice.rejected(s.firmware, r.stockNote, System.currentTimeMillis()))
        _state.value = st.copy(note = "Приборка показывает «нет данных»: ${r.stockNote}")
    }

    @Synchronized
    fun useStock(ctx: Context, why: String = "выбрано вручную") {
        val app = ctx.applicationContext
        PedalChoiceStore(app.filesDir).clear()
        log(app, "источник педали — штатный сигнал; причина: $why")
        VehicleGateway.applyPedalSource(app)
        _state.value = _state.value.copy(note = "Источник педали — штатный сигнал")
    }

    private fun put(app: Context, c: PedalChoice) {
        PedalChoiceStore(app.filesDir).set(c)
        log(
            app, if (c.rejected) "источника педали нет, на приборке «нет данных»; причина: ${c.reason}"
            else "источник педали — ${c.key} ${c.name ?: "без имени"} ${RpmCapture.fmt(c.released)}→${RpmCapture.fmt(c.pressed)}, " +
                "задержка ${c.delayMs?.let { "$it мс" } ?: "не измерена"}; причина: ${c.reason}"
        )
        VehicleGateway.applyPedalSource(app)
    }

    @Synchronized
    fun cancel() {
        val was = _state.value.stage
        if (was != Stage.IDLE && was != Stage.DONE) Journal.line("педаль: ловля прервана")
        close("ловля прервана")
        _state.value = State()
    }

    @Synchronized
    private fun abort(why: String) {
        if (_state.value.stage == Stage.DONE || _state.value.stage == Stage.IDLE) return
        Journal.line("педаль: ловля остановлена — $why")
        close(why)
        _state.value = State(error = "Ловля остановлена: $why")
    }

    // ── Общее ───────────────────────────────────────────────────────────────────────────

    /** Полный снимок; до и после него машина должна стоять на P. */
    private suspend fun snap(r: LearnReader): Map<String, Double> {
        refusal()?.let { error(it) }
        val text = r.dump()
        refusal()?.let { error(it) }
        return LearnSnapshot.parse(text, System.currentTimeMillis()).values
    }

    private suspend fun step(block: () -> Unit) {
        val ctx = currentCoroutineContext()
        synchronized(this) {
            // Прерванный сеанс продолжать нельзя: cancel() отменяет работу под этим же замком.
            ctx.ensureActive()
            block()
        }
    }

    private fun launchWork(block: suspend () -> Unit) {
        work = scope.launch {
            try {
                block()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                abort((t.message ?: t.javaClass.simpleName).take(200))
            }
        }
    }

    private fun close(why: String) {
        work?.cancel()
        work = null
        session = null
        stopReading(why)
    }

    private fun stopReading(why: String) {
        poll?.cancel()
        poll = null
        limit?.cancel()
        limit = null
        reader?.close(why)
        reader = null
    }

    private fun head(firmware: String): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date()) + " EvoDeck ${BuildConfig.VERSION_NAME} $firmware"

    private fun save(app: Context, text: String) {
        runCatching { File(app.filesDir, FILE).writeText(text) }.onFailure { Journal.err("педаль", it) }
    }

    private fun log(app: Context, text: String) {
        Journal.line("педаль: $text")
        runCatching { File(app.filesDir, FILE).takeIf { it.isFile }?.appendText(text + "\n") }
    }
}
