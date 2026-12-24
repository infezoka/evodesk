package com.evolute.evodeck.core.learn

import android.content.Context
import com.evolute.evodeck.BuildConfig
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.RpmCapture
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.climate.ClimateRuntime
import com.evolute.evodeck.core.climate.EvoClimateAutoRuntime
import com.evolute.evodeck.core.climate.HvacDaemonClient
import com.evolute.evodeck.core.fogbrake.CarServeLink
import com.evolute.evodeck.core.fogbrake.FogBrakeStore
import com.evolute.evodeck.core.fogbrake.FogBridgeEvent
import com.evolute.evodeck.core.fogbrake.FogBridgeParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * «Проверить команду» — единственное место, где обучение пишет в машину: одна команда из [WriteAllow], по кнопке, с возвратом.
 * Право — [DynamicWritePolicy], последовательность — [CommandTest], запись — прежними путями: мост ПТФ или демон климата.
 */
object CommandCheck {

    enum class Stage { IDLE, PREPARE, ASK, RUN }

    data class State(
        val stage: Stage = Stage.IDLE,
        val action: String? = null,
        /** Что можно проверить; выбирает человек, заранее ничего не выбрано. */
        val plans: List<CommandPlan> = emptyList(),
        val error: String? = null,
        val saved: String? = null
    )

    private const val OWNER = "learn-command"
    private const val FEED_WAIT_MS = 10_000L
    private const val LINK_WAIT_MS = 6_000L
    private const val ECHO_MS = 2_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private var work: Job? = null
    /** Возврат последней проверки подтверждён или возвращать было нечего. */
    @Volatile private var restored = false

    /** Экран обучения виден. Ставит [com.evolute.evodeck.ui.diagnostics.ActionLearnActivity]. */
    @Volatile var visible = false

    val active: Boolean get() = _state.value.stage != Stage.IDLE

    /** Подготовить выбор команды для [action]. В машину ничего не уходит. */
    @Synchronized
    fun prepare(ctx: Context, action: LearnAction) {
        if (active || LearnRuntime.state.value.stage != LearnRuntime.Stage.IDLE) return
        val app = ctx.applicationContext
        _state.value = State(Stage.PREPARE, action.id)
        work = scope.launch(Dispatchers.IO) {
            val next = try {
                val e = LearnedCommands.env(app)
                val spec = WriteAllow.of(action.id)
                val why = DynamicWritePolicy.refusal(e, action.id)
                val own = e.firmware?.let { LearnedStore(app.filesDir).own(it) }.orEmpty()
                val b = own[action.id]
                when {
                    why != null || spec == null -> State(action = action.id, error = why ?: DynamicWritePolicy.NOT_ALLOWED)
                    b == null || !WriteRules.readReady(b) -> State(action = action.id, error = "сначала обучите и проверьте чтение")
                    else -> WriteRules.walkRefusal(spec, b)?.let { State(action = action.id, error = it) } ?: WriteRules.plans(spec, e, own).let { p ->
                        if (p.isEmpty()) State(action = action.id, error = NO_COMMAND) else State(Stage.ASK, action.id, p)
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                State(action = action.id, error = t.message ?: t.javaClass.simpleName)
            }
            next.error?.let { Journal.line("learn: команда ${action.id} — $it") }
            // Отменённая подготовка дочитывает файлы до конца: к этому времени человек мог начать другую функцию.
            synchronized(this@CommandCheck) { if (isActive) _state.value = next }
        }
    }

    /**
     * Человек прочитал предупреждение и нажал «Отправить». [CoroutineStart.ATOMIC]: отменённая до запуска работа не дошла бы до
     * `finally`, и состояние навсегда осталось бы «идёт проверка».
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Synchronized
    fun run(ctx: Context, plan: CommandPlan) {
        val s = _state.value
        if (s.stage != Stage.ASK || plan !in s.plans) return
        val app = ctx.applicationContext
        _state.value = s.copy(stage = Stage.RUN)
        work = scope.launch(start = CoroutineStart.ATOMIC) {
            val port = Port(app, plan)
            var end = State(action = plan.spec.action)
            LearnedCommands.checking = true
            try {
                end = check(app, plan, port)
            } catch (c: CancellationException) {
                end = State(action = plan.spec.action, error = "Проверка прервана. Убедитесь, что функция в исходном положении")
                throw c
            } catch (t: Throwable) {
                Journal.err("learn", t)
                end = State(action = plan.spec.action, error = "Проверка не удалась: ${t.message ?: t.javaClass.simpleName}")
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { runCatching { port.close(restored) } }
                LearnedCommands.checking = false
                synchronized(this@CommandCheck) { _state.value = end }
            }
        }
    }

    private suspend fun check(app: Context, plan: CommandPlan, port: Port): State {
        val e = withContext(Dispatchers.IO) { LearnedCommands.env(app) }
        // Между показом и нажатием могло пройти сколько угодно времени.
        val fw = e.firmware
        val own = fw?.let { LearnedStore(app.filesDir).own(it) }.orEmpty()
        restored = true
        refusal(e, plan, own)?.let { return State(action = plan.spec.action, error = it) }
        Journal.line("learn: проверка команды ${plan.spec.action} — ${plan.key} ${plan.name}, чтение ${plan.readKey}")
        port.open()
        restored = false
        val r = CommandTest(plan, e.names, port).run()
        restored = r.restored != false
        val now = System.currentTimeMillis()
        val store = LearnedStore(app.filesDir)
        // Пока шла проверка, привязку никто не менял: обучение на это время закрыто ([active]).
        val b = own.getValue(plan.spec.action)
        // За время проверки не должно было измениться ничего: ни прошивка, ни модель, ни сама привязка.
        val late = if (!r.ok) null else withContext(Dispatchers.IO) { LearnedCommands.env(app).let { n -> refusal(n, plan, n.firmware?.let(store::own).orEmpty()) } }
        if (r.ok && late == null) {
            store.save(
                fw!!, b.copy(
                    command = LearnedCommand(
                        plan.key, plan.name, plan.type, plan.access, plan.walk.steps, plan.walk.back, plan.readKey, plan.source == CommandSource.STATIC,
                        e.device, now, "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", plan.down
                    )
                ), now
            )
            runCatching { withContext(Dispatchers.IO) { LearnedCommands.refreshZone(app) } }
            Journal.line("learn: команда ${plan.spec.action} = ${plan.key} проверена записью, исходное состояние возвращено")
            return State(
                action = plan.spec.action, saved = "Команда проверена: ${plan.key}" +
                    if (plan.source == CommandSource.STATIC) ". Номер и раньше был верным, работа не изменится" else ". Теперь функции EvoDeck шлют этот номер"
            )
        }
        // Отправляли, но не сошлось: прежняя отметка, если была, больше ничего не доказывает.
        if (r.restored != null && b.command != null) store.save(fw!!, b.copy(command = null), now)
        val tail = when (r.restored) {
            null -> "Команда не отправлялась"
            true -> "Исходное состояние возвращено"
            false -> "ВОЗВРАТ НЕ ПОДТВЕРЖДЁН: верните функцию в исходное штатной кнопкой"
        }
        Journal.line("learn: команда ${plan.spec.action} НЕ подтверждена — ${r.reason ?: late}; ${tail.lowercase()}")
        return State(action = plan.spec.action, error = "Команда не подтверждена: ${r.reason ?: late}. $tail")
    }

    /** Закрыть. Идёт проверка — она вернёт исходное состояние и закончится сама. */
    @Synchronized
    fun cancel() {
        if (_state.value.stage == Stage.RUN) work?.cancel()
        else {
            work?.cancel()
            _state.value = State()
        }
    }

    /** Забыть команду; чтение остаётся. */
    fun revoke(ctx: Context, action: LearnAction) {
        if (active) return
        val app = ctx.applicationContext
        scope.launch(Dispatchers.IO) {
            runCatching {
                val fw = LearnedCommands.env(app).firmware ?: error(DynamicWritePolicy.NO_FIRMWARE)
                val store = LearnedStore(app.filesDir)
                store.own(fw)[action.id]?.takeIf { it.command != null }?.let { store.save(fw, it.copy(command = null), System.currentTimeMillis()) }
                LearnedCommands.refreshZone(app)
            }.onSuccess {
                Journal.line("learn: команда ${action.id} отозвана")
                _state.value = State(action = action.id, saved = "Команда отозвана")
            }.onFailure { Journal.err("learn", it) }
        }
    }

    private fun refusal(e: DynamicWritePolicy.Env, plan: CommandPlan, own: Map<String, LearnedBinding>): String? =
        DynamicWritePolicy.refusal(e, plan.spec.action) ?: "привязка с тех пор изменилась".takeIf { plan !in WriteRules.plans(plan.spec, e, own) }

    const val NO_COMMAND = "команда не найдена: в этой прошивке нет свойства только для записи с подходящим именем и типом"

    /** Канал записи проверки: мост ПТФ или демон климата. */
    private interface Link {
        suspend fun connect(): String?
        suspend fun send(step: CommandStep, less: Boolean): String?
        /** Блокирует. Возврат, который не подтверждён, делает сторож на той стороне. */
        fun close(restored: Boolean)
    }

    /** Машина для [CommandTest]: чтение — [LearnReader], запись — [Link] функции. */
    private class Port(private val app: Context, private val plan: CommandPlan) : CommandPort {
        private val reader = LearnReader(AdbLearnPort(app))
        private val link: Link = if (plan.spec.via == WriteVia.FOG_BRIDGE) FogLink(app, plan) else DaemonLink(app, plan)

        suspend fun open() {
            VehicleGateway.start(app, owner = OWNER)
            withTimeoutOrNull(FEED_WAIT_MS) { while (facts().ageMs?.let { it in 0..CommandFacts.STALE_MS } != true) delay(100) }
        }

        private fun facts(): CommandFacts = LearnedCommands.facts(visible, automation)

        /** Настройку мог включить и процесс приборки, поэтому из файла; один раз — на время проверки. */
        private val automation: String? = when {
            plan.spec.via == WriteVia.FOG_BRIDGE -> "Стоп-сигнал из задних ПТФ".takeIf { FogBrakeStore(app).run { eulaAccepted && get().master } }
            plan.spec.climate -> "Автоклимат EvoDeck".takeIf { EvoClimateAutoRuntime.enabled(app) }
            else -> null
        }

        /** Как у обычных команд: без согласия владельца EvoDeck этими узлами не управляет. */
        private val consent: String? = when {
            plan.spec.via == WriteVia.FOG_BRIDGE -> "сначала примите риски в карточке «Стоп-сигнал из задних ПТФ»".takeIf { !FogBrakeStore(app).eulaAccepted }
            plan.spec.climate -> "сначала разрешите управление климатом в карточке климата".takeIf { !ClimateRuntime.ownerPref(app) }
            else -> null
        }

        private val doors = DoorWatch()

        /** Дверь открыли посреди проверки — дальше не идём, даже если её закрыли. */
        @Volatile private var door: String? = null

        @Synchronized
        override fun blocked(): String? = consent ?: facts().refusal() ?: (door ?: doors.moved(VehicleGateway.state.value.raw).also { door = it })

        override suspend fun snapshot(): LearnSnapshot = LearnSnapshot.parse(reader.dump(), System.currentTimeMillis())

        override suspend fun read(key: String): Double? = RpmCapture.parseDump(reader.get(PropId.base(key), PropId.area(key)))[key]

        override suspend fun connect(): String? = link.connect()

        override suspend fun send(step: CommandStep, less: Boolean): String? = link.send(step, less)

        override fun log(text: String) = Journal.line("learn: $text")

        fun close(restored: Boolean) {
            runCatching { link.close(restored) }
            reader.close("проверка команды закончена")
            runCatching { VehicleGateway.stop(OWNER) }
        }
    }

    /** Задние ПТФ: `EvoCar serve <номер>`; при обрыве и выходе лампу гасит он сам. */
    private class FogLink(private val app: Context, private val plan: CommandPlan) : Link {
        private var link: CarServeLink? = null
        @Volatile private var fault: String? = null
        private var beat: Job? = null
        /** Ждём эхо этой команды: значение → ответ. */
        @Volatile private var echo: Pair<Boolean, CompletableDeferred<String?>>? = null

        override suspend fun connect(): String? {
            // Первый запуск при Enforcing может упасть на binder; мост запомнит это и второй раз откроет своё окно.
            repeat(2) {
                fault = null
                // Номер из кода — под предохранителем, как всегда; право на остальные проверено в [check].
                val l = CarServeLink(app, ::onLine, { why -> onFault(why) }, plan.key, if (plan.source == CommandSource.STATIC) null else ({ null }))
                link = l
                l.start()
                withTimeoutOrNull(LINK_WAIT_MS) { while (!l.ready && !l.dead) delay(50) }
                if (l.ready) return null
                withContext(Dispatchers.IO) { l.stop() }
            }
            return fault ?: "нет ответа"
        }

        override suspend fun send(step: CommandStep, less: Boolean): String? {
            val on = step != plan.walk.back
            val l = link?.takeIf { it.ready } ?: return fault ?: "мост закрыт"
            val answer = CompletableDeferred<String?>()
            echo = on to answer
            beat?.cancel()
            // Сторож serve гасит лампу через 5 с молчания, а снимок после включения идёт дольше.
            beat = if (!on) null else scope.launch(Dispatchers.IO) {
                while (true) {
                    delay(1_000)
                    l.ping()
                }
            }
            return try {
                withContext(Dispatchers.IO) { l.set(on) }
                withTimeoutOrNull(ECHO_MS) { answer.await() ?: ACCEPTED }.let { if (it == null) "нет ответа за ${ECHO_MS / 1000} с" else it.takeIf { t -> t != ACCEPTED } }
            } finally {
                echo = null
            }
        }

        private fun onLine(line: String) {
            when (val ev = FogBridgeParser.parse(line, plan.key)) {
                is FogBridgeEvent.FogSet -> echo?.takeIf { it.first == ev.on }?.second?.complete(null)
                FogBridgeEvent.Fail -> onFault(line.take(160))
                else -> Unit
            }
        }

        private fun onFault(why: String) {
            fault = why
            echo?.second?.complete(why)
        }

        /** Мост закрывается с `quit`, и serve сам гасит то, что включил. */
        override fun close(restored: Boolean) {
            beat?.cancel()
            link?.stop()
        }

        private companion object {
            const val ACCEPTED = "ok"
        }
    }

    /**
     * Сиденья, руль, климат: своё соединение с демоном. До первой записи демону объявлены номер (`b`) и сторож (`w`): пропало
     * соединение или команды не было 6 с — демон сам возвращает исходное. Поэтому после обрыва не переподключаемся.
     */
    private class DaemonLink(app: Context, private val plan: CommandPlan) : Link {
        private val daemon = HvacDaemonClient(app)
        private var beat: Job? = null

        override suspend fun connect(): String? = withContext(Dispatchers.IO) {
            val back = plan.walk.back
            val lines = listOfNotNull(
                command(back).bind, if (plan.down == null) null else command(back, less = true).bind,
                "w ${command(back).action} ${plan.key} ${PropId.base(plan.readKey)} ${back.read} ${command(back).arg}" + (plan.down?.let { " $it" } ?: "")
            )
            // Первая строка поднимает демон, остальные — по тому же соединению: сторож живёт вместе с ним.
            lines.forEachIndexed { i, line ->
                val r = if (i == 0) daemon.prepare(line) else daemon.sameLink(line)
                if (!r.ok) return@withContext r.detail
            }
            beat = scope.launch(Dispatchers.IO) {
                while (true) {
                    delay(1_500)
                    daemon.sameLink("n")
                }
            }
            null
        }

        private fun command(step: CommandStep, less: Boolean = false) = LearnedSend.of(plan.spec, plan.key, plan.down, step, less)

        override suspend fun send(step: CommandStep, less: Boolean): String? =
            withContext(Dispatchers.IO) { daemon.sameLink(command(step, less).line) }.let { if (it.ok) null else it.detail }

        override fun close(restored: Boolean) {
            beat?.cancel()
            // Возврат подтверждён — сторож не нужен. Иначе оставляем его: закрытие соединения и есть сигнал вернуть.
            if (restored) daemon.sameLink("w -")
            daemon.close()
        }
    }
}
