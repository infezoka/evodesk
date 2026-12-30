package com.evolute.evodeck.core

import dadb.AdbShellStream
import dadb.Dadb
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

/**
 * adbd на localhost: ровно столько протокола, сколько нужно dadb для `shell,v2`. Обрывы и тишину проверяем через настоящую
 * библиотеку: как она их сообщает, и есть половина дела.
 */
internal class FakeAdbd(private val port: Int = 0, private val answer: Shell.(String) -> Unit) : Closeable {

    /** Одна запущенная команда. */
    class Shell(private val s: Socket, private val his: Int) {
        fun out(text: String) = packet(1, text.toByteArray())
        fun exit(code: Int = 0) { packet(3, byteArrayOf(code.toByte())); send(s, CLSE, 7, his) }
        /** adbd умер: сокет закрыт без ответа. */
        fun die(): Nothing { s.close(); throw IOException("умер") }
        /** Поток закрыт без кода возврата, соединение живо. */
        fun closeStream() = send(s, CLSE, 7, his)
        private fun packet(id: Int, d: ByteArray) =
            send(s, WRTE, 7, his, ByteBuffer.allocate(5 + d.size).order(ByteOrder.LITTLE_ENDIAN).put(id.toByte()).putInt(d.size).put(d).array())
    }

    val cmds = CopyOnWriteArrayList<String>()
    private val links = CopyOnWriteArrayList<Socket>()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var accept: Thread? = null
    val listens: Int get() = server!!.localPort

    init { up(port) }

    fun up(at: Int = lastPort) {
        val srv = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), at)) }
        server = srv
        lastPort = srv.localPort
        accept = Thread {
            while (true) {
                val s = runCatching { srv.accept() }.getOrNull() ?: break
                links += s
                Thread { runCatching { serve(s) }; runCatching { s.close() } }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true; start() }
    }

    /** Порт закрыт и все сеансы оборваны, как при перезапуске adbd. */
    fun down() {
        server?.close()
        // Иначе соединение, принятое в этот самый миг, пережило бы «перезапуск».
        accept?.join(2_000)
        links.forEach { runCatching { it.close() } }
    }

    val open: Int get() = links.count { !it.isClosed }
    private var lastPort = 0

    override fun close() = down()

    private fun serve(s: Socket) {
        val i = DataInputStream(s.getInputStream())
        while (true) {
            val h = ByteArray(24).also { i.readFully(it) }
            val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
            val cmd = b.int
            val a0 = b.int
            b.int
            val data = ByteArray(b.int).also { i.readFully(it) }
            when (cmd) {
                CNXN -> send(s, CNXN, 0x01000000, 1 shl 20, "device::ro.product.name=f515;features=shell_v2,cmd\u0000".toByteArray())
                OPEN -> {
                    val c = String(data).trimEnd('\u0000').substringAfter(':')
                    cmds += c
                    send(s, OKAY, 7, a0)
                    val sh = Shell(s, a0)
                    Thread { runCatching { sh.answer(c) } }.apply { isDaemon = true }.start()
                }
            }
        }
    }

    /** То же соединение, что у [Adb], без Android. */
    class Link(port: Int, ms: Int) : DiagAdb.Link {
        private val d = Dadb.create("127.0.0.1", port, null, 1_000, ms)
        override fun handshake() { d.supportsFeature("shell_v2") }
        override fun open(cmd: String): AdbShellStream = d.openShell(cmd)
        override fun close() = d.close()
    }

    companion object {
        private const val CNXN = 0x4e584e43
        private const val OPEN = 0x4e45504f
        private const val OKAY = 0x59414b4f
        private const val CLSE = 0x45534c43
        private const val WRTE = 0x45545257

        private fun send(s: Socket, cmd: Int, a0: Int, a1: Int, d: ByteArray = ByteArray(0)) = synchronized(s) {
            val b = ByteBuffer.allocate(24 + d.size).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(cmd).putInt(a0).putInt(a1).putInt(d.size).putInt(d.sumOf { it.toInt() and 0xff }).putInt(cmd.inv()).put(d)
            s.getOutputStream().apply { write(b.array()); flush() }
        }
    }
}
