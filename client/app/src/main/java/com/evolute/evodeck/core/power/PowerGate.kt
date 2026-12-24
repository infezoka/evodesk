package com.evolute.evodeck.core.power

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.evolute.evodeck.core.Journal
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Процессный «шлюз сна»: экран/doze/shutdown → [awake].
 *
 * Пока [awake] == false, поток EvoCar, мост ПТФ и тикеры должны стоять:
 * постоянный root-опрос CarService (5 Гц × десятки свойств) не даёт ГУ уснуть
 * после ACC off, и MCU снимает питание → холодный ребут (docs/SLEEP-FIX.md).
 *
 * Никаких wakelock'ов и будильников: пересчёт по Handler главного потока,
 * который в настоящем suspend просто замирает. Переходы пишутся в
 * `files/power.log` (logcat приложения на этой прошивке не виден).
 */
object PowerGate {

    private val _awake = MutableStateFlow(true)
    val awake: StateFlow<Boolean> = _awake

    private val _screenOn = MutableStateFlow(true)
    val screenOnFlow: StateFlow<Boolean> = _screenOn

    /**
     * Монотонный счётчик включений экрана: каждый SCREEN_ON инкрементирует.
     * FeatureKeeper сравнивает с сохранённым значением, чтобы обнаружить
     * «экран гас и вернулся» даже внутри grace-периода, когда awake не менялся.
     */
    @Volatile
    var wakeEpoch: Long = 0L
        private set

    /** Последняя скорость и её возраст (мс); задаёт VehicleGateway. */
    @Volatile
    var speedSource: () -> Pair<Double?, Long?> = { null to null }

    private var app: Context? = null
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var screenOn = true
    @Volatile private var idle = false
    @Volatile private var shutdown = false
    @Volatile private var screenOffAt: Long? = null
    /** Когда последний раз видели движение (см. [SleepPolicy.lastMovingAfter]). */
    @Volatile private var lastMovingAt: Long? = null
    /** Ехали на прошлом пересчёте. */
    @Volatile private var wasMoving = false
    private val recheck = Runnable { evaluate("recheck") }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    _screenOn.value = false
                    screenOffAt = SystemClock.elapsedRealtime()
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    _screenOn.value = true
                    screenOffAt = null
                    shutdown = false
                    wakeEpoch++
                    // Камеры после сна: страховка evo-camrest (только при включённом тумблере).
                    CamRestFailsafe.onScreenOn(context) { log(it) }
                }
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    idle = runCatching {
                        context.getSystemService(PowerManager::class.java)?.isDeviceIdleMode == true
                    }.getOrDefault(false)
                }
                Intent.ACTION_SHUTDOWN -> shutdown = true
            }
            evaluate(intent.action?.substringAfterLast('.') ?: "?")
        }
    }

    /** Идемпотентно. Регистрирует приёмник в этом процессе и считает начальное состояние. */
    @Synchronized
    fun init(ctx: Context) {
        if (app != null) return
        val a = ctx.applicationContext
        app = a
        val pm = runCatching { a.getSystemService(PowerManager::class.java) }.getOrNull()
        screenOn = runCatching { pm?.isInteractive }.getOrNull() ?: true
        _screenOn.value = screenOn
        idle = runCatching { pm?.isDeviceIdleMode }.getOrNull() ?: false
        if (!screenOn) screenOffAt = SystemClock.elapsedRealtime()
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(Intent.ACTION_SHUTDOWN)
        }
        // Системные broadcast'ы: флаг RECEIVER_EXPORTED не нужен даже на targetSdk 34.
        runCatching { a.registerReceiver(receiver, f) }
            .onFailure { log("register failed: ${it.message}") }
        evaluate("init")
    }

    fun input(nowMs: Long = SystemClock.elapsedRealtime()): SleepPolicy.Input {
        val (speed, age) = runCatching { speedSource() }.getOrDefault(null to null)
        val i = SleepPolicy.Input(
            screenOn = screenOn,
            deviceIdle = idle,
            shuttingDown = shutdown,
            screenOffAtMs = screenOffAt,
            speedKmh = speed,
            speedAgeMs = age,
            nowMs = nowMs,
            lastMovingAtMs = lastMovingAt
        )
        // Стоянка с погашенным экраном отсчитывается от последнего движения, а не от SCREEN_OFF.
        val moved = SleepPolicy.lastMovingAfter(i, wasMoving)
        wasMoving = SleepPolicy.moving(i)
        lastMovingAt = moved
        return i.copy(lastMovingAtMs = moved)
    }

    @Synchronized
    private fun evaluate(why: String) {
        val i = input()
        val run = SleepPolicy.shouldRun(i)
        handler.removeCallbacks(recheck)
        SleepPolicy.recheckInMs(i)?.let { handler.postDelayed(recheck, it) }
        if (run != _awake.value) {
            log(
                "${if (run) "WAKE" else "SLEEP"} ($why) screen=${i.screenOn} idle=${i.deviceIdle} " +
                    "shutdown=${i.shuttingDown} speed=${i.speedKmh} age=${i.speedAgeMs}"
            )
            _awake.value = run
        } else if (why != "recheck") {
            log("$why: awake=$run screen=${i.screenOn} idle=${i.deviceIdle}")
        }
    }

    private val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    /**
     * Synchronized: пишет и главный поток (evaluate), и поток страховки EVS
     * ([CamRestFailsafe]); SimpleDateFormat и дозапись power.log не потокобезопасны.
     */
    @Synchronized
    private fun log(line: String) {
        Journal.line("power: $line")
        val a = app ?: return
        runCatching {
            val f = File(a.filesDir, "power.log")
            if (f.length() > 64 * 1024) f.renameTo(File(a.filesDir, "power.log.1"))
            f.appendText("${ts.format(Date())} pid=${Process.myPid()} $line\n")
        }
    }
}
