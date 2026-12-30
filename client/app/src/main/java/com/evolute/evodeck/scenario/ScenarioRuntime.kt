package com.evolute.evodeck.scenario

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.OpenScreens
import com.evolute.evodeck.core.SoloJob
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.charge.ChargeState
import com.evolute.evodeck.core.climate.ClimateSignals
import com.evolute.evodeck.core.power.PowerGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Рантайм сценариев: раз в секунду передаёт данные автомобиля в ScenarioEngine.
 *
 * Живёт весь процесс (не только пока открыт экран Home): стартует из HomeActivity и
 * из BootReceiver; [stop] из `onDispose` Home рантайм НЕ гасит. Раньше уход с Home
 * (кнопка «Назад», пересоздание Activity) останавливал сценарии до следующего открытия
 * EvoDeck. Во сне (PowerGate) рантайм ничего не делает; при включённых правилах сам
 * поднимает VehicleGateway, если тот не запущен (Home мог остановить поток в onDispose).
 */
object ScenarioRuntime {

    private val runner = SoloJob(CoroutineScope(Dispatchers.IO))
    /** Открытые главные экраны: их бывает несколько сразу. */
    private val screens = OpenScreens()
    /** Держатель потока машины от имени сценариев. */
    private const val FEED_OWNER = "scenario"
    @Volatile private var engine: ScenarioEngine? = null
    @Volatile private var reloadRequested = false
    /** Есть включённые правила — без них поток машины ради сценариев не поднимаем. */
    @Volatile private var hasEnabledRules = false

    val skipped: List<String> get() = engine?.lastSkipped ?: emptyList()

    /** Последнее срабатывание/ошибка каждого правила (карточки редактора). */
    internal val activity = RuleActivity()

    /**
     * Ожидающие возвраты «включить на время» (10/20 мин). Общие для всех профилей: это
     * состояние машины, а не правил. Файл `scenario_reverts.json` переживает перезапуск.
     */
    internal val reverts = FeatureReverts()
    @Volatile private var revertsLoaded = false
    @Volatile private var savedRevertsVersion = -1L

    private fun revertsFile(ctx: Context) = java.io.File(ctx.filesDir, "scenario_reverts.json")

    @Synchronized
    private fun ensureReverts(ctx: Context) {
        if (revertsLoaded) return
        revertsLoaded = true
        runCatching {
            val f = revertsFile(ctx)
            if (f.exists()) reverts.restore(f.readText())
        }.onFailure { Journal.line("scenario: ожидание возврата функций не прочитано — ${it.message}") }
        savedRevertsVersion = reverts.version
    }

    @Synchronized
    private fun saveReverts(ctx: Context) {
        val v = reverts.version
        if (v == savedRevertsVersion) return
        runCatching {
            val f = revertsFile(ctx)
            val tmp = java.io.File(f.path + ".tmp")
            tmp.writeText(reverts.encode())
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
            savedRevertsVersion = v
        }.onFailure { Journal.line("scenario: ожидание возврата функций не записано — ${it.message}") }
    }

    /** Исполнитель рантайма и ручного запуска: Android + планирование возврата. */
    private fun sinkFor(ctx: Context, manual: Boolean = false): Pair<ActionSink, ActionSink> {
        val inner = AndroidActionSink(ctx)
        return inner to RevertingActionSink(inner, reverts, manual)
    }

    /**
     * Выключить то, у чего наступило «выключить, когда…» ([FeatureReverts.takeUntil]). [values] —
     * значения этого же тика, исполнитель — без обёртки, как в [runReverts].
     */
    private fun runUntil(ctx: Context, inner: ActionSink, values: Map<String, Double>, now: Long) {
        val r = reverts.takeUntil(values, now)
        r.dropped.forEach { (p, why) ->
            val off = ScenarioLabels.featureText(p.feature, p.revertTo)
            Journal.line(
                "scenario ${p.ruleId}: " + when (why) {
                    FeatureReverts.Drop.ALREADY_OFF -> "$off — уже выключено без сценария, больше не слежу"
                    FeatureReverts.Drop.CONFIRMED -> "$off — подтверждено статусом"
                    FeatureReverts.Drop.UNCONFIRMED -> "$off — отправлено ${p.sent} раз, статус не подтвердил"
                }
            )
        }
        r.release.forEach { p ->
            val ok = runCatching { inner.execute("until:${p.ruleId}", p.action) }.getOrDefault(false)
            val why = p.until?.let { ScenarioLabels.conditionText(it) }.orEmpty()
            Journal.line(
                "scenario ${p.ruleId}: $why → ${ScenarioLabels.featureText(p.feature, p.revertTo)}" +
                    if (ok) "" else " не выполнено — ${inner.lastDetail() ?: "ошибка"} (повторю)"
            )
            reverts.released(p, ok, now)
        }
        saveReverts(ctx)
    }

    /**
     * Выполнить наступившие возвраты «на время». Вызывается из тика (только когда ГУ не спит);
     * исполнитель — без обёртки, чтобы возврат не трогал таймеры. Неудача — повтор через минуту.
     */
    private fun runReverts(ctx: Context, inner: ActionSink) {
        val due = reverts.takeDue(System.currentTimeMillis())
        due.forEach { p ->
            val ok = runCatching { inner.execute("revert:${p.ruleId}", p.action) }.getOrDefault(false)
            val text = ScenarioLabels.featureText(p.feature, p.revertTo)
            if (ok) {
                Journal.line("scenario ${p.ruleId}: время вышло — $text")
            } else {
                val again = reverts.retry(p, System.currentTimeMillis())
                Journal.line(
                    "scenario ${p.ruleId}: время вышло, возврат «$text» не выполнен — " +
                        (inner.lastDetail() ?: "ошибка") + if (again) " (повтор через минуту)" else ""
                )
            }
        }
        saveReverts(ctx)
    }

    /** Версия [activity], уже записанная в файл профиля. */
    @Volatile private var savedActivityVersion = -1L

    /** Файл последних срабатываний профиля: переживает перезапуск процесса и ребут ГУ. */
    private fun activityFile(ctx: Context): java.io.File {
        val pid = runCatching { com.evolute.evodeck.profile.ProfileStore.active(ctx).id }.getOrDefault("p1")
        return java.io.File(ctx.filesDir, "scenario_activity_$pid.json")
    }

    /**
     * Файл того профиля, с которым рантайм запущен. Активный профиль к концу последнего шага мог смениться, и чужие
     * срабатывания записались бы новому водителю.
     */
    @Volatile private var activityTarget: java.io.File? = null

    private fun loadActivity(ctx: Context) {
        activityTarget = activityFile(ctx)
        runCatching {
            val f = activityTarget ?: return
            if (f.exists()) activity.restore(f.readText())
        }.onFailure { Journal.line("scenario: журнал срабатываний не прочитан — ${it.message}") }
        savedActivityVersion = activity.version
    }

    @Synchronized
    private fun saveActivity(ctx: Context) {
        val v = activity.version
        if (v == savedActivityVersion) return
        runCatching {
            val f = activityTarget ?: activityFile(ctx)
            val tmp = java.io.File(f.path + ".tmp")
            tmp.writeText(activity.encode())
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
            savedActivityVersion = v
        }.onFailure { Journal.line("scenario: журнал срабатываний не записан — ${it.message}") }
    }

    /**
     * Кнопка «Проверить» → «Выполнить действия»: реально выполнить действия правила сейчас
     * тем же исполнителем, что и рантайм ([AndroidActionSink]: непроверенные команды и
     * подтверждение владельца климата учитываются). Блокирующий вызов — только из IO-потока.
     * Итог пишется в журнал и на карточку правила (переживает перезапуск).
     */
    fun runNow(ctx: Context, rule: Rule, onStep: (StepResult) -> Unit = {}): List<StepResult> {
        val app = ctx.applicationContext
        Journal.line("scenario ${rule.id}: ручной запуск «${rule.name}» — действий ${rule.actions.size}")
        ensureReverts(app)
        val steps = ScenarioCheck.runActions(rule, sinkFor(app, manual = true).second, onStep)
        saveReverts(app)
        steps.forEach { s ->
            Journal.line(
                "scenario ${rule.id}: вручную ${s.index + 1}. ${s.action.describe()} → " +
                    (if (s.ok) "ок" else "НЕ выполнено") + " — ${s.detail} (${s.durationMs} мс)"
            )
        }
        activity.recordManual(rule.id, ScenarioCheck.toEntry(steps, System.currentTimeMillis()))
        saveActivity(app)
        return steps
    }

    /** [screen] — имя открытого экрана ([FeedOwners.unique]); null — запуск без экрана (загрузка). Повторный запуск — no-op. */
    @Synchronized
    fun start(ctx: Context, boot: Boolean = true, screen: String? = null) {
        val app = ctx.applicationContext
        if (screen != null) screens.enter(screen)
        runner.start { run(app, boot) }
    }

    /**
     * Перезапускает рантайм при смене профиля: правила у каждого водителя свои. Новый ждёт, пока прежний закончит начатый шаг:
     * иначе правила обоих водителей секунду работали бы вместе и одно действие ушло бы в машину дважды.
     */
    @Synchronized
    fun restart(ctx: Context) {
        val app = ctx.applicationContext
        runner.replace {
            activity.clear()
            reloadRequested = false
            run(app, boot = false)
        }
    }

    /**
     * Просит цикл перечитать правила. Файл читается и правила применяются в том
     * же IO-потоке, что и tick, — без гонки с работающим движком.
     */
    fun reload() {
        if (engine != null) reloadRequested = true
    }

    /**
     * Экран, запустивший рантайм, ушёл (onDispose Home). Сценарии должны работать и
     * без открытого EvoDeck, поэтому рантайм остаётся жить; только отметка в журнале — одна, когда закрылся последний
     * экран: 26.12.2026 три закрытых сразу экрана дали три одинаковые строки.
     */
    fun stop(screen: String) {
        if (screens.leave(screen) && runner.active) Journal.line("scenario: экран закрыт — рантайм продолжает работу в фоне")
    }

    /**
     * Значения для движка (рантайм и сухой прогон редактора): ключи, которые считает
     * VehicleGateway, и сырые propId (0x21400248 — масса сиденья, 0x2140045a — замок и т.п.).
     *
     * Сигнал каталога без отдельного поля в State приходит только propId. Триггер ищет
     * значение по точному имени, а редактор пишет короткий ключ — без копии под ключом
     * триггеры «Масса сиденья», «Замок», «Климат: A/C» и т.п. не срабатывали никогда.
     * Ключи из State не перекрываются сырым значением: там уже фильтр диапазона.
     */
    internal fun signalValues(v: VehicleGateway.State): Map<String, Double> {
        val out = LinkedHashMap<String, Double>()
        out["speed"] = v.speedKmh?.toDouble() ?: Double.NaN
        out["power"] = v.battKw ?: Double.NaN
        out["soc"] = v.soc ?: Double.NaN
        // Ключ каталога — вход зарядки; без кабеля приходит 0, это «нет данных», а не напряжение.
        out["voltage"] = VehicleGateway.chargerVoltage(v.raw) ?: Double.NaN
        out["current"] = v.current ?: Double.NaN
        out["gear"] = v.gear?.toDouble() ?: Double.NaN
        out["climate"] = v.climate ?: Double.NaN
        out["batteryTemp"] = v.batteryTemp ?: Double.NaN
        // Объявлен в SignalCatalog; до чтения уровня правила по топливу не срабатывали.
        out["fuel"] = v.fuel ?: Double.NaN
        out.putAll(v.raw)
        // С флагом достоверности: «нет данных» и под ключом, и под номером.
        for ((id, value) in listOf(ClimateSignals.OUTSIDE to ClimateSignals.outside(v.raw), ClimateSignals.PM25_IN to ClimateSignals.pm25In(v.raw)))
            if (id in v.raw) out[id] = value ?: Double.NaN
        // Старый номер — для правил, где он записан сам: там через пять минут зарядки 65535.
        for (id in listOf(ChargeState.GRID_V_ID, VehicleGateway.OLD_CHARGER_VOLTAGE_ID)) if (id in v.raw) out[id] = out.getValue("voltage")
        out.putAll(CarConditions.decode(v.raw))
        for (spec in SignalCatalog.ALL) {
            if (spec.key in out) continue
            out[spec.id]?.let { out[spec.key] = it }
        }
        return out
    }

    private fun applyRules(repo: ScenarioRepository, eng: ScenarioEngine, why: String) {
        val rules = runCatching { repo.load() }
            .onFailure { Journal.line("scenario $why: ${it.message ?: it}") }
            .getOrNull() ?: return
        repo.lastLoadErrors.forEach { Journal.line("scenario $why: пропущено — $it") }
        hasEnabledRules = rules.any { it.enabled }
        Journal.line("scenario $why: правил ${rules.size}, включено ${rules.count { it.enabled }}")
        val rejected = eng.setRules(rules)
        rejected.forEach { (id, reasons) ->
            Journal.line("scenario $id отклонён: ${reasons.joinToString()}")
        }
    }

    /** TIME — раз в минуту на процесс, не на каждый старт рантайма. */
    private val minuteGate = MinuteGate()
    private val minuteFmt = DateTimeFormatter.ofPattern("HH:mm")

    private fun currentBoot(ctx: Context): BootMark {
        val count = runCatching {
            Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT)
        }.getOrNull()
        return BootMark(count, System.currentTimeMillis() - SystemClock.elapsedRealtime())
    }

    private fun bootOnce(ctx: Context): BootOnce {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return BootOnce(
            load = { prefs.getString(KEY_BOOT, null) },
            save = { prefs.edit().putString(KEY_BOOT, it).apply() }
        )
    }

    private const val PREFS = "scenario_runtime"
    private const val KEY_BOOT = "boot_mark"

    private fun warnUnsupported(rules: List<Rule>) {
        rules.filter { r -> r.enabled && r.triggers.any { it is Trigger.Event && it.kind !in SystemEvent.RUNTIME } }
            .forEach { Journal.line("scenario ${it.id}: событие триггера не поддерживается рантаймом — не сработает") }
    }

    /** Сколько ждать свежих данных для BOOT_READY (поток поднимается не раньше 2 мин uptime). */
    private const val BOOT_WAIT_MS = 180_000L
    /** Сколько ждать свежих данных для ACC_ON после пробуждения. */
    private const val ACC_WAIT_MS = 30_000L

    /** Один шаг цикла; исключения ловит вызывающий. */
    private fun tickOnce(
        ctx: Context,
        repo: ScenarioRepository,
        eng: ScenarioEngine,
        wake: WakeEdge,
        bootEvent: PendingEvent,
        accEvent: PendingEvent,
        feed: FeedKeeper,
        revertSink: ActionSink
    ) {
        if (reloadRequested) {
            reloadRequested = false
            applyRules(repo, eng, "перезагрузка правил")
        }
        val awake = PowerGate.awake.value
        if (!awake) {
            // Сон: ни событий, ни действий; данные потока заморожены.
            feed.reset()
            accEvent.clear()
            return
        }
        // Возвраты «включить на время» — до правил: если правило в этом же тике снова
        // включит функцию, его новый таймер заменит уже выполненный возврат, а не наоборот.
        runReverts(ctx, revertSink)
        val now = SystemClock.elapsedRealtime()
        // Поток машины мог остановить закрытый экран (Home onDispose → VehicleGateway.stop):
        // при включённых правилах поднимаем его сами (идемпотентно, сон учитывает сам gateway).
        // «Выключить, когда…» ждёт данных, даже если правило за это время выключили.
        val need = hasEnabledRules || reverts.hasUntil()
        when (feed.step(need, VehicleGateway.isRunning, VehicleGateway.holds(FEED_OWNER), now)) {
            FeedKeeper.Step.START, FeedKeeper.Step.HOLD -> {
                if (!VehicleGateway.isRunning) Journal.line("scenario: поток машины не запущен — запускаю для сценариев")
                runCatching { VehicleGateway.start(ctx, owner = FEED_OWNER) }
                    .onFailure { Journal.line("scenario: VehicleGateway.start — ${it.message ?: it}") }
            }
            FeedKeeper.Step.RELEASE -> VehicleGateway.stop(FEED_OWNER)
            FeedKeeper.Step.NONE -> Unit
        }
        val vs = VehicleGateway.state.value
        val values = ScenarioTiming.tickValues(awake, vs.receivedAtMs, now) { signalValues(vs) }
        val haveData = values.isNotEmpty()
        runUntil(ctx, revertSink, values, now)
        val events = ArrayList<EngineEvent>(3)
        if (wake.take()) accEvent.arm(now)
        if (bootEvent.take(now, haveData)) events += EngineEvent(SystemEvent.BOOT_READY)
        if (accEvent.take(now, haveData)) events += EngineEvent(SystemEvent.ACC_ON)
        val time = LocalTime.now()
        val minute = time.format(minuteFmt)
        if (minuteGate.next(minute)) events += EngineEvent(SystemEvent.TIME, minute)
        val done = eng.tick(now, values, events, time)
        done.forEach { Journal.line("scenario: $it") }
        // Исключения исполнителя и «не выполнено» раньше оставались только в lastSkipped
        // и в журнал не попадали; COOLDOWN/ARMED-пропуски не пишем (TIME раз в минуту).
        eng.lastSkipped.filter(ScenarioTiming::isJournalWorthy)
            .forEach { Journal.line("scenario: пропуск — $it") }
        activity.record(done, eng.lastSkipped, System.currentTimeMillis())
        // Срабатывания редкие: файл пишется только при изменении.
        saveActivity(ctx)
        saveReverts(ctx)
    }

    private suspend fun run(ctx: Context, boot: Boolean) = coroutineScope {
        // Старт из BootReceiver — до VehicleGateway: без init awake навсегда «true».
        runCatching { PowerGate.init(ctx) }
        val repo = ScenarioRepository(ctx)
        ensureReverts(ctx)
        val (revertSink, sink) = sinkFor(ctx)
        val eng = ScenarioEngine(sink)
        engine = eng
        loadActivity(ctx)
        // Старые неизменённые копии встроенных пресетов (мёртвая масса сиденья, «люк и окна»)
        // обновляются до текущей версии пака, «включено» сохраняется (docs/SCENARIOS.md).
        runCatching { repo.migratePresets() }
            .onSuccess { ids -> if (ids.isNotEmpty()) Journal.line("scenario: пресеты обновлены до новой версии: ${ids.joinToString()}") }
            .onFailure { Journal.line("scenario: миграция пресетов — ${it.message ?: it}") }
        applyRules(repo, eng, "старт")
        runCatching { warnUnsupported(repo.load()) }

        // ACC_ON — переход PowerGate.awake false→true (пробуждение ГУ после ACC off).
        val wake = WakeEdge()
        val watcher = launch { PowerGate.awake.collect { wake.onAwake(it) } }

        // BOOT_READY — один раз за загрузку ГУ, а не при каждом открытии Home. Подаётся не
        // сразу (раньше — тиком с пустой картой, условия по сигналам всегда ложны), а в первый
        // тик со свежими данными машины или через BOOT_WAIT_MS без них.
        val bootEvent = PendingEvent(BOOT_WAIT_MS)
        if (boot && runCatching { bootOnce(ctx).shouldFire(currentBoot(ctx)) }.getOrDefault(false)) {
            bootEvent.arm(SystemClock.elapsedRealtime())
        }
        // ACC_ON — так же: после пробуждения первый снимок устаревший (пустая карта).
        val accEvent = PendingEvent(ACC_WAIT_MS)
        val feed = FeedKeeper()
        var errorsInRow = 0
        try {
            while (currentCoroutineContext().isActive) {
                // Исключение одного тика (журнал, gateway, исполнитель) раньше завершало корутину
                // молча — сценарии вставали до следующего открытия EvoDeck/ребута.
                try {
                    tickOnce(ctx, repo, eng, wake, bootEvent, accEvent, feed, revertSink)
                    errorsInRow = 0
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (++errorsInRow <= 3 || errorsInRow % 60 == 0) {
                        Journal.line("scenario: ошибка тика #$errorsInRow — ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
                delay(1_000)
            }
        } finally {
            watcher.cancel()
        }
    }
}
