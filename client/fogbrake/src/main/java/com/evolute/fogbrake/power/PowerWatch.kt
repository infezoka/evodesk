package com.evolute.fogbrake.power

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * «Шлюз сна» FogBrake: экран/doze/shutdown → [awake].
 *
 * Пока [awake] == false, мост `EvoCar serve` + `watchhz` 5 Гц и тикер 10 Гц
 * стоят: постоянный root-опрос CarService мешает ГУ уснуть после ACC off
 * (docs/SLEEP-FIX.md). Без wakelock'ов и будильников. Переходы — в
 * `files/power.log` (logcat приложения на этой прошивке не виден).
 */
object PowerWatch {

    private val _awake = MutableStateFlow(true)
    val awake: StateFlow<Boolean> = _awake

    /** Последняя скорость и её возраст (мс); задаёт FogBrakeEngine. */
    @Volatile
    var speedSource: () -> Pair<Double?, Long?> = { null to null }

    private var app: Context? = null
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var screenOn = true
    @Volatile private var idle = false
    @Volatile private var shutdown = false
    @Volatile private var screenOffAt: Long? = null
    private val recheck = Runnable { evaluate("recheck") }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    screenOffAt = SystemClock.elapsedRealtime()
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    screenOffAt = null
                    shutdown = false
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

    @Synchronized
    fun init(ctx: Context) {
        if (app != null) return
        val a = ctx.applicationContext
        app = a
        val pm = runCatching { a.getSystemService(PowerManager::class.java) }.getOrNull()
        screenOn = runCatching { pm?.isInteractive }.getOrNull() ?: true
        idle = runCatching { pm?.isDeviceIdleMode }.getOrNull() ?: false
        if (!screenOn) screenOffAt = SystemClock.elapsedRealtime()
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(Intent.ACTION_SHUTDOWN)
        }
        runCatching { a.registerReceiver(receiver, f) }
            .onFailure { log("register failed: ${it.message}") }
        evaluate("init")
    }

    @Synchronized
    private fun evaluate(why: String) {
        val (speed, age) = runCatching { speedSource() }.getOrDefault(null to null)
        val i = SleepPolicy.Input(
            screenOn = screenOn,
            deviceIdle = idle,
            shuttingDown = shutdown,
            screenOffAtMs = screenOffAt,
            speedKmh = speed,
            speedAgeMs = age,
            nowMs = SystemClock.elapsedRealtime()
        )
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

    fun log(line: String) {
        android.util.Log.i("FogBrakePower", line)
        val a = app ?: return
        runCatching {
            val f = File(a.filesDir, "power.log")
            if (f.length() > 64 * 1024) f.renameTo(File(a.filesDir, "power.log.1"))
            f.appendText("${ts.format(Date())} $line\n")
        }
    }
}
