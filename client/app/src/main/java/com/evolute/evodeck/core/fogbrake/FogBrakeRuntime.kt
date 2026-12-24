package com.evolute.evodeck.core.fogbrake

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.learn.LearnedCommands
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Runtime «стоп-сигнала из задних ПТФ» внутри EvoDeck.
 *
 * Читает данные из общего потока VehicleGateway, пишет лампу через
 * постоянный root-мост CarServeLink. При выключении/остановке всегда
 * пытается вернуть лампу в выключенное состояние, но никогда не трогает
 * лампу, если её включил человек.
 */
object FogBrakeRuntime {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(FogBrakeStatus.DISABLED)
    val status: StateFlow<FogBrakeStatus> = _status

    private val _snapshot = MutableStateFlow<FogBrakeSnapshot?>(null)
    val snapshot: StateFlow<FogBrakeSnapshot?> = _snapshot

    private var controller: FogBrakeController? = null
    private var link: CarServeLink? = null
    private var session: Job? = null
    private var appCtx: Context? = null
    private var store: FogBrakeStore? = null
    private var settings = FogBrakeSettings()
    private val decisions = ArrayDeque<String>()
    private val ts = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun recentDecisions(): List<String> = synchronized(decisions) { decisions.toList() }

    private fun logDecision(line: String) {
        val s = synchronized(decisions) {
            // SimpleDateFormat не потокобезопасен: форматируем под тем же lock.
            val text = "${ts.format(Date())} $line"
            if (decisions.size >= 80) decisions.removeFirst()
            decisions.addLast(text)
            text
        }
        Log.i("FogBrake", s)
        Journal.line("ПТФ-стоп: $line")
    }

    /** Процесс спит (см. [sleep]): чужие изменения настроек только запоминаем, мост не поднимаем. */
    @Volatile
    private var sleeping = false
    private var receiverRegistered = false

    /**
     * Перечитывает настройки и EULA из файла (общего для UI и `:cluster`) и
     * применяет. Зовётся из VehicleGateway.start() при запуске/пробуждении.
     */
    fun configure(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        sleeping = false
        registerChangeReceiver(app)
        reloadFromStore(app, fromBroadcast = false)
    }

    @Synchronized
    private fun reloadFromStore(app: Context, fromBroadcast: Boolean) {
        val st = FogBrakeStore(app)
        store = st
        val s = st.get()
        val effective = if (st.eulaAccepted) s else s.copy(master = false)
        // Во сне или в процессе, который уже не ведёт поток данных, мост не поднимаем —
        // только запоминаем; выключение (master=false / EULA отозвана) применяем всегда.
        if (sleeping || (fromBroadcast && !VehicleGateway.isRunning)) {
            settings = effective.validated()
            if (!effective.master) apply(effective)
            return
        }
        apply(effective)
    }

    /**
     * Настройки сменили в другом процессе ([FogBrakeStore] рассылает
     * [FogBrakeStore.ACTION_CHANGED] при каждом `set`/`eulaAccepted=`).
     * Текущий процесс пропускаем: там UI уже зовёт [apply] сам.
     */
    @Synchronized
    private fun registerChangeReceiver(app: Context) {
        if (receiverRegistered) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (i?.getIntExtra(FogBrakeStore.EXTRA_PID, -1) == Process.myPid()) return
                scope.launch { runCatching { reloadFromStore(app, fromBroadcast = true) } }
            }
        }
        val f = IntentFilter(FogBrakeStore.ACTION_CHANGED)
        receiverRegistered = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED)
            } else {
                app.registerReceiver(r, f)
            }
        }.isSuccess
    }

    @Synchronized
    fun apply(s: FogBrakeSettings) {
        val ctx = appCtx ?: return
        val st = store ?: FogBrakeStore(ctx).also { store = it }
        val validated = s.validated()
        settings = validated
        // Уже работаем — обновляем пороги на лету, не сбрасывая защиту.
        if (validated.master && st.eulaAccepted && controller != null && session?.isActive == true) {
            controller?.updateSettings(validated)
            publish()
            return
        }
        stopSession()
        if (!validated.master || !st.eulaAccepted) {
            publishDisabled()
            return
        }

        val own = FogBridgeParser.ownLampAfterRestart(
            st.lastCommandOn, st.lastCommandAt, System.currentTimeMillis()
        )

        val c = FogBrakeController(
            settings,
            actuator = object : FogLampActuator {
                override val id = "car-service-fog"
                override val isAvailable: Boolean get() = link?.ready == true
                override fun set(on: Boolean) {
                    st.lastCommandOn = on
                    st.lastCommandAt = System.currentTimeMillis()
                    link?.set(on)
                }
                override fun ping() {
                    if (st.lastCommandOn) st.lastCommandAt = System.currentTimeMillis()
                    link?.ping()
                }
            },
            log = { line -> logDecision(line) },
            weOwnLamp = own
        )
        controller = c

        session = scope.launch {
            // Данные и тикер — сразу: пока моста нет, контроллер держит FAULT без счёта
            // ошибок (step → «Мост к CarService недоступен») и сам вернётся в ARMING.
            launch {
                VehicleGateway.state.collect { vs ->
                    val fog = FogSignals.on(vs.raw[VehicleGateway.FOG_STATUS_ID]
                        ?: vs.raw[VehicleGateway.FOG_LAMP_ID])
                    val sw = FogSignals.on(vs.raw[VehicleGateway.FOG_SWITCH_ID])
                    val pv = FogSignals.pedalValid(vs.raw[VehicleGateway.BRAKE_VALID_ID])
                    val low = FogSignals.on(vs.raw[VehicleGateway.LOW_BEAM_ID]
                        ?: vs.raw[VehicleGateway.LOW_BEAM_LAMP_ID])
                    val auto = FogSignals.on(vs.raw[VehicleGateway.AUTO_LIGHT_ID]
                        ?: vs.raw[VehicleGateway.AUTO_LOW_BEAM_ID])
                    c.onSample(
                        vs.speedKmh?.toDouble(),
                        vs.powerKw,
                        vs.current,
                        vs.soc,
                        vs.brake,
                        pv,
                        low,
                        auto,
                        fog,
                        sw,
                        SystemClock.elapsedRealtime(),
                        vs.raw[VehicleGateway.ENGINE_RPM_ID]?.toDouble(),
                        vs.raw[VehicleGateway.VOLTAGE_ID]?.toDouble()
                    )
                    publish()
                }
            }
            launch {
                while (isActive) {
                    delay(100)
                    c.onTick(SystemClock.elapsedRealtime())
                    publish()
                }
            }
            superviseBridge(ctx, c, own)
        }
        publish()
    }

    /**
     * Держит мост `EvoCar serve` живым, пока сессия активна: после ребута ADB/root
     * поднимаются позже EvoDeck, а в Enforcing первый запуск serve падает на binder
     * (см. [FogBridgeRetry]). Раньше одна неудача за 6 с оставляла автоматику в FAULT
     * до ручного выключения/включения — так ПТФ и «не работали после перезагрузки».
     */
    private suspend fun superviseBridge(ctx: Context, c: FogBrakeController, own: Boolean) {
        val cctx = currentCoroutineContext()
        var attempt = 0
        var announced = false
        while (cctx.isActive) {
            // Перед каждым запуском: привязку могли проверить или отозвать.
            val cmd = LearnedCommands.resolve(ctx, FOG_ACTION)
            val l = CarServeLink(
                ctx,
                fogId = cmd.key,
                permit = LearnedCommands.permit(ctx, FOG_ACTION, cmd),
                onEvent = { line -> onEvent(line, c, cmd.key) },
                onFault = { why ->
                    // Повторы до 2 мин: в журнал — только первая и каждая 10-я неудача.
                    if (FogBridgeRetry.shouldLog(attempt)) {
                        c.faultFromBridge(SystemClock.elapsedRealtime(), why, counted = false)
                    }
                    publish()
                }
            )
            // Под тем же монитором, что stopSession(): либо видим отмену, либо stopSession
            // увидит этот link и остановит его.
            val started = synchronized(this) {
                if (!cctx.isActive || controller !== c) {
                    false
                } else {
                    link = l
                    l.start()
                    true
                }
            }
            if (!started) return
            var waited = 0L
            while (!l.ready && !l.dead && waited < FogBridgeRetry.READY_WAIT_MS) {
                delay(100)
                waited += 100
            }
            if (l.ready) {
                if (!announced || attempt > 0) {
                    Journal.line(
                        "ПТФ-стоп: мост готов, режим=${settings.mode}, own=$own" +
                            (if (attempt > 0) ", попытка ${attempt + 1}" else "") +
                            (if (CarServeLink.needWindow) ", окно SELinux" else "")
                    )
                }
                announced = true
                attempt = 0
                while (l.ready && !l.dead) delay(200)
            } else if (FogBridgeRetry.shouldLog(attempt)) {
                logDecision("мост к CarService не готов (попытка ${attempt + 1}), повтор через ${FogBridgeRetry.delayMs(attempt) / 1000} с")
            }
            // Неготовность моста — не ошибка автоматики: защиту (tripped) не взводим.
            c.faultFromBridge(SystemClock.elapsedRealtime(), "Мост к CarService недоступен", counted = false)
            publish()
            synchronized(this) {
                if (link === l) link = null
            }
            l.stop()
            delay(FogBridgeRetry.delayMs(attempt))
            attempt++
        }
    }

    /**
     * Сон ГУ (ACC off / экран выключен, см. PowerGate): гасим мост `EvoCar serve`
     * и тикер 10 Гц. Лампа выключается, если её включил EvoDeck; ручную не трогаем.
     * Настройки сохраняются — при пробуждении VehicleGateway.start() зовёт [configure].
     */
    @Synchronized
    fun sleep() {
        sleeping = true
        if (controller == null && link == null && session == null) return
        logDecision("сон: мост остановлен до пробуждения")
        stopSession()
    }

    @Synchronized
    fun resetFault() {
        controller?.resetFault(SystemClock.elapsedRealtime())
        publish()
    }

    /** Короткий тест лампы (1 с). Разрешён только когда автоматика не активна. */
    fun testPulse(onDone: (String) -> Unit = {}) {
        val ctx = appCtx ?: return
        val st = store ?: FogBrakeStore(ctx).also { store = it }
        if (!st.eulaAccepted) {
            onDone("Сначала примите риски")
            return
        }
        val c = controller
        if (c != null) {
            onDone("Сначала выключите автоматику")
            return
        }
        if (LearnedCommands.checking) {
            onDone(LearnedCommands.CHECKING)
            return
        }
        scope.launch {
            val existing = link
            val cmd = LearnedCommands.resolve(ctx, FOG_ACTION)
            // Своё право у выученной команды; номеру из кода его даёт только предохранитель.
            (if (cmd.learned) null else com.evolute.evodeck.core.compat.WriteGate.refusal())?.let {
                onDone(it)
                return@launch
            }
            val l = existing ?: CarServeLink(ctx, onEvent = {}, onFault = {}, fogId = cmd.key, permit = LearnedCommands.permit(ctx, FOG_ACTION, cmd)).also { it.start() }
            var waited = 0
            while (!l.ready && waited < 6_000) {
                delay(100)
                waited += 100
            }
            if (!l.ready) {
                if (existing == null) l.stop()
                onDone("Мост к CarService не готов")
                return@launch
            }
            l.set(true)
            delay(1_000)
            l.set(false)
            if (existing == null) {
                delay(200)
                l.stop()
            }
            onDone("Тест лампы выполнен")
        }
    }

    @Synchronized
    private fun stopSession() {
        session?.cancel()
        session = null
        controller?.let { c ->
            val userOwned = c.snapshot().userOwned
            c.kill(SystemClock.elapsedRealtime(), "Остановка автоматики")
            if (!userOwned) runCatching { link?.set(false) }
        }
        controller = null
        link?.stop()
        link = null
        _snapshot.value = null
        _status.value = FogBrakeStatus.DISABLED
    }

    private const val FOG_ACTION = "light.rear_fog"

    private fun onEvent(line: String, c: FogBrakeController, fogId: String) {
        when (val ev = FogBridgeParser.parse(line, fogId)) {
            FogBridgeEvent.Failsafe -> {
                c.faultFromBridge(SystemClock.elapsedRealtime(), "Watchdog выключил ПТФ")
                store?.lastCommandOn = false
                store?.lastCommandAt = System.currentTimeMillis()
                publish()
            }
            is FogBridgeEvent.FogSet -> {
                store?.lastCommandOn = ev.on
                store?.lastCommandAt = System.currentTimeMillis()
            }
            FogBridgeEvent.FailsafeFail, FogBridgeEvent.Fail -> Journal.line("ПТФ-стоп: $line")
            FogBridgeEvent.OtherSet, FogBridgeEvent.Other -> Unit
        }
    }

    private fun publish() {
        val snap = controller?.snapshot()
        _snapshot.value = snap
        _status.value = snap?.let { FogBrakeStatus.of(it) } ?: FogBrakeStatus.DISABLED
    }

    private fun publishDisabled() {
        _snapshot.value = null
        _status.value = FogBrakeStatus.DISABLED
    }
}
