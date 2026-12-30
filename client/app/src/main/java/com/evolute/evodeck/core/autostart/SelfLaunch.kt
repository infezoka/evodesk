package com.evolute.evodeck.core.autostart

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.BinderCmd
import com.evolute.evodeck.core.BootLog
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.ui.home.HomeActivity
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Автооткрытие главного экрана EvoDeck (HomeActivity) после загрузки ГУ (docs/AUTOSTART.md).
 *
 * Android 11 запрещает приложению стартовать activity из фона (BAL), в том числе из
 * BOOT_COMPLETED. Обход без хаков:
 *  1. ADB — `am start` от uid shell: на shell ограничения BAL не действуют;
 *  2. запасной —  startActivity, если у EvoDeck есть SYSTEM_ALERT_WINDOW
 *     (Android 10/11 разрешают BAL приложению с этим правом; его выдаёт SelfGrant);
 *  3. иначе — пропуск с записью причины.
 *
 * Тумблер «Открывать EvoDeck после загрузки» — `features/f_self_launch`, по умолчанию вкл.
 */
object SelfLaunch {

    const val FEATURE_ID = "self_launch"
    const val PREF_FILE = "features"
    const val PREF_KEY = "f_$FEATURE_ID"
    const val DEFAULT_ON = true

    /** Сколько ждать после BOOT_COMPLETED, чтобы штатный лаунчер успел подняться и не перекрыл нас. */
    const val BOOT_DELAY_MS = 10_000L

    /** Та же задержка в секундах — для отложенной shell-команды на машине. */
    const val BOOT_DELAY_SEC = BOOT_DELAY_MS / 1000L

    /** FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_REORDER_TO_FRONT: повторный вызов не плодит экземпляры. */
    const val AM_FLAGS = 0x10000000 or 0x00020000

    enum class Method { ADB, OVERLAY, NONE }

    data class Decision(val method: Method, val reason: String)

    /** Ранний путь (AdbEarlyReceiver) уже запланирован — второй раз не ставим. */
    private val earlyScheduled = AtomicBoolean(false)
    /** Главный экран уже открыт ранним путём — поздний BootReceiver не дёргает его снова. */
    @Volatile private var earlyLaunched = false
    private const val EARLY_UNLOCK_WAIT_MS = 30_000L

    /**
     * Пауза после BOOT_COMPLETED: штатные сервисы ещё грузятся, и наш экран только удлинял общий старт
     * (23.12.2026: экран на 14-й секунде, BOOT_COMPLETED на 34-й, главный поток стоял 3,4 с).
     */
    const val EARLY_DELAY_MS = 5_000L

    /** «Автозапуск приложений» открыл или открывает чужие экраны: поверх них EvoDeck не поднимаем. */
    @Volatile var foreignStarted = false

    /** Через сколько после раннего открытия проверяем, что нас не перекрыл штатный лаунчер. */
    const val RECHECK_MS = 10_000L
    /** Сколько раз поднимаем экран повторно, прежде чем отдать запуск BootReceiver. */
    const val MAX_RERAISE = 2

    /** Главный экран сейчас на переднем плане (ведёт HomeActivity). */
    @Volatile var homeResumed = false
        set(value) {
            field = value
            if (value) homeSeen = true
        }

    /**
     * HomeActivity хоть раз была на переднем плане в этом процессе. Если потом её нет —
     * значит, пользователь сам ушёл в другое приложение: повторно не вытаскиваем.
     */
    @Volatile var homeSeen = false
        private set
    /** Экрана касались: дальше на нём то, что выбрал пользователь, — не перебиваем. */
    @Volatile var homeTouched = false

    fun isEnabled(ctx: Context): Boolean {
        val p = ctx.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        return enabledFrom(if (p.contains(PREF_KEY)) p.getBoolean(PREF_KEY, DEFAULT_ON) else null)
    }

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit().putBoolean(PREF_KEY, on).apply()
    }

    /** Нет сохранённого значения — по умолчанию включено. */
    fun enabledFrom(stored: Boolean?): Boolean = stored ?: DEFAULT_ON

    fun decide(enabled: Boolean, adbReady: Boolean, canOverlay: Boolean): Decision = when {
        !enabled -> Decision(Method.NONE, "выключено в настройках")
        adbReady -> Decision(Method.ADB, "am start через root-ADB")
        canOverlay -> Decision(Method.OVERLAY, "startActivity с SYSTEM_ALERT_WINDOW")
        else -> Decision(Method.NONE, "нет ADB и SYSTEM_ALERT_WINDOW — Android 11 не даст открыть из фона")
    }

    /** Что делать позднему BootReceiver с главным экраном. */
    enum class Late { SKIP, SCHEDULE }

    /**
     * [earlyOwned] — ранний путь уже запланирован или сработал: владелец один.
     * [foreignPlanned] — есть список автозапуска: отложенный экран лёг бы поверх выбранных приложений. Если ни одно
     * не откроется, EvoDeck поднимет сам автозапуск ([openHomeAfterAutostart]).
     */
    fun decideLate(enabled: Boolean, earlyOwned: Boolean, foreignPlanned: Boolean): Late =
        if (!enabled || earlyOwned || foreignPlanned) Late.SKIP else Late.SCHEDULE

    /** После автозапуска: приложения открылись — остаются сверху; ни одного — нужен хотя бы EvoDeck. */
    fun openHomeAfterAutostart(enabled: Boolean, started: Int, homeSeen: Boolean): Boolean =
        enabled && started == 0 && !homeSeen

    /** Итог проверки после раннего открытия. */
    enum class Recheck { DONE, RERAISE, HAND_OVER }

    /**
     * [seen] — главный экран уже был на переднем плане: раз его сейчас нет, его закрыл
     * или перекрыл пользователь — не перебиваем его выбор (DONE). [foreign] — сверху приложения
     * автозапуска: их и должно быть видно.
     */
    fun recheck(
        enabled: Boolean,
        resumed: Boolean,
        touched: Boolean,
        reraised: Int,
        seen: Boolean = false,
        foreign: Boolean = false
    ): Recheck = when {
        !enabled || resumed || touched || seen || foreign -> Recheck.DONE
        reraised < MAX_RERAISE -> Recheck.RERAISE
        else -> Recheck.HAND_OVER
    }

    fun component(pkg: String): String = "$pkg/${HomeActivity::class.java.name}"

    /** Со сроком и из домена shell; без одинарных кавычек — вставляется в `sh -c '…'`. */
    fun amStartCmd(component: String): String = BinderCmd.line("am start -n $component -f $AM_FLAGS", 15)

    /**
     * Отложенный запуск силами машины: broadcast отпускается сразу после коротких шагов,
     * а `am start` выполняет background-шелл через [delaySec]. Раньше поток BootReceiver
     * спал здесь же ([BOOT_DELAY_MS]), из-за чего `goAsync()` держал BOOT_COMPLETED 8–10 с
     * и задерживал доставку остальным приложениям.
     */
    fun delayedStartCmd(component: String, delaySec: Long = BOOT_DELAY_SEC): String {
        val d = delaySec.coerceAtLeast(0L)
        return "nohup sh -c 'sleep $d; ${amStartCmd(component)}' </dev/null >/dev/null 2>&1 &"
    }

    /**
     * Успех `am start`. «Warning: Activity not started, its current task has been brought
     * to the front» — тоже успех (EvoDeck уже на экране).
     */
    fun amStartOk(exit: Int, output: String): Boolean {
        val t = output.lowercase()
        return exit == 0 && !t.contains("error") && !t.contains("exception")
    }

    /**
     * Ранний запуск после загрузки (из [com.evolute.evodeck.api.AdbEarlyReceiver]).
     *
     * Приёмник priority=1000 получает BOOT_COMPLETED раньше длинной цепочки BootReceiver. По
     * LOCKED_BOOT_COMPLETED не зовётся. Через [EARLY_DELAY_MS] и после разблокировки CE-хранилища
     * открываем HomeActivity через SYSTEM_ALERT_WINDOW (SAW уже выдан на прошлой загрузке).
     * Не вышло — сразу путь через ADB ([handOver]).
     * `startActivity` без исключения ещё не значит, что экран виден: штатный лаунчер
     * стартует одновременно, поэтому через [RECHECK_MS] результат проверяется.
     * Вызывать с main-потока; не блокирует.
     */
    fun scheduleEarlyBoot(ctx: Context, reason: String = "boot-early"): Boolean {
        val app = ctx.applicationContext
        if (!earlyScheduled.compareAndSet(false, true)) return false
        val handler = Handler(Looper.getMainLooper())
        val deadlineAt = SystemClock.uptimeMillis() + EARLY_DELAY_MS + EARLY_UNLOCK_WAIT_MS
        val attempt = object : Runnable {
            override fun run() {
                if (earlyLaunched) return
                val unlocked = runCatching {
                    (app.getSystemService(Context.USER_SERVICE) as UserManager).isUserUnlocked
                }.getOrDefault(true)
                if (!unlocked) {
                    if (SystemClock.uptimeMillis() < deadlineAt) {
                        handler.postDelayed(this, 250L)
                    } else {
                        earlyScheduled.set(false)
                        Journal.line("self-launch[$reason]: пользователь не разблокирован — ждёт BootReceiver")
                    }
                    return
                }
                if (!isEnabled(app)) {
                    Journal.line("self-launch[$reason]: не открыт — выключено в настройках")
                    return
                }
                if (launch(app, null, reason)) {
                    earlyLaunched = true
                    handler.postDelayed({ recheckEarly(app, handler, 0) }, RECHECK_MS)
                } else {
                    // BootReceiver мог уже решить «владелец — ранний путь», поэтому не бросаем.
                    handOver(app)
                }
            }
        }
        return runCatching {
            handler.postDelayed(attempt, EARLY_DELAY_MS)
            true
        }.getOrDefault(false)
    }

    private fun recheckEarly(app: Context, handler: Handler, reraised: Int) {
        when (recheck(isEnabled(app), homeResumed, homeTouched, reraised, homeSeen, foreignStarted)) {
            Recheck.DONE -> Unit
            Recheck.RERAISE -> {
                launch(app, null, "boot-recheck")
                handler.postDelayed({ recheckEarly(app, handler, reraised + 1) }, RECHECK_MS)
            }
            Recheck.HAND_OVER -> handOver(app)
        }
    }

    /**
     * SAW-путь так и не показал экран. Раньше здесь только сбрасывался [earlyLaunched]
     * в надежде на BootReceiver, но тот мог уже принять SKIP — и автозапуск терялся.
     * Теперь поднимаем экран сами через ADB (`am start` от shell, BAL не действует;
     * при неудаче [launch] сам пробует SYSTEM_ALERT_WINDOW). Не вышло — отдаём
     * BootReceiver (если он ещё не решил).
     */
    private fun handOver(app: Context) {
        val started = runCatching {
            Thread({
                if (foreignStarted || !handOverNeeded(isEnabled(app), homeResumed, homeTouched, homeSeen)) return@Thread
                val adb = Adb(app, socketTimeout = 6_000, connectTimeout = 3_000)
                val ok = try {
                    adb.connect()
                    launch(app, adb.takeIf { it.ping() == null }, "boot-handover")
                } catch (_: Throwable) {
                    launch(app, null, "boot-handover")
                } finally {
                    runCatching { adb.close() }
                }
                if (!ok) {
                    earlyLaunched = false
                    val line = "self-launch[boot-handover]: главный экран не открыт — отдано BootReceiver"
                    Journal.line(line)
                    BootLog.record(app, line)
                }
            }, "evodeck-self-launch").apply { isDaemon = true }.start()
        }.isSuccess
        if (!started) earlyLaunched = false
    }

    /** Поднимать ли экран на HAND_OVER: пока его не видели и пользователь не трогал экран. */
    fun handOverNeeded(enabled: Boolean, resumed: Boolean, touched: Boolean, seen: Boolean): Boolean =
        enabled && !resumed && !touched && !seen

    /**
     * Ранний путь открыл главный экран. false — ещё ждёт разблокировки, не сработал или
     * проверка так и не увидела экран на переднем плане: запуск за BootReceiver.
     */
    fun earlyBootLaunched(): Boolean = earlyLaunched

    /** Ранний путь взялся открыть экран (ждёт паузу) или уже открыл. */
    fun earlyBootOwned(): Boolean = earlyLaunched || earlyScheduled.get()

    /**
     * Открыть главный экран отложенно, силами машины. Вызывать вне UI-потока.
     * Без ADB — запасной путь через SYSTEM_ALERT_WINDOW, но с той же паузой:
     * сразу после BOOT_COMPLETED экран открывать нельзя, штатный лаунчер ещё
     * поднимается и перекроет нас. Поток BootReceiver при этом не спит.
     *
     * @return true, если открытие запланировано (команда на машине или postDelayed)
     */
    fun schedule(ctx: Context, adb: Adb?, reason: String, delaySec: Long = BOOT_DELAY_SEC): Boolean {
        if (!isEnabled(ctx)) {
            val line = "self-launch[$reason]: не открыт — выключено в настройках"
            Journal.line(line)
            BootLog.record(ctx, line)
            return false
        }
        if (adb == null) return postDelayed(ctx, reason, delaySec)
        val cmd = delayedStartCmd(component(ctx.packageName), delaySec)
        val r = runCatching { adb.shell(cmd) }
        val ok = r.getOrNull()?.let { amStartOk(it.exitCode, it.output) } ?: false
        val line = if (ok) {
            "self-launch[$reason]: запланирован через ${delaySec.coerceAtLeast(0L)} с (am start)"
        } else {
            "self-launch[$reason]: отложенный am start не принят — " +
                (r.getOrNull()?.output?.trim()?.take(160) ?: r.exceptionOrNull()?.message ?: "ошибка")
        }
        Journal.line(line)
        BootLog.record(ctx, line)
        if (!ok) {
            // ADB-сессия могла закрыться во время долгой загрузки — не теряем автозапуск:
            // fallback через startActivity с SYSTEM_ALERT_WINDOW (SelfGrant уже отработал).
            if (postDelayed(ctx, reason, delaySec)) return true
        }
        return ok
    }

    /**
     * Запасной путь без ADB: `startActivity` разрешён только приложению с
     * SYSTEM_ALERT_WINDOW, но и его нельзя звать сразу — держим ту же паузу
     * [delaySec], что и отложенный `am start` на машине.
     */
    private fun postDelayed(ctx: Context, reason: String, delaySec: Long): Boolean {
        val app = ctx.applicationContext
        val delay = delaySec.coerceAtLeast(0L)
        val ok = runCatching {
            Handler(Looper.getMainLooper()).postDelayed(
                { launch(app, null, reason) },
                delay * 1_000L
            )
            true
        }.getOrDefault(false)
        val line = if (ok) {
            "self-launch[$reason]: запланирован через $delay с (без ADB)"
        } else {
            "self-launch[$reason]: запасное открытие не запланировано"
        }
        Journal.line(line)
        BootLog.record(ctx, line)
        return ok
    }

    /**
     * Открыть главный экран. Вызывать вне UI-потока. Исключения не выбрасывает.
     * @return true, если команда на открытие ушла успешно
     */
    fun launch(ctx: Context, adb: Adb?, reason: String): Boolean {
        val canOverlay = runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)
        val d = decide(isEnabled(ctx), adb != null, canOverlay)
        var ok = false
        var detail = d.reason
        if (d.method == Method.ADB && adb != null) {
            val r = runCatching { adb.shell(amStartCmd(component(ctx.packageName))) }
            ok = r.getOrNull()?.let { amStartOk(it.exitCode, it.output) } ?: false
            if (!ok) {
                detail = "am start: " + (r.getOrNull()?.output?.trim()?.take(160)
                    ?: r.exceptionOrNull()?.message ?: "ошибка")
                // ADB есть, но не сработал — пробуем  старт, если есть право.
                if (canOverlay) {
                    ok = startSelf(ctx)
                    detail += if (ok) "; открыто через SYSTEM_ALERT_WINDOW" else "; startActivity тоже не прошёл"
                }
            }
        } else if (d.method == Method.OVERLAY) {
            ok = startSelf(ctx)
            if (!ok) detail += ": startActivity не прошёл"
        }
        val line = "self-launch[$reason]: ${if (ok) "открыт" else "не открыт"} — $detail"
        Journal.line(line)
        BootLog.record(ctx, line)
        return ok
    }

    private fun startSelf(ctx: Context): Boolean = runCatching {
        ctx.startActivity(
            Intent(ctx, HomeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        )
        true
    }.getOrDefault(false)
}
