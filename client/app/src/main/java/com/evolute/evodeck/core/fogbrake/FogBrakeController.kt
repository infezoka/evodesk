package com.evolute.evodeck.core.fogbrake

import java.util.Locale

/**
 * Состояние автоматики задних ПТФ.
 *
 * OFF        — автоматика выключена.
 * ARMING     — включена, ждёт рекуперацию и проверяет условия.
 * ACTIVE     — автоматика владеет лампой и включает/мигает ею.
 * USER_OWNED — ПТФ включены/выключены вручную; автоматика не вмешивается.
 * FAULT      — мост к CarService недоступен или лампа не реагирует.
 */
enum class FogState { OFF, ARMING, ACTIVE, USER_OWNED, FAULT }

data class FogBrakeSnapshot(
    val state: FogState,
    val reason: String,
    val speedKmh: Double?,
    val powerKw: Double?,
    val currentA: Double?,
    val motorPowerKw: Double?,
    val generatorPowerKw: Double?,
    val engineRpm: Double?,
    val engineRunning: Boolean,
    val soc: Double?,
    val brake: Boolean?,
    val pedalValid: Boolean?,
    val lowBeam: Boolean?,
    val autoLight: Boolean?,
    val fogLamp: Boolean?,
    val fogSwitch: Boolean?,
    val requestedOn: Boolean,
    val userOwned: Boolean,
    val blink: Boolean,
    val dataAgeMs: Long?,
    val faultCount: Int,
    val tripped: Boolean,
    val master: Boolean,
    val mode: FogMode,
    /** Мост к CarService на связи и команда открыта. */
    val linked: Boolean = true
)

/** Актуатор лампы. Запись асинхронная: состояние подтверждается чтением CarProperty. */
interface FogLampActuator {
    val id: String
    val isAvailable: Boolean
    /** Почему недоступен — для карточки и журнала; null — причины нет. */
    val whyUnavailable: String? get() = null
    /** Спрашивается прямо перед включением: причина не слать команду или null. Отказ лампу своей не делает. */
    fun refusal(): String? = null
    fun set(on: Boolean)
    fun ping()
}

/**
 * Логика «стоп-сигнала из задних ПТФ».
 *
 * Главные правила:
 *  - не трогаем лампу, если её включил человек (переключатель, штатный UI, прошлый запуск);
 *  - не включаем при нажатой педали: штатные стопы уже горят;
 *  - не включаем, если рекуперации фактически нет (в т.ч. при заряде ВВБ > 95%);
 *  - выключаем при потере данных, остановке, педали и по таймауту;
 *  - режим BLINK — только пока идёт рекуперация, с переходом в постоянное горение.
 */
class FogBrakeController(
    settings: FogBrakeSettings,
    private val actuator: FogLampActuator,
    private val log: (String) -> Unit = {},
    /** true, если прошлый запуск оставил лампу включённой командой EvoDeck. */
    weOwnLamp: Boolean = false
) {
    var settings: FogBrakeSettings = settings.validated()
        private set

    var state: FogState = if (this.settings.master) FogState.ARMING else FogState.OFF
        private set
    var reason: String = if (this.settings.master) "Ожидание данных" else "Автоматика OFF"
        private set

    private var lastNow: Long? = null
    private var lastValidMs: Long? = null
    private var speed: Double? = null
    private var power: Double? = null
    private var current: Double? = null
    private var soc: Double? = null
    private var brake: Boolean? = null
    private var pedalValid: Boolean? = null
    private var lowBeam: Boolean? = null
    private var autoLight: Boolean? = null
    private var fogLamp: Boolean? = null
    private var fogSwitch: Boolean? = null
    private var engineRpm: Double? = null
    private var engineAt = 0L
    private var voltageV: Double? = null
    /** Мощность привода, кВт. Сигнала пока нет: `0x21600142` оказался педалью газа, рантайм передаёт null. */
    private var driveKw: Double? = null
    private val speedWindow = ArrayDeque<Pair<Long, Double>>()
    private var decelHoldUntil = 0L
    private var decelerating = false
    private var initialized = false

    private var userOwned = false
    private var manualOffUntil = 0L
    private var ownedByUs = weOwnLamp

    private var expectedOn = false
    private var lastWriteAt = 0L
    private var lastWriteOn = false
    private var lastPingAt = 0L

    private var candidateSince: Long? = null
    private var episodeSince: Long? = null
    private var releasedAt: Long? = null
    private var rearmBlocked = false
    private var lastFogOnAt: Long? = null
    private var lastFogOffAt: Long? = null
    /** Когда последний раз приходил достоверный readback лампы. */
    private var lastFogAt: Long? = null
    /** С какого момента лампа противоречит ожидаемой команде EvoDeck. */
    private var mismatchSince: Long? = null
    /** Отдельные таймеры непрерывного состояния лампы для BLINK. */
    private var lampOnSince: Long? = null
    private var lampOffSince: Long? = null
    /** После kill() старый контроллер больше не должен трогать лампу. */
    private var killed = false
    /** OFF не удалось отправить (мост пропал) — повторим, когда связь вернётся. */
    private var pendingOff = false

    private val activations = ArrayDeque<Long>()
    var faultCount: Int = 0
        private set
    var tripped: Boolean = false
        private set

    init {
        log("init state=$state act=${actuator.id} mode=${this.settings.mode} own=$ownedByUs")
        if (!this.settings.master) state = FogState.OFF
    }

    /** Вызывается с частотой потока автомобиля (5 Гц). */
    @Synchronized
    fun onSample(
        speedKmh: Double?,
        powerKw: Double?,
        currentA: Double?,
        socPct: Double?,
        brakePressed: Boolean?,
        pedalIsValid: Boolean?,
        lowBeamOn: Boolean?,
        autoLightOn: Boolean?,
        fogLampOn: Boolean?,
        fogSwitchOn: Boolean?,
        nowMs: Long,
        engineRpm: Double? = null,
        voltageV: Double? = null,
        driveKw: Double? = null
    ) {
        val rpm = engineRpm?.takeIf { it.isFinite() && it in 0.0..10_000.0 }
        if (rpm != null) {
            this.engineRpm = rpm
            engineAt = nowMs
        } else if (engineAt > 0L && nowMs - engineAt > ENGINE_STALE_MS) {
            this.engineRpm = null
        }
        this.voltageV = voltageV?.takeIf { it.isFinite() && it in 100.0..800.0 } ?: this.voltageV
        this.driveKw = driveKw?.takeIf { it.isFinite() && it in -1000.0..1000.0 }
        val prev = lastNow
        if (prev != null && nowMs < prev) {
            lastValidMs = null
            candidateSince = null
            speedWindow.clear()
            decelHoldUntil = 0L
            decelerating = false
        }
        val v = speedKmh?.takeIf { it.isFinite() && it in 0.0..250.0 }
        if (v != null && nowMs >= 0L) {
            while (speedWindow.isNotEmpty() && nowMs - speedWindow.first().first > 1_500L) {
                speedWindow.removeFirst()
            }
            speedWindow.addLast(nowMs to v)
            val old = speedWindow.firstOrNull()
            if (old != null && nowMs - old.first >= 700L) {
                val rate = (old.second - v) * 1000.0 / (nowMs - old.first)
                if (rate >= DECEL_KMH_PER_S) decelHoldUntil = nowMs + 800L
            }
            decelerating = nowMs <= decelHoldUntil
        } else if (v == null) {
            decelerating = false
            speedWindow.clear()
            decelHoldUntil = 0L
        }
        speed = v
        if (v != null) {
            lastValidMs = nowMs
            power = powerKw?.takeIf { it.isFinite() && it in -1000.0..1000.0 }
            current = currentA?.takeIf { it.isFinite() && it in -1000.0..1000.0 }
            soc = socPct?.takeIf { it.isFinite() && it in 0.0..100.0 }
            brake = brakePressed
            pedalValid = pedalIsValid
            lowBeam = lowBeamOn
            autoLight = autoLightOn
        }
        if (fogLampOn != null) {
            if (fogLampOn != fogLamp) {
                if (fogLampOn) lastFogOnAt = nowMs else lastFogOffAt = nowMs
            }
            fogLamp = fogLampOn
            lastFogAt = nowMs
            if (fogLampOn) {
                if (lampOnSince == null) lampOnSince = nowMs
                lampOffSince = null
            } else {
                if (lampOffSince == null) lampOffSince = nowMs
                lampOnSince = null
            }
        }
        if (fogSwitchOn != null) {
            fogSwitch = fogSwitchOn
        }
        step(nowMs)
    }

    /** Вызывается по таймеру (10 Гц): моргание, таймауты, watchdog. */
    @Synchronized
    fun onTick(nowMs: Long) = step(nowMs)

    /** Принудительно выключить (остановка сервиса, смена настроек). */
    @Synchronized
    fun kill(nowMs: Long, why: String) {
        if (!userOwned) commandOff(nowMs, why)
        killed = true
        state = FogState.OFF
        reason = why
        log("kill reason=$why")
    }

    /** Обновить пороги на лету, не сбрасывая счётчики ошибок и активный эпизод. */
    @Synchronized
    fun updateSettings(s: FogBrakeSettings) {
        settings = s.validated()
    }

    @Synchronized
    fun resetFault(nowMs: Long) {
        tripped = false
        faultCount = 0
        if (state == FogState.FAULT) {
            state = FogState.ARMING
            reason = "Ошибка сброшена"
        }
        step(nowMs)
    }

    /** Ошибка со стороны моста (ADB/serve/watchdog). */
    @Synchronized
    fun faultFromBridge(nowMs: Long, why: String, counted: Boolean = true) {
        fault(nowMs, why, counted)
    }

    @Synchronized
    fun snapshot(): FogBrakeSnapshot {
        val blinkActive = state == FogState.ACTIVE && settings.mode == FogMode.BLINK &&
            episodeSince?.let { (lastNow ?: 0L) - it < settings.blinkMaxMs } == true
        val battKw = power?.let { p -> voltageV?.let { v -> p * v / 1000.0 } }
        val motorKw = driveKw
        val generatorKw = if (motorKw != null && battKw != null) {
            (motorKw - battKw).coerceAtLeast(0.0)
        } else null
        return FogBrakeSnapshot(
            state = state,
            reason = reason,
            speedKmh = speed,
            powerKw = battKw,
            currentA = current,
            motorPowerKw = motorKw,
            generatorPowerKw = generatorKw,
            engineRpm = engineRpm,
            engineRunning = engineRunning(),
            soc = soc,
            brake = brake,
            pedalValid = pedalValid,
            lowBeam = lowBeam,
            autoLight = autoLight,
            fogLamp = fogLamp,
            fogSwitch = fogSwitch,
            requestedOn = expectedOn,
            userOwned = userOwned,
            blink = blinkActive,
            dataAgeMs = lastNow?.let { now -> lastValidMs?.let { now - it } },
            faultCount = faultCount,
            tripped = tripped,
            master = settings.master,
            mode = settings.mode,
            linked = actuator.isAvailable
        )
    }

    // ------------------------------------------------------------------

    private fun step(now: Long) {
        if (killed) return
        lastNow = now
        val s = settings

        if (!s.master) {
            if (state != FogState.OFF) {
                if (!userOwned) commandOff(now, "Автоматика OFF")
                state = FogState.OFF
            }
            reason = "Автоматика OFF"
            return
        }

        if (tripped) {
            if (!userOwned) commandOff(now, "Защита: слишком много ошибок")
            state = FogState.FAULT
            reason = "Защита: ${faultCount} ошибок, нужен сброс"
            return
        }

        if (!actuator.isAvailable) {
            fault(now, actuator.whyUnavailable ?: NO_BRIDGE, counted = false)
            return
        }

        // Мост на связи, защита не сработала: одиночный сбой (watchdog, частые включения,
        // пропажа моста) не держим. Ветка ARMING ниже работает и из FAULT, но состояние не
        // меняла: при свежих данных «нет связи» висело до следующего включения.
        if (state == FogState.FAULT) state = FogState.ARMING

        if (pendingOff) {
            val lampFresh = lastFogAt?.let { now - it <= s.staleMs } == true
            if (!lampFresh) {
                // Не шлём OFF вслепую: человек мог включить лампу, пока моста не было.
                reason = "Ждём данные о ПТФ после переподключения"
                return
            }
            pendingOff = false
            ownedByUs = false
            if (fogLamp == true) {
                lastWriteAt = now
                actuator.set(false)
                actuator.ping()
                log("retry OFF after reconnect")
            }
        }

        // Первый достоверный кадр: понять, чья лампа.
        if (!initialized) {
            if (fogLamp == null) {
                state = FogState.ARMING
                reason = "Ожидание данных о задних ПТФ"
                return
            }
            initialized = true
            if (fogLamp == true) {
                if (ownedByUs) {
                    commandOff(now, "Возврат после перезапуска: лампу включил EvoDeck")
                    state = FogState.ARMING
                    reason = "Лампа выключена после перезапуска"
                } else {
                    userTookOver(now, "ПТФ были включены вручную — не вмешиваемся", manualOff = false)
                }
                return
            }
            state = FogState.ARMING
            reason = "Ожидание рекуперации"
        }

        if (userOwned) {
            val offFor = lastFogOffAt?.let { now - it } ?: 0L
            if (fogLamp == false && offFor >= s.userReleaseMs) {
                userOwned = false
                expectedOn = false
                lastWriteOn = false
                ownedByUs = false
                state = FogState.ARMING
                reason = "ПТФ снова свободны"
                candidateSince = null
                log("release user-owned after ${offFor}ms")
            } else {
                state = FogState.USER_OWNED
                reason = "ПТФ включены вручную — не вмешиваемся"
                return
            }
        }

        val age = lastValidMs?.let { now - it }
        val fresh = age != null && age in 0..s.staleMs
        if (!fresh) {
            if (state == FogState.ACTIVE) {
                commandOff(now, "Нет свежих данных")
                endEpisode(now)
            }
            state = FogState.ARMING
            reason = if (lastValidMs == null) "Ожидание данных автомобиля"
            else "Данные устарели: ${age}мс"
            return
        }

        val v = speed ?: run {
            if (state == FogState.ACTIVE) {
                commandOff(now, "Нет скорости")
                endEpisode(now)
            }
            state = FogState.ARMING
            reason = "Нет скорости"
            return
        }
        val p = power
        val c = current
        val b = brake
        val pv = pedalValid

        val blocker: String? = when {
            b == true -> "Педаль тормоза нажата — штатные стопы уже горят"
            b == null -> "Нет данных о педали тормоза"
            pv == false -> "Сигнал педали недостоверен"
            v < s.minSpeedKmh -> "Скорость ${fmt0(v)} км/ч < ${fmt0(s.minSpeedKmh)}"
            soc != null && soc!! >= s.maxSocPct ->
                "Заряд ВВБ ${fmt0(soc!!)}% ≥ ${fmt0(s.maxSocPct)}% — рекуперация может не включиться"
            lowBeam != true && autoLight != true ->
                "Включите ближний свет или режим AUTO — без света задние ПТФ не включаются"
            fogLamp == null -> "Нет данных о задних ПТФ"
            p == null && c == null -> "Нет данных о мощности рекуперации"
            else -> null
        }

        val regenOn = isRegen(p, driveKw, s.regenOnKw, decelerating)
        val regenHold = isRegen(p, driveKw, s.regenOffKw, decelerating)

        if (state == FogState.ACTIVE) {
            if (blocker != null) {
                commandOff(now, blocker)
                endEpisode(now)
                state = FogState.ARMING
                reason = blocker
                return
            }
            if (!regenHold) {
                // Держим лампу хотя бы minOnMs, чтобы не мигать на границе рекуперации.
                val since = episodeSince ?: now
                if (now - since < s.minOnMs) {
                    drive(now, since, p, c)
                    return
                }
                commandOff(now, "Рекуперация закончилась")
                endEpisode(now)
                state = FogState.ARMING
                reason = "Рекуперация закончилась"
                return
            }
            val since = episodeSince ?: now
            if (now - since >= s.maxOnMs) {
                commandOff(now, "Максимум ${s.maxOnMs / 1000} с")
                endEpisode(now)
                rearmBlocked = true
                state = FogState.ARMING
                reason = "Таймаут: ждём спада рекуперации"
                return
            }
            drive(now, since, p, c)
            return
        }

        // ARMING: если человек включил ПТФ сам — не трогаем.
        // После команды OFF от EvoDeck readback ещё какое-то время показывает старые
        // данные, поэтому противоречие должно продержаться writeGrace + manualConfirm.
        if (fogLamp == true && !ownedByUs) {
            val wroteOff = lastWriteAt > 0L && !lastWriteOn
            // Окно, в котором «горит» ещё можно списать на задержку readback.
            val recent = wroteOff &&
                now - lastWriteAt < s.writeGraceMs + s.manualConfirmMs + 1_000L
            if (!recent) {
                mismatchSince = null
                userTookOver(now, "ПТФ включены вручную — не вмешиваемся", manualOff = false)
                return
            }
            if (now - lastWriteAt < s.writeGraceMs) {
                mismatchSince = null
                reason = "Ожидание данных о ПТФ после команды"
            } else {
                val since = mismatchSince ?: now.also { mismatchSince = it }
                if (now - since < s.manualConfirmMs) {
                    reason = "Проверяем, не включены ли ПТФ вручную"
                } else {
                    mismatchSince = null
                    userTookOver(now, "ПТФ включены вручную — не вмешиваемся", manualOff = false)
                    return
                }
            }
            // Пока лампа противоречит команде OFF от EvoDeck, ничего не включаем.
            return
        } else if (fogLamp == false) {
            mismatchSince = null
        }

        // ARMING
        if (now < manualOffUntil) {
            reason = "ПТФ выключены вручную — пауза ${(manualOffUntil - now) / 1000} с"
            candidateSince = null
            return
        }
        if (blocker != null) {
            reason = blocker
            candidateSince = null
            if (rearmBlocked && regenHold) {
                reason = "Ждём спада рекуперации после таймаута"
            } else if (rearmBlocked) {
                rearmBlocked = false
            }
            return
        }
        if (!regenOn) {
            reason = "Рекуперации нет: ${fmtKw(p, c)}"
            candidateSince = null
            if (rearmBlocked) rearmBlocked = false
            return
        }
        if (rearmBlocked) {
            reason = "Ждём спада рекуперации после таймаута"
            return
        }
        val since = candidateSince ?: now.also { candidateSince = it }
        if (now - since < s.debounceOnMs) {
            reason = "Рекуперация есть, подтверждаем"
            return
        }
        val released = releasedAt
        if (released != null && now - released < s.minOffMs) {
            reason = "Пауза перед включением"
            return
        }
        if (activations.size >= s.maxActivationsPerMin) {
            val first = activations.firstOrNull()
            if (first != null && now - first < 60_000L) {
                fault(now, "Слишком частые включения")
                return
            }
        }
        activate(now, p, c)
    }

    private fun drive(now: Long, since: Long, p: Double?, c: Double?) {
        val s = settings
        if (expectedOn) pingIfNeeded(now)
        if (s.mode == FogMode.STEADY) {
            if (!expectedOn) commandOn(now)
            if (state != FogState.ACTIVE) return
            reason = "ПТФ горят: рекуперация ${fmtKw(p, c)}"
            checkSteadyOverride(now)
            return
        }

        val elapsed = now - since
        if (elapsed >= s.blinkMaxMs) {
            if (!expectedOn) commandOn(now)
            if (state != FogState.ACTIVE) return
            reason = "Моргание > ${s.blinkMaxMs / 1000} с — постоянное горение"
        } else {
            val cycle = s.blinkOnMs + s.blinkOffMs
            val phase = elapsed % cycle
            val wantOn = phase < s.blinkOnMs
            if (wantOn != expectedOn) command(wantOn, now)
            if (state != FogState.ACTIVE) return
            reason = if (wantOn) "Моргаем: горит" else "Моргаем: пауза"
        }
        checkBlinkOverride(now)
    }

    private fun checkSteadyOverride(now: Long) {
        val lamp = fogLamp ?: return
        if (expectedOn == lamp) {
            mismatchSince = null
            return
        }
        if (now - lastWriteAt < settings.writeGraceMs) return
        val since = mismatchSince ?: now.also { mismatchSince = it }
        if (now - since < settings.manualConfirmMs) return
        mismatchSince = null
        if (expectedOn && !lamp) {
            userTookOver(now, "ПТФ выключены вручную", manualOff = true)
        } else {
            userTookOver(now, "ПТФ включены вручную", manualOff = false)
        }
    }

    private fun checkBlinkOverride(now: Long) {
        if (fogLamp == null) return
        val limit = maxOf(settings.blinkOnMs, settings.blinkOffMs) + settings.writeGraceMs
        if (!expectedOn && fogLamp == true) {
            // Лампа горит всю паузу моргания и дольше — её включили вручную.
            val since = lampOnSince ?: return
            if (now - since >= limit) {
                userTookOver(now, "ПТФ горят постоянно — включены вручную", manualOff = false)
            }
        } else if (expectedOn && fogLamp == false) {
            // Лампа не загорается всю фазу «горит» и дольше — выключили вручную.
            val since = lampOffSince ?: return
            if (now - since >= limit) {
                userTookOver(now, "ПТФ выключены вручную", manualOff = true)
            }
        }
    }

    private fun activate(now: Long, p: Double?, c: Double?) {
        val s = settings
        while (activations.isNotEmpty() && now - activations.first() >= 60_000L) {
            activations.removeFirst()
        }
        if (activations.size >= s.maxActivationsPerMin) {
            fault(now, "Слишком частые включения")
            return
        }
        activations.addLast(now)
        episodeSince = now
        candidateSince = null
        mismatchSince = null
        lampOnSince = null
        lampOffSince = null
        releasedAt = null
        state = FogState.ACTIVE
        commandOn(now)
        if (state != FogState.ACTIVE) {
            activations.removeLastOrNull()
            return
        }
        reason = "ПТФ включены: рекуперация ${fmtKw(p, c)}"
        log("activate v=${fmt0(speed ?: 0.0)} p=${fmtKw(p, c)} i=${current?.let { fmt1(it) } ?: "—"} rpm=${engineRpm?.let { fmt0(it) } ?: "—"} u=${voltageV?.let { fmt0(it) } ?: "—"} mode=${s.mode}")
    }

    private fun endEpisode(now: Long) {
        episodeSince = null
        candidateSince = null
        releasedAt = now
        lampOnSince = null
        lampOffSince = null
    }

    private fun commandOn(now: Long) {
        if (userOwned) return
        if (expectedOn) {
            pingIfNeeded(now)
            return
        }
        // Команда не ушла — лампа не наша: иначе потом погасили бы ПТФ, включённые человеком.
        actuator.refusal()?.let { why ->
            fault(now, why, counted = false)
            return
        }
        expectedOn = true
        lastWriteOn = true
        lastWriteAt = now
        mismatchSince = null
        ownedByUs = true
        pendingOff = false
        actuator.set(true)
        actuator.ping()
        lastPingAt = now
        log("set ON")
    }

    private fun commandOff(now: Long, why: String) {
        if (userOwned) return
        if (!expectedOn && !ownedByUs) return
        expectedOn = false
        lastWriteOn = false
        lastWriteAt = now
        mismatchSince = null
        if (!actuator.isAvailable) {
            // Мост пропал: не теряем владение, повторим OFF после переподключения.
            pendingOff = true
            log("set OFF отложен: $why")
            return
        }
        ownedByUs = false
        pendingOff = false
        actuator.set(false)
        log("set OFF reason=$why")
    }

    private fun command(on: Boolean, now: Long) {
        if (on) commandOn(now) else commandOff(now, "фаза моргания")
    }

    private fun pingIfNeeded(now: Long) {
        if (now - lastPingAt >= settings.heartbeatMs) {
            actuator.ping()
            lastPingAt = now
        }
    }

    private fun userTookOver(now: Long, why: String, manualOff: Boolean) {
        userOwned = true
        expectedOn = fogLamp ?: expectedOn
        ownedByUs = false
        episodeSince = null
        candidateSince = null
        if (manualOff) manualOffUntil = now + 60_000L
        state = FogState.USER_OWNED
        reason = why
        log("user-owned: $why")
    }

    private fun fault(now: Long, why: String, counted: Boolean = true) {
        // Мост может быть недоступен много тиков подряд — не засоряем лог.
        if (!counted && state == FogState.FAULT && reason == why) return
        if (!userOwned) commandOff(now, "FAULT: $why")
        state = FogState.FAULT
        reason = why
        episodeSince = null
        candidateSince = null
        if (counted) {
            faultCount++
            if (faultCount >= 2) tripped = true
            log("fault #$faultCount: $why")
        } else {
            log("fault (bridge): $why")
        }
    }

    private fun isRegen(p: Double?, drive: Double?, thresholdKw: Double, decel: Boolean): Boolean {
        // 0x21600123 — ток зарядки от сети, на ходу 0, поэтому для рекуперации не используется.
        // 0x21600101 — ток ВВБ (А); при известном напряжении переводим в кВт, иначе сравниваем сырой ток.
        val battKw = p?.let { raw -> voltageV?.let { v -> raw * v / 1000.0 } }
        return if (engineKnownOff()) {
            (battKw != null && battKw <= -thresholdKw) || (drive != null && drive <= -thresholdKw)
        } else {
            // При работающем/неизвестном ДВС рекуперация видна по зарядке ВВБ (поездка 20.12.2026).
            // Генератор заряжает ВВБ и на ровном ходу, поэтому без отрицательного привода
            // требуем ещё и замедление (decel).
            (drive != null && drive <= -thresholdKw) ||
                (battKw != null && battKw <= -thresholdKw && decel)
        }
    }

    private fun engineRunning(): Boolean = (engineRpm ?: 0.0) > 300.0
    private fun engineKnownOff(): Boolean {
        val r = engineRpm ?: return false
        return r <= 300.0
    }

    private fun fmtKw(p: Double?, c: Double?): String = when {
        p != null -> "${fmt1(p)} А"
        c != null -> "${fmt1(c)} А"
        else -> "нет данных"
    }

    companion object {
        const val NO_BRIDGE = "Мост к CarService недоступен"
        internal fun fmt1(x: Double) = String.format(Locale.US, "%.1f", x)
        internal fun fmt0(x: Double) = String.format(Locale.US, "%.0f", x)
        /** Сколько держим последние валидные обороты, прежде чем считать состояние ДВС неизвестным. */
        const val ENGINE_STALE_MS = 2_000L
        /** Замедление для запасного признака рекуперации при ДВС, км/ч за секунду. */
        const val DECEL_KMH_PER_S = 0.5
    }
}
