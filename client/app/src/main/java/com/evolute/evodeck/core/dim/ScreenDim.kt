package com.evolute.evodeck.core.dim

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.mutableIntStateOf
import com.evolute.evodeck.core.GearMapper
import com.evolute.evodeck.core.Journal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Локальное «Затемнение экрана» (Extra Dim): чёрное полупрозрачное окно поверх
 * всего экрана ГУ. Нужно потому, что на F515 даже системная яркость 0/255 слепит.
 *
 * Работает без ADB и без root: нужен только доступ «поверх других окон»
 * (`SYSTEM_ALERT_WINDOW`). Окно рисует [ScreenDimService]. 0 % — окно убрано,
 * сервис остановлен. На заднем ходу (R) окно снимается ([reverseActive]).
 * Подробно — `docs/EXTRA-DIM.md`.
 *
 * Верхняя граница [MAX_PERCENT] = 90: остаётся десятая часть яркости, чтобы экран не был
 * слепым. С [EXIT_MIN_PERCENT] поверх слоя есть кнопка выхода. На F515 (Android 11) касания проходят сквозь overlay
 * при любой альфе. На Android 12+ система может перестать пропускать касания
 * при альфе > 0.8 (`getMaximumObscuringOpacityForTouch`), — там верхний предел
 * придётся ограничить 80 % (в коде это одна константа [MAX_PERCENT]).
 */
object ScreenDim {
    const val PREFS = "evodeck_dim"
    const val KEY_PERCENT = "percent"
    /** Последний ненулевой процент: тап по луне возвращает его. */
    const val KEY_LAST = "last"
    const val KEY_NIGHT_ON = "night_on"
    const val KEY_NIGHT_START = "night_start"
    const val KEY_NIGHT_END = "night_end"
    const val KEY_NIGHT_PERCENT = "night_percent"

    const val MIN_PERCENT = 0
    /** Было 99, затем 95: темнее 90 % на экране уже ничего не найти. Сохранённое большее зажимается. */
    const val MAX_PERCENT = 90
    const val DEFAULT_PERCENT = 0
    /** Значение для «включить» тапом, если раньше затемнение не включали. */
    const val DEFAULT_LAST = 40

    /** Ночной режим по умолчанию: 21:00–07:00, 85 %. */
    const val DEFAULT_NIGHT_START = 21 * 60
    const val DEFAULT_NIGHT_END = 7 * 60
    const val DEFAULT_NIGHT_PERCENT = 85
    const val NIGHT_STEP_MIN = 30

    /** Быстрые пресеты для диалога затемнения. */
    val PRESETS: List<Int> = listOf(20, 40, 60, 80, 90)

    /**
     * С этого процента поверх слоя появляется кнопка выхода: без ПК и ADB. Ниже экран читается и выключить можно
     * обычным путём, а лишняя плашка мешает.
     */
    const val EXIT_MIN_PERCENT = 70

    /** Сколько кнопка показывает подсказку, прежде чем сжаться до значка. */
    const val EXIT_HINT_MS = 6_000L

    /** Настройки ночного автоматического затемнения. */
    data class NightConfig(
        val enabled: Boolean = false,
        /** Минуты от 00:00 (0..1439). */
        val startMinute: Int = DEFAULT_NIGHT_START,
        val endMinute: Int = DEFAULT_NIGHT_END,
        val percent: Int = DEFAULT_NIGHT_PERCENT
    ) {
        fun normalized(): NightConfig = copy(
            startMinute = normalizeMinute(startMinute),
            endMinute = normalizeMinute(endMinute),
            percent = clamp(percent)
        )
    }

    // ------------------------------------------------------------ чистые функции

    /** Зажим процента в [MIN_PERCENT]…[MAX_PERCENT]. */
    fun clamp(percent: Int): Int = percent.coerceIn(MIN_PERCENT, MAX_PERCENT)

    /** Процент из float (слайдер): округление + зажим; NaN/∞ → 0. */
    fun clamp(percent: Float): Int =
        if (percent.isNaN() || percent.isInfinite()) MIN_PERCENT else clamp(percent.roundToInt())

    /** Затемнение включено (окно нужно). */
    fun isActive(percent: Int): Boolean = clamp(percent) > MIN_PERCENT

    /** Процент → непрозрачность окна 0…0.9. */
    fun alphaOf(percent: Int): Float = clamp(percent) / 100f

    /** Альфа-канал 0…255 для процента. */
    fun alpha255Of(percent: Int): Int = (alphaOf(percent) * 255f).roundToInt().coerceIn(0, 255)

    /** Чёрный цвет ARGB с непрозрачностью процента (без android.graphics.Color — для JVM-тестов). */
    fun argbOf(percent: Int): Int = alpha255Of(percent) shl 24

    /** Подпись для UI: «выкл» или «45%». */
    fun label(percent: Int): String =
        if (isActive(percent)) "${clamp(percent)}%" else "выкл"

    /** Нужна ли кнопка выхода при показанном [windowPercent] (на R и при 0 % слоя нет — нет и кнопки). */
    fun exitVisible(windowPercent: Int): Boolean = clamp(windowPercent) >= EXIT_MIN_PERCENT

    /** Подпись кнопки: сначала — что она делает, потом — только состояние. */
    fun exitLabel(percent: Int, hint: Boolean): String =
        if (hint) "Затемнение ${clamp(percent)}% · нажмите, чтобы выключить" else "☾ ${clamp(percent)}%"

    // ------------------------------------------------------------ ночной режим

    fun normalizeMinute(minute: Int): Int = ((minute % 1440) + 1440) % 1440

    /** Попадает ли минута суток в окно [start, end); окно через полночь поддерживается. */
    fun inNightWindow(minute: Int, startMinute: Int, endMinute: Int): Boolean {
        val m = normalizeMinute(minute)
        val s = normalizeMinute(startMinute)
        val e = normalizeMinute(endMinute)
        if (s == e) return false
        return if (s < e) m in s until e else m >= s || m < e
    }

    /** Минут до следующей границы окна; null — окно пустое (start == end). */
    fun minutesToNextBoundary(minute: Int, startMinute: Int, endMinute: Int): Int? {
        val m = normalizeMinute(minute)
        val s = normalizeMinute(startMinute)
        val e = normalizeMinute(endMinute)
        if (s == e) return null
        val next = if (inNightWindow(m, s, e)) e else s
        val delta = (next - m + 1440) % 1440
        return if (delta == 0) 1440 else delta
    }

    /** Целевой процент по расписанию: ночью — night.percent, днём — 0. */
    fun nightTarget(cfg: NightConfig, minute: Int): Int {
        val c = cfg.normalized()
        return if (c.enabled && inNightWindow(minute, c.startMinute, c.endMinute)) c.percent else 0
    }

    /**
     * Что показать сейчас с учётом расписания: в ночном окне — ночной процент,
     * иначе — сохранённый ручной [manual] (ночной процент его не перезаписывает).
     */
    fun scheduledTarget(cfg: NightConfig, minute: Int, manual: Int): Int {
        val c = cfg.normalized()
        return if (c.enabled && inNightWindow(minute, c.startMinute, c.endMinute)) c.percent else clamp(manual)
    }

    fun minuteOfDay(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): Int {
        val t = Instant.ofEpochMilli(epochMs).atZone(zone).toLocalTime()
        return t.hour * 60 + t.minute
    }

    fun formatMinute(minute: Int): String {
        val m = normalizeMinute(minute)
        return "%02d:%02d".format(m / 60, m % 60)
    }

    fun shiftMinute(minute: Int, delta: Int): Int = normalizeMinute(minute + delta)

    fun loadNight(ctx: Context): NightConfig = runCatching {
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        NightConfig(
            enabled = p.getBoolean(KEY_NIGHT_ON, false),
            startMinute = p.getInt(KEY_NIGHT_START, DEFAULT_NIGHT_START),
            endMinute = p.getInt(KEY_NIGHT_END, DEFAULT_NIGHT_END),
            percent = p.getInt(KEY_NIGHT_PERCENT, DEFAULT_NIGHT_PERCENT)
        ).normalized()
    }.getOrDefault(NightConfig())

    private fun storeNight(ctx: Context, cfg: NightConfig) {
        val c = cfg.normalized()
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_NIGHT_ON, c.enabled)
            .putInt(KEY_NIGHT_START, c.startMinute)
            .putInt(KEY_NIGHT_END, c.endMinute)
            .putInt(KEY_NIGHT_PERCENT, c.percent)
            .apply()
    }

    private fun scheduleIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx.applicationContext,
        7,
        Intent(ctx.applicationContext, ScreenDimScheduleReceiver::class.java)
            .setAction(ScreenDimScheduleReceiver.ACTION_TICK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /**
     * Поставить следующий будильник на границу ночного окна. При выключенном
     * расписании — снять. Никогда не бросает.
     */
    fun scheduleNight(ctx: Context) {
        runCatching {
            val app = ctx.applicationContext
            val am = app.getSystemService(AlarmManager::class.java)
            val pi = scheduleIntent(app)
            val cfg = loadNight(app)
            if (!cfg.enabled) {
                am?.cancel(pi)
                return
            }
            val now = System.currentTimeMillis()
            val delta = minutesToNextBoundary(minuteOfDay(now), cfg.startMinute, cfg.endMinute)
                ?: run {
                    am?.cancel(pi)
                    return
                }
            val at = now + delta * 60_000L + 1_000L
            // RTC без WAKEUP: затемнение нужно только при включённом экране, ГУ во сне
            // ради него не будим. Пропущенная во сне граница срабатывает при пробуждении,
            // а цель считается по текущей минуте (onNightAlarm), поэтому итог тот же.
            try {
                am?.setExactAndAllowWhileIdle(AlarmManager.RTC, at, pi)
            } catch (_: SecurityException) {
                am?.setAndAllowWhileIdle(AlarmManager.RTC, at, pi)
            }
        }.onFailure { Journal.err("ScreenDim schedule", it) }
    }

    /**
     * Срабатывание будильника: ночью — ночной процент, днём — сохранённый ручной
     * процент (0, если ручного затемнения не было). Ночной процент не перезаписывает
     * ручную настройку в prefs; ставит следующий будильник.
     */
    fun onNightAlarm(ctx: Context, nowMs: Long = System.currentTimeMillis()): Result = synchronized(gate) {
        val app = ctx.applicationContext
        val cfg = loadNight(app)
        rememberPhase(cfg, nowMs)
        if (!cfg.enabled) {
            scheduleNight(app)
            return Result.OFF
        }
        val target = scheduledTarget(cfg, minuteOfDay(nowMs), manual(app))
        val r = apply(app, target, persist = false, notify = true)
        scheduleNight(app)
        r
    }

    /** Были ли внутри ночного окна, когда расписание применяли последний раз; null — в этом процессе ещё нет. */
    private var nightPhase: Boolean? = null

    private fun rememberPhase(cfg: NightConfig, nowMs: Long) {
        nightPhase = cfg.enabled && inNightWindow(minuteOfDay(nowMs), cfg.startMinute, cfg.endMinute)
    }

    /**
     * Перевели часы или сменился пояс. Синхронизация времени приходит и посреди ночи: если граница окна не пройдена,
     * только переставляем будильник, иначе она возвращала бы ночной процент после «выключить».
     */
    fun onClockChanged(ctx: Context, nowMs: Long = System.currentTimeMillis()) = synchronized(gate) {
        val app = ctx.applicationContext
        val cfg = loadNight(app)
        val inside = cfg.enabled && inNightWindow(minuteOfDay(nowMs), cfg.startMinute, cfg.endMinute)
        if (clockReapplies(inside, nightPhase, choices > 0)) onNightAlarm(app, nowMs) else scheduleNight(app)
    }

    /** Применять ли расписание после перевода часов: только если пересекли границу окна. */
    internal fun clockReapplies(inside: Boolean, before: Boolean?, chosen: Boolean): Boolean =
        if (before == null) !chosen else inside != before

    /**
     * Сохранить настройки ночного режима, переставить будильник и сразу показать
     * цель расписания на текущую минуту: в ночном окне — ночной процент, иначе —
     * сохранённый ручной (окно сузили ночью / расписание выключили → возврат к ручному).
     * Ручная настройка в prefs не перезаписывается.
     */
    fun setNight(ctx: Context, cfg: NightConfig): Result = synchronized(gate) {
        val app = ctx.applicationContext
        val c = cfg.normalized()
        storeNight(app, c)
        scheduleNight(app)
        val now = System.currentTimeMillis()
        rememberPhase(c, now)
        val target = scheduledTarget(c, minuteOfDay(now), manual(app))
        apply(app, target, persist = false, notify = true)
    }

    /** Тап по иконке: включено → 0; выключено → последний ненулевой (или [DEFAULT_LAST]). */
    fun toggleTarget(current: Int, last: Int): Int = when {
        isActive(current) -> MIN_PERCENT
        isActive(last) -> clamp(last)
        else -> DEFAULT_LAST
    }

    /** Что сделать с сервисом при [apply]. */
    enum class Action {
        /** Сервис не запущен: startForegroundService. */
        START,
        /** Сервис запущен/запускается: обновить окно. */
        UPDATE,
        /** 0 %: снять окно, остановить сервис. */
        STOP,
        /** Нет доступа «поверх других окон»: окно не поднимать, сервис остановить. */
        NO_PERMISSION
    }

    /** Чистое решение [apply]: 0 % важнее отсутствия доступа (выключить можно всегда). */
    fun decide(percent: Int, canOverlay: Boolean, running: Boolean): Action = when {
        !isActive(percent) -> Action.STOP
        !canOverlay -> Action.NO_PERMISSION
        running -> Action.UPDATE
        else -> Action.START
    }

    /**
     * Устаревшая команда: каждый вызов show/stop получает монотонный номер; команда
     * с номером ≤ последнего применённого пришла не по порядку (intent'ы до onCreate
     * против прямых вызовов) и игнорируется. 0 — без номера (перезапуск системой,
     * кнопка в уведомлении): применяется всегда.
     */
    fun isStaleSeq(seq: Long, lastApplied: Long): Boolean = seq > 0L && seq <= lastApplied

    // ------------------------------------------------------------ задний ход

    /** Данные старше этого считаем «нет данных» (vehicle.json пишется ~1 Гц). */
    const val REVERSE_STALE_MS = 5_000L

    /** Период опроса vehicle.json сервисом (поток может жить в процессе `:cluster`). */
    const val REVERSE_POLL_MS = 400L

    /**
     * Снимок передачи из одного источника: [selector] `0x21400149`, [reverse]
     * `0x21400448` ([GearMapper]), [ageMs] — возраст данных на момент решения.
     */
    data class GearSample(val selector: Int?, val reverse: Int?, val ageMs: Long)

    /**
     * Включён ли R: берётся самый свежий из источников с известной передачей и
     * возрастом не больше [staleMs] (отрицательный возраст — сдвиг часов — тоже
     * ограничен). Нет свежих данных — false: затемнение показывается как обычно.
     */
    fun reverseActive(
        vararg samples: GearSample?,
        staleMs: Long = REVERSE_STALE_MS
    ): Boolean {
        val fresh = samples.filterNotNull()
            .filter { it.ageMs in -staleMs..staleMs && (it.selector != null || it.reverse != null) }
            .minByOrNull { abs(it.ageMs) }
            ?: return false
        return GearMapper.map(fresh.selector, fresh.reverse) == GearMapper.Gear.R
    }

    /** Непрозрачность окна с учётом R: на заднем ходу окно снимается (камера не темнеет). */
    fun windowPercent(target: Int, reverse: Boolean): Int = if (reverse) MIN_PERCENT else clamp(target)

    private val GEAR_SEL_RE = Regex("\"gearSel\"\\s*:\\s*(-?\\d+)")
    private val REVERSE_RE = Regex("\"reverse\"\\s*:\\s*(-?\\d+)")

    /** `gearSel`/`reverse` из vehicle.json (нет ключа — null). Без org.json — для JVM-тестов. */
    fun gearFromSnapshot(json: String): Pair<Int?, Int?> =
        GEAR_SEL_RE.find(json)?.groupValues?.get(1)?.toIntOrNull() to
            REVERSE_RE.find(json)?.groupValues?.get(1)?.toIntOrNull()

    // ------------------------------------------------------------ состояние

    /** Ещё не известно: в этом процессе затемнение не применяли. */
    private const val UNKNOWN = -1

    /**
     * Один замок на решение, запись в prefs и публикацию. [apply] зовут и из IO (ползунок ГУ, загрузка), а кнопка и
     * сервис живут на главном потоке: без него запоздавшее «сохранить 90 %» ложилось поверх уже нажатого «выключить».
     * Под замком нет ни ADB, ни ожиданий.
     */
    internal val gate = Any()

    private val state = MutableStateFlow<Int?>(null)

    /**
     * Та же величина для Compose: экраны читают её через [load] прямо в композиции и перерисовываются сами. Раньше
     * [load] читал prefs, и после кнопки на слое плитка показывала прежний процент, пока экран не открыть заново.
     */
    private val uiState = mutableIntStateOf(UNKNOWN)

    /** Единственное место, где меняется показанный процент. Зовут [apply] и [ScreenDimService] — по факту. */
    internal fun publish(percent: Int): Unit = synchronized(gate) {
        val p = clamp(percent)
        state.value = p
        uiState.intValue = p
    }

    /** Показанный процент (живой поток): R его не меняет, слой там снят временно. */
    fun flow(ctx: Context): StateFlow<Int?> {
        // Не затирать то, что опубликовали, пока читали prefs.
        if (state.value == null) state.compareAndSet(null, load(ctx))
        return state.asStateFlow()
    }

    /** Что показано сейчас; до первого применения — то, что положено по расписанию. */
    fun load(ctx: Context): Int = uiState.intValue.let { if (it == UNKNOWN) scheduledNow(ctx) else it }

    /** Ручной процент из prefs: к нему возвращается расписание. */
    fun manual(ctx: Context): Int = runCatching {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_PERCENT, DEFAULT_PERCENT)
    }.map { clamp(it) }.getOrDefault(DEFAULT_PERCENT)

    /** Процент по расписанию на текущую минуту. */
    fun scheduledNow(ctx: Context): Int =
        scheduledTarget(loadNight(ctx), minuteOfDay(System.currentTimeMillis()), manual(ctx))

    fun save(ctx: Context, percent: Int): Unit = synchronized(gate) {
        val p = clamp(percent)
        runCatching {
            val e = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_PERCENT, p)
            if (isActive(p)) e.putInt(KEY_LAST, p)
            e.apply()
        }
        appliedInProcess = true
        undo = null
        choices++
        publish(p)
    }

    /** Сколько раз процент выбирал пользователь (не расписание) в этом процессе. */
    @Volatile
    internal var choices = 0
        private set

    /** Прежние [KEY_PERCENT]/[KEY_LAST]: новый процент записан, но окно сервис ещё не показал. */
    internal data class Saved(val percent: Int, val last: Int)

    private var undo: Saved? = null

    /** Сервис выполнил последнюю команду: возвращать нечего. */
    internal fun confirmed() = synchronized(gate) { undo = null }

    /** Окно не появилось: непоказанный процент в prefs не оставляем, иначе он вернётся после перезагрузки. */
    internal fun failed(ctx: Context): Unit = synchronized(gate) {
        val old = undo ?: return
        undo = null
        runCatching {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_PERCENT, old.percent).putInt(KEY_LAST, old.last).apply()
        }
    }

    /** Последний ненулевой процент (для включения тапом). */
    fun lastActive(ctx: Context): Int = runCatching {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_LAST, DEFAULT_LAST)
    }.getOrDefault(DEFAULT_LAST).let { if (isActive(it)) clamp(it) else DEFAULT_LAST }

    // ------------------------------------------------------------ разрешение

    /** Есть ли доступ «поверх других окон». Ошибка платформы = нет. */
    fun canOverlay(ctx: Context): Boolean =
        runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)

    /** Экран выдачи доступа «поверх других окон» для пакета EvoDeck. */
    fun permissionIntent(ctx: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${ctx.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Открыть экран разрешения; false — на прошивке нет такого экрана. */
    fun openPermissionScreen(ctx: Context): Boolean = runCatching {
        ctx.startActivity(permissionIntent(ctx))
        true
    }.recoverCatching {
        // Часть автомобильных прошивок не знает package:-URI — общий список.
        ctx.startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    }.getOrDefault(false)

    // ------------------------------------------------------------ применение

    enum class Result {
        /** Окно показано / обновлено. */
        ON,
        /** 0 %: окно убрано, сервис остановлен. */
        OFF,
        /** Нет доступа «поверх других окон»: сервис не запускался. */
        NO_PERMISSION,
        /** Сервис не запустился (ошибка платформы, см. Journal). */
        FAILED
    }

    /** Текст ошибки для UI; null — ошибки нет. */
    fun errorText(r: Result): String? = when (r) {
        Result.ON, Result.OFF -> null
        Result.NO_PERMISSION -> "Затемнение: нет доступа «поверх других окон»"
        Result.FAILED -> "Затемнение: не удалось запустить"
    }

    /**
     * Применяет [percent]: 0 — стоп, иначе показ/обновление окна.
     * [persist] = false — предпросмотр при движении слайдера (без записи в prefs
     * и без обновления уведомления). Сохраняется только то, что удалось показать. Никогда не бросает.
     */
    fun apply(ctx: Context, percent: Int, persist: Boolean = true, notify: Boolean = persist): Result = synchronized(gate) {
        val p = clamp(percent)
        appliedInProcess = true
        val before = undo ?: Saved(manual(ctx), lastActive(ctx))
        val result = when (decide(p, canOverlay(ctx), ScreenDimService.isRunning)) {
            Action.STOP -> {
                ScreenDimService.stop(ctx)
                Result.OFF
            }
            Action.NO_PERMISSION -> {
                ScreenDimService.stop(ctx)
                Result.NO_PERMISSION
            }
            Action.START, Action.UPDATE ->
                if (ScreenDimService.show(ctx, p, notify = notify)) Result.ON else {
                    ScreenDimService.stop(ctx)
                    Result.FAILED
                }
        }
        if (result == Result.NO_PERMISSION || result == Result.FAILED) {
            failed(ctx)
            publish(MIN_PERCENT)
        } else if (persist) {
            save(ctx, p)
            // Окно сервис поставит позже (intent). Не выйдет — он опубликует 0 и вернёт прежнее ([failed]).
            if (result == Result.ON && ScreenDimService.awaiting) undo = before
        } else {
            if (!ScreenDimService.awaiting) undo = null
            publish(p)
        }
        result
    }

    /** В этом процессе уже применяли затемнение (apply/save, в т.ч. из уведомления). */
    @Volatile
    private var appliedInProcess = false

    /** Причина восстановления «при открытии EvoDeck» (HomeActivity.onResume). */
    const val RESTORE_START = "start"

    /**
     * Нужно ли восстанавливать: boot — если пользователь ещё не выбрал процент сам ([chosen]: загрузка
     * доходит сюда через десятки секунд, EvoDeck уже открыт); «при открытии» ([RESTORE_START]) — только если
     * процесс ещё ничего не применял (переустановка/перезапуск процесса).
     * Иначе каждый onResume ночью возвращал бы ночной процент поверх ручного выбора.
     */
    fun shouldRestore(reason: String, appliedInProcess: Boolean, chosen: Boolean = false): Boolean =
        !chosen && (reason != RESTORE_START || !appliedInProcess)

    /** Выключить и запомнить 0. */
    fun off(ctx: Context): Result = apply(ctx, 0, persist = true)

    /**
     * Восстановление после загрузки: поднимает окно, только если сохранён
     * процент > 0 и доступ есть. Никогда не бросает.
     */
    fun restore(ctx: Context, reason: String): Result = synchronized(gate) {
        val app = ctx.applicationContext
        if (!shouldRestore(reason, appliedInProcess, choices > 0)) {
            // Будильник после загрузки нужен в любом случае.
            if (reason != RESTORE_START) scheduleNight(app)
            // Процесс уже применял затемнение (ручное/будильник/прошлый restore): onResume
            // HomeActivity не должен перебивать выбор пользователя ночным процентом.
            return if (ScreenDimService.isRunning) Result.ON else Result.OFF
        }
        val p = scheduledNow(app)
        rememberPhase(loadNight(app), System.currentTimeMillis())
        scheduleNight(app)
        if (!isActive(p)) {
            publish(MIN_PERCENT)
            BarDim.clearLeftover(app)
            return Result.OFF
        }
        if (!canOverlay(app)) {
            publish(MIN_PERCENT)
            BarDim.clearLeftover(app)
            Journal.line("ScreenDim($reason): $p% сохранено, но нет доступа поверх окон — пропуск")
            return Result.NO_PERMISSION
        }
        apply(app, p, persist = false, notify = true).also {
            Journal.line("ScreenDim($reason): $p% → $it")
        }
    }
}
