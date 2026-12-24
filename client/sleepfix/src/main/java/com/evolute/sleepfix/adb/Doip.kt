package com.evolute.sleepfix.adb

import com.evolute.sleepfix.Deadline
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Штатная вендорская DoIP/UDS-рутина включения ADB (`31 01 E0 6A`), детали —
 * `docs/ADB-RECOVERY.md`.
 *
 * Копия `core/Doip.kt` EvoDeck; единственное отличие — [Deadline]: в SleepFix рутина
 * вызывается из `BootReceiver` (лимит фонового broadcast), поэтому таймауты сокета
 * обрезаются по общему сроку, ожидание «response pending» прерывается по сроку, а
 * остальные адреса после истечения срока не перебираются.
 */
class Doip(private val log: (String) -> Unit) {

    private var deadline: Deadline = Deadline.NONE

    fun enable(recipe: Recipe, deadline: Deadline = Deadline.NONE): Boolean {
        this.deadline = deadline
        for (ip in recipe.ips) {
            if (deadline.expired) {
                log("  вышли из бюджета времени, адрес $ip не пробуем")
                break
            }
            log("=> $ip:${recipe.port}")
            try {
                if (runSession(ip, recipe)) return true
            } catch (t: Throwable) {
                log("  ${t.message ?: t.javaClass.simpleName}")
            }
        }
        return false
    }

    private fun runSession(ip: String, r: Recipe): Boolean {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(ip, r.port), timeout(4_000))
            socket.soTimeout = timeout(5_000)
            val input = socket.getInputStream()
            val output = socket.getOutputStream()

            var target = r.ecu
            if (!ip.startsWith("127.")) {
                socket.soTimeout = timeout(1_200)
                target = try {
                    discoverTarget(input, r)
                } catch (_: SocketTimeoutException) {
                    log("  target 0x%04X (default; no VIR)".format(r.ecu))
                    r.ecu
                }
            }

            socket.soTimeout = timeout(5_000)
            send(output, 0x0005, byteArrayOf(
                ((r.tester ushr 8) and 0xff).toByte(),
                (r.tester and 0xff).toByte(),
                0, 0, 0, 0, 0
            ))
            val (raType, raPayload) = readFrame(input)
            if (raType != 0x0006 || raPayload.size < 5) {
                log("  routing activation FAILED")
                return false
            }
            val code = raPayload[4].toInt() and 0xff
            log("  routing activation 0x%02X".format(code))
            if (code != 0x10 && code != 0x11) return false

            val session = uds(socket, r.tester, target, r.session)
            if (firstByte(session) != 0x50) {
                log("  session FAILED")
                return false
            }
            log("  session -> ${Hex.encode(session)}")

            val seedResp = uds(socket, r.tester, target, r.seedReq)
            if (firstByte(seedResp) != 0x67 || seedResp.size < 3) {
                log("  security access FAILED (no seed)")
                return false
            }
            val seed = seedResp.copyOfRange(2, seedResp.size)
            if (seed.all { it.toInt() == 0 }) {
                log("  seed zero — already unlocked")
            } else {
                if (seed.size != r.seedKeyAdd.size) {
                    log("  seed len ${seed.size} != add len ${r.seedKeyAdd.size}")
                    return false
                }
                val key = ByteArray(seed.size) { i ->
                    (((seed[i].toInt() and 0xff) + r.seedKeyAdd[i]) and 0xff).toByte()
                }
                val keyResp = uds(socket, r.tester, target, r.keySend + key)
                if (firstByte(keyResp) != 0x67) {
                    log("  sendKey (additive) FAILED")
                    return false
                }
                log("  sendKey (additive) -> ${Hex.encode(keyResp)}  UNLOCKED")
            }

            val routine = uds(socket, r.tester, target, r.routine)
            if (firstByte(routine) == 0x71) {
                log("  *** ADB ENABLED ***")
                return true
            }
            log("  RoutineControl FAILED")
            return false
        }
    }

    private fun discoverTarget(input: InputStream, r: Recipe): Int {
        val (type, payload) = readFrame(input)
        if (type == 0x0004 && payload.size >= 19) {
            val addr = ((payload[17].toInt() and 0xff) shl 8) or (payload[18].toInt() and 0xff)
            val vin = String(payload, 0, 17, Charsets.US_ASCII).trim('\u0000', ' ')
            log("  target 0x%04X (VIN %s)".format(addr, vin))
            return addr
        }
        log("  target 0x%04X (default; no VIR)".format(r.ecu))
        return r.ecu
    }

    /** Таймаут шага, обрезанный по общему сроку; срок вышел — исключение, а не таймаут 0 (= бесконечно). */
    private fun timeout(ms: Int): Int {
        val left = deadline.cap(ms.toLong())
        if (left <= 0L) throw IOException("бюджет времени исчерпан")
        return left.toInt()
    }

    private fun uds(
        socket: Socket,
        tester: Int,
        target: Int,
        request: ByteArray
    ): ByteArray {
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        socket.soTimeout = timeout(5_000)
        val payload = ByteArray(4 + request.size)
        payload[0] = ((tester ushr 8) and 0xff).toByte()
        payload[1] = (tester and 0xff).toByte()
        payload[2] = ((target ushr 8) and 0xff).toByte()
        payload[3] = (target and 0xff).toByte()
        System.arraycopy(request, 0, payload, 4, request.size)

        send(output, 0x8001, payload)

        var tries = 30
        while (tries-- > 0) {
            socket.soTimeout = timeout(5_000)
            val (type, data) = readFrame(input)
            if (type == 0x8003) throw IOException("diag NACK")
            if (type != 0x8001 || data.size < 4) continue
            val uds = data.copyOfRange(4, data.size)
            if (uds.size >= 3 && (uds[0].toInt() and 0xff) == 0x7f &&
                (uds[2].toInt() and 0xff) == 0x78
            ) continue
            return uds
        }
        return ByteArray(0)
    }

    private fun readFrame(input: InputStream): Pair<Int, ByteArray> {
        val header = ByteArray(8)
        readFully(input, header)
        if ((header[0].toInt() and 0xff) != 0x02 || (header[1].toInt() and 0xff) != 0xfd) {
            throw IOException("bad DoIP header")
        }
        val type = ((header[2].toInt() and 0xff) shl 8) or (header[3].toInt() and 0xff)
        val len = (((header[4].toLong() and 0xff) shl 24) or
            ((header[5].toLong() and 0xff) shl 16) or
            ((header[6].toLong() and 0xff) shl 8) or
            (header[7].toLong() and 0xff)).toInt()
        if (len < 0 || len > 0x10000) throw IOException("bad DoIP len $len")
        val payload = ByteArray(len)
        if (len > 0) readFully(input, payload)
        return type to payload
    }

    private fun send(output: OutputStream, type: Int, payload: ByteArray) {
        val header = ByteArray(8)
        header[0] = 0x02
        header[1] = 0xFD.toByte()
        header[2] = ((type ushr 8) and 0xff).toByte()
        header[3] = (type and 0xff).toByte()
        val n = payload.size
        header[4] = ((n ushr 24) and 0xff).toByte()
        header[5] = ((n ushr 16) and 0xff).toByte()
        header[6] = ((n ushr 8) and 0xff).toByte()
        header[7] = (n and 0xff).toByte()
        output.write(header)
        if (n > 0) output.write(payload)
        output.flush()
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException("peer closed")
            off += n
        }
    }

    private fun firstByte(a: ByteArray): Int =
        if (a.isEmpty()) -1 else a[0].toInt() and 0xff
}
