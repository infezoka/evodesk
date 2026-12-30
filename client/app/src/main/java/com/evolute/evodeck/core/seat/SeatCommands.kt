package com.evolute.evodeck.core.seat

import android.content.Context
import com.evolute.evodeck.core.Journal
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Канал сиденья: подогрев или вентиляция/обдув. */
enum class SeatChannel { HEAT, VENT }

/**
 * Зона сиденья и её вендорские свойства. [name] — ключ [SeatLevelsRuntime]
 * (совпадает с `SeatPlace` в UI), [code] — суффикс функции сценария (`seat.heat.fl`).
 *
 * [heatId]/[ventId] — команды (только запись, access=2). [heatStatusId]/
 * [ventStatusId] — фактический уровень (только чтение, access=1): по ним карточка
 * синхронизируется с машиной ([SeatStatusSync]), в т.ч. когда уровень поменяли
 * штатным окном. Пары команда→статус проверены на машине 2026-12-20 (запись
 * меняет статус 1:1, docs/VEHICLE-SIGNALS.md).
 *
 * Все зоны проверены на машине (передние 2026-12-20, задние 2026-12-21:
 * подогрев и вентиляция работают, запись 0x214002b4…b7 меняет статус
 * 0x2140024c…4f 1:1, docs/VEHICLE-SIGNALS.md).
 */
enum class SeatZone(
    val code: String,
    val heatId: String,
    val ventId: String,
    val heatStatusId: String,
    val ventStatusId: String,
    val verified: Boolean
) {
    DRIVER("fl", "0x2140028d", "0x2140028f", "0x21400244", "0x21400245", true),
    PASSENGER("fr", "0x2140028e", "0x21400290", "0x21400246", "0x21400247", true),
    REAR_LEFT("rl", "0x214002b4", "0x214002b6", "0x2140024c", "0x2140024d", true),
    REAR_RIGHT("rr", "0x214002b5", "0x214002b7", "0x2140024e", "0x2140024f", true);

    fun id(channel: SeatChannel): String = if (channel == SeatChannel.HEAT) heatId else ventId

    /** Статус (read-only) канала: фактический уровень 0…3 из CarProperty. */
    fun statusId(channel: SeatChannel): String =
        if (channel == SeatChannel.HEAT) heatStatusId else ventStatusId

    /** Строка демона: `s <id> 0 int <level>` (уровень зажат в 0…3). */
    fun line(channel: SeatChannel, level: Int): String =
        "s ${id(channel)} 0 int ${level.coerceIn(0, SeatPresets.MAX_LEVEL)}"

    companion object {
        /** Функция сценария `seat.heat.fl` / `seat.vent.rr` → (зона, канал); null — не сиденье. */
        fun ofFeature(featureId: String): Pair<SeatZone, SeatChannel>? {
            val parts = featureId.trim().split('.')
            if (parts.size != 3 || parts[0] != "seat") return null
            val channel = when (parts[1]) {
                "heat" -> SeatChannel.HEAT
                "vent" -> SeatChannel.VENT
                else -> return null
            }
            val zone = entries.firstOrNull { it.code == parts[2] } ?: return null
            return zone to channel
        }
    }
}

/** Что сделать с зоной. Цель считается от **свежего** состояния внутри очереди. */
sealed interface SeatCommand {
    val zone: SeatZone

    /** Подпись для уведомления на карточке/в журнале. */
    val what: String

    /** Тап по палочке [tapped] (1…3): повторный тап по верхней активной — выключить. */
    data class Bar(
        override val zone: SeatZone,
        val channel: SeatChannel,
        val tapped: Int,
        override val what: String
    ) : SeatCommand

    /**
     * Абсолютный уровень канала (сценарий). [force] — слать, даже если локально
     * уровень уже такой: статус мог ещё не прийти или отстать, а штатная панель
     * могла поменять уровень без нас.
     */
    data class Level(
        override val zone: SeatZone,
        val channel: SeatChannel,
        val level: Int,
        override val what: String,
        val force: Boolean = false
    ) : SeatCommand

    /** Пресет: один канал (взаимоисключение), второй обязательно гасится. */
    data class Preset(
        override val zone: SeatZone,
        val heat: Int,
        val vent: Int,
        override val what: String
    ) : SeatCommand
}

/** Одна запись в канал, в порядке отправки. */
data class SeatWrite(val channel: SeatChannel, val level: Int)

/** Итог одной записи: ушла, упала, не отправлялась (после ошибки раньше в плане). */
enum class SeatWriteStatus { OK, FAILED, SKIPPED }

/** Ответ транспорта на строку демона. */
data class SeatReply(val ok: Boolean, val detail: String)

/** Итог команды: [ok] — все записи прошли (или писать было нечего); [message] — для карточки. */
data class SeatRunResult(
    val ok: Boolean,
    val message: String?,
    val lines: List<String> = emptyList()
)

/** Чистая логика плана/оптимистичного состояния/отката (для unit-тестов). */
object SeatPlanner {

    fun level(state: SeatChannelState, channel: SeatChannel): Int =
        if (channel == SeatChannel.HEAT) state.heat else state.vent

    fun known(state: SeatChannelState, channel: SeatChannel): Boolean =
        if (channel == SeatChannel.HEAT) state.heatKnown else state.ventKnown

    private fun other(channel: SeatChannel): SeatChannel =
        if (channel == SeatChannel.HEAT) SeatChannel.VENT else SeatChannel.HEAT

    private fun put(state: SeatChannelState, channel: SeatChannel, level: Int, known: Boolean): SeatChannelState =
        if (channel == SeatChannel.HEAT) {
            state.copy(heat = level, heatKnown = known)
        } else {
            state.copy(vent = level, ventKnown = known)
        }

    /**
     * Записи команды по порядку: сначала гасим встречный канал, потом ставим
     * выбранный — иначе на миг включены оба. Пустой список — писать нечего.
     */
    fun writes(state: SeatChannelState, cmd: SeatCommand): List<SeatWrite> = when (cmd) {
        is SeatCommand.Bar -> {
            val target = SeatLevels.barTarget(level(state, cmd.channel), known(state, cmd.channel), cmd.tapped)
            channelWrites(state, cmd.channel, target, force = false)
        }
        is SeatCommand.Level -> channelWrites(state, cmd.channel, cmd.level, cmd.force)
        is SeatCommand.Preset -> {
            val (h, v) = SeatLevels.exclusive(cmd.heat, cmd.vent)
            if (h > 0) {
                listOf(SeatWrite(SeatChannel.VENT, v), SeatWrite(SeatChannel.HEAT, h))
            } else {
                listOf(SeatWrite(SeatChannel.HEAT, h), SeatWrite(SeatChannel.VENT, v))
            }
        }
    }

    private fun channelWrites(
        state: SeatChannelState,
        channel: SeatChannel,
        next: Int,
        force: Boolean
    ): List<SeatWrite> {
        val v = next.coerceIn(0, SeatPresets.MAX_LEVEL)
        val opposite = other(channel)
        val sendMain = force || SeatLevels.shouldSend(v, level(state, channel), known(state, channel))
        val sendOff = v > 0 &&
            (force || SeatLevels.shouldSend(0, level(state, opposite), known(state, opposite)))
        return listOfNotNull(
            if (sendOff) SeatWrite(opposite, 0) else null,
            if (sendMain) SeatWrite(channel, v) else null
        )
    }

    /** Что показать сразу после постановки в работу: цели всех записей, known = true. */
    fun optimistic(state: SeatChannelState, writes: List<SeatWrite>): SeatChannelState =
        writes.fold(state) { s, w -> put(s, w.channel, w.level.coerceIn(0, SeatPresets.MAX_LEVEL), true) }

    /**
     * Состояние после отправки, по каждому каналу отдельно:
     *  - запись прошла → целевой уровень, known = true;
     *  - запись упала → уровень цели, но known = false (не утверждаем ни старое, ни новое:
     *    ack мог потеряться уже после записи);
     *  - запись не отправлялась → значение канала из [before].
     * Канал трогаем, только если в [current] он всё ещё равен оптимистичному: более
     * новую команду старым откатом не перетираем.
     */
    fun applyResult(
        current: SeatChannelState,
        before: SeatChannelState,
        optimistic: SeatChannelState,
        results: List<Pair<SeatWrite, SeatWriteStatus>>
    ): SeatChannelState {
        var out = current
        // По последней записи канала (в плане каждый канал встречается не больше раза).
        val byChannel = results.associateBy({ it.first.channel }, { it })
        for ((channel, r) in byChannel) {
            val untouched = level(current, channel) == level(optimistic, channel) &&
                known(current, channel) == known(optimistic, channel)
            if (!untouched) continue
            val (w, status) = r
            val lvl = w.level.coerceIn(0, SeatPresets.MAX_LEVEL)
            out = when (status) {
                SeatWriteStatus.OK -> put(out, channel, lvl, true)
                SeatWriteStatus.FAILED -> put(out, channel, lvl, false)
                SeatWriteStatus.SKIPPED -> put(out, channel, level(before, channel), known(before, channel))
            }
        }
        return out
    }

    /** Подпись итога для карточки. */
    fun message(what: String, results: List<Pair<SeatWrite, SeatWriteStatus>>, firstError: String?): String {
        val ok = results.count { it.second == SeatWriteStatus.OK }
        return when {
            firstError == null -> "$what: записано"
            ok == 0 -> "$what: $firstError"
            else -> "$what: частично ($firstError)"
        }
    }
}

/**
 * Исполнитель команд сидений: **одна команда за раз** на весь процесс. План
 * считается от свежего состояния уже под замком, строки уходят строго по порядку
 * плана, итог применяется по каждому каналу ([SeatPlanner.applyResult]).
 *
 * Mutex kotlinx честный (FIFO), поэтому две быстрые команды из разных карточек
 * или сценария не перемешивают строки (`vent0, heat0, vent2, heat3` невозможно).
 * После первой упавшей записи остальные не шлются: иначе при не погашенном
 * встречном канале включились бы оба.
 */
class SeatCommandRunner(
    private val send: (String) -> SeatReply,
    private val read: (String) -> SeatChannelState = SeatLevelsRuntime::state,
    private val write: (String, SeatChannelState) -> Unit = SeatLevelsRuntime::set,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String) -> Unit = {},
    /**
     * Удержание оптимистичного состояния от синхронизации со статусом машины:
     * `true` — запись началась, `false` — закончилась (дальше ещё [SeatStatusSync.HOLD_MS]).
     */
    private val hold: (String, Boolean) -> Unit = SeatStatusSync::hold
) {
    private val mutex = Mutex()

    suspend fun run(cmd: SeatCommand): SeatRunResult = mutex.withLock {
        val key = cmd.zone.name
        val before = read(key)
        val writes = SeatPlanner.writes(before, cmd)
        if (writes.isEmpty()) return@withLock SeatRunResult(true, null)
        val optimistic = SeatPlanner.optimistic(before, writes)
        // Удержание — до оптимистичной записи: синхронизация не откатит её старым статусом.
        hold(key, true)
        try {
            runWrites(cmd, key, before, optimistic, writes)
        } finally {
            hold(key, false)
        }
    }

    private suspend fun runWrites(
        cmd: SeatCommand,
        key: String,
        before: SeatChannelState,
        optimistic: SeatChannelState,
        writes: List<SeatWrite>
    ): SeatRunResult {
        write(key, optimistic)

        val results = ArrayList<Pair<SeatWrite, SeatWriteStatus>>(writes.size)
        val lines = ArrayList<String>(writes.size)
        var firstError: String? = null
        withContext(io) {
            for (w in writes) {
                if (firstError != null) {
                    results += w to SeatWriteStatus.SKIPPED
                    continue
                }
                val line = cmd.zone.line(w.channel, w.level)
                lines += line
                val r = runCatching { send(line) }
                    .getOrElse { SeatReply(false, it.message ?: "нет связи с демоном") }
                if (r.ok) {
                    results += w to SeatWriteStatus.OK
                } else {
                    results += w to SeatWriteStatus.FAILED
                    firstError = r.detail
                    log("Сиденье: $line — ${r.detail}")
                }
            }
        }
        write(key, SeatPlanner.applyResult(read(key), before, optimistic, results))
        return SeatRunResult(firstError == null, SeatPlanner.message(cmd.what, results, firstError), lines)
    }
}

/**
 * Общий на процесс вход команд сидений: карточки водителя/пассажира/задних и
 * общая карточка 4 сидений, а также сценарии ходят через один [SeatCommandRunner].
 *
 * Отправка живёт в scope процесса, а не композиции: удалённая/ушедшая с экрана
 * карточка не оставляет оптимистичное состояние навсегда — итог применится.
 */
object SeatCommands {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var runner: SeatCommandRunner? = null

    fun runner(ctx: Context): SeatCommandRunner = runner ?: synchronized(this) {
        runner ?: run {
            val app = ctx.applicationContext
            SeatCommandRunner(
                send = { line ->
                    val r = com.evolute.evodeck.core.climate.HvacDaemon.shared(app).send(line)
                    SeatReply(r.ok, r.detail)
                },
                log = Journal::line
            ).also { runner = it }
        }
    }

    /**
     * Поставить команду в очередь из UI. `UNDISPATCHED` — до первой приостановки
     * код идёт в потоке вызова, поэтому место в честной очереди mutex занимается в
     * порядке тапов. [onDone] вызывается в главном потоке (если есть сообщение).
     */
    fun submit(ctx: Context, cmd: SeatCommand, onDone: (String) -> Unit = {}) {
        val r = runner(ctx)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = r.run(cmd)
            val msg = result.message ?: return@launch
            runCatching { withContext(Dispatchers.Main) { onDone(msg) } }
        }
    }
}
