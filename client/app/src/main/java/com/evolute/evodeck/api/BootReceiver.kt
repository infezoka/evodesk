package com.evolute.evodeck.api

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.AdbAutoEnable
import com.evolute.evodeck.core.AdbAutoEnablePolicy
import com.evolute.evodeck.core.AdbPersist
import com.evolute.evodeck.core.BootLog
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.CapabilityExecutor
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.EvodInstaller
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.InstallAllowBridge
import com.evolute.evodeck.core.InstallAutoGrant
import com.evolute.evodeck.core.FstrimGuard
import com.evolute.evodeck.core.autostart.Autostart
import com.evolute.evodeck.core.autostart.SelfLaunch
import com.evolute.evodeck.core.dim.ScreenDim
import com.evolute.evodeck.core.fullscreen.EvoFullscreen
import com.evolute.evodeck.core.perm.SelfGrant
import com.evolute.evodeck.core.voice.VoiceBridgeService
import com.evolute.evodeck.feature.FeatureCatalog
import com.evolute.evodeck.feature.Kind
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Сколько максимум держать `goAsync()` в BootReceiver. Лимит broadcast — 60 с, но любая
 * блокировка ADB (чужой `stage()`, зависший shell) не должна превращать его в ANR: к этому
 * времени broadcast отпускается принудительно, а цепочка доделывает работу в фоне.
 */
internal const val BOOT_PENDING_MAX_MS = 15_000L

/** Тумблеры на boot: без поднятого ADB и по истёкшему сроку не запускаем (лимит broadcast). */
internal fun bootToggleRunnable(adbPresent: Boolean, expired: Boolean): Boolean =
    adbPresent && !expired

/** Тумблеры, которые общий проход загрузки пропускает: у каждого свой путь восстановления, второй запуск им мешает. */
internal val BOOT_OWN_PATH = setOf(
    // По умолчанию включены, ставятся ниже без отката тумблера.
    InstallAllowBridge.FEATURE_ID,
    InstallAutoGrant.FEATURE_ID,
    com.evolute.evodeck.core.LogFixBridge.FEATURE_ID,
    // Хуки обложки и голосовых подсказок ставит FeatureKeeper, когда их хосты уже поднялись.
    com.evolute.evodeck.core.CoverBridge.FEATURE_ID,
    com.evolute.evodeck.core.CarVoiceBridge.FEATURE_ID,
    // Настройка для mute_voice: применяется вместе с ним.
    com.evolute.evodeck.core.MuteVoiceBridge.KEEP_ID,
    // AVAS ведёт AvasKeeper. CapabilityExecutor при сбое откатывал в off, то есть сам
    // включал звук и писал ключи «1», хотя тумблер оставался включённым.
    com.evolute.evodeck.core.avas.AvasBridge.FEATURE_ID,
    // Кнопки руля поднимает WheelKeyService.start ниже (guard с проверкой версии/маркера); повторный
    // CapabilityExecutor-apply на загрузке перезапускал агента и мог откатиться в off по watchdog.
    "wheel_remap",
    // USB-модем: демон и хук индикатора поднимает хранитель (ModemController.ensureAsync) после старта.
    com.evolute.evodeck.core.modem.ModemStore.FEATURE_ID
)

/**
 * После перезагрузки заново применяет включённые тумблеры (без открытия приложения).
 *
 * `goAsync()` держим, пока идёт ограниченная работа (SelfGrant, тумблеры, FITRIM), но не дольше [BOOT_PENDING_MAX_MS]: общий срок цепочки
 * [Deadline.BOOT_BUDGET_MS] проверяется между шагами, а зависший шаг мог перейти лимит broadcast (60 с, ANR 27.12.2026). `finish()`
 * вызывает кто раньше — таймер или конец цепочки; после таймера она доделывает остальное уже без broadcast.
 *
 * Открытие экрана отдано машине отложенной shell-командой (`SelfLaunch.schedule`),
 * поэтому в потоке нет `Thread.sleep` на [SelfLaunch.BOOT_DELAY_MS], а `am start`
 * выполняет фоновый шелл уже после того, как broadcast отпущен.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val deadline = Deadline.after(Deadline.BOOT_BUDGET_MS)
        val pending = goAsync()
        val finished = AtomicBoolean(false)
        val ctx = context.applicationContext
        val handler = Handler(Looper.getMainLooper())
        var watchdog: Runnable? = null
        fun finish() {
            if (finished.compareAndSet(false, true)) {
                watchdog?.let { runCatching { handler.removeCallbacks(it) } }
                runCatching { pending.finish() }
            }
        }
        watchdog = Runnable {
            if (finished.compareAndSet(false, true)) {
                BootLog.record(ctx, "boot: broadcast отпущен по таймеру ${BOOT_PENDING_MAX_MS / 1000} с")
                runCatching { pending.finish() }
            }
        }
        handler.postDelayed(watchdog, BOOT_PENDING_MAX_MS)
        // Без attach строки ensureAdb/root на загрузке жили только в памяти и попадали в
        // journal.log, лишь если пользователь потом открывал EvoDeck.
        runCatching { Journal.attach(ctx) }
        BootLog.record(ctx, "BOOT_COMPLETED")

        // Своим потоком и сроком: в конце очереди на медленном старте до него не доходило (docs/AUTOSTART.md).
        runCatching { Autostart.runOnBoot(ctx) }

        /** Шаг не выполняется: срок вышел. В журнал — один раз на шаг (повтор безопасен). */
        val skipped = HashSet<String>()
        fun skip(step: String) {
            if (skipped.add(step)) {
                BootLog.record(ctx, "boot: срок ${Deadline.BOOT_BUDGET_MS / 1000} с истёк — $step пропущен")
            }
        }

        thread(name = "evodeck-boot") {
            var adbShellRef: AdbShell? = null
            var adbRef: Adb? = null
            try {
                // ADB может быть выключен (после сброса настроек). Поднимаем
                // его вендорской DoIP-рутиной до применения тумблеров, которым нужен root.
                // Срок ограничивает DoIP, ожидание adbd и таймауты shell.
                val adbShell = AdbShell(ctx)
                adbShellRef = adbShell
                val adb: Adb? = runCatching { adbShell.ensureAdb(deadline) }
                    .onFailure {
                        BootLog.record(
                            ctx,
                            "boot: локальный ADB не поднят — ${it.message ?: it.javaClass.simpleName}"
                        )
                    }
                    .getOrNull()
                adbRef = adb
                // job 808 (idle maintenance/FITRIM) не должен дождаться ACC off:
                // отменяем сразу, до долгих шагов ниже. См. core/FstrimGuard.kt.
                if (adb != null) runCatching { FstrimGuard.cancel(adb) }

                // Само-выдача прав только пакету EvoDeck (docs/SELF-GRANT.md). SYSTEM_ALERT_WINDOW
                // нужен запасному пути автооткрытия без ADB. Без root — пропуск с записью.
                if (deadline.expired) skip("SelfGrant") else
                    runCatching { SelfGrant.run(ctx, adb, "boot", force = true) }

                // «Затемнение экрана» (docs/EXTRA-DIM.md): ADB не нужен, только доступ
                // поверх окон (его как раз выдаёт SelfGrant выше). 0 % или нет доступа —
                // пропуск; ошибки не валят остальные шаги загрузки.
                if (deadline.expired) skip("затемнение экрана") else
                    runCatching { ScreenDim.restore(ctx, "boot") }
                        .onFailure { BootLog.record(ctx, "boot: затемнение — ${it.message}") }

                // До остальных тумблеров и без общего срока: сам поднимет ADB и повторит неудачу.
                runCatching { com.evolute.evodeck.core.avas.AvasKeeper.start(ctx) }
                val prefs = ctx.getSharedPreferences("features", Context.MODE_PRIVATE)
                if (!bootToggleRunnable(adb != null, deadline.expired)) {
                    if (adb == null) {
                        BootLog.record(ctx, "boot: тумблеры пропущены — локальный ADB не поднят")
                    } else {
                        skip("тумблеры")
                    }
                } else {
                    FeatureCatalog.features.filter { it.kind == Kind.TOGGLE }.forEach { f ->
                        if (f.id in BOOT_OWN_PATH) return@forEach
                        if (!deadline.expired && prefs.getBoolean("f_${f.id}", false)) {
                            // mute_voice: без CapabilityExecutor, иначе сбой appops на загрузке
                            // откатил бы PLAY_AUDIO в default и тумблер не вернулся бы.
                            if (f.id == com.evolute.evodeck.core.MuteVoiceBridge.FEATURE_ID) {
                                runCatching {
                                    com.evolute.evodeck.core.MuteVoiceBridge.set(ctx, true) { cmd ->
                                        adbShell.shell(deadline, cmd)
                                    }
                                }
                            } else {
                                runCatching {
                                    // Полный экран: без вывода EvoDeck поверх приложений автозапуска.
                                    if (f.id == EvoFullscreen.FEATURE_ID) EvoFullscreen.restore(adb!!, ctx)
                                    else CapabilityExecutor.apply(ctx, f, true, deadline, CapabilityExecutor.SOURCE_BOOT)
                                }.onFailure {
                                    BootLog.record(ctx, "boot: ${f.id} не восстановлен — ${it.message ?: it.javaClass.simpleName}")
                                }
                            }
                        }
                    }
                    // Кнопки руля: приёмник поднимаем и после истёкшего срока — иначе включённый
                    // помощник EvoKeys слал бы нажатия в пустоту до открытия EvoDeck.
                    if (prefs.getBoolean("f_wheel_remap", false)) {
                        runCatching { com.evolute.evodeck.core.wheel.WheelKeyService.start(ctx) }
                            .onFailure { Journal.line("wheel: boot: сервис не запущен — ${it.message ?: it.javaClass.simpleName}") }
                    }
                    // Фиксы прошивки: логи (logd 2M/prune, стоп tcpdump/systemlogserver).
                    if (!deadline.expired) runCatching { InstallAllowBridge.ensure(ctx, "boot", adbShell, deadline) }
                    // Не блокирует broadcast BOOT_COMPLETED: иначе ANR при медленном ADB (1.138, лог 13:43).
                    if (!deadline.expired) runCatching { InstallAutoGrant.ensureAsync(ctx, "boot", force = true) }
                    if (!deadline.expired) runCatching { com.evolute.evodeck.core.LogFixBridge.ensure(ctx, "boot", adbShell, deadline) }
                }
                if (!deadline.expired) runCatching { VoiceBridgeService.refresh(ctx) }
                // Сценарии работают без открытого EvoDeck (docs/SCENARIOS.md «Где живёт рантайм»):
                // дешёвый цикл раз в секунду; поток машины поднимет сам не раньше 2 мин uptime.
                runCatching { com.evolute.evodeck.scenario.ScenarioRuntime.start(ctx) }
                // Хранитель тумблеров: дотягивает то, что boot пропустил (поздний ADB, хост ещё не
                // поднят), и возвращает агентов/AVAS после сна и перезапуска хостов
                // (docs/FEATURE-PERSISTENCE.md). поток, boot не задерживает.
                runCatching { com.evolute.evodeck.core.keep.FeatureKeeper.start(ctx) }

                // FITRIM (idle maintenance) убираем из окна ACC off: иначе vold
                // режет свободное место дольше окна QNX и машина уходит в холодный
                // старт. См. docs/SLEEP-FIX.md и core/FstrimGuard.kt. Обрезка сама
                // ждёт 10 минут uptime root-скриптом, поэтому её можно ставить сейчас.
                if (adb != null) {
                    if (deadline.expired) skip("обрезка FITRIM") else
                        runCatching { FstrimGuard.trimIfNeeded(adb, ctx.packageName) }
                }

                // Квоту логов раньше держал watcher; теперь чистим раз за загрузку.
                if (adb != null) {
                    if (deadline.expired) skip("чистка логов") else
                        runCatching { adbShell.trimLogs(adb) }
                }

                // Открытие EvoDeck — ровно один владелец на загрузку (SelfLaunch.decideLate):
                // * ранний путь (AdbEarlyReceiver) взялся — больше ничего;
                // * есть список автозапуска — экран не планируем, он лёг бы поверх приложений;
                // * иначе отдаём машине отложенный `am start` (без Thread.sleep).
                val foreignPlanned = runCatching {
                    Autostart.plan(Autostart.list(ctx), ctx.packageName).isNotEmpty()
                }.getOrDefault(false)
                runCatching {
                    when (
                        SelfLaunch.decideLate(SelfLaunch.isEnabled(ctx), SelfLaunch.earlyBootOwned(), foreignPlanned)
                    ) {
                        SelfLaunch.Late.SKIP -> Unit
                        SelfLaunch.Late.SCHEDULE -> if (deadline.expired) {
                            skip("автозапуск EvoDeck")
                        } else {
                            // Задержка считается от BOOT_COMPLETED, а не от конца цепочки.
                            val elapsedSec =
                                (Deadline.BOOT_BUDGET_MS - deadline.remainingMs()) / 1_000L
                            SelfLaunch.schedule(
                                ctx, adb, "boot",
                                (SelfLaunch.BOOT_DELAY_SEC - elapsedSec).coerceAtLeast(0L)
                            )
                        }
                    }
                }.onFailure {
                    BootLog.record(ctx, "boot: автозапуск EvoDeck — ${it.message}")
                }

                // Self-update мог убить процесс до открытия приложения: забираем
                // результат evod один раз и запоминаем для Dashboard. Делаем это
                // последним и только при живом ADB, чтобы не задерживать boot.
                if (adb != null) {
                    if (deadline.expired) skip("итог установки") else
                        runCatching {
                            val outcomes = EvodInstaller.reconcile(ctx, adb, limit = 10)
                            EvodInstaller.storePending(ctx, outcomes)
                        }
                }
                // Слой приборки отсюда НЕ поднимается: инвариант 3 docs/CLUSTER-SAFETY.md.
                // Его автостарт (a4a6b94) держал поток EvoCar 5 Гц с первой секунды и совпал
                // с холодными ребутами (docs/SLEEP-FIX.md). Включённый пользователем слой
                // возвращает HomeActivity (restoreFromUi, uptime ≥ 30 с), если он не
                // заблокирован после падений или ребутов в первые минуты показа.
            } catch (t: Throwable) {
                BootLog.record(ctx, "boot: ошибка — ${t.message ?: t.javaClass.simpleName}")
            } finally {
                // Сессию ADB закрываем здесь же: иначе сокет живёт до смерти процесса.
                runCatching { adbShellRef?.close() }
                runCatching { adbRef?.close() }
                // Таймер мог отпустить broadcast раньше: второй раз finish() не вызывается.
                finish()
                if (deadline.expired) {
                    BootLog.record(ctx, "boot: общий срок ${Deadline.BOOT_BUDGET_MS / 1000} с истёк")
                }
            }
        }
    }
}

/** Какие действия ранний приёмник ADB обрабатывает и что в каждом делает. */
internal object AdbEarly {
    const val LOCKED = "android.intent.action.LOCKED_BOOT_COMPLETED"

    fun tag(action: String?): String? = when (action) {
        LOCKED -> "locked-boot"
        Intent.ACTION_BOOT_COMPLETED -> "boot"
        Intent.ACTION_MY_PACKAGE_REPLACED -> "replaced"
        else -> null
    }

    /**
     * `root:` перезапускает adbd и рвёт все сессии, поэтому только на загрузке (раньше
     * чужих boot-receiver) и только когда доступен ключ ADB (CE-хранилище). После
     * обновления APK — нет: может оборвать ещё живую установку/сессии.
     */
    fun rootAllowed(tag: String, unlocked: Boolean): Boolean = unlocked && tag == "boot"

    /** Держать broadcast (goAsync) — только там, где ради порядка нужен root до чужих приёмников. */
    fun holdBroadcast(tag: String, unlocked: Boolean): Boolean = rootAllowed(tag, unlocked)

    /** Ключ ADB лежит в CE-хранилище, поэтому только после разблокировки. */
    fun persistNeeded(unlocked: Boolean, canWrite: Boolean): Boolean = unlocked && !canWrite

    /** Открывать главный экран — только по BOOT_COMPLETED. */
    fun selfLaunchAllowed(tag: String): Boolean = tag == "boot"

    /** Догоняющие проверки — только после загрузки, один раз за процесс. */
    fun followUpAllowed(tag: String): Boolean = tag != "replaced"
}

/**
 * Ранний подъём ADB (1.80, docs/ADB-RECOVERY.md «Ранний подъём»).
 *
 * Сторонние root-приложения (BootReceiver + `127.0.0.1:5555`)
 * стартуют по тому же BOOT_COMPLETED. BOOT_COMPLETED упорядоченный: manifest-приёмники
 * получают его по очереди по приоритету, поэтому этот приёмник (priority 1000,
 * directBootAware, ещё и LOCKED_BOOT_COMPLETED) поднимает adbd и root ДО чужих приёмников
 * и до длинной цепочки [BootReceiver]. Держит broadcast не дольше
 * [AdbAutoEnablePolicy.EARLY_BUDGET_MS]. MY_PACKAGE_REPLACED — после обновления APK.
 *
 * Только Settings.Global + connect сокета (+ `root:` на boot). Без UI, DoIP и QNX;
 * SELinux не трогает.
 */
class AdbEarlyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val tag = AdbEarly.tag(intent.action) ?: return
        val app = context.applicationContext ?: context
        val unlocked = runCatching {
            (app.getSystemService(Context.USER_SERVICE) as UserManager).isUserUnlocked
        }.getOrDefault(false)
        // В direct boot CE-хранилище (files/) недоступно — журнал подключаем после разблокировки.
        if (unlocked) runCatching { Journal.attach(app) }
        // Ранний автозапуск EvoDeck: только после BOOT_COMPLETED. На LOCKED_BOOT_COMPLETED штатные
        // сервисы ещё грузятся, и наш экран замедлял весь старт.
        if (AdbEarly.selfLaunchAllowed(tag)) {
            runCatching { SelfLaunch.scheduleEarlyBoot(app, "boot-early") }
        }
        // Держать упорядоченный broadcast имеет смысл только на BOOT_COMPLETED с root (поднять
        // adbd от root раньше чужих приёмников). LOCKED_BOOT_COMPLETED/MY_PACKAGE_REPLACED
        // отпускаем сразу: root там не запрашивается, а удержание задерживало бы остальных.
        val pending = if (AdbEarly.holdBroadcast(tag, unlocked)) goAsync() else null
        thread(name = "evodeck-adb-early") {
            try {
                synchronized(LOCK) { runEarly(app, tag, unlocked) }
                // «Плюс в номерах»: не ждать конца цепочки BootReceiver — первый звонок может быть раньше.
                // Порт закрыт — сторож поднимется позже, из FeatureKeeper.
                if (unlocked && tag != "locked-boot" && AdbAutoEnable.tcpListening()) {
                    runCatching { com.evolute.evodeck.core.dialplus.DialPlus.ensure(app) }
                }
            } catch (t: Throwable) {
                Journal.line("adb[$tag]: ошибка — ${t.message ?: t.javaClass.simpleName}")
            } finally {
                runCatching { pending?.finish() }
            }
            if (AdbEarly.followUpAllowed(tag) && followUpStarted.compareAndSet(false, true)) {
                runCatching { followUps(app) }
            }
        }
    }

    private fun runEarly(app: Context, tag: String, unlocked: Boolean) {
        val deadline = Deadline.after(AdbAutoEnablePolicy.EARLY_BUDGET_MS)
        val res = AdbAutoEnable.bringUp(app, tag, deadline)
        if (unlocked) BootLog.record(app, "adb-early[$tag]: ${res.describe()}")
        if (res.up && AdbEarly.persistNeeded(unlocked, AdbAutoEnable.canWrite(app))) AdbPersist.catchUp(app, tag)
        if (!res.up || !AdbEarly.rootAllowed(tag, unlocked) || deadline.expired) return
        val d = deadline.within(AdbAutoEnablePolicy.ROOT_BUDGET_MS)
        // Короткие таймауты: основная сессия Adb по умолчанию ждёт shell до 120 с.
        val adb = Adb(app, socketTimeout = 4_000, connectTimeout = 2_000)
        try {
            adb.connect()
            val why = adb.ping()
            if (why != null) {
                Journal.line("adb[$tag]: 5555 слушает, но shell не ответил ($why) — root отложен до BootReceiver")
                return
            }
            // Политика общая на процесс: BootReceiver/FeatureKeeper потом не перезапустят adbd.
            val root = adb.ensureRoot(d)
            Journal.line("adb[$tag]: ${if (root) "adbd от root" else "adbd без root (см. строки adb: выше)"}")
        } catch (t: Throwable) {
            Journal.line("adb[$tag]: root не проверен — ${t.message ?: t.javaClass.simpleName}")
        } finally {
            adb.close()
        }
    }

    /**
     * Вендор может сбросить `adb_enabled` позже нас: несколько дешёвых проверок порта
     * (connect сокета) в первые минуты. Подъём — только если порт закрыт.
     */
    private fun followUps(app: Context) {
        var elapsed = 0L
        for (at in AdbAutoEnablePolicy.FOLLOW_UP_MS) {
            Deadline.NONE.pause(at - elapsed)
            elapsed = at
            val listening = AdbAutoEnable.tcpListening()
            if (!AdbAutoEnablePolicy.followUpNeeded(listening, AdbAutoEnable.canWrite(app))) continue
            synchronized(LOCK) {
                AdbAutoEnable.bringUp(app, "follow+${at / 1000}s", Deadline.after(AdbAutoEnablePolicy.EARLY_BUDGET_MS))
            }
        }
    }

    companion object {
        private val LOCK = Any()
        private val followUpStarted = AtomicBoolean(false)
    }
}
