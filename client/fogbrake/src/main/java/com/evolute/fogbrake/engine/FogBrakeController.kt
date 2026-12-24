package com.evolute.fogbrake.engine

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
    val autoLowBeam: Boolean?,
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
    /** Режим света, который мы подменили принудительным ближним и должны вернуть (1 = OFF, 3 = AUTO). */
    val beamRestoreMode: Int? = null,
    /** Поездка началась (первая активация) и ещё не закончилась. */
    val tripActive: Boolean = false
)

/**
 * Актуатор лампы. Запись асинхронная: состояние подтверждается чтением CarProperty.
 *
 * [beamMode] — режим света (IVI_BEAMLIGHTMODESET: 1 = OFF, 2 = ближний, 3 = AUTO).
 * По умолчанию актуатор свет не умеет — тогда автоматика работает только при горящих фарах.
 */
interface FogLampActuator {
    val id: String
    val isAvailable: Boolean
    fun set(on: Boolean)
    fun ping()
    fun beamMode(mode: Int) {}
}

/**
 * Логика «стоп-сигнала из задних ПТФ».
 *
 * Главные правила:
 *  - не трогаем лампу, если её включил человек (переключатель, штатный UI, прошлый запуск);
 *  - не включаем при нажатой педали: штатные стопы уже горят;
 *  - не включаем, если рекуперации фактически нет (в т.ч. при заряде ВВБ > 95%);
 *  - выключаем при потере данных, остановке, педали и по таймауту;
 *  - режим BLINK — только пока идёт рекуперация, с переходом в постоянное горение;
 *  - если BCM молча не зажёг лампу — снимаем запрос и ждём спада рекуперации;
 *  - без ближнего света BCM игнорирует ПТФ, поэтому на время поездки (от первой
 *    активации до стоянки) автоматика принудительно включает ближний, а в конце
 *    поездки возвращает прежний режим освещения. Между эпизодами свет не трогаем.
 */
class FogBrakeController(
    settings: FogBrakeSettings,
    private val actuator: FogLampActuator,
    private val log: (String) -> Unit = {},
    /** true, если прошлый запуск оставил лампу включённой командой. */
    weOwnLamp: Boolean = false,
    /** Режим света, который прошлый запуск не успел вернуть (1 = OFF, 3 = AUTO); 0 — ничего не должны. */
    resumeBeamMode: Int = 0,
    /** true, если поездка, начатая прошлым запуском, ещё не закончилась. */
    resumeTrip: Boolean = false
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
    private var autoLowBeam: Boolean? = null
    private var fogLamp: Boolean? = null
    private var fogSwitch: Boolean? = null
    private var engineRpm: Double? = null
    private var engineAt = 0L
    private var voltageV: Double? = null
    /** Мощность привода `0x21600142`, кВт: отрицательная — рекуперация. */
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
    /** С какого момента лампа противоречит ожидаемой команде. */
    private var mismatchSince: Long? = null
    /** Отдельные таймеры непрерывного состояния лампы для BLINK. */
    private var lampOnSince: Long? = null
    private var lampOffSince: Long? = null
    /** После kill() старый контроллер больше не должен трогать лампу. */
    private var killed = false
    /** OFF не удалось отправить (мост пропал) — повторим, когда связь вернётся. */
    private var pendingOff = false

    // --- Поездка и принудительный ближний свет ---
    /** Поездка идёт: с первой активации до стоянки, команды водителя или остановки сервиса. */
    private var tripActive: Boolean = resumeTrip
    /** Режим света, который мы подменили записью «ближний» и должны вернуть; null — ничего не должны. */
    private var beamRestoreMode: Int? =
        resumeBeamMode.takeIf { it == BEAM_MODE_OFF || it == BEAM_MODE_AUTO }
    /** Команда отправлена, ждём, пока BCM зажжёт ближний. */
    private var beamPending = false
    /** Принудительный ближний подтвердился (фары загорелись после команды). */
    private var beamConfirmed = resumeTrip && beamRestoreMode != null
    private var beamRequestAt = 0L
    /** BCM не зажёг ближний после команды — до конца поездки больше не пробуем. */
    private var beamFailed = false
    /** Водитель сам выключил свет — до конца поездки ближний не включаем. */
    private var beamBlocked = false
    /** С какого момента свет выключен при включённом принудительном режиме. */
    private var beamOffSince: Long? = null
    /** С какого момента автомобиль непрерывно стоит. */
    private var idleSince: Long? = null

    // --- Защита от «молча не работает» ---
    /** С какого момента пытаемся зажечь лампу (первая команда ON), пока readback не покажет «горит». */
    private var firstOnAt = 0L
    /** BCM отверг команду ON: не повторяем, пока рекуперация не спадёт. */
    private var fogRejected = false

    private val activations = ArrayDeque<Long>()
    /** Начало окна активаций, за перегрузку которого ошибка уже засчитана. */
    private var rateFaultWindow: Long? = null
    var faultCount: Int = 0
        private set
    var tripped: Boolean = false
        private set

    init {
        log("init state=$state act=${actuator.id} mode=${this.settings.mode} own=$ownedByUs trip=$tripActive beam=$beamRestoreMode")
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
        autoLowBeamOn: Boolean?,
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
            autoLowBeam = autoLowBeamOn
        }
        if (fogLampOn != null) {
            if (fogLampOn != fogLamp) {
                if (fogLampOn) lastFogOnAt = nowMs else lastFogOffAt = nowMs
            }
            fogLamp = fogLampOn
            lastFogAt = nowMs
            if (fogLampOn) {
                // Лампа загорелась — команда ON сработала.
                firstOnAt = 0L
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

    /**
     * Принудительно выключить (остановка сервиса, смена настроек).
     *
     * [keepTrip]: перезапуск на лету — поездка и долг по свету переходят новому
     * контроллеру, поэтому свет сейчас не трогаем. Иначе поездка заканчивается:
     * сначала ПТФ OFF, затем возвращаем прежний режим света.
     */
    @Synchronized
    fun kill(nowMs: Long, why: String, keepTrip: Boolean = false) {
        if (!userOwned) commandOff(nowMs, why)
        if (!keepTrip) {
            beamPending = false
            // Моста может уже не быть: тогда долг (beamRestoreMode) останется в снимке,
            // и следующий запуск вернёт режим света.
            restoreBeam(nowMs, "stop: $why")
            tripActive = false
            beamConfirmed = false
            beamFailed = false
            beamBlocked = false
            beamOffSince = null
            idleSince = null
        }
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
            autoLowBeam = autoLowBeam,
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
            beamRestoreMode = beamRestoreMode,
            tripActive = tripActive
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
            if (tripActive || beamRestoreMode != null) endTrip(now, "Автоматика OFF")
            reason = "Автоматика OFF"
            return
        }

        if (tripped) {
            if (!userOwned) commandOff(now, "Защита: слишком много ошибок")
            if (tripActive || beamRestoreMode != null) endTrip(now, "защита")
            state = FogState.FAULT
            reason = "Защита: ${faultCount} ошибок, нужен сброс"
            return
        }

        if (!actuator.isAvailable) {
            // Мост пропал: поездка считается законченной. ПТФ OFF уйдёт после
            // переподключения (pendingOff), следом вернём и режим света.
            if (tripActive || beamRestoreMode != null) endTrip(now, "мост недоступен")
            fault(now, "Мост к CarService недоступен", counted = false)
            return
        }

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
                    commandOff(now, "Возврат после перезапуска: лампа была ")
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

        // Поездка: принудительный ближний и её окончание (стоянка, водитель выключил свет).
        if (tripStep(now)) return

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

        val regenOn = isRegen(p, driveKw, s.regenOnKw, decelerating)
        val regenHold = isRegen(p, driveKw, s.regenOffKw, decelerating)

        // Без фактического ближнего света BCM игнорирует задние ПТФ. Гейт закрыт, когда
        // фары не горят и AUTO их не включил. До начала поездки его открывает
        // принудительный ближний (beginTrip), поэтому блокирует он только внутри поездки.
        val beamGateClosed = lowBeam != true && autoLowBeam != true
        val blocker: String? = when {
            b == true -> "Педаль тормоза нажата — штатные стопы уже горят"
            b == null -> "Нет данных о педали тормоза"
            pv == false -> "Сигнал педали недостоверен"
            v < s.minSpeedKmh -> "Скорость ${fmt0(v)} км/ч < ${fmt0(s.minSpeedKmh)}"
            soc != null && soc!! >= s.maxSocPct ->
                "Заряд ВВБ ${fmt0(soc!!)}% ≥ ${fmt0(s.maxSocPct)}% — рекуперация может не включиться"
            beamGateClosed && tripActive -> when {
                beamFailed -> "Не удалось включить ближний"
                beamBlocked -> "Свет выключен вручную — до конца поездки ближний не включаем"
                else -> "Включите ближний свет — AUTO сам по себе не зажигает лампы, и задние ПТФ не включатся"
            }
            fogLamp == null -> "Нет данных о задних ПТФ"
            p == null && c == null -> "Нет данных о мощности рекуперации"
            else -> null
        }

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
        // После команды OFF readback ещё какое-то время показывает старые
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
            // Пока лампа противоречит команде OFF, ничего не включаем.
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
            if (fogRejected && !regenHold) fogRejected = false
            return
        }
        // BCM отверг команду ON: пока рекуперация не спала, ПТФ не включаем.
        if (fogRejected) {
            candidateSince = null
            if (regenHold) {
                reason = "Задние ПТФ не включились (BCM)"
                return
            }
            fogRejected = false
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
        if (tooFrequent(now)) return
        // Первая активация в поездке: если фары не горят — сначала принудительно включаем ближний.
        if (!tripActive && !beginTrip(now)) return
        activate(now, p, c)
    }

    private fun drive(now: Long, since: Long, p: Double?, c: Double?) {
        val s = settings
        if (expectedOn) pingIfNeeded(now)
        if (s.mode == FogMode.STEADY) {
            if (!expectedOn) commandOn(now)
            reason = "ПТФ горят: рекуперация ${fmtKw(p, c)}"
            if (checkLampRejected(now)) return
            checkSteadyOverride(now)
            return
        }

        val elapsed = now - since
        if (elapsed >= s.blinkMaxMs) {
            if (!expectedOn) commandOn(now)
            reason = "Моргание > ${s.blinkMaxMs / 1000} с — постоянное горение"
        } else {
            val cycle = s.blinkOnMs + s.blinkOffMs
            val phase = elapsed % cycle
            val wantOn = phase < s.blinkOnMs
            if (wantOn != expectedOn) command(wantOn, now)
            reason = if (wantOn) "Моргаем: горит" else "Моргаем: пауза"
        }
        if (checkLampRejected(now)) return
        checkBlinkOverride(now)
    }

    /**
     * BCM может молча отвергнуть команду ON (например, без ближнего света).
     * Если за writeGraceMs + 500 мс с первой команды ON лампу ни разу не видели
     * горящей — снимаем запрос и до спада рекуперации ПТФ не включаем.
     */
    private fun checkLampRejected(now: Long): Boolean {
        if (firstOnAt == 0L) return false
        if (now - firstOnAt < settings.writeGraceMs + LAMP_REJECT_GRACE_MS) return false
        fogRejected = true
        commandOff(now, "BCM не включил ПТФ")
        endEpisode(now)
        state = FogState.ARMING
        reason = "Задние ПТФ не включились (BCM)"
        log("fog rejected: lamp off")
        return true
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

    /**
     * Окно активаций за минуту переполнено — пауза в FAULT. Ошибкой (faultCount) одна
     * перегрузка окна считается один раз: раньше повтор через debounce (~250 мс) давал
     * вторую ошибку, и одна серия частых включений сразу взводила «защиту».
     */
    private fun tooFrequent(now: Long): Boolean {
        while (activations.isNotEmpty() && now - activations.first() >= 60_000L) {
            activations.removeFirst()
        }
        if (activations.size < settings.maxActivationsPerMin) return false
        val window = activations.first()
        if (rateFaultWindow != window) {
            rateFaultWindow = window
            fault(now, RATE_LIMIT_REASON)
        } else if (state != FogState.FAULT || reason != RATE_LIMIT_REASON) {
            // Та же перегрузка: держим паузу без нового счёта и без спама в лог.
            if (!userOwned) commandOff(now, "FAULT: $RATE_LIMIT_REASON")
            state = FogState.FAULT
            reason = RATE_LIMIT_REASON
            episodeSince = null
            candidateSince = null
        }
        return true
    }

    private fun activate(now: Long, p: Double?, c: Double?) {
        val s = settings
        if (tooFrequent(now)) return
        activations.addLast(now)
        episodeSince = now
        candidateSince = null
        mismatchSince = null
        firstOnAt = 0L
        lampOnSince = null
        lampOffSince = null
        releasedAt = null
        state = FogState.ACTIVE
        commandOn(now)
        reason = "ПТФ включены: рекуперация ${fmtKw(p, c)}"
        log("activate v=${fmt0(speed ?: 0.0)} p=${fmtKw(p, c)} i=${current?.let { fmt1(it) } ?: "—"} rpm=${engineRpm?.let { fmt0(it) } ?: "—"} u=${voltageV?.let { fmt0(it) } ?: "—"} mode=${s.mode}")
    }

    private fun endEpisode(now: Long) {
        episodeSince = null
        candidateSince = null
        firstOnAt = 0L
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
        expectedOn = true
        lastWriteOn = true
        lastWriteAt = now
        // Первая команда ON текущей попытки зажечь лампу (в BLINK фаз может быть несколько).
        if (firstOnAt == 0L) firstOnAt = now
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

    // ------------------------------------------------------------------
    // Поездка и принудительный ближний свет
    // ------------------------------------------------------------------

    /**
     * Каждым шагом, до ранних выходов (ручная лампа, устаревшие данные).
     *
     * @return true — шаг нужно прервать: ждём, пока BCM зажжёт ближний, или поездка
     *   только что закончилась.
     */
    private fun tripStep(now: Long): Boolean {
        val fresh = dataFresh(now)

        // 1. Ждём подтверждения команды принудительного ближнего.
        if (beamPending) {
            if (lowBeam == true) {
                beamPending = false
                beamConfirmed = true
                log("beam on after ${now - beamRequestAt}ms")
            } else if (now - beamRequestAt >= BEAM_CONFIRM_MS) {
                // BCM не зажёг ближний: снимаем запрос, в этой поездке больше не пробуем.
                beamPending = false
                beamFailed = true
                restoreBeam(now, "no confirm")
                reason = "Не удалось включить ближний"
                return true
            } else {
                reason = "Включаю ближний для ПТФ"
                return true
            }
        }

        // 2. Поездка уже закончилась, а вернуть свет не удалось (не было моста).
        if (!tripActive) {
            if (beamRestoreMode != null) restoreBeam(now, "trip ended")
            return false
        }

        // 3. Водитель сам выключил свет: не воюем — снимаем принудительный режим
        //    и до конца поездки ближний больше не включаем.
        if (beamConfirmed && fresh && lowBeam == false && autoLight == false) {
            val since = beamOffSince ?: now.also { beamOffSince = it }
            if (now - since >= BEAM_DRIVER_OFF_MS) {
                beamConfirmed = false
                beamBlocked = true
                // Водитель сам перевёл свет — не возвращаем прежний режим за его спиной.
                beamRestoreMode = null
                log("trip: driver switched lights off, low beam stays off until trip end")
                if (state == FogState.ACTIVE) {
                    if (!userOwned) commandOff(now, "Свет выключен вручную")
                    endEpisode(now)
                    state = FogState.ARMING
                }
            }
        } else {
            beamOffSince = null
        }

        // 4. Стоянка: скорость около нуля непрерывно tripEndIdleMs.
        val idle = fresh && isTripIdle(speed)
        idleSince = if (idle) (idleSince ?: now) else null
        if (tripIdleEnded(idleSince, now, settings.tripEndIdleMs)) {
            endTrip(now, "idle ${fmt0((now - (idleSince ?: now)) / 1000.0)}s")
            reason = "Поездка окончена"
            return true
        }
        return false
    }

    /**
     * Первая активация в поездке. Фары горят — свет не трогаем. Иначе запоминаем,
     * какой режим вернуть, и принудительно включаем ближний: без него BCM
     * игнорирует задние ПТФ.
     *
     * @return true — можно включать ПТФ; false — ждём, пока BCM зажжёт ближний.
     */
    private fun beginTrip(now: Long): Boolean {
        tripActive = true
        idleSince = null
        beamFailed = false
        beamBlocked = false
        beamOffSince = null
        val restore = restoreBeamMode(autoLight, lowBeam)
        beamRestoreMode = restore
        beamConfirmed = false
        if (restore == null) return true
        beamPending = true
        beamRequestAt = now
        actuator.beamMode(BEAM_MODE_LOW)
        log("beam force mode=$BEAM_MODE_LOW restore=$restore")
        reason = "Включаю ближний для ПТФ"
        return false
    }

    /**
     * Завершить поездку: сначала ПТФ OFF (если лампа ), затем прежний режим света.
     * Без моста долг по свету остаётся в [beamRestoreMode] — его снимет следующий шаг.
     */
    private fun endTrip(now: Long, why: String) {
        val wasActive = tripActive
        if (state == FogState.ACTIVE) {
            if (!userOwned) commandOff(now, "Поездка окончена")
            endEpisode(now)
            state = FogState.ARMING
        }
        tripActive = false
        beamPending = false
        beamConfirmed = false
        beamFailed = false
        beamBlocked = false
        beamOffSince = null
        idleSince = null
        restoreBeam(now, why)
        if (wasActive) log("trip end reason=$why")
    }

    /** Вернуть подменённый режим света. false — моста нет, долг остаётся. */
    private fun restoreBeam(now: Long, why: String): Boolean {
        val mode = beamRestoreMode ?: return true
        if (!actuator.isAvailable) return false
        actuator.beamMode(mode)
        log("beam restored: mode=$mode reason=$why")
        beamRestoreMode = null
        return true
    }

    private fun dataFresh(now: Long): Boolean =
        lastValidMs?.let { now - it in 0..settings.staleMs } == true

    // ------------------------------------------------------------------

    private fun isRegen(p: Double?, drive: Double?, thresholdKw: Double, decel: Boolean): Boolean {
        // 0x21600123 — ток зарядки от сети, на ходу 0, поэтому для рекуперации не используется.
        // 0x21600101 — ток ВВБ (А); при известном напряжении переводим в кВт, иначе сравниваем сырой ток.
        val battKw = p?.let { raw -> voltageV?.let { v -> raw * v / 1000.0 } }
        return if (engineKnownOff()) {
            (battKw != null && battKw <= -thresholdKw) || (drive != null && drive <= -thresholdKw)
        } else {
            // При работающем/неизвестном ДВС 0x21600142 на F515 не уходит в минус (проверено
            // по поездке 20.12.2026: минимум 0.0), а рекуперация видна по зарядке ВВБ.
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
        /** IVI_BEAMLIGHTMODESET: 1 = свет OFF, 2 = ближний, 3 = AUTO (0 = «нет запроса»). */
        const val BEAM_MODE_OFF = 1
        const val BEAM_MODE_LOW = 2
        const val BEAM_MODE_AUTO = 3
        /** Сколько ждать, пока BCM зажжёт ближний после команды. */
        const val BEAM_CONFIRM_MS = 1_500L
        /** Столько свет должен оставаться выключенным, чтобы считать, что его выключил водитель. */
        const val BEAM_DRIVER_OFF_MS = 2_000L
        /** Запас к writeGraceMs перед тем, как считать команду ПТФ отвергнутой BCM. */
        const val LAMP_REJECT_GRACE_MS = 500L
        /** Ниже этой скорости автомобиль считается стоящим. */
        const val TRIP_IDLE_MAX_KMH = 1.0
        /** Сколько держим последние валидные обороты, прежде чем считать состояние ДВС неизвестным. */
        const val ENGINE_STALE_MS = 2_000L
        /** Замедление для запасного признака рекуперации при ДВС, км/ч за секунду. */
        const val DECEL_KMH_PER_S = 0.5
        const val RATE_LIMIT_REASON = "Слишком частые включения"

        /**
         * Какой режим света вернуть после поездки, если пришлось включать ближний принудительно:
         * AUTO → AUTO, иначе OFF. null — фары уже горят сами, принудительный режим не нужен.
         */
        internal fun restoreBeamMode(autoLight: Boolean?, lowBeam: Boolean?): Int? = when {
            lowBeam == true -> null
            autoLight == true -> BEAM_MODE_AUTO
            else -> BEAM_MODE_OFF
        }

        /** Скорость около нуля по достоверному кадру. */
        internal fun isTripIdle(speedKmh: Double?): Boolean =
            speedKmh != null && speedKmh < TRIP_IDLE_MAX_KMH

        /** Поездка закончилась: автомобиль стоит непрерывно [tripEndIdleMs]. */
        internal fun tripIdleEnded(idleSince: Long?, nowMs: Long, tripEndIdleMs: Long): Boolean =
            idleSince != null && nowMs - idleSince >= tripEndIdleMs

        internal fun fmt1(x: Double) = String.format(Locale.US, "%.1f", x)
        internal fun fmt0(x: Double) = String.format(Locale.US, "%.0f", x)
    }
}
