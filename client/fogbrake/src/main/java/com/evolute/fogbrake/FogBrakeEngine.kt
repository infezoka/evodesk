package com.evolute.fogbrake

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.evolute.fogbrake.engine.BridgeEvent
import com.evolute.fogbrake.engine.DecisionLog
import com.evolute.fogbrake.engine.FogBrakeController
import com.evolute.fogbrake.engine.FogBrakeSettings
import com.evolute.fogbrake.engine.FogBrakeSnapshot
import com.evolute.fogbrake.engine.FogBrakeStatus
import com.evolute.fogbrake.engine.FogLampActuator
import com.evolute.fogbrake.engine.FogMode
import com.evolute.fogbrake.engine.beamDebtToPersist
import com.evolute.fogbrake.engine.coldStartWatchdog
import com.evolute.fogbrake.engine.ownLampAfterRestart
import com.evolute.fogbrake.power.Backoff
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Автономный движок FogBrake: ADB-мост + контроллер лампы. */
object FogBrakeEngine {

    const val LOG_LIMIT = 120
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(FogBrakeStatus.DISABLED)
    val status: StateFlow<FogBrakeStatus> = _status

    private val _snapshot = MutableStateFlow<FogBrakeSnapshot?>(null)
    val snapshot: StateFlow<FogBrakeSnapshot?> = _snapshot

    private val _test = MutableStateFlow<String?>(null)
    val test: StateFlow<String?> = _test

    private var controller: FogBrakeController? = null
    @Volatile
    private var link: CarLink? = null
    private var ticker: Job? = null
    private var reconnect: Job? = null
    private var coldWatchdog: Job? = null
    private var linkStartedAt = 0L
    private var generation = 0
    private var activeSettings: FogBrakeSettings? = null
    private var appCtx: Context? = null
    private var settings: Settings? = null
    @Volatile
    private var running = false
    @Volatile
    private var warming = false
    /** Остановлены сном ГУ (а не пользователем): разбудит [wake]. */
    @Volatile
    private var sleeping = false
    @Volatile
    private var lastSpeed: Double? = null
    @Volatile
    private var lastSpeedAt = 0L
    private val testBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val decisions = DecisionLog(LOG_LIMIT)

    /** Что уже записано на диск: режим света к возврату и признак открытой поездки. */
    private var persistedBeam = 0
    private var persistedTrip = false
    /** Снимок и запись долга — атомарно: publish() зовут тикер, потоки моста и UI. */
    private val publishLock = Any()

    /** Повторных стартов cold-start watchdog на один внешний start(). */
    private const val COLD_RESTARTS = 4

    fun recentDecisions(): List<String> = decisions.recent()

    fun clearLogs() {
        decisions.clear()
    }

    private fun addLog(line: String) {
        val s = decisions.add(line)
        Log.i("FogBrake", s)
    }

    fun attach(ctx: Context) {
        appCtx = ctx.applicationContext
        if (settings == null) settings = Settings(ctx)
    }

    /** Фоновый прогрев ADB/ключа/dex, чтобы первое включение не ждало. */
    fun warmUp(ctx: Context) {
        if (running || warming) return
        warming = true
        val app = ctx.applicationContext
        scope.launch {
            val l = CarLink(app, {}, {}, {})
            try {
                l.prepareOnly()
            } catch (_: Throwable) {
            } finally {
                l.stop()
                warming = false
            }
        }
    }

    /**
     * Поднять автоматику по сохранённым настройкам.
     *
     * @return false — автоматика выключена (master/соглашение/подпись): сервису незачем
     *   жить. true — запущена или отложена (сон ГУ, идёт тест лампы).
     */
    @Synchronized
    fun start(ctx: Context): Boolean = startInternal(ctx, COLD_RESTARTS)

    @Synchronized
    private fun startInternal(ctx: Context, coldLeft: Int): Boolean {
        val app = ctx.applicationContext
        appCtx = app
        val st = Settings(app)
        settings = st
        val s = st.get()
        if (!s.master || !st.eulaAccepted) {
            stopInternal(turnOff = true)
            publishDisabled()
            return false
        }
        if (!com.evolute.fogbrake.power.PowerWatch.awake.value) {
            // ГУ засыпает (sticky-рестарт, обновление, BOOT при погашенном экране):
            // мост не поднимаем, разбудит wake() по SCREEN_ON.
            if (!sleeping) addLog("сон: старт отложен до пробуждения")
            sleeping = true
            return true
        }
        sleeping = false
        if (!Integrity.check(app)) {
            addLog("подпись APK не совпадает — автоматика запрещена")
            stopInternal(turnOff = true)
            publishDisabled()
            return false
        }
        if (testBusy.get()) {
            // Не поднимаем второй мост, пока идёт тест лампы.
            addLog("старт после теста лампы")
            scope.launch {
                while (testBusy.get()) delay(100)
                start(app)
            }
            return true
        }
        // Повторный start() (открытие Activity, onStartCommand) не должен
        // сбрасывать счётчики ошибок и заново дёргать лампу.
        if (running && controller != null && link != null && activeSettings == s &&
            (link?.healthy == true ||
                SystemClock.elapsedRealtime() - linkStartedAt < 20_000L)
        ) {
            publish()
            return true
        }
        stopInternal(turnOff = false)
        running = true
        activeSettings = s
        val own = ownLampAfterRestart(st.lastCommandOn, st.lastCommandAt, System.currentTimeMillis())

        // Что прошлый запуск не успел вернуть: режим света и незакрытую поездку.
        synchronized(publishLock) {
            persistedBeam = st.beamRestoreMode
            persistedTrip = st.tripActive
        }

        val c = FogBrakeController(
            s,
            actuator = object : FogLampActuator {
                override val id = "car-service-fog"
                override val isAvailable: Boolean get() = link?.ready == true
                override fun set(on: Boolean) {
                    // Синхронно фиксируем, какой командой мы оставили лампу.
                    // Раньше флаг ждал эха EVOCAR_SET и мог залипнуть на true.
                    st.lastCommandOn = on
                    st.lastCommandAt = System.currentTimeMillis()
                    link?.set(on)
                }
                override fun ping() {
                    // Пинги идут, пока лампа : после падения процесса
                    // timestamp останется свежим, и мы не примем лампу за чужую.
                    if (st.lastCommandOn) st.lastCommandAt = System.currentTimeMillis()
                    link?.ping()
                }
                override fun beamMode(mode: Int) {
                    addLog("свет: режим $mode")
                    link?.setBeamMode(mode)
                }
            },
            log = { line -> addLog(line) },
            weOwnLamp = own,
            resumeBeamMode = st.beamRestoreMode,
            resumeTrip = st.tripActive
        )
        controller = c

        val l = newLink(app, c)
        link = l
        l.start()
        ticker = scope.launch {
            while (isActive) {
                try {
                    val fast = link?.ready == true
                    delay(if (fast) 100 else 500)
                    c.onTick(SystemClock.elapsedRealtime())
                    publish()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    addLog("ошибка цикла: ${t.message ?: t.javaClass.simpleName}")
                    runCatching { c.kill(SystemClock.elapsedRealtime(), "Ошибка цикла") }
                    persistBeamDebt(c.snapshot())
                    running = false
                    activeSettings = null
                    controller = null
                    runCatching { link?.stop() }
                    link = null
                    publishDisabled()
                    break
                }
            }
        }
        reconnect = scope.launch {
            // Проверка здоровья раз в 2 с; пересоздание моста — 2 → 4 → … → 60 с (потолок),
            // сброс только когда мост снова здоров. В сне корутина отменена (stopInternal).
            val backoff = Backoff(2_000L, 60_000L)
            var wait = 2_000L
            while (isActive) {
                delay(wait)
                if (!running) continue
                val gen = generation
                val cur = link ?: continue
                // Даём мосту время подняться, прежде чем пересоздавать.
                if (SystemClock.elapsedRealtime() - linkStartedAt < 8_000) continue
                if (cur.healthy) {
                    backoff.reset()
                    wait = 2_000L
                    continue
                }
                wait = backoff.next()
                addLog("переподключение моста (попытка ${backoff.attempts}, следующая проверка через ${wait / 1000} с)")
                cur.stop()
                link = null
                delay(500)
                if (!running || gen != generation) continue
                val nl = newLink(app, c)
                if (!running || gen != generation) {
                    nl.stop()
                    continue
                }
                link = nl
                nl.start()
            }
        }
        // Cold boot is special: BOOT_COMPLETED often arrives before adbd and
        // the vehicle bus are ready. If the first bridge never becomes healthy,
        // a fresh FogBrakeEngine.start() is what MainActivity used to do
        // manually. Do it ourselves every 25 s (max 4 attempts in total: the
        // remaining budget is handed over to the watchdog of the restarted engine).
        coldWatchdog?.cancel()
        coldWatchdog = scope.launch {
            coldStartWatchdog(coldLeft, 25_000L, { !running || link?.healthy == true }) { left ->
                addLog("cold start watchdog: повторный старт моста (осталось $left)")
                startInternal(app, left)
            }
        }
        publish()
        return true
    }

    private fun newLink(app: Context, c: FogBrakeController): CarLink {
        linkStartedAt = SystemClock.elapsedRealtime()
        return CarLink(
            app,
            onSample = { sample ->
                lastSpeed = sample.speedKmh
                lastSpeedAt = SystemClock.elapsedRealtime()
                c.onSample(
                    sample.speedKmh, sample.powerKw, sample.currentA, sample.socPct,
                    sample.brake, sample.pedalValid, sample.lowBeam,
                    sample.autoLight, sample.autoLowBeam, sample.fogLamp, sample.fogSwitch,
                    SystemClock.elapsedRealtime(), sample.engineRpm, sample.voltageV, sample.driveKw
                )
                publish()
            },
            onEvent = { line -> onEvent(line, c) },
            onFault = { why ->
                addLog("fault: $why")
                c.faultFromBridge(SystemClock.elapsedRealtime(), why, counted = false)
                publish()
            }
        )
    }

    @Synchronized
    fun apply(s: FogBrakeSettings) {
        val ctx = appCtx ?: return
        val validated = s.validated()
        settings?.set(validated)
        // Если автоматика уже работает — обновляем пороги на лету,
        // не сбрасывая faultCount/tripped и не гася активный эпизод.
        if (validated.master && running && controller != null && link != null) {
            activeSettings = validated
            controller?.updateSettings(validated)
            publish()
            return
        }
        stopInternal(turnOff = true)
        if (validated.master) start(ctx) else publishDisabled()
    }

    @Synchronized
    fun stop() {
        sleeping = false
        stopInternal(turnOff = true)
        publishDisabled()
    }

    /** Скорость и её возраст (мс) для [com.evolute.fogbrake.power.PowerWatch]. */
    fun speedForPower(): Pair<Double?, Long?> {
        val at = lastSpeedAt
        return lastSpeed to (if (at > 0L) SystemClock.elapsedRealtime() - at else null)
    }

    val isSleeping: Boolean get() = sleeping

    /**
     * Сон ГУ (ACC off / экран выключен, см. PowerWatch): мост `EvoCar serve`/`watchhz`,
     * тикер 10 Гц, реконнект и cold-watchdog останавливаются. Это «перезапуск»,
     * а не выключение: лампа ПТФ гаснет (если ), а поездка и долг по свету
     * остаются в prefs — после пробуждения (или ребута) новый контроллер вернёт режим.
     */
    @Synchronized
    fun sleep() {
        if (!running && controller == null && link == null) return
        sleeping = true
        addLog("сон: мост и тикер остановлены до пробуждения")
        stopInternal(turnOff = false)
        publishDisabled()
    }

    /** Пробуждение после [sleep]: поднимаем мост, если автоматика была включена. */
    @Synchronized
    fun wake(ctx: Context) {
        if (!sleeping) return
        sleeping = false
        addLog("пробуждение: поднимаю мост")
        start(ctx)
    }

    @Synchronized
    fun resetFault() {
        controller?.resetFault(SystemClock.elapsedRealtime())
        publish()
    }

    @Synchronized
    fun testPulse(
        durationMs: Long = 1_000,
        mode: FogMode = FogMode.STEADY,
        onDone: (String) -> Unit = {}
    ) {
        val ctx = appCtx ?: return
        val st = settings ?: Settings(ctx).also { settings = it }
        if (!st.eulaAccepted) {
            onDone("Сначала примите риски")
            return
        }
        if (controller != null) {
            onDone("Сначала выключите автоматику")
            return
        }
        if (!testBusy.compareAndSet(false, true)) {
            onDone("Тест уже идёт")
            return
        }
        val ms = durationMs.coerceIn(1_000L, 30_000L)
        val label = if (mode == FogMode.BLINK) "моргает" else "постоянно"
        _test.value = "Тест: $label (${ms / 1000} с)"
        scope.launch {
            val existing = link
            val l = existing ?: CarLink(ctx, {}, {}, {}).also { it.start() }
            var tested = false
            try {
                var waited = 0
                while (!l.ready && waited < 6_000) {
                    delay(100)
                    waited += 100
                }
                if (!l.ready) {
                    onDone("Мост к CarService не готов")
                    return@launch
                }
                // Не трогаем лампу, если она уже горит вручную.
                val lamp = l.query(CarLink.FOG_STATUS_ID) ?: l.query(CarLink.FOG_LAMP_ID)
                if (lamp == null) {
                    onDone("Не удалось проверить состояние ПТФ")
                    return@launch
                }
                if (lamp != 0.0) {
                    onDone("ПТФ уже горят — тест отменён")
                    return@launch
                }
                val speed = l.query(CarLink.SPEED_ID)
                if (speed == null) {
                    onDone("Не удалось проверить скорость")
                    return@launch
                }
                if (speed > 1.0) {
                    onDone("Тест запрещён на ходу")
                    return@launch
                }
                tested = true
                addLog("test $label ${ms}ms")
                var left = ms
                if (mode == FogMode.BLINK) {
                    while (left > 0) {
                        val on = minOf(350L, left)
                        l.set(true)
                        delay(on)
                        left -= on
                        if (left <= 0) break
                        val off = minOf(350L, left)
                        l.set(false)
                        delay(off)
                        left -= off
                        l.ping()
                    }
                } else {
                    l.set(true)
                    while (left > 0) {
                        val step = minOf(1_000L, left)
                        delay(step)
                        left -= step
                        l.ping()
                    }
                }
                l.set(false)
                st.lastCommandOn = false
                st.lastCommandAt = System.currentTimeMillis()
                addLog("test OFF")
                onDone("Тест лампы выполнен")
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    if (tested) runCatching { l.set(false) }
                    st.lastCommandOn = false
                    st.lastCommandAt = System.currentTimeMillis()
                    if (existing == null) {
                        delay(200)
                        l.stop()
                    }
                    _test.value = null
                    testBusy.set(false)
                }
            }
        }
    }

    private fun stopInternal(turnOff: Boolean) {
        running = false
        generation++
        activeSettings = null
        coldWatchdog?.cancel()
        coldWatchdog = null
        reconnect?.cancel()
        reconnect = null
        ticker?.cancel()
        ticker = null
        controller?.let { c ->
            val userOwned = c.snapshot().userOwned
            if (turnOff) {
                c.kill(SystemClock.elapsedRealtime(), "Остановка")
                // Если мост уже пропал, kill не смог отправить OFF —
                // пробуем ещё раз напрямую, но не трогаем ручную лампу.
                if (!userOwned) runCatching { link?.set(false) }
            } else {
                // Перезапуск сервиса не должен обрывать поездку: свет и лампа
                // остаются как были, новый контроллер подхватит долг из prefs.
                c.kill(SystemClock.elapsedRealtime(), "Перезапуск", keepTrip = true)
            }
            // kill мог не смочь вернуть свет без моста — сохраняем ровно то,
            // что осталось в снапшоте, чтобы следующий запуск знал про долг.
            persistBeamDebt(c.snapshot())
        }
        controller = null
        link?.stop()
        link = null
    }

    private fun onEvent(line: String, c: FogBrakeController) {
        when (val e = BridgeEvent.parse(line, CarLink.FOG_ID)) {
            BridgeEvent.Failsafe -> {
                addLog("failsafe")
                c.faultFromBridge(SystemClock.elapsedRealtime(), "Watchdog выключил ПТФ")
                settings?.lastCommandOn = false
                settings?.lastCommandAt = System.currentTimeMillis()
                publish()
            }
            BridgeEvent.FailsafeFail -> {
                // Watchdog не смог погасить лампу: она может гореть — владение не снимаем,
                // fault() повторит OFF.
                addLog(line)
                c.faultFromBridge(SystemClock.elapsedRealtime(), "Watchdog не смог выключить ПТФ")
                publish()
            }
            is BridgeEvent.FogSet -> {
                addLog(line)
                settings?.lastCommandOn = e.on
                settings?.lastCommandAt = System.currentTimeMillis()
            }
            // Эхо записи режима света: к лампе ПТФ отношения не имеет.
            BridgeEvent.OtherSet, BridgeEvent.Fail -> addLog(line)
            BridgeEvent.Other -> Unit
        }
    }

    private fun publish() {
        synchronized(publishLock) {
            val snap = controller?.snapshot()
            _snapshot.value = snap
            _status.value = snap?.let { FogBrakeStatus.of(it) } ?: FogBrakeStatus.DISABLED
            persistBeamDebt(snap)
        }
    }

    /**
     * Долг по свету пишем на диск, чтобы он пережил падение процесса или ребут ГУ:
     * иначе после перезапуска никто не вернёт водителю его AUTO.
     * Без контроллера не пишем ничего (см. [beamDebtToPersist]).
     */
    private fun persistBeamDebt(snap: FogBrakeSnapshot?) {
        val st = settings ?: return
        synchronized(publishLock) {
            val (restore, trip) = beamDebtToPersist(snap, persistedBeam, persistedTrip) ?: return
            persistedBeam = restore
            persistedTrip = trip
            st.beamRestoreMode = restore
            st.tripActive = trip
        }
    }

    private fun publishDisabled() {
        _snapshot.value = null
        _status.value = FogBrakeStatus.DISABLED
    }
}
