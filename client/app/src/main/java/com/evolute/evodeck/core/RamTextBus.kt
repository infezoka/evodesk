package com.evolute.evodeck.core

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Небольшой RAM-канал «последний текстовый снимок» по abstract Unix-сокету. */
class RamTextBus(private val socketName: String, private val readerIdleMs: Long = 2_000L) {
    data class Frame(val epoch: Long, val seq: Long, val at: Long, val text: String)

    internal fun encode(frame: Frame): String =
        "${frame.epoch}\t${frame.seq}\t${frame.at}\t${Base64.getEncoder().encodeToString(frame.text.toByteArray(Charsets.UTF_8))}"

    internal fun decode(line: String): Frame? {
        val p = line.split('\t', limit = 4)
        if (p.size != 4) return null
        val epoch = p[0].toLongOrNull() ?: return null
        val seq = p[1].toLongOrNull() ?: return null
        val at = p[2].toLongOrNull() ?: return null
        val text = runCatching {
            String(Base64.getDecoder().decode(p[3]), Charsets.UTF_8)
        }.getOrNull() ?: return null
        return Frame(epoch, seq, at, text)
    }

    internal fun isNewer(incoming: Frame, current: Frame?): Boolean {
        if (current == null) return true
        if (incoming.at < current.at) return false
        if (incoming.at > current.at) return true
        if (incoming.epoch == current.epoch) return incoming.seq > current.seq
        return incoming.epoch > current.epoch
    }

    private val epoch = System.nanoTime()
    private val seq = AtomicLong(0L)
    private val latest = AtomicReference<Frame?>(null)
    private val lock = Any()
    private val serverLock = Any()
    @Volatile private var server: LocalServerSocket? = null
    private val connections = CopyOnWriteArrayList<Conn>()
    private val readerStarted = AtomicBoolean(false)
    private val lastReadAt = AtomicLong(0L)
    @Volatile private var clientSocket: LocalSocket? = null

    fun publish(text: String?) {
        val frame = Frame(epoch, seq.incrementAndGet(), SystemClock.elapsedRealtime(), text ?: "")
        ensureServer()
        synchronized(lock) {
            latest.set(frame)
            for (c in connections) c.enqueue(frame)
        }
    }

    fun stopServer() {
        val srv = synchronized(serverLock) {
            val cur = server
            server = null
            cur
        }
        val conns = synchronized(lock) {
            connections.toList().also { connections.clear() }
        }
        if (srv != null) {
            runCatching {
                LocalSocket().use { it.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT)) }
            }
            runCatching { srv.close() }
        }
        conns.forEach { it.close() }
    }

    fun cachedText(): String? = latest.get()?.text?.takeIf { it.isNotEmpty() }

    fun latestText(waitMs: Long = 0L): String? {
        lastReadAt.set(SystemClock.elapsedRealtime())
        latest.get()?.text?.takeIf { it.isNotEmpty() }?.let { return it }
        ensureReader()
        if (waitMs <= 0L) return latest.get()?.text?.takeIf { it.isNotEmpty() }
        val deadline = SystemClock.elapsedRealtime() + waitMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val text = latest.get()?.text
            if (!text.isNullOrEmpty()) return text
            try {
                Thread.sleep(20L)
            } catch (_: InterruptedException) {
                break
            }
        }
        return latest.get()?.text?.takeIf { it.isNotEmpty() }
    }

    private fun ensureReader(): Boolean {
        if (server != null) return false
        if (!readerStarted.compareAndSet(false, true)) return false
        lastReadAt.set(SystemClock.elapsedRealtime())
        thread(name = "evodeck-ram-client", isDaemon = true) {
            try {
                clientLoop()
            } finally {
                readerStarted.set(false)
            }
        }
        return true
    }

    private fun ensureServer() {
        if (server != null) return
        synchronized(serverLock) {
            if (server != null) return
            val srv = runCatching { LocalServerSocket(socketName) }.getOrNull() ?: return
            server = srv
            thread(name = "evodeck-ram-server", isDaemon = true) { acceptLoop(srv) }
        }
    }

    private fun acceptLoop(srv: LocalServerSocket) {
        try {
            while (true) {
                val sock = srv.accept()
                val conn = synchronized(serverLock) {
                    if (server !== srv) {
                        runCatching { sock.close() }
                        null
                    } else {
                        val c = Conn(sock) { connections.remove(it) }
                        synchronized(lock) {
                            c.start()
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
            synchronized(serverLock) { if (server === srv) server = null }
            runCatching { srv.close() }
        }
    }

    internal fun nextBackoff(current: Long): Long =
        if (current < 300L) 300L else (current * 2L).coerceAtMost(2_000L)

    private fun clientLoop() {
        var backoff = 300L
        while (SystemClock.elapsedRealtime() - lastReadAt.get() < readerIdleMs) {
            var sock: LocalSocket? = null
            var connected = false
            try {
                sock = LocalSocket()
                clientSocket = sock
                sock.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                connected = true
                backoff = 300L
                BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8)).use { r ->
                    while (SystemClock.elapsedRealtime() - lastReadAt.get() < readerIdleMs) {
                        val line = r.readLine() ?: break
                        val f = decode(line) ?: continue
                        synchronized(lock) {
                            if (isNewer(f, latest.get())) latest.set(f)
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { sock?.close() }
                if (clientSocket === sock) clientSocket = null
            }
            if (SystemClock.elapsedRealtime() - lastReadAt.get() >= readerIdleMs) break
            val delay = if (connected) 300L else nextBackoff(backoff).also { backoff = it }
            try {
                Thread.sleep(delay)
            } catch (_: InterruptedException) {
                break
            }
        }
        synchronized(lock) {
            if (server == null) latest.set(null)
        }
    }

    private class Conn(private val socket: LocalSocket, private val onClosed: (Conn) -> Unit) {
        private val queue = ArrayBlockingQueue<Frame>(4)
        private val worker = thread(start = false, name = "evodeck-ram-conn", isDaemon = true) {
            try {
                val out = socket.outputStream
                while (true) {
                    val f = queue.take()
                    out.write((encodeF(f) + "\n").toByteArray(Charsets.UTF_8))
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

        private fun encodeF(f: Frame): String =
            "${f.epoch}\t${f.seq}\t${f.at}\t${Base64.getEncoder().encodeToString(f.text.toByteArray(Charsets.UTF_8))}"
    }
}
