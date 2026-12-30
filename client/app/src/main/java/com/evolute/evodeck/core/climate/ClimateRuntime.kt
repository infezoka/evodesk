package com.evolute.evodeck.core.climate

import android.content.Context
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.ShellResult
import com.evolute.evodeck.core.compat.WriteGate
import com.evolute.evodeck.core.learn.LearnedCommands
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Запись через штатный SeresPlatformAdapter тем же путём, что режим езды
 * (`evo-adapter.sh set KEY VALUE` → app_process EvoAdapter). Ключи и формат значений —
 * как у com.seres.hvac. ВНИМАНИЕ: на 2026-12-06 EvoAdapter падает на init, поэтому
 * без подтверждения владельцем ([ClimateRuntime.CONFIRM_FILE]) этот транспорт не вызывается.
 */
class AdapterShellTransport(private val ctx: Context) : ClimateTransport {
    override val ready: Boolean = true

    override suspend fun set(key: String, value: String): TransportReply = withContext(Dispatchers.IO) {
        require(key in ClimateCommands.ALLOWED_KEYS) { "ключ не в белом списке" }
        val out = AdbShell(ctx).let { f ->
            try { f.apply("evo-adapter.sh", "set", key, value) } finally { runCatching { f.close() } }
        }
        val line = out.lineSequence().lastOrNull { it.contains("EVOADAPTER_") } ?: out.trim().take(200)
        when {
            line.contains("EVOADAPTER_SET") && line.contains(" ok") -> TransportReply(true, line)
            // Readback не совпал/неизвестен: команда ушла, но подтверждения нет — считаем ошибкой.
            line.contains("EVOADAPTER_SET") -> TransportReply(false, line)
            else -> TransportReply(false, line.ifBlank { "нет ответа EvoAdapter" })
        }
    }
}

/** Транспорт климата: прямой bind к службе адаптеров, при её отсутствии — evo-adapter. В карточку не подключён. */
class HvacBinderTransport(private val ctx: Context) : ClimateTransport {
    private val fallback = AdapterShellTransport(ctx)

    override val ready: Boolean = true

    override suspend fun set(key: String, value: String): TransportReply =
        withContext(Dispatchers.IO) {
            require(key in ClimateCommands.ALLOWED_KEYS) { "ключ не в белом списке" }
            val r = HvacServiceClient.set(ctx, key, value)
            Journal.line("HVAC $key=$value ok=${r.ok} actual=${r.actual} ${r.note}")
            if (r.ok) return@withContext TransportReply(true, "HVAC $key=$value actual=${r.actual ?: "?"}")
            // Команда ушла, но не подтвердилась: повтор другим путём нажал бы клавишу-тумблер второй раз.
            if (HvacServiceClient.boundComponent() != null) return@withContext TransportReply(false, "климат: ${r.note}")
            val fb = fallback.set(key, value)
            if (fb.ok) fb else TransportReply(false, "климат: ${r.note}; ${fb.detail}")
        }
}

/** Синглтон климата для UI: контроллер + список подтверждённых элементов. */
object ClimateRuntime {
    /**
     * Файл подтверждений владельца (пишется только из adb shell: /data/local/tmp принадлежит shell,
     * обычные приложения туда не пишут). Пример содержимого: `temp fan`. Из UI пишется
     * через локальный ADB ([setOwnerConfirmed], команды — [ClimateOwnerConfirm]).
     */
    const val CONFIRM_FILE = "/data/local/tmp/evodeck/climate-confirmed"

    @Volatile
    private var controller: ClimateController? = null
    @Volatile
    private var migrated = false

    /** Счётчик записей/отзывов из UI: чтение, начатое до записи, её не затирает. */
    private val writes = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var readFailLogged = false

    private val _confirmed = MutableStateFlow<Set<ClimateControl>>(emptySet())
    val confirmed: StateFlow<Set<ClimateControl>> = _confirmed

    private val _fileRead = MutableStateFlow(false)
    /** Файл подтверждений прочитан или записан: до этого пустой [confirmed] не значит «не разрешено». */
    val fileRead: StateFlow<Boolean> = _fileRead

    private val _gate = MutableStateFlow(ClimateGate(WriteGate.refusal()))
    /** Чем карточка объясняет закрытую запись. Команды по нему не пропускаем: их проверяет транспорт. */
    val gate: StateFlow<ClimateGate> = _gate

    /** Пересчитать [gate]: раскладку сверяют через секунды после старта, команду могут проверить обучением в любой момент. */
    suspend fun refreshGate(ctx: Context) = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        val refusal = WriteGate.refusal()
        val learned = if (refusal == null) emptySet() else ClimateControl.entries.filter { c ->
            c.adapterKey?.let { LearnedCommands.usable(app, CarPropTransport.action(it)) } == true
        }.toSet()
        _gate.value = ClimateGate(refusal, learned)
    }

    /** Причина — на сейчас, список выученных — на последний [refreshGate]. */
    internal fun gateNow(): ClimateGate = ClimateGate(WriteGate.refusal(), _gate.value.learned)

    @Volatile private var cardLogged: String? = null
    @Volatile private var cardLines = 0

    /** Что видит человек на карточке: данные и управление — раздельно; каждая перемена одной строкой. */
    fun noteCard(feed: ClimateFeed, gate: ClimateGate) {
        val text = "данные — ${feed.label ?: "идут"}; управление — ${gate.label ?: "предохранитель открыт"}" +
            if (gate.refusal != null && gate.learned.isNotEmpty()) " (проверено обучением: ${names(gate.learned)})" else ""
        if (text == cardLogged || cardLines >= CARD_LOG_MAX) return
        cardLogged = text
        cardLines++
        Journal.line("Климат: $text")
    }

    fun controller(ctx: Context): ClimateController =
        controller ?: synchronized(this) {
            controller ?: ClimateController(
                transport = CarPropClimateTransport(ctx.applicationContext),
                log = Journal::line,
                gate = ::gateNow
            ).also { controller = it }
        }

    /**
     * Запись, отзыв и дописывание токенов — строго по одному: иначе дописывание, начатое до отзыва,
     * вернуло бы файл после него.
     */
    private val writeLock = Mutex()

    /** Последняя записанная в журнал причина закрытого управления. */
    @Volatile
    private var gateLogged = false
    @Volatile private var signalsKey: String? = null
    @Volatile private var signalsLines = 0

    /** Команда к файлу разрешения. Запись требует root-adbd: каталог root:root 755. */
    private fun shell(app: Context, cmd: String, root: Boolean): ShellResult =
        Adb(app, socketTimeout = 8_000).use { a ->
            a.connect()
            // Уже подтверждённый root — один `id -u`; не вышло — пробуем как есть, ошибку покажет ответ.
            if (root) runCatching { a.ensureRoot(Deadline.after(ROOT_BUDGET_MS)) }
            a.shell(cmd)
        }

    /** Перечитать подтверждения (через локальный adb, только чтение файла). false — прочитать не удалось, стоит повторить. */
    suspend fun refresh(ctx: Context): Boolean = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        // Запись/отзыв из UI во время этого чтения: её результат новее, наше чтение не применяем.
        val gen = writes.get()
        var error = "ответ не разобран"
        val text = try {
            ClimateOwnerConfirm.parseRead(shell(app, ClimateOwnerConfirm.readCommand(), root = false))
        } catch (t: Throwable) {
            error = t.message ?: t.javaClass.simpleName
            null
        }
        if (text == null) {
            if (!readFailLogged) {
                readFailLogged = true
                Journal.line("Климат: файл подтверждений не прочитан ($error), оставляю ${names(_confirmed.value)}")
            }
        } else {
            readFailLogged = false
            _fileRead.value = true
        }
        writeLock.withLock {
            if (gen != writes.get()) return@withLock
            // Сбой чтения не сбрасывает уже известное разрешение (раньше — emptySet до перезапуска).
            var set = ClimateOwnerConfirm.afterRead(_confirmed.value, text)
            // Обновление 1.50: добавились POWER/REAR_DEFROST/RECIRC. Владелец уже
            // разрешал управление климатом — дописываем новые токены один раз за процесс,
            // иначе кнопки навсегда остаются под замком после апдейта.
            if (!migrated && ClimateOwnerConfirm.needsMigration(set, ownerPref(app))) {
                migrated = true
                val r = ClimateOwnerConfirm.execute(grant = true, run = { shell(app, it, root = true) })
                if (r is ClimateOwnerConfirm.Result.Ok) {
                    set = ClimateOwnerConfirm.EXPECTED
                    Journal.line("Климат: подтверждение владельца дополнено новыми кнопками")
                }
            }
            apply(app, set)
            // Флаг prefs синхронизируем только если файл удалось прочитать: при недоступном
            // ADB не «забываем», что владелец разрешал.
            if (text != null && set.containsAll(ClimateOwnerConfirm.EXPECTED)) setPref(app, true)
            if (text != null && set.isEmpty() && !gateLogged) {
                gateLogged = true
                Journal.line(
                    "Климат: нет разрешения владельца — " +
                        ClimateOwnerConfirm.uiState(set, ownerPref(app)).label + "; команды не отправляются"
                )
            }
        }
        text != null
    }

    private fun names(set: Set<ClimateControl>) = if (set.isEmpty()) "ничего" else set.joinToString { it.id }

    /** Единственное место, где меняется набор: UI и контроллер видят одно и то же. */
    private fun apply(app: Context, set: Set<ClimateControl>) {
        if (set != _confirmed.value) Journal.line("Климат: подтверждено владельцем — ${names(set)}")
        if (set.isNotEmpty()) gateLogged = false
        _confirmed.value = set
        controller(app).confirmed = set
    }

    /** Состав сигналов климата — в журнал, каждый вариант один раз за процесс. */
    fun noteSignals(raw: Map<String, Double>) {
        val text = ClimateSignals.report(raw) ?: return
        val key = ClimateSignals.reportKey(raw)
        if (key == signalsKey || signalsLines >= SIGNALS_LOG_MAX) return
        signalsKey = key
        signalsLines++
        Journal.line("Климат сигналы: $text")
    }

    private const val ROOT_BUDGET_MS = 8_000L
    private const val SIGNALS_LOG_MAX = 80
    private const val CARD_LOG_MAX = 40

    fun ownerPref(ctx: Context): Boolean =
        ctx.getSharedPreferences(ClimateOwnerConfirm.PREFS, Context.MODE_PRIVATE)
            .getBoolean(ClimateOwnerConfirm.PREF_CONFIRMED, false)

    private fun setPref(ctx: Context, v: Boolean) {
        ctx.getSharedPreferences(ClimateOwnerConfirm.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(ClimateOwnerConfirm.PREF_CONFIRMED, v).apply()
    }

    /**
     * Разрешить ([grant] = true) или отозвать управление из UI: запись/удаление
     * [CONFIRM_FILE] через локальный ADB, затем перечитать. Не бросает исключений.
     */
    suspend fun setOwnerConfirmed(ctx: Context, grant: Boolean): ClimateOwnerConfirm.Result =
        withContext(Dispatchers.IO) {
            val app = ctx.applicationContext
            val r = writeLock.withLock {
                writes.incrementAndGet()
                val r = ClimateOwnerConfirm.execute(
                    grant = grant,
                    run = { shell(app, it, root = true) },
                    attempts = ClimateOwnerConfirm.UI_ATTEMPTS,
                    pause = { ms -> Thread.sleep(ms) }
                )
                // Чтение (цикл карточки), начатое до записи, не должно её затереть.
                writes.incrementAndGet()
                Journal.line(
                    "Климат: ${if (grant) "разрешение" else "отзыв"} владельцем — " +
                        when (r) {
                            is ClimateOwnerConfirm.Result.Ok -> "ok"
                            is ClimateOwnerConfirm.Result.Failed -> r.reason
                        }
                )
                if (r is ClimateOwnerConfirm.Result.Ok) {
                    setPref(app, grant)
                    _fileRead.value = true
                    // Контрольное чтение уже было в той же команде (`cat`): применяем сразу, не
                    // завися от следующего подключения к adbd (оно могло не пройти — и UI серел).
                    apply(app, ClimateOwnerConfirm.afterWrite(_confirmed.value, grant, r))
                }
                r
            }
            runCatching { shell(app, ClimateOwnerConfirm.rightsCommand(), root = false) }
                .onSuccess { Journal.line("Климат: права — ${ClimateOwnerConfirm.rightsLine(it)}") }
            runCatching { refresh(app) }
            r
        }
}
