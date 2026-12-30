package com.evolute.evodeck.core.fogbrake

import android.content.Context
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.EvoDex
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.SelinuxWindow
import com.evolute.evodeck.core.compat.WriteGate
import dadb.AdbShellStream

/** Что [CarServeLink] нужно от машины; в тестах — поддельное. */
internal interface ServePort {
    fun connect()

    /** Почему `EvoCar` запускать нельзя; null — `evo.dex` проверен. */
    fun dexRefusal(): String?
    fun window(): SelinuxWindow?
    fun open(cmd: String): AdbShellStream
    fun close()
}

private class AdbServePort(private val ctx: Context) : ServePort {
    private val adb = Adb(ctx)
    override fun connect() = adb.connect()
    override fun dexRefusal(): String? = EvoDex.refusal(ctx, adb).also { EvoDex.refusals.note("ПТФ-стоп", it) }
    override fun window(): SelinuxWindow? = SelinuxWindow.open(ctx, "ПТФ-стоп")
    override fun open(cmd: String): AdbShellStream = adb.openShell(cmd)
    override fun close() = adb.close()
}

/**
 * Постоянный мост к CarService через root `app_process EvoCar serve`.
 *
 * Нужен для быстрой записи: запуск `app_process` на каждую команду занимает
 * сотни миллисекунд, а для моргания нужна реакция за десятки миллисекунд.
 */
class CarServeLink internal constructor(
    private val port: ServePort,
    private val onEvent: (String) -> Unit,
    private val onFault: (String) -> Unit,
    /**
     * Номер команды. По умолчанию — из кода; выученный даёт только [com.evolute.evodeck.core.learn.LearnedCommands] или
     * проверка команды.
     */
    private val fogId: String = FOG_ID,
    /**
     * Право слать выученный номер: спрашивается перед каждой командой, ответ — причина отказа. null — номер из кода, и решает
     * [WriteGate]. С правом serve принимает запись одного этого номера и по нему же гасит лампу при обрыве.
     */
    private val permit: (() -> String?)? = null
) {
    constructor(
        ctx: Context,
        onEvent: (String) -> Unit,
        onFault: (String) -> Unit,
        fogId: String = FOG_ID,
        permit: (() -> String?)? = null
    ) : this(AdbServePort(ctx), onEvent, onFault, fogId, permit)

    private var stream: AdbShellStream? = null
    private var reader: Thread? = null
    private var heartbeat: Thread? = null
    private val writeLock = Any()

    @Volatile
    var ready: Boolean = false
        private set

    @Volatile
    private var stopping = false

    /** Последняя отправленная команда — «включить». */
    @Volatile
    private var lit = false

    /**
     * Мост больше не работает (ADB не поднялся, serve завершился, binder-отказ после
     * READY). [FogBrakeRuntime] видит флаг и перезапускает мост с паузой.
     */
    @Volatile
    var dead: Boolean = false
        private set

    /** `evo.dex` не готов, serve не запускали; null — дело не в нём. */
    @Volatile
    var notStarted: String? = null
        private set

    /** Окно setenforce 0 на запуск serve (см. [FogBridgeRetry]); закрывается на READY. */
    @Volatile
    private var window: SelinuxWindow? = null

    fun start() {
        stopping = false
        dead = false
        notStarted = null
        Thread({
            try {
                port.connect()
                port.dexRefusal()?.let { why ->
                    runCatching { port.close() }
                    notStarted = why
                    // Раньше dead: по нему уже читают причину.
                    if (!stopping) onFault(why)
                    dead = true
                    return@Thread
                }
                // В Enforcing serve из su не получает binder ICarProperty (avc transfer
                // carservice_app -> su). После первого такого отказа запускаем serve в коротком
                // окне Permissive; дальнейшие set/get работают уже в Enforcing.
                if (needWindow && !stopping) window = port.window()
                val serve = "CLASSPATH=${EvoDex.DEX} app_process /system/bin EvoCar serve"
                val st = port.open(if (permit == null) serve else "$serve $fogId")
                // stop() мог прийти, пока поднимали ADB/dex/serve (короткое пробуждение ГУ,
                // тест лампы после 6 с ожидания). Он stream не видел — без этой проверки
                // root-процесс EvoCar serve, чтение и соединение ADB жили бы до смерти приложения.
                val abandoned = synchronized(writeLock) {
                    if (!stopping) stream = st
                    stopping
                }
                if (abandoned) {
                    runCatching { st.write("quit\n") }
                    runCatching { st.close() }
                    runCatching { port.close() }
                    return@Thread
                }
                reader = Thread({ readLoop(st) }, "fogbrake-serve").apply {
                    isDaemon = true
                    start()
                }
                // Держим ADB-соединение живым: иначе после ~120 с без команд
                // сокет закрывается, и первая запись при рекуперации даёт ошибку.
                heartbeat = Thread({
                    while (!stopping) {
                        try {
                            Thread.sleep(10_000)
                        } catch (e: InterruptedException) {
                            return@Thread
                        }
                        if (ready) send("ping")
                    }
                }, "fogbrake-heartbeat").apply {
                    isDaemon = true
                    start()
                }
                val deadline = System.currentTimeMillis() + 6_000
                while (!ready && !stopping && !dead && System.currentTimeMillis() < deadline) {
                    Thread.sleep(50)
                }
                if (!ready && !stopping && !dead) {
                    dead = true
                    onFault("EvoCar serve не ответил за 6 с")
                }
            } catch (t: Throwable) {
                dead = true
                if (!stopping) onFault("ADB: ${t.message ?: t.javaClass.simpleName}")
                // Остановлены посреди подключения: соединение могло открыться уже после stop().
                else runCatching { port.close() }
            } finally {
                window?.closeAsync("запуск serve завершён")
            }
        }, "fogbrake-connect").apply {
            isDaemon = true
            start()
        }
    }

    /** Причина не слать «включить» сейчас; null — можно. Своё право у выученной команды, у номера из кода — [WriteGate]. */
    fun refusal(): String? = if (permit == null) WriteGate.refusal() else permit.invoke()

    fun set(on: Boolean) {
        // Выключение того, что уже включили мы, пропускаем всегда.
        if (on || !lit) (if (permit == null) WriteGate.refusal() else permit.invoke())?.let { why ->
            if (on) onFault(why)
            // Выученный номер отозвали: мост перезапустится уже с действующим.
            if (on && permit != null) dead = true
            return
        }
        lit = on
        send("set $fogId 0 int ${if (on) 1 else 2}")
    }

    fun ping() = send("ping")

    fun stop() {
        stopping = true
        window?.closeAsync("мост остановлен")
        heartbeat?.interrupt()
        heartbeat = null
        // Под тем же замком, что и публикация в start(): либо видим stream, либо поток
        // подключения увидит stopping и закроет serve сам.
        val st = synchronized(writeLock) { stream }
        if (st != null) {
            // Не отправляем OFF: если лампа включена вручную, мы не должны её гасить.
            // EvoCar serve сам выключит лампу только если последняя команда была от EvoDeck.
            runCatching {
                synchronized(writeLock) { st.write("quit\n") }
            }
        }
        runCatching { st?.close() }
        runCatching { port.close() }
        ready = false
    }

    private fun send(line: String) {
        val st = stream ?: return
        if (!ready) return
        synchronized(writeLock) {
            try {
                st.write(line + "\n")
            } catch (t: Throwable) {
                if (!stopping) onFault("Запись: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun readLoop(st: AdbShellStream) {
        val buf = StringBuilder()
        try {
            while (true) {
                val packet = st.read()
                if (packet.id == 3) break
                buf.append(String(packet.payload, Charsets.UTF_8))
                while (true) {
                    val i = buf.indexOf("\n")
                    if (i < 0) break
                    val line = buf.substring(0, i).trim()
                    buf.delete(0, i + 1)
                    if (line.isEmpty()) continue
                    if (line.startsWith("EVOCAR_READY")) {
                        // Старый evo.dex номер не понял бы и при обрыве гасил бы не ту лампу.
                        if (permit != null && "fog=$fogId" !in line.split(' ')) throw java.io.IOException("в машине старый EvoCar")
                        ready = true
                        window?.closeAsync("EVOCAR_READY")
                    } else if (FogBridgeRetry.needsWindow(line)) {
                        if (!ready && !stopping) onFault("CarService отказал мосту (SELinux), повторю в коротком окне")
                        if (!needWindow) {
                            Journal.line("ПТФ-стоп: binder-отказ EvoCar serve — следующий запуск с окном SELinux")
                        }
                        needWindow = true
                        // После READY: CarService перезапущен, а serve в Enforcing не может
                        // заново взять binder — мост перезапустит FogBrakeRuntime (с окном).
                        if (ready) {
                            ready = false
                            dead = true
                        }
                    }
                    onEvent(line)
                }
            }
        } catch (t: Throwable) {
            if (!stopping) onFault("Чтение: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            ready = false
            dead = true
            if (!stopping) onFault("EvoCar serve завершился")
        }
    }

    companion object {
        const val FOG_ID = "0x214002e1"

        /** Липкий на процесс: serve уже падал с binder-отказом — запускать с окном SELinux. */
        @Volatile
        var needWindow: Boolean = false
            private set
    }
}
