package com.evolute.evodeck.core.climate

import android.content.Context
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.AdbRootPolicy
import com.evolute.evodeck.core.SelinuxWindow
import com.evolute.evodeck.core.StagedDex
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.EvoDex
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.compat.CarIds
import com.evolute.evodeck.core.compat.WriteGate
import com.evolute.evodeck.core.learn.LearnedCommands
import com.evolute.evodeck.core.learn.LearnedRoute
import com.evolute.evodeck.core.learn.LearnedSend
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/** Политика повторов клиента демона (чистая, JVM-тесты). */
internal object HvacDaemonPolicy {
    /** Неудачная (ADB недоступен) проверка версии повторяется не чаще этого. */
    const val VERSION_RETRY_MS = 60_000L

    /** `setenforce 0` на время запуска — один раз за процесс, не на каждое нажатие. */
    private val permissiveTried = AtomicBoolean(false)

    fun shouldCheckVersion(checked: Boolean, lastAttemptAt: Long, now: Long): Boolean =
        !checked && (lastAttemptAt == 0L || now - lastAttemptAt !in 0 until VERSION_RETRY_MS)

    /** true — этому вызову разрешено попробовать permissive (первый раз за процесс). */
    fun claimPermissiveRetry(): Boolean = permissiveTried.compareAndSet(false, true)

    /** Окно SELinux не открылось — разрешаем попытку позже (не сжигаем лимит). */
    fun releasePermissiveRetry() {
        permissiveTried.set(false)
    }

    enum class Warmup { START, WAIT, SKIP }

    /** Раскладку при старте ещё проверяют (таблица имён — секунды, первый запуск на прошивке — до минуты). */
    const val WARMUP_POLL_MS = 5_000L
    const val WARMUP_WAIT_MS = 180_000L

    /** Демон нужен только для записи: запись закрыта — не нужен и он, и окно Permissive ради него. */
    fun warmup(refusal: String?, waitedMs: Long): Warmup = when {
        refusal == null -> Warmup.START
        refusal == WriteGate.UNKNOWN && waitedMs < WARMUP_WAIT_MS -> Warmup.WAIT
        else -> Warmup.SKIP
    }

    private val blockedLogged = java.util.concurrent.atomic.AtomicReference<String?>(null)

    /** true — эту причину отказа в журнал ещё не писали. */
    fun claimBlockedLog(reason: String): Boolean = blockedLogged.getAndSet(reason) != reason

    /** Фоновый прогрев демона при старте UI — один раз за процесс. */
    private val warmupClaimed = AtomicBoolean(false)

    /** true — этому вызову разрешено выполнить прогрев (первый раз за процесс). */
    fun claimWarmup(): Boolean = warmupClaimed.compareAndSet(false, true)

    internal fun resetForTest() {
        permissiveTried.set(false)
        warmupClaimed.set(false)
        blockedLogged.set(null)
    }
}

/**
 * Следы прежнего демона. `hvacd.version` и `hvacd.state` лежат в /data и переживают перезагрузку, а сам демон — нет: 26.12.2026 на 260717
 * версия 8 и `fan=…` от 24.12 остались без процесса. Верить этим файлам можно, только пока жив тот, кто их написал.
 */
internal object HvacLeftovers {
    /** `[D]` — чтобы не найти командную строку самого shell. */
    private const val ALIVE = "grep -qsa 'EvoHvac[D]aemon' /proc/[0-9]*/cmdline 2>/dev/null"

    data class Found(val version: String, val alive: Boolean)

    enum class Verdict {
        /** Нужная версия работает. */
        OK,
        /** Работает другая версия: остановить. */
        OLD,
        /** Процесса нет, есть только файлы или нет ничего. */
        DEAD
    }

    fun probeCommand(): String = "cat ${HvacDaemon.VERSION} 2>/dev/null; echo; if $ALIVE; then echo HVACD_UP; else echo HVACD_NONE; fi"

    /** null — ответ оборван: не решаем. */
    fun parse(output: String): Found? {
        val lines = output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val alive = when (lines.lastOrNull()) {
            "HVACD_UP" -> true
            "HVACD_NONE" -> false
            else -> return null
        }
        return Found(lines.dropLast(1).firstOrNull().orEmpty(), alive)
    }

    fun verdict(f: Found): Verdict = when {
        !f.alive -> Verdict.DEAD
        f.version == HvacDaemon.DAEMON_VERSION -> Verdict.OK
        else -> Verdict.OLD
    }

    /** Уровень вентилятора из файла — только при живом демоне. */
    fun stateCommand(): String = "if $ALIVE; then cat ${CarPropTransport.STATE} 2>/dev/null; fi"

    /** Убрать файлы умершего: демон, поднявшийся за это время, свои сохранит. Токен, журнал и pid (на нём замок) не трогаем. */
    fun cleanCommand(): String = "if $ALIVE; then :; else rm -f ${HvacDaemon.VERSION} ${CarPropTransport.STATE}; fi; true"

    /** SIGTERM: выход у демона сам отпускает нажатую клавишу. */
    fun stopCommand(): String =
        "pkill -f '[E]voHvacDaemon' 2>/dev/null; " +
            "for p in /proc/[0-9]*; do grep -qsa 'EvoHvac[D]aemon' \"\$p/cmdline\" 2>/dev/null " +
            "&& kill \"\${p##*/}\" 2>/dev/null; done; sleep 0.8; true"
}

/**
 * Разбор состояния, которое публикует демон климата (`hvacd.state`, например `fan=5`).
 * Уровень вентилятора — в единицах UI (1…9), а не в сырых 0…8.
 */
internal object HvacState {
    fun fan(text: String?): Int? = text
        ?.lineSequence()
        ?.map { it.trim() }
        ?.firstOrNull { it.startsWith("fan=") }
        ?.substringAfter("fan=")
        ?.toIntOrNull()
}

/**
 * Разбор ответов демона по TCP (чистые функции для тестов).
 * Формат: `OK <ms>`, `FAN <n>` (n = -1 — уровень неизвестен), `ERR <текст>`.
 */
internal object HvacWire {
    fun ok(reply: String?): Boolean = reply?.startsWith("OK") == true

    fun error(reply: String?): String? =
        reply?.takeIf { it.startsWith("ERR") }?.removePrefix("ERR")?.trim()

    /**
     * Объявить демону номер (`b`). После перезапуска CarService демон держит мёртвый binder, а `b` его не переоткрывает: выученные
     * команды отказывали бы до первого обычного чтения. Поэтому один раз делаем такое чтение ([wake]) и объявляем снова.
     */
    fun declare(line: String, send: (String) -> HvacDaemonClient.Reply, wake: () -> Unit): HvacDaemonClient.Reply {
        val r = send(line)
        if (r.ok || !r.detail.contains("DeadObject")) return r
        wake()
        return send(line)
    }

    fun fan(reply: String?): Int? = reply
        ?.takeIf { it.startsWith("FAN ") }
        ?.removePrefix("FAN ")
        ?.trim()
        ?.toIntOrNull()
        ?.takeIf { it > 0 }

    /** Ответ на `a`: 1 — AUTO включён, 0 — выключен. */
    fun auto(reply: String?): Int? = reply
        ?.takeIf { it.startsWith("AUTO ") }
        ?.removePrefix("AUTO ")
        ?.trim()
        ?.toIntOrNull()
}

/**
 * Один разделяемый экземпляр на процесс (по образцу `ClimateRuntime`). Вынесено
 * отдельным классом, чтобы правило «создать один раз / закрыть один раз» проверялось
 * unit-тестом без Android `Context`.
 */
internal class SharedInstance<T : Any> {
    @Volatile
    private var value: T? = null

    @Synchronized
    fun get(factory: () -> T): T = value ?: factory().also { value = it }

    /** Закрывает текущий экземпляр и очищает ссылку; повторный close — no-op. */
    @Synchronized
    fun close(close: (T) -> Unit) {
        val v = value ?: return
        value = null
        close(v)
    }

    @Synchronized
    fun peek(): T? = value
}

/**
 * Фабрика общего клиента демона климата ([EvoHvacDaemon] из `native/src`).
 *
 * Клиент один на процесс: карточка и сценарии не создают новую ADB-сессию на каждое
 * действие (раньше `AndroidActionSink` делал `HvacDaemon(ctx)` в каждом вызове).
 * [close] освобождает TCP/ADB; при следующем обращении клиент создастся заново.
 */
internal object HvacDaemon {
    private val holder = SharedInstance<HvacDaemonClient>()

    fun shared(ctx: Context): HvacDaemonClient =
        holder.get { HvacDaemonClient(ctx.applicationContext) }

    fun close() = holder.close { it.close() }

    /** Текущий экземпляр, если уже создан (диагностика/тесты). */
    internal fun current(): HvacDaemonClient? = holder.peek()

    /**
     * Фоновый прогрев после ребута: без него демон поднимался только по первой
     * команде климата, и карточка до этого выглядела недоступной. Вызывать НЕ из
     * main-потока. Один раз за процесс; любые ошибки глушатся. Пока запись закрыта ([WriteGate]), не запускает.
     */
    suspend fun warmup(ctx: Context) {
        var waited = 0L
        while (true) {
            val refusal = WriteGate.refusal()
            when (HvacDaemonPolicy.warmup(refusal, waited)) {
                HvacDaemonPolicy.Warmup.START -> break
                HvacDaemonPolicy.Warmup.SKIP -> {
                    noteBlocked(refusal.orEmpty())
                    runCatching { shared(ctx).sweepOld() }
                    return
                }
                HvacDaemonPolicy.Warmup.WAIT -> {
                    kotlinx.coroutines.delay(HvacDaemonPolicy.WARMUP_POLL_MS)
                    waited += HvacDaemonPolicy.WARMUP_POLL_MS
                }
            }
        }
        if (!HvacDaemonPolicy.claimWarmup()) return
        val ok = runCatching { shared(ctx).ensureRunning() }.getOrDefault(false)
        Journal.line("Климат: прогрев демона — ${if (ok) "готов" else "недоступен"}")
    }

    internal fun noteBlocked(reason: String) {
        if (HvacDaemonPolicy.claimBlockedLog(reason))
            Journal.line("Климат: демон команд не нужен и не запущен, окно SELinux не открывалось; показ климата идёт из потока машины. Запись закрыта: $reason")
    }

    /**
     * Команда запуска демона. `umask 077` — чтобы FIFO/токен/лог/состояние, созданные
     * демоном, не оказались world-writable. `setenforce` здесь нет: глобальный
     * permissive не оставляем (см. [HvacDaemonClient.permissiveRetry]).
     */
    fun launchCommand(detach: String): String =
        "umask 077; mkdir -p $DIR; " +
            "export CLASSPATH=$DEX; " +
            "$detach app_process /system/bin EvoHvacDaemon </dev/null >/dev/null 2>&1 &"

    /** Сузить права файлов демона: клиент работает от того же uid shell/root. */
    fun hardenCommand(): String =
        "chmod 600 ${CarPropTransport.FIFO} ${CarPropTransport.STATE} $TOKEN $LOG 2>/dev/null"

    const val DIR = "/data/local/tmp/evodeck"
    const val DEX = "$DIR/agents/evo.dex"
    const val LOG = "$DIR/hvacd.log"
    const val TOKEN = "$DIR/hvac.token"
    const val VERSION = "$DIR/hvacd.version"
    /** Должно совпадать с `EvoHvacDaemon.DAEMON_VERSION`. */
    const val DAEMON_VERSION = "9"

    /** Ожидание чужого короткого Permissive-окна (cover/bardim) перед своим окном. */
    const val PERMISSIVE_WAIT_TRIES = 12
    const val PERMISSIVE_WAIT_MS = 200L

    /** TCP-порт демона на loopback; должен совпадать с `EvoHvacDaemon.PORT`. */
    const val PORT = 47654
}

/**
 * Клиент постоянного демона климата ([EvoHvacDaemon] из `native/src`).
 *
 * Канал — **TCP на loopback** (127.0.0.1:47654), одна строка на команду, перед
 * командами — `AUTH <токен>` (файл `hvac.token`, 0600 root; читается через ADB один
 * раз). Это главный путь: нажатие кнопки — миллисекунды вместо `adb shell`
 * (~0.3–0.5 с), поэтому карточка отвечает так же быстро, как штатная панель.
 * FIFO и `adb shell` остались запасными.
 *
 * Протокол: `s …` — прямая запись, `p <id> <hold>` — нажатие с паузой (держит
 * демон), `g` — уровень вентилятора. Ответ — `OK <ms>`, `FAN <n>` или `ERR …`.
 *
 * Потерянный ответ на `p` **не повторяется**: демон мог уже нажать клавишу, и
 * повтор превратился бы в двойное переключение AUTO/A-C/обдува. Прямые записи
 * (`s`) идемпотентны и повторяются один раз.
 */
internal class HvacDaemonClient(private val ctx: Context) {

    data class Reply(val ok: Boolean, val detail: String)

    /** Результат обмена по TCP: ответ, «не отправлено» или «отправлено без ответа». */
    private sealed class Wire {
        data class Reply(val text: String) : Wire()
        object NotSent : Wire()
        object Lost : Wire()
    }

    private var adb: Adb? = null
    private var staged = false
    /** Почему демон не запускали: `evo.dex` не готов. null — дело не в нём. */
    private var refusal: String? = null
    private var fanLevel: Int? = null
    private var fanAt = 0L

    private var sock: Socket? = null
    private var out: BufferedWriter? = null
    private var inp: BufferedReader? = null
    private var token: String? = null
    private var triedTcpRestart = false
    private var versionChecked = false
    private var versionTriedAt = 0L

    /** Демон читает номер из кода. На 260717 под ним другой сигнал: вместо вентилятора — флаг датчика улицы, всегда «1». */
    private fun foreign(id: String): Boolean = CarIds.current.actual(id) != id

    /**
     * Уровень вентилятора (`0x214004ad` в публикации демона), в единицах UI 1…9.
     * [fresh] — прочитать заново, не доверяя кэшу: шаг вентилятора обязан проверить,
     * что уровень действительно изменился.
     */
    @Synchronized
    fun fanLevel(fresh: Boolean = false): Int? {
        if (foreign(ClimateSignals.BLOWER_RAW)) return null
        val now = System.currentTimeMillis()
        val cached = fanLevel
        if (!fresh && cached != null && now - fanAt < FAN_TTL_MS) return cached
        // Сначала быстрый TCP-опрос датчика уровня (демон отдаёт уже UI-уровень).
        val v = HvacWire.fan((tcp("g") as? Wire.Reply)?.text)
        if (v != null) {
            fanLevel = v
            fanAt = now
            return v
        }
        // TCP недоступен: читаем state-файл через локальный ADB (медленный запасной путь).
        val a = adb() ?: return if (fresh) null else cached
        val text = try {
            a.shell(HvacLeftovers.stateCommand()).output
        } catch (t: Throwable) {
            drop()
            null
        }
        val fileValue = HvacState.fan(text)
        if (fileValue != null) {
            fanLevel = fileValue
            fanAt = now
        } else if (fresh) {
            fanLevel = null
        }
        return if (fresh) fileValue else (fileValue ?: cached)
    }

    /**
     * Убедиться, что демон запущен (для фонового прогрева). Без ADB — сразу false.
     * При неудаче обычного запуска может один раз за процесс открыть короткое окно
     * SELinux ([permissiveRetry]). Работающий демон прежней версии сначала останавливаем: раньше прогрев принимал его за свой.
     */
    @Synchronized
    fun ensureRunning(): Boolean {
        WriteGate.refusal()?.let { HvacDaemon.noteBlocked(it); return false }
        if (versionChecked && tcp("g") is Wire.Reply) return true
        val a = adb() ?: return tcp("g") is Wire.Reply
        if (!versionChecked) probe(a)?.let { found ->
            when (HvacLeftovers.verdict(found)) {
                HvacLeftovers.Verdict.OK -> versionChecked = true
                HvacLeftovers.Verdict.OLD -> stopOld(a, found, "запускаю свой")
                HvacLeftovers.Verdict.DEAD -> clean(a, found)
            }
        }
        if (alive(a)) return true
        // Первый запуск после ребута: в Enforcing демон падает DeadObjectException на
        // CarService, поэтому при неудаче открываем короткое окно setenforce 0 (permissiveRetry).
        if (restart(a, allowPermissive = true)) return true
        drop()
        return false
    }

    /** AUTO включён (1/0); null — канал недоступен. Быстрый TCP-опрос. */
    @Synchronized
    fun autoStatus(): Int? = if (foreign(ClimateSignals.AUTO)) null else HvacWire.auto((tcp("a") as? Wire.Reply)?.text)

    /**
     * Отправляет строку демону; при отсутствии TCP поднимает демон и повторяет. Единственный вход команд карточек, пресетов, руля и
     * сценариев. Номера в [line] — из кода; если для функции действует проверенная выученная команда, уходит она ([sendLearned]).
     */
    fun send(line: String): Reply {
        if (LearnedCommands.checking) return Reply(false, LearnedCommands.CHECKING)
        when (val r = LearnedCommands.route(ctx, line)) {
            is LearnedRoute.Send -> return sendLearned(r.cmd)
            is LearnedRoute.Nothing -> return Reply(true, r.detail)
            is LearnedRoute.Refuse -> return Reply(false, r.why)
            null -> Unit
        }
        WriteGate.refusal()?.let { return Reply(false, it) }
        return exchange(line, press = isPress(line), learned = false)
    }

    /**
     * Команда по выученному номеру: право на неё проверил тот, кто собрал [LearnedSend]. Демон принимает номер, только если он
     * объявлен для этого действия (`b`), а в машине у него тот же тип и доступ «только запись». Запасных путей нет: ни FIFO, ни EvoCar.
     */
    fun sendLearned(cmd: LearnedSend): Reply {
        val r = exchange(cmd.line, press = !cmd.repeatable, learned = true)
        if (r.ok || !r.detail.contains(NOT_BOUND)) return r
        // Демон номера ещё не знает и ничего не сделал: объявляем и шлём один раз снова.
        val b = declare(cmd.bind)
        return if (b.ok) exchange(cmd.line, press = !cmd.repeatable, learned = true) else b
    }

    /** Строка проверки команды до первой записи (`b`, `w`): поднимает демон, если его нет. */
    fun prepare(line: String): Reply = declare(line)

    private fun declare(line: String): Reply =
        HvacWire.declare(line, { exchange(it, press = true, learned = true) }, { synchronized(this) { tcp("g") } })

    /**
     * Строка по уже открытому соединению, без переподключения: пока идёт проверка, обрыв означает, что возврат уже делает сторож
     * демона, и новая команда ему помешала бы.
     */
    @Synchronized
    fun sameLink(line: String): Reply {
        if (out == null) return Reply(false, "связь с демоном оборвалась")
        return when (val w = tcp(line)) {
            is Wire.Reply -> reply(line, w.text)
            else -> Reply(false, "связь с демоном оборвалась")
        }
    }

    @Synchronized
    private fun exchange(line: String, press: Boolean, learned: Boolean): Reply {
        val nowMs = System.currentTimeMillis()
        if (HvacDaemonPolicy.shouldCheckVersion(versionChecked, versionTriedAt, nowMs)) {
            // Флаг ставится только после успешного чтения: при недоступном ADB
            // проверка повторится (не чаще VERSION_RETRY_MS, чтобы не тормозить нажатия).
            versionTriedAt = nowMs
            val a = adb()
            val found = a?.let { probe(it) }
            if (a != null && found != null) {
                versionChecked = true
                when (HvacLeftovers.verdict(found)) {
                    HvacLeftovers.Verdict.OK -> Unit
                    HvacLeftovers.Verdict.OLD ->
                        restartForced(a, "демон версии ${found.version.ifEmpty { "?" }} (нужна ${HvacDaemon.DAEMON_VERSION})")
                    // Останавливать некого: ниже демон поднимется обычным путём.
                    HvacLeftovers.Verdict.DEAD -> clean(a, found)
                }
            }
        }
        when (val w = tcp(line)) {
            is Wire.Reply -> return reply(line, w.text)
            Wire.Lost -> return lost(line, press, learned)
            Wire.NotSent -> Unit
        }

        // TCP недоступен: возможно, демон не запущен. Поднимаем и пробуем снова.
        val first = adb() ?: return Reply(false, "локальный ADB недоступен")
        if (!alive(first) && !restart(first)) {
            drop()
            return Reply(false, refusal ?: "демон климата не поднялся")
        }
        // restart() мог закрыть мёртвое соединение и открыть новое: дальше — только текущее,
        // иначе restartForced/fallback шли бы в закрытый Adb (и rawSend сбрасывал бы новое).
        val a = adb() ?: return Reply(false, "локальный ADB недоступен")
        when (val w = tcp(line)) {
            is Wire.Reply -> return reply(line, w.text)
            Wire.Lost -> return lost(line, press, learned)
            Wire.NotSent -> Unit
        }

        // Живой демон без TCP — старая сборка dex. Перезапускаем один раз за процесс,
        // чтобы команды шли по быстрому каналу, а не через adb shell.
        if (!triedTcpRestart) {
            triedTcpRestart = true
            restartForced(a)
            when (val w = tcp(line)) {
                is Wire.Reply -> return reply(line, w.text)
                Wire.Lost -> return lost(line, press, learned)
                Wire.NotSent -> Unit
            }
        }

        if (learned) return Reply(false, NO_TCP)
        // Совсем без TCP: пишем в FIFO через локальный ADB.
        return fallback(a, line)
    }

    /**
     * Запись закрыта, демон не нужен: остановить работающий прежней версии (пережил обновление EvoDeck) и убрать файлы умершего. Нового не
     * запускает, окна SELinux не открывает, в машину ничего не пишет. Демон нужной версии не трогает: он нужен проверенным командам.
     */
    @Synchronized
    fun sweepOld() {
        val a = adb() ?: return
        val found = probe(a) ?: return
        when (HvacLeftovers.verdict(found)) {
            HvacLeftovers.Verdict.OK -> Unit
            HvacLeftovers.Verdict.OLD -> stopOld(a, found, "запись закрыта, он не нужен")
            HvacLeftovers.Verdict.DEAD -> clean(a, found)
        }
    }

    private fun probe(a: Adb): HvacLeftovers.Found? =
        runCatching { a.shell(HvacLeftovers.probeCommand()).output }.onFailure { drop() }.getOrNull()?.let(HvacLeftovers::parse)

    /** Без `versionChecked`: не остановился — следующая команда проверит версию снова. */
    private fun stopOld(a: Adb, found: HvacLeftovers.Found, why: String) {
        dropTcp()
        val left = runCatching {
            a.shell(HvacLeftovers.stopCommand())
            a.shell(HvacLeftovers.cleanCommand())
            HvacLeftovers.parse(a.shell(HvacLeftovers.probeCommand()).output)
        }.getOrNull()
        val done = when (left?.alive) { false -> "остановлен"; true -> "НЕ остановился"; null -> "останавливаю, ответа нет" }
        Journal.line("Климат: демон прежней версии ${found.version.ifEmpty { "?" }} $done — $why")
    }

    private fun clean(a: Adb, found: HvacLeftovers.Found) {
        runCatching { a.shell(HvacLeftovers.cleanCommand()) }
        if (found.version.isNotEmpty())
            Journal.line("Климат: убраны файлы прежнего демона (версия ${found.version}), процесса нет")
    }

    /** Освободить TCP/ADB (общий экземпляр живёт до [HvacDaemon.close]). */
    @Synchronized
    fun close() {
        dropTcp()
        drop()
    }

    // ------------------------------------------------------------------

    private fun isPress(line: String): Boolean = line.trimStart().startsWith("p ")

    /** Ответ потерян после отправки. Нажатие не повторяем, запись идемпотентна. */
    private fun lost(line: String, press: Boolean, learned: Boolean): Reply {
        if (press) return Reply(false, "нет подтверждения нажатия; повтор не выполнялся")
        val a = adb() ?: return Reply(false, "нет подтверждения записи")
        return when (val again = tcp(line)) {
            is Wire.Reply -> reply(line, again.text)
            else -> if (learned) Reply(false, NO_TCP) else fallback(a, line)
        }
    }

    private fun fallback(a: Adb, line: String): Reply =
        rawSend(a, line) ?: Reply(false, "демон климата не принял команду")

    private fun reply(line: String, response: String): Reply = when {
        HvacWire.ok(response) -> Reply(true, "hvacd $line")
        HvacWire.error(response) != null -> Reply(false, HvacWire.error(response)!!)
        else -> Reply(false, response)
    }

    /** Отправляет строку по TCP; различает «не отправлено» и «потерян ответ». */
    private fun tcp(line: String): Wire {
        try {
            if (out == null || inp == null) {
                if (!openTcp()) return Wire.NotSent
            }
            out!!.write(line)
            out!!.newLine()
            out!!.flush()
        } catch (t: Throwable) {
            dropTcp()
            return Wire.NotSent
        }
        return try {
            val r = inp!!.readLine()
            if (r == null) {
                dropTcp()
                Wire.Lost
            } else {
                Wire.Reply(r)
            }
        } catch (t: Throwable) {
            dropTcp()
            Wire.Lost
        }
    }

    private fun openTcp(): Boolean {
        val tok = token ?: loadToken() ?: return false
        return try {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(
                InetSocketAddress(InetAddress.getByName("127.0.0.1"), HvacDaemon.PORT),
                CONNECT_TIMEOUT_MS
            )
            s.soTimeout = TCP_TIMEOUT_MS
            val o = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
            val i = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            // Аутентификация: без неё демон отвечает ERR и закрывает соединение.
            o.write("AUTH $tok")
            o.newLine()
            o.flush()
            val hello = i.readLine()
            if (hello == null || !hello.startsWith("OK")) {
                runCatching { i.close() }
                runCatching { o.close() }
                runCatching { s.close() }
                token = null
                return false
            }
            sock = s
            out = o
            inp = i
            token = tok
            true
        } catch (t: Throwable) {
            dropTcp()
            false
        }
    }

    /** Токен демона: 0600 root, поэтому читаем через локальный ADB и кэшируем. */
    private fun loadToken(): String? {
        val a = adb() ?: return null
        return runCatching {
            a.shell("cat ${HvacDaemon.TOKEN} 2>/dev/null").output.trim()
        }.getOrNull()?.takeIf { it.length in 8..128 && it.all(Char::isLetterOrDigit) }
    }

    private fun dropTcp() {
        runCatching { inp?.close() }
        runCatching { out?.close() }
        runCatching { sock?.close() }
        inp = null
        out = null
        sock = null
    }

    /** true — демон ответил по TCP или виден в /proc с FIFO. */
    private fun alive(a: Adb): Boolean {
        if (tcp("g") is Wire.Reply) return true
        return try {
            // В `ps -A` имя процесса — app_process64, а не класс. Шаблон с [D] не
            // совпадает с командной строкой самого shell/grep (self-match).
            a.shell(
                "grep -qsa 'EvoHvac[D]aemon' /proc/[0-9]*/cmdline 2>/dev/null " +
                    "&& [ -p ${CarPropTransport.FIFO} ] && echo up || echo down"
            ).output.trim() == "up"
        } catch (t: Throwable) {
            false
        }
    }

    /** null — демон не ответил (нет pid, нет FIFO или порвался ADB). */
    private fun rawSend(a: Adb, line: String): Reply? {
        val safe = line.replace("\\", "").replace("'", "")
        val cmd = "if grep -qsa 'EvoHvac[D]aemon' /proc/[0-9]*/cmdline 2>/dev/null " +
            "&& [ -p ${CarPropTransport.FIFO} ]; then " +
            "printf '%s\\n' '$safe' > ${CarPropTransport.FIFO} && echo HVACD_OK; else echo HVACD_DOWN; fi"
        val out = try {
            a.shell(cmd).output
        } catch (t: Throwable) {
            drop()
            return null
        }
        return if (out.contains("HVACD_OK")) Reply(true, "hvacd $line") else null
    }

    private fun restart(first: Adb, allowPermissive: Boolean = true): Boolean {
        stageOnce()
        refusal = null
        if (alive(first)) {
            harden(first)
            return true
        }
        val a = readyToLaunch(first) ?: return false
        Journal.line("Климат: демон не найден, запускаю EvoHvacDaemon")
        if (launchAndWait(a, "setsid")) return true
        // Окно 2 с: первый запуск мог подняться на самой границе ожидания. Проверяем
        // ещё раз перед nohup, чтобы не поднять второй демон.
        if (alive(a)) {
            harden(a)
            return true
        }
        // На части прошивок toybox без setsid — хватает nohup.
        if (launchAndWait(a, "nohup")) return true
        if (alive(a)) {
            harden(a)
            return true
        }
        // Кэшированное ADB-соединение могло умереть (долгий простой, обрыв adbd, сбой
        // после сна): shell тогда молча не выполняет launch. Переподключаемся один раз.
        if (enforce(a) == null) {
            drop()
            val fresh = adb() ?: return false
            Journal.line("Климат: ADB-соединение не отвечает — переподключился, повторяю запуск")
            if (launchAndWait(fresh, "setsid")) return true
            if (alive(fresh)) {
                harden(fresh)
                return true
            }
            return allowPermissive && permissiveRetry(fresh)
        }
        return allowPermissive && permissiveRetry(a)
    }

    /**
     * Перезапуск старого демона без TCP: SIGTERM (shutdown hook отпустит нажатую
     * клавишу), затем свежий dex. Один раз за процесс — см. [triedTcpRestart].
     */
    private fun restartForced(first: Adb, why: String = "демон без TCP") {
        Journal.line("Климат: $why, перезапускаю")
        runCatching {
            first.shell(HvacLeftovers.stopCommand())
            first.shell(HvacLeftovers.cleanCommand())
        }
        dropTcp()
        stageOnce()
        val a = readyToLaunch(first) ?: return
        if (launchAndWait(a, "setsid")) return
        if (launchAndWait(a, "nohup")) return
        // Демон стартует из su-домена, а в Enforcing binder к car_service режется:
        // короткое окно setenforce 0 только на запуск (Enforcing вернёт SelinuxWindow).
        val window = SelinuxWindow.open(ctx, "Климат", START_WAIT_MS + 1_000L) ?: return
        try {
            if (!launchAndWait(a, "setsid")) launchAndWait(a, "nohup")
        } finally {
            window.close("перезапуск демона")
        }
    }

    /**
     * Демону может мешать SELinux. Пробуем `setenforce 0` только если он включён и
     * демон не поднялся обычным путём, и сразу возвращаем прежний режим: глобальный
     * permissive не оставляем.
     *
     * Не больше одного раза за процесс ([HvacDaemonPolicy.claimPermissiveRetry]):
     * раньше каждое неудачное нажатие снова переключало SELinux.
     */
    private fun permissiveRetry(a: Adb): Boolean {
        // Claim до чтения режима: иначе параллельный вызов мог уже взять claim и открыть
        // окно, а мы бы его сбросили в ветке mode != Enforcing.
        if (!HvacDaemonPolicy.claimPermissiveRetry()) return false
        var mode = enforce(a)
        // Короткое окно Permissive мог открыть другой хук (cover/bardim) в тот же момент;
        // не считаем его «окно не нужно», а ждём возврата Enforcing.
        var waited = 0
        while (mode == "Permissive" && waited < HvacDaemon.PERMISSIVE_WAIT_TRIES) {
            try { Thread.sleep(HvacDaemon.PERMISSIVE_WAIT_MS) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
            waited++
            mode = enforce(a)
        }
        if (mode != "Enforcing") {
            Journal.line("Климат: окно SELinux не нужно или режим не прочитан (режим=${mode ?: "?"})")
            HvacDaemonPolicy.releasePermissiveRetry()
            return false
        }
        Journal.line(
            "Климат: при Enforcing демон не поднялся (${AdbRootPolicy.summary(AdbRootPolicy.lastProps)}), " +
                "пробую окно setenforce 0 на время запуска"
        )
        // Окно на отдельном соединении; Enforcing возвращается в finally или по таймеру.
        val window = SelinuxWindow.open(ctx, "Климат", START_WAIT_MS + 1_000L)
        if (window == null) {
            HvacDaemonPolicy.releasePermissiveRetry()
            Journal.line("Климат: окно SELinux не открылось — повторю позже")
            return false
        }
        var ok = false
        try {
            ok = launchAndWait(a, "setsid")
            if (!ok && alive(a)) {
                harden(a)
                ok = true
            }
        } finally {
            window.close(if (ok) "демон поднят" else "демон не поднялся")
        }
        Journal.line(
            "Климат: демон при окне SELinux " + if (ok) {
                "поднят; если команды после возврата Enforcing не проходят — SELinux режет каждый binder-вызов"
            } else {
                "не поднялся — дело не в SELinux (или окно не помогло)"
            }
        )
        return ok
    }

    /**
     * Соединение, по которому демон можно запускать: копия `evo.dex` проверена или восстановлена. null — нельзя, причина в [refusal] и
     * журнале; окно SELinux тогда не открываем — без файла оно не поможет.
     */
    private fun readyToLaunch(first: Adb): Adb? {
        var a = first
        val why = try {
            StagedDex.prepare(ctx, a, StagedDex.AGENTS)
        } catch (t: Throwable) {
            // Кэшированное соединение могло умереть за долгий простой: одно новое, прежде чем отказать.
            drop()
            a = adb() ?: return null
            runCatching { StagedDex.prepare(ctx, a, StagedDex.AGENTS) }.getOrElse { "ADB не ответил: ${it.message ?: it.javaClass.simpleName}" }
        }
        refusal = why?.let { EvoDex.refused("демон климата", it) }
        EvoDex.refusals.note("Климат", refusal)
        return a.takeIf { why == null }
    }

    private fun launchAndWait(a: Adb, detach: String): Boolean {
        launch(a, detach)
        if (!await(a, START_WAIT_MS)) return false
        harden(a)
        return true
    }

    private fun launch(a: Adb, detach: String) {
        runCatching { a.shell(HvacDaemon.launchCommand(detach)) }
    }

    /** FIFO/токен/лог/состояние — только для uid (shell/root). */
    private fun harden(a: Adb) {
        runCatching { a.shell(HvacDaemon.hardenCommand()) }
    }

    private fun enforce(a: Adb): String? = try {
        a.shell("getenforce 2>/dev/null").output.trim().takeIf { it.isNotEmpty() }
    } catch (t: Throwable) {
        null
    }

    private fun await(a: Adb, ms: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        var seenAlive = false
        var checkedAt = System.currentTimeMillis()
        while (System.currentTimeMillis() < end) {
            // Ждём именно ответа TCP: при Enforcing демон печатает «token ready» и сразу
            // падает DeadObjectException на CarService, но FIFO/процесс ещё мгновение
            // существуют — старый alive() успевал вернуть true и restart() не доходил
            // до окна SELinux (20.12.2026: «демон не найден» каждые 4–5 с без окна).
            if (tcp("g") is Wire.Reply) return true
            val now = System.currentTimeMillis()
            if (now - checkedAt >= 250) {
                checkedAt = now
                val up = alive(a)
                if (up) {
                    seenAlive = true
                } else if (seenAlive) {
                    // Процесс был жив и умер (DeadObjectException) — не ждём полный таймаут.
                    return false
                }
            }
            try {
                Thread.sleep(100)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return tcp("g") is Wire.Reply
    }

    /**
     * evo.dex раскладывает [AdbShell.stage]; вызываем один раз, чтобы демон стартовал
     * из свежего dex, а не из копии прошлой версии APK. Не вышло — решает [readyToLaunch] по самому файлу. Срок короткий (6 с), а не
     * дефолтные 120 с ADB: staging — фоновая операция и не должен вешать вызов.
     */
    private fun stageOnce() {
        if (staged) return
        staged = runCatching {
            AdbShell(ctx).let { f ->
                try {
                    f.shell(Deadline.after(STAGE_TIMEOUT_MS), "true")
                } finally {
                    runCatching { f.close() }
                }
            }
        }.isSuccess
    }

    private fun adb(): Adb? {
        adb?.let { return it }
        return try {
            Adb(ctx, socketTimeout = SHELL_TIMEOUT_MS, connectTimeout = CONNECT_TIMEOUT_MS)
                .also { it.connect() }
                // adbd от shell не запустит демон: один раз за процесс (политика
                // AdbRootPolicy) просим root; подтверждённый root — без лишних команд.
                .also { runCatching { it.ensureRoot(Deadline.after(ROOT_BUDGET_MS)) } }
                .also { adb = it }
        } catch (t: Throwable) {
            null
        }
    }

    private fun drop() {
        adb?.let { runCatching { it.close() } }
        adb = null
    }

    private companion object {
        /** Начало ответа демона на команду, чей номер ему не объявлен. */
        const val NOT_BOUND = "not bound"
        const val NO_TCP = "демон климата не отвечает, команда по выученному номеру не отправлена"

        /** Короткий таймаут: без читателя открытие FIFO на запись блокируется. */
        const val SHELL_TIMEOUT_MS = 4_000
        const val CONNECT_TIMEOUT_MS = 4_000

        /** Ответ приходит после выполнения: нажатие AUTO/A-C держит ключ до 1 с. */
        const val TCP_TIMEOUT_MS = 6_000

        /** Сколько ждать появления демона/pid после старта. */
        const val START_WAIT_MS = 2_000L

        /** Кэш уровня вентилятора: серия нажатий не делает опрос на каждое. */
        const val FAN_TTL_MS = 5_000L

        /** Срок раскладки ассетов перед запуском демона. */
        const val STAGE_TIMEOUT_MS = 6_000L

        /** Срок перезапуска adbd от root при первом подключении (см. Adb.ensureRoot). */
        const val ROOT_BUDGET_MS = 8_000L
    }
}
