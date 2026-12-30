package com.evolute.evodeck.core

import android.content.Context
import dadb.AdbKeyPair
import dadb.AdbShellStream
import dadb.Dadb
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

data class ShellResult(val exitCode: Int, val output: String)

class Adb(
    private val ctx: Context,
    private val socketTimeout: Int = 120_000,
    private val connectTimeout: Int = 8_000
) : Closeable {

    /** Видимость между потоками: сессию делят корутины Dashboard и фоновые клиенты. */
    @Volatile
    private var dadb: Dadb? = null

    /** [restarts] на момент connect(): перезапуск adbd другим потоком рвёт эту сессию. */
    @Volatile
    private var generation = 0

    @Synchronized
    fun connect() {
        close()
        generation = restarts.get()
        try {
            dadb = Dadb.create(HOST, PORT, key(), connectTimeout, socketTimeout)
        } catch (t: Throwable) {
            // Соединение не вышло: подтверждённый ранее root мог пропасть вместе с adbd.
            forgetRoot()
            throw t
        }
    }

    private fun key(): AdbKeyPair {
        cachedKey?.let { return it }
        val dir = File(ctx.filesDir, "adb-keys").apply { mkdirs() }
        val priv = File(dir, "adbkey")
        val pub = File(dir, "adbkey.pub")
        if (!priv.exists()) AdbKeyPair.generate(priv, pub)
        val kp = AdbKeyPair.read(priv, pub)
        cachedKey = kp
        return kp
    }

    /** uid процесса adbd (`id -u`); null — не удалось узнать. */
    fun uid(): Int? = try {
        AdbRootPolicy.parseUid(shell("id -u").output)
    } catch (_: Throwable) {
        null
    }

    /**
     * Запрос `root:` (как `adb root` / `Dadb.root()`) по отдельному короткому соединению.
     * Проверено по байткоду dadb 1.2.10: `Dadb.root()` = `restartAdb(this, "root:")`
     * (`open("root:")` + чтение байтов до `\n`), затем `waitRootOrClose` крутит
     * `getprop service.adb.root` без паузы и предела — поэтому его не зовём. Ответ —
     * первая строка adbd; при RESTARTING adbd перезапускается, и ВСЕ сессии к нему рвутся.
     * Пустая строка — adbd закрыл поток без ответа (или сокет оборвался при перезапуске).
     */
    fun requestRoot(): Pair<AdbRootPolicy.Reply, String> {
        val temp = Dadb.create(HOST, PORT, key(), ROOT_CONNECT_MS, ROOT_SOCKET_MS)
        try {
            val line = temp.open("root:").use { s ->
                runCatching { s.source.readUtf8Line() }.getOrNull().orEmpty().trim()
            }
            return AdbRootPolicy.parseReply(line) to line
        } finally {
            runCatching { temp.close() }
        }
    }

    /** `id -u` по отдельному короткому соединению; null — adbd ещё не ответил. */
    private fun probeUid(): Int? {
        val temp = try {
            Dadb.create(HOST, PORT, key(), ROOT_CONNECT_MS, ROOT_SOCKET_MS)
        } catch (_: Throwable) {
            return null
        }
        return try {
            AdbRootPolicy.parseUid(temp.shell("id -u").output)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { temp.close() }
        }
    }

    /**
     * Гарантировать root-adbd, если это возможно: `id -u` == 0 — ничего не делаем; иначе
     * (не чаще политики [AdbRootPolicy]) просим adbd перезапуститься от root, ждём новый
     * adbd в пределах [deadline] и переподключаем ЭТУ сессию. На production-сборке adbd
     * откажет — сессия остаётся рабочей shell.
     *
     * Сериализовано на процесс: второй поток дождётся первого и только переподключится.
     * Каждый выход без root пишет причину в [Journal] (с анти-спамом), исключения не
     * бросает: все вызывающие раньше глотали их через runCatching — молча.
     *
     * @return true — adbd от root; false — остались на shell (сессия по-прежнему пригодна,
     *   если adbd отвечает)
     */
    fun ensureRoot(deadline: Deadline = Deadline.NONE): Boolean {
        synchronized(ROOT_LOCK) {
            return try {
                ensureRootLocked(deadline)
            } catch (t: Throwable) {
                Journal.line("adb: ensureRoot сбой: ${t.message ?: t.javaClass.simpleName}")
                false
            }
        }
    }

    private fun note(key: String, text: String) {
        val state = AdbRootPolicy.process
        val ok = key in AdbRootPolicy.OK_KEYS
        if (!ok) state.forgetOkLogs()
        if (state.shouldLog(key, if (ok) AdbRootPolicy.LOG_OK_REPEAT_MS else AdbRootPolicy.LOG_REPEAT_MS)) Journal.line(text)
    }

    private fun ensureRootLocked(deadline: Deadline): Boolean {
        val state = AdbRootPolicy.process
        // Пока ждали lock, другой поток мог перезапустить adbd: сессия мертва.
        if (generation != restarts.get()) connect()
        // rootStale: после обрыва connect/ping кэш «root подтверждён» не доверяем.
        if (!rootStale && !state.needsCheck()) {
            // Кэш не доказывает, что ЭТОТ adbd — тот же: вендор/watchdog мог перезапустить
            // adbd от shell между нашими сессиями (свежий connect при этом проходит, и
            // rootStale не ставится). Один дешёвый `id -u` вместо полного probe.
            val quick = runCatching { AdbRootPolicy.parseUid(shell("id -u").output) }.getOrNull()
            if (AdbRootCache.trust(quick)) {
                note("root-cached", "adb: в порядке, root есть (${lastProbe.ifEmpty { "-" }})")
                return true
            }
            note("root-lost", "adb: кэш root устарел — id -u=${quick ?: "нет ответа"}, полная проверка")
            rootStale = true
        }
        // Одна команда: uid + SELinux-контекст + свойства — до любых early-return.
        val probeOut = try {
            shell(AdbRootPolicy.PROBE_CMD).output
        } catch (t: Throwable) {
            note("uid-fail", "adb: root не проверен — probe не прошёл: ${t.message ?: t.javaClass.simpleName}")
            return false
        }
        var props = AdbRootPolicy.parseProps(probeOut)
        // Запасной путь: по одной простейшей команде (на случай, если составная не прошла).
        val extra = HashMap<String, String>()
        if (AdbRootPolicy.context(props).isEmpty()) {
            runCatching { AdbRootPolicy.firstLine(shell("cat /proc/self/attr/current").output) }.getOrNull()
                ?.takeIf { it.startsWith("u:") }?.let { extra["ctx"] = it }
        }
        if (AdbRootPolicy.enforcing(props) == null) {
            runCatching { AdbRootPolicy.firstLine(shell("getenforce").output) }.getOrNull()
                ?.takeIf { it.isNotEmpty() && ' ' !in it }?.let { extra["enf"] = it }
        }
        if (extra.isNotEmpty()) props = props + extra
        AdbRootPolicy.lastProps = props
        val brief = AdbRootPolicy.summary(props)
        lastProbe = brief
        note("probe-raw", "adb: probe raw «${AdbRootPolicy.sanitize(probeOut).replace('\n', ' ').take(300)}»")
        val uid = AdbRootPolicy.probeUid(props)
            ?: runCatching { AdbRootPolicy.parseUid(shell("id -u").output) }.getOrNull()
        if (uid == null) {
            note("uid-null", "adb: root не проверен — uid не разобран, probe «$brief»")
            return false
        }
        if (uid == 0) {
            note("uid-root", "adb: в порядке, adbd от root ($brief)")
            AdbRootPolicy.rootHint(props)?.let { note("root-hint", "adb: root-hint: $it") }
            state.markRoot()
            rootStale = false
            return true
        }
        when (state.claim()) {
            AdbRootPolicy.Claim.OK -> Unit
            AdbRootPolicy.Claim.COOLDOWN -> {
                note(
                    "cooldown",
                    "adb: adbd от uid=$uid, root-запрос отложен (cooldown ${state.cooldownLeftMs() / 1000} с, " +
                        "попыток ${state.attempts()}/${AdbRootPolicy.MAX_ATTEMPTS}; $brief)"
                )
                return false
            }
            AdbRootPolicy.Claim.LIMIT -> {
                note("limit", "adb: adbd от uid=$uid, лимит root-попыток за процесс исчерпан (${state.attempts()}; $brief)")
                return false
            }
        }
        Journal.line(
            "adb: adbd от uid=$uid ($brief), попытка ${state.attempts()}/${AdbRootPolicy.MAX_ATTEMPTS}: root:"
        )
        if (AdbRootPolicy.productionBuild(props)) {
            Journal.line("adb: ro.debuggable=0 — adbd, скорее всего, откажет в root")
        }
        if (props.isNotEmpty() && !AdbRootPolicy.tcpPortConfigured(props)) {
            // Без порта перезапущенный adbd может не слушать TCP: ADB пропадёт до ребута.
            val set = runCatching { shell("setprop persist.adb.tcp.port $PORT; getprop persist.adb.tcp.port").output.trim() }
                .getOrNull()
            Journal.line("adb: tcp-порт adbd не задан, persist.adb.tcp.port → «${set.orEmpty().take(20)}»")
            if (set != PORT.toString()) {
                Journal.line("adb: порт не записался — root-перезапуск пропущен, чтобы не потерять ADB")
                return false
            }
        }
        val (reply, line) = try {
            requestRoot()
        } catch (t: Throwable) {
            Journal.line("adb: root-запрос не прошёл (uid=$uid): ${t.message ?: t.javaClass.simpleName}")
            return false
        }
        Journal.line("adb: ответ adbd на root: «${line.take(100)}» → $reply")
        when {
            reply == AdbRootPolicy.Reply.RESTARTING -> Unit
            line.isEmpty() -> {
                // adbd закрыл поток без строки: перезапуск мог начаться (сокет оборван).
                // Живая основная сессия = перезапуска не было, ждать нечего.
                deadline.pause(AdbRootPolicy.RESTART_SETTLE_MS)
                if (ping() == null) {
                    Journal.line("adb: пустой ответ на root:, adbd не перезапускался (uid=$uid)")
                    return false
                }
                Journal.line("adb: пустой ответ на root:, основная сессия оборвана — ждём новый adbd")
            }
            else -> {
                // ALREADY при uid!=0 / REFUSED (production adbd): setprop service.adb.root +
                // ctl.restart из shell запрещены и на production adbd всё равно сбросит root —
                // не пробуем, чтобы не потерять ADB. Пишем только, есть ли su.
                Journal.line(
                    "adb: root недоступен ($reply), su=${props["su"].orEmpty().ifEmpty { "нет" }}, " +
                        "service.adb.root=${props["root"].orEmpty().ifEmpty { "-" }}"
                )
                return false
            }
        }
        restarts.incrementAndGet()
        close()
        val wait = deadline.within(AdbRootPolicy.RESTART_WAIT_MS)
        wait.pause(AdbRootPolicy.RESTART_SETTLE_MS)
        var last: Int? = null
        while (!wait.expired && !Thread.currentThread().isInterrupted) {
            // Пробы — короткими таймаутами: у основной сессии socketTimeout до 120 с.
            last = probeUid()
            if (last == 0) {
                connect()
                state.markRoot()
                rootStale = false
                Journal.line("adb: adbd перезапущен от root")
                return true
            }
            if (!wait.pause(AdbRootPolicy.RECONNECT_PAUSE_MS)) break
        }
        connect()
        Journal.line("adb: после перезапуска adbd root не подтверждён (uid=${last ?: "нет ответа"})")
        return false
    }

    fun shell(cmd: String): ShellResult {
        val d = dadb ?: throw IllegalStateException("ADB не подключён")
        val r = d.shell(cmd)
        return ShellResult(r.exitCode, r.allOutput)
    }

    /**
     * Команда с binder к system_server (`settings`, `cmd`, `am`, `pm`, `svc`, `appops`): домен shell и
     * срок [sec] ([BinderCmd]). Зависла и убита — [java.io.IOException], чтобы пустой вывод не приняли за значение.
     */
    fun binderShell(cmd: String, sec: Int = BinderCmd.TIMEOUT_S): ShellResult {
        val r = shell(BinderCmd.line(cmd, sec))
        if (BinderCmd.isTimeout(r.exitCode)) throw java.io.IOException("команда зависла (>$sec с) и убита: ${cmd.take(60)}")
        return r
    }

    /** Соединиться сейчас, не запуская команд: [connect] откладывает это до первой команды. */
    fun handshake() {
        val d = dadb ?: throw IllegalStateException("ADB не подключён")
        d.supportsFeature("shell_v2")
    }

    /** Интерактивная оболочка: stdin/stdout остаются открытыми (EvoCar serve). */
    fun openShell(cmd: String): AdbShellStream {
        val d = dadb ?: throw IllegalStateException("ADB не подключён")
        return d.openShell(cmd)
    }

    fun push(file: File, remote: String, mode: Int): Boolean = pushError(file, remote, mode) == null

    /** null — файл передан, иначе причина (нет места, нет прав, обрыв ADB). */
    fun pushError(file: File, remote: String, mode: Int): String? = try {
        val d = dadb ?: throw IllegalStateException("ADB не подключён")
        d.push(file, remote, mode, file.lastModified())
        null
    } catch (t: Throwable) {
        t.message ?: t.javaClass.simpleName
    }

    /**
     * Реальная проверка соединения: `Dadb.create` сам по себе ничего не доказывает (соединение
     * открывается только на первой команде). null — adbd ответил, иначе причина.
     */
    fun ping(): String? = try {
        val out = shell("echo ok").output.trim()
        if (out == "ok") null else "неожиданный ответ «${out.take(80)}»"
    } catch (t: Throwable) {
        // adbd не ответил: root мог пропасть (перезапуск, сброс adb_enabled).
        forgetRoot()
        t.message ?: t.javaClass.simpleName
    }

    fun alive(): Boolean = ping() == null

    @Synchronized
    override fun close() {
        val d = dadb
        dadb = null
        try {
            d?.close()
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val HOST = "127.0.0.1"
        const val PORT = 5555

        /** Короткие таймауты отдельного соединения для `root:`. */
        private const val ROOT_CONNECT_MS = 3_000
        private const val ROOT_SOCKET_MS = 4_000

        private val ROOT_LOCK = Any()

        /** Счётчик перезапусков adbd этим процессом (см. [ensureRoot]). */
        private val restarts = AtomicInteger(0)

        /** Последняя строка [AdbRootPolicy.PROBE_CMD] — для журнала при пропуске проверки. */
        @Volatile
        private var lastProbe = ""

        @Volatile
        private var cachedKey: AdbKeyPair? = null

        /** Кэш root в [AdbRootPolicy.process] устарел: следующий ensureRoot проверит uid заново. */
        @Volatile
        private var rootStale = false

        /** Сбросить доверие к кэшу root (неудачный connect/ping). */
        fun forgetRoot() {
            rootStale = true
        }
    }
}

/**
 * Доверять ли кэшу «root подтверждён недавно» ([AdbRootPolicy.ROOT_RECHECK_MS]).
 * Без Android — покрыто unit-тестом. Кэш верен, только если быстрый `id -u` текущей
 * сессии вернул 0; иначе (uid 2000 после чужого перезапуска adbd, нет ответа) —
 * полная проверка и, по cooldown/лимиту [AdbRootPolicy.State], запрос `root:`.
 */
internal object AdbRootCache {
    fun trust(quickUid: Int?): Boolean = quickUid == 0
}
