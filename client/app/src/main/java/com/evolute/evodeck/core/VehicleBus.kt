package com.evolute.evodeck.core

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * RAM-канал состояния автомобиля: процесс-владелец потока публикует кадры,
 * остальные процессы (`:cluster`, сервисы) получают их по abstract Unix-сокету.
 */
object VehicleBus {
    const val SOCKET = "evodeck.vehicle"
    private val epoch = System.nanoTime()

    data class Frame(val epoch: Long, val seq: Long, val receivedAtMs: Long, val json: String)

    internal fun encodeFrame(frame: Frame): String {
        val json = frame.json.replace('\r', ' ').replace('\n', ' ')
        return "${frame.epoch}\t${frame.seq}\t${frame.receivedAtMs}\t$json"
    }

    internal fun decodeFrame(line: String): Frame? {
        val parts = line.split('\t', limit = 4)
        if (parts.size != 4 || parts[3].isEmpty()) return null
        val epoch = parts[0].toLongOrNull() ?: return null
        val seq = parts[1].toLongOrNull() ?: return null
        val at = parts[2].toLongOrNull() ?: return null
        return Frame(epoch, seq, at, parts[3])
    }

    fun isOwnFrame(frame: Frame): Boolean = frame.epoch == epoch

    internal fun isNewer(incoming: Frame, current: Frame?): Boolean {
        if (current == null) return true
        if (incoming.receivedAtMs < current.receivedAtMs) return false
        if (incoming.receivedAtMs > current.receivedAtMs) return true
        if (incoming.epoch == current.epoch) return incoming.seq > current.seq
        return incoming.epoch > current.epoch
    }

    private val seq = AtomicLong(0L)
    private val latest = AtomicReference<Frame?>(null)
    private val listeners = CopyOnWriteArrayList<(Frame) -> Unit>()
    private val deliverLock = Any()
    private val callbacks = LinkedBlockingQueue<() -> Unit>()
    @Volatile private var dispatchStarted = false

    @Volatile private var server: LocalServerSocket? = null
    private val serverLock = Any()
    private val connections = CopyOnWriteArrayList<Conn>()
    @Volatile private var publishingAllowed = false

    private val clientLock = Any()
    private var clientUsers = 0
    private var clientThread: Thread? = null
    private val clientGeneration = AtomicLong(0L)
    @Volatile private var clientSocket: LocalSocket? = null

    fun enableServer() {
        publishingAllowed = true
        ensureServer()
    }

    fun latest(): Frame? = latest.get()

    fun latestJson(maxAgeMs: Long = 6_000L, waitMs: Long = 800L): String? {
        val now = SystemClock.elapsedRealtime()
        latest.get()?.takeIf { now - it.receivedAtMs in 0..maxAgeMs }?.let { return it.json }
        val started = acquireClient()
        try {
            val deadline = now + waitMs
            while (SystemClock.elapsedRealtime() < deadline) {
                val f = latest.get()
                if (f != null && SystemClock.elapsedRealtime() - f.receivedAtMs in 0..maxAgeMs) return f.json
                Thread.sleep(25L)
            }
        } catch (_: InterruptedException) {
        } finally {
            if (started) releaseClient()
        }
        return null
    }

    fun subscribe(listener: (Frame) -> Unit): AutoCloseable {
        synchronized(deliverLock) {
            listeners.add(listener)
            latest.get()?.let { f ->
                enqueueCallback { if (listener in listeners) runCatching { listener(f) } }
            }
        }
        acquireClient()
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                listeners.remove(listener)
                releaseClient()
            }
        }
    }

    fun publish(json: String, receivedAtMs: Long) {
        if (!publishingAllowed) return
        val at = if (receivedAtMs > 0L) receivedAtMs else SystemClock.elapsedRealtime()
        val frame = Frame(epoch, seq.incrementAndGet(), at, json)
        ensureServer()
        deliver(frame)
    }

    fun stopServer() {
        publishingAllowed = false
        val srv = synchronized(serverLock) {
            val current = server
            server = null
            current
        }
        val conns = connections.toList()
        connections.clear()
        if (srv != null) {
            runCatching {
                LocalSocket().use { it.connect(LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.ABSTRACT)) }
            }
            runCatching { srv.close() }
        }
        conns.forEach { it.close() }
    }

    private fun deliver(frame: Frame): Boolean {
        synchronized(deliverLock) {
            if (!isNewer(frame, latest.get())) return false
            latest.set(frame)
            for (l in listeners) {
                enqueueCallback { if (l in listeners) runCatching { l(frame) } }
            }
            for (c in connections) c.enqueue(frame)
            ensureDispatcher()
            return true
        }
    }

    private fun enqueueCallback(action: () -> Unit) {
        callbacks.offer(action)
        ensureDispatcher()
    }

    private fun ensureDispatcher() {
        if (dispatchStarted) return
        dispatchStarted = true
        thread(name = "evodeck-vehicle-dispatch", isDaemon = true) {
            while (true) {
                val action = try {
                    callbacks.poll(1_000L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    synchronized(deliverLock) { dispatchStarted = false }
                    break
                }
                if (action != null) {
                    runCatching { action() }
                    continue
                }
                var stop = false
                synchronized(deliverLock) {
                    if (callbacks.isEmpty() && listeners.isEmpty()) {
                        dispatchStarted = false
                        stop = true
                    }
                }
                if (stop) break
            }
        }
    }

    private fun ensureServer() {
        if (server != null || !publishingAllowed) return
        synchronized(serverLock) {
            if (server != null || !publishingAllowed) return
            val srv = runCatching { LocalServerSocket(SOCKET) }.getOrNull() ?: return
            server = srv
            thread(name = "evodeck-vehicle-bus", isDaemon = true) { acceptLoop(srv) }
        }
    }

    private fun acceptLoop(srv: LocalServerSocket) {
        try {
            while (true) {
                val sock = srv.accept()
                val conn = synchronized(serverLock) {
                    if (server !== srv || !publishingAllowed) {
                        runCatching { sock.close() }
                        null
                    } else {
                        val c = Conn(sock) { connections.remove(it) }
                        c.start()
                        synchronized(deliverLock) {
                            connections.add(c)
                            latest.get()?.let { c.enqueue(it) }
                        }
                        c
                    }
                }
                if (conn == null) break
            }
        } catch (_: Throwable) {
        } finally {
            synchronized(serverLock) {
                if (server === srv) server = null
            }
            runCatching { srv.close() }
        }
    }

    private fun acquireClient(): Boolean {
        synchronized(clientLock) {
            clientUsers++
            if (clientThread == null) {
                val gen = clientGeneration.incrementAndGet()
                val t = thread(start = false, isDaemon = true, name = "evodeck-vehicle-client") { clientLoop(gen) }
                clientThread = t
                t.start()
            }
        }
        return true
    }

    private fun releaseClient() {
        synchronized(clientLock) {
            if (clientUsers > 0) clientUsers--
            if (clientUsers == 0) {
                clientGeneration.incrementAndGet()
                runCatching { clientSocket?.close() }
                clientSocket = null
                clientThread?.interrupt()
                clientThread = null
            }
        }
    }

    private fun activeClient(gen: Long): Boolean = synchronized(clientLock) {
        clientGeneration.get() == gen && clientUsers > 0
    }

    private fun clientLoop(gen: Long) {
        while (activeClient(gen)) {
            var sock: LocalSocket? = null
            try {
                sock = LocalSocket()
                var abort = false
                synchronized(clientLock) {
                    if (!activeClient(gen)) {
                        runCatching { sock.close() }
                        abort = true
                    } else {
                        clientSocket = sock
                    }
                }
                if (abort) break
                sock.connect(LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.ABSTRACT))
                BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8)).use { r ->
                    while (activeClient(gen)) {
                        val line = r.readLine() ?: break
                        val frame = decodeFrame(line) ?: continue
                        deliver(frame)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { sock?.close() }
                if (clientSocket === sock) clientSocket = null
            }
            if (!activeClient(gen)) break
            try {
                Thread.sleep(300L)
            } catch (_: InterruptedException) {
                break
            }
        }
        synchronized(clientLock) {
            if (clientThread === Thread.currentThread()) clientThread = null
        }
    }

    private class Conn(private val socket: LocalSocket, private val onClosed: (Conn) -> Unit) {
        private val queue = ArrayBlockingQueue<Frame>(4)
        private val worker = thread(start = false, name = "evodeck-vehicle-conn", isDaemon = true) {
            try {
                val out = socket.outputStream
                while (true) {
                    val f = queue.take()
                    out.write((encodeFrame(f) + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            } catch (_: Throwable) {
            } finally {
                close()
                onClosed(this)
            }
        }

        fun start() = worker.start()

        fun enqueue(frame: Frame) {
            synchronized(queue) {
                if (!queue.offer(frame)) {
                    queue.poll()
                    queue.offer(frame)
                }
            }
        }

        fun close() {
            runCatching { socket.close() }
            worker.interrupt()
        }
    }
}
