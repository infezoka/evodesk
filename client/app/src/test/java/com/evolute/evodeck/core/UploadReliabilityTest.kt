package com.evolute.evodeck.core

import com.evolute.evodeck.core.trip.TripUploadPlan
import com.evolute.evodeck.core.trip.TripUploadQueue
import com.evolute.evodeck.core.trip.TripStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue

/** Отправка логов и поездок против настоящего локального HTTP-сервера: 5xx, 413, таймаут, обрыв, повтор. */
class UploadReliabilityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class Request(val headers: Map<String, String>, val body: String) {
        val names = Regex("filename=\"([^\"]*)\"").findAll(body).map { it.groupValues[1] }.toList()
        val id get() = headers["x-upload-id"]
    }

    /** Что сервер делает с очередным запросом; сценарий кончился — отвечает `ok`. */
    private sealed class Act {
        class Reply(val code: Int, val body: String, val extra: String = "") : Act()
        /** Принял всё и молчит. */
        object Silence : Act()
        /** Принял всё и закрыл соединение без ответа. */
        object DropAfterBody : Act()
        /** Закрыл соединение, не дочитав тело. */
        object DropInBody : Act()
        /** Не читает тело и не закрывает. */
        object Stuck : Act()
    }

    private val script = LinkedBlockingQueue<Act>()
    private val seen = CopyOnWriteArrayList<Request>()
    private val open = CopyOnWriteArrayList<Socket>()
    private lateinit var server: ServerSocket
    private lateinit var acceptor: Thread
    private val url get() = "http://127.0.0.1:${server.localPort}/v1/logs"
    private val ok = Act.Reply(200, """{"ok":true,"saved":[]}""")
    private val journal = ArrayList<String>()
    private var clock = 1_800_000_000_000L

    @Before
    fun setUp() {
        server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        acceptor = Thread {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                open += s
                Thread { runCatching { serve(s) } }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true; start() }
    }

    @After
    fun tearDown() {
        server.close()
        open.forEach { runCatching { it.close() } }
    }

    private fun serve(s: Socket) {
        val input = s.getInputStream().buffered()
        val headers = HashMap<String, String>()
        line(input)
        while (true) {
            val l = line(input)
            if (l.isEmpty()) break
            headers[l.substringBefore(':').lowercase()] = l.substringAfter(':').trim()
        }
        val act = script.poll() ?: ok
        if (act == Act.Stuck) return
        if (act == Act.DropInBody) {
            input.read()
            s.setSoLinger(true, 0)
            s.close()
            return
        }
        val out = ByteArrayOutputStream()
        var left = headers.getValue("content-length").toLong()
        val buf = ByteArray(64 * 1024)
        while (left > 0) {
            val n = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (n < 0) return
            out.write(buf, 0, n)
            left -= n
        }
        seen += Request(headers, out.toString("UTF-8"))
        when (act) {
            is Act.Reply -> {
                val b = act.body.toByteArray()
                s.getOutputStream().write(
                    "HTTP/1.1 ${act.code} X\r\nContent-Length: ${b.size}\r\nConnection: close\r\n${act.extra}\r\n".toByteArray() + b
                )
                s.close()
            }
            Act.DropAfterBody -> s.close()
            else -> Unit
        }
    }

    private fun line(i: InputStream): String {
        val b = StringBuilder()
        while (true) {
            val c = i.read()
            if (c < 0 || c == '\n'.code) return b.toString().trim()
            b.append(c.toChar())
        }
    }

    private fun file(name: String, bytes: Int = 1_000, dir: File = tmp.root) =
        File(dir, name).apply { writeText("x".repeat(bytes)); setLastModified(clock - 3_600_000L) }

    private fun send(files: List<File>, readMs: Int = 1_000, limitMs: Long = 20_000L): String {
        val body = Multipart("----t").apply { files.forEach { file("files", it) } }
        return UploadHttp.post(
            url, mapOf(UploadHttp.ID_HEADER to UploadHttp.uploadId("t", files)), body, TripUploadPlan::replyOk,
            limitMs, 1_000, readMs
        )
    }

    private fun failure(block: () -> Unit): UploadException {
        try {
            block()
        } catch (e: UploadException) {
            return e
        }
        fail("ошибки не было")
        throw AssertionError()
    }

    // ---- один запрос ----

    @Test
    fun failuresAreToldApart() {
        val f = listOf(file("a.log"))
        for ((act, fault) in listOf(
            Act.Reply(500, "No space left on device") to UploadFault.SERVER,
            Act.Reply(200, """{"ok": false}""") to UploadFault.SERVER,
            Act.Reply(429, "", "Retry-After: 120\r\n") to UploadFault.SERVER,
            Act.Reply(413, "too big") to UploadFault.REJECTED,
            Act.Reply(401, "key") to UploadFault.CONFIG,
            Act.Reply(302, "", "Location: http://127.0.0.1:1/\r\n") to UploadFault.CONFIG,
            Act.Silence to UploadFault.BROKEN,
            Act.DropAfterBody to UploadFault.BROKEN
        )) {
            script += act
            val e = failure { send(f) }
            assertEquals("${e.message}", fault, e.fault)
            if (e.code == 429) assertEquals(120_000L, e.retryAfterMs)
            if (e.code == 500) assertTrue(e.message!!, e.message!!.contains("HTTP 500: No space"))
        }
        assertEquals("скрытых повторов нет", 8, seen.size)
        script += Act.DropInBody
        assertEquals(UploadFault.BROKEN, failure { send(listOf(file("big.csv", 6_000_000))) }.fault)
        server.close()
        // Порт закрыт, только когда из accept() вышел последний поток: до этого он ещё может принять соединение.
        acceptor.join(10_000)
        assertEquals(UploadFault.NO_CONNECT, failure { send(f) }.fault)
        assertEquals("файл цел", 1_000L, f[0].length())
    }

    /** Сервер перестал читать: у записи своего таймаута нет, выручает общий срок. */
    @Test(timeout = 15_000)
    fun stuckUploadIsCutByOverallLimit() {
        script += Act.Stuck
        val e = failure { send(listOf(file("big.csv", 30_000_000)), readMs = 60_000, limitMs = 1_500L) }
        assertEquals(UploadFault.BROKEN, e.fault)
        assertTrue(e.message!!, e.message!!.contains("не принял данные"))
    }

    @Test
    fun hotspotPageIsNotAnAcknowledgement() {
        script += Act.Reply(200, "<html>Войдите в сеть</html>")
        assertEquals(UploadFault.SERVER, failure { LogUploader.send(url, "k", "dev", "diag", null, listOf(file("a.log"))) }.fault)
        LogUploader.send(url, "k", "dev", "diag", "logs dialog 1.131", listOf(file("a.log")))
        assertEquals("тот же набор — тот же код", seen[0].id, seen[1].id)
        assertTrue(seen[1].body.contains("logs dialog 1.131"))
    }

    @Test
    fun limitGrowsWithSizeButIsBounded() {
        assertTrue(UploadHttp.limitMs(0) > UploadHttp.CONNECT_MS + UploadHttp.READ_MS)
        assertTrue(UploadHttp.limitMs(LogDelivery.BATCH_BYTES) > UploadHttp.limitMs(1_000_000))
        assertEquals(UploadHttp.MAX_MS, UploadHttp.limitMs(1L shl 40))
    }

    // ---- пакет логов ----

    @Test
    fun quickRetryOnlyWhenNothingWasSaved() {
        val f = listOf(file("a.log"))
        val slept = ArrayList<Long>()
        fun go() = LogDelivery.withRetry(sleep = { slept += it }) { send(f) }
        script += Act.Reply(500, "disk"); script += Act.Reply(503, "")
        go()
        assertEquals(3, seen.size)
        assertEquals(listOf(3_000L, 10_000L), slept)
        repeat(3) { script += Act.Reply(500, "disk") }
        assertEquals(500, failure { go() }.code)
        assertEquals("не бесконечно", 6, seen.size)
        for (act in listOf(Act.DropAfterBody, Act.Reply(504, ""), Act.Reply(413, ""), Act.Reply(401, ""))) {
            val n = seen.size
            script += act
            failure { go() }
            assertEquals("данные могли дойти или повтор бесполезен", n + 1, seen.size)
        }
    }

    /** Большой пакет идёт частями; повторяется только то, что не подтверждено. */
    @Test
    fun bigBundleIsSplitAndOnlyRestIsRepeated() {
        val files = (1..5).map { file("part$it.txt", 3_000_000) }
        script += ok; script += Act.Reply(500, "disk")
        val r = LogDelivery.deliver(files) { send(it) }
        assertEquals(listOf("part1.txt", "part2.txt"), r.sent.map { it.name })
        assertEquals(listOf("part3.txt", "part4.txt", "part5.txt"), r.left.map { it.name })
        val box = outbox()
        assertEquals(3, box.put(r.left, "dev-1", "diag", "note", r.error))
        assertFalse("перенесены: временный каталог можно удалять", files[2].exists())
        assertEquals(1, box.flush(force = true) { _, part -> send(part) })
        assertEquals("каждый файл принят ровно раз", files.map { it.name },
            (seen[0].names + seen.drop(2).flatMap { it.names }).sorted())
        assertTrue(box.isEmpty())
        // Один файл больше части — отдельным запросом, а не бесконечным делением.
        assertEquals(listOf(1, 1), LogDelivery.batches(listOf(file("x.apk", 9_000_000), file("y.log"))).map { it.size })
    }

    @Test
    fun oneTooBigFileDoesNotLoseTheRest() {
        val files = listOf(file("a.log"), file("huge.txt"), file("c.log"))
        val r = LogDelivery.deliver(files) { b ->
            script += if (b.any { it.name == "huge.txt" }) Act.Reply(413, "huge.txt > 64MB") else ok
            send(b)
        }
        assertEquals(listOf("a.log", "c.log"), r.sent.map { it.name })
        assertEquals(listOf("huge.txt"), r.rejected.map { it.name })
        assertTrue(r.left.isEmpty())
        assertEquals("весь набор, затем по одному", 4, seen.size)
    }

    private fun outbox() = LogOutbox(File(tmp.root, "outbox"), { clock }) { journal += it }

    @Test
    fun outboxSurvivesRestartAndWaitsLongerEachTime() {
        val e = UploadException(UploadFault.SERVER, "HTTP 500", 500)
        assertEquals(1, outbox().put(listOf(file("a.log")), "dev-1", "diag", "logs dialog", e))
        // Новый экземпляр = новый процесс.
        fun tick(): Int {
            val n = seen.size
            outbox().flush { m, part -> assertEquals("dev-1", m.device); send(part) }
            return seen.size - n
        }
        assertEquals("срок не вышел", 0, tick())
        for (pause in listOf(2, 5, 15, 60)) {
            clock += pause * 60_000L
            script += Act.Reply(500, "disk")
            assertEquals("пауза $pause мин", 1, tick())
            assertEquals("сразу не повторяем", 0, tick())
        }
        clock += 6 * 3600_000L
        assertEquals(1, tick())
        assertTrue(outbox().isEmpty())
        assertEquals("один и тот же код — сервер может узнать повтор", 1, seen.map { it.id }.toSet().size)
    }

    @Test
    fun outboxIsBounded() {
        val e = UploadException(UploadFault.SERVER, "HTTP 500", 500)
        repeat(5) {
            clock += 1_000L
            assertEquals(1, outbox().put(listOf(file("j$it.log"), file("host$it.apk", 9_000_000)), "d", "diag", null, e))
        }
        assertEquals(LogOutbox.MAX_PACKAGES, File(tmp.root, "outbox").list()!!.size)
        val got = ArrayList<String>()
        outbox().flush(force = true) { _, part -> got += part.map { it.name } }
        assertEquals(listOf("j2.log", "j3.log", "j4.log"), got)
        // Вечно не лежит и вечно не шлётся.
        outbox().put(listOf(file("old.log")), "d", "diag", null, e)
        repeat(40) {
            clock += UploadBackoff.MAX_MS
            outbox().flush { _, _ -> throw e }
        }
        assertTrue(outbox().isEmpty())
        assertTrue(journal.last(), journal.last().contains("удалён"))
        assertTrue(journal.count { "не ушёл" in it } <= LogOutbox.MAX_TRIES)
    }

    // ---- очередь поездок ----

    private val trips by lazy { tmp.newFolder("trips") }
    private fun trip(n: Int, bytes: Int = 4_000) = file("trip_$n.csv", bytes, trips).apply { setLastModified(clock - 86_400_000L + n) }
    private fun queue() = TripUploadQueue(trips, { clock }) { journal += it }
    private fun TripUploadQueue.go(max: Int = 2, manual: Boolean = false, target: String = "t", active: File? = null) =
        flush(url, target, active, max, manual) { send(it) }

    @Test
    fun serverFailureKeepsTripsAndDoesNotResendEveryTick() {
        val a = trip(1)
        trip(2)
        repeat(50) { script += Act.Reply(500, "No space left") }
        // Час тиков раз в 2 мин, каждый раз — как после перезапуска процесса.
        repeat(30) { queue().go(); clock += 120_000L }
        assertTrue("за час ушло ${seen.size} запросов", seen.size in 3..5)
        assertTrue(a.isFile && TripUploadPlan.pending(trips, url).size == 2)
        script.clear()
        clock += 3600_000L
        assertEquals("сервер ожил", 2, queue().go())
        assertEquals("повтора нет", 0, queue().go())
        assertEquals(listOf("trip_1.csv", "trip_2.csv"), seen.takeLast(2).flatMap { it.names })
        assertFalse(File(trips, TripUploadQueue.STATE).exists())
    }

    @Test
    fun rejectedTripDoesNotBlockTheQueue() {
        val bad = trip(1)
        trip(2)
        script += Act.Reply(413, "too big")
        assertEquals(1, queue().go())
        assertEquals(listOf("trip_1.csv", "trip_2.csv"), seen.flatMap { it.names })
        repeat(5) { clock += 3600_000L; assertEquals(0, queue().go()) }
        assertEquals("отклонённый больше не шлём", 2, seen.size)
        clock += TripUploadPlan.REJECT_MS
        assertEquals("через неделю — ещё раз", 1, queue().go())
        assertFalse(TripUploadPlan.rejectMark(bad).exists())
    }

    @Test
    fun buttonAndNewSettingsIgnorePause() {
        trip(1)
        script += Act.Reply(401, "key")
        assertEquals(0, queue().go())
        clock += 3600_000L
        assertEquals("ключ неверный: ждём 6 часов", 0, queue().go())
        assertEquals(1, seen.size)
        script += Act.Reply(401, "key")
        queue().go(manual = true)
        assertEquals(2, seen.size)
        assertEquals("ключ сменили", 1, queue().go(target = "other"))
    }

    /** Короткая стоянка: файл ещё допишут, отправка сразу дала бы дубль. */
    @Test
    fun tripThatMayContinueIsNotSentYet() {
        val f = trip(1).apply { setLastModified(clock - 60_000L) }
        assertEquals(0, queue().go())
        assertEquals("по кнопке — сразу", 1, queue().go(manual = true))
        f.appendText("more")
        f.setLastModified(clock - 60_000L)
        clock += 11 * 60_000L
        assertEquals(1, queue().go())
        File(trips, "trip_3.csv").apply { writeText("y".repeat(900)); setLastModified(clock) }
        File(trips, "trip_3.closed").writeText("1")
        assertEquals("«Новая поездка» — завершена, ждать нечего", 1, queue().go())
    }

    /** Отметку записать нельзя (диск полон): в этом процессе файл всё равно не уходит второй раз. */
    @Test
    fun missingMarkerDoesNotLoop() {
        val f = trip(1)
        File(TripUploadPlan.marker(f).path, "x").mkdirs() // на месте отметки непустой каталог
        val q = queue()
        assertEquals(1, q.go())
        repeat(5) { assertEquals(0, q.go()) }
        assertEquals(1, seen.size)
    }

    @Test
    fun backoffSurvivesClockJump() {
        assertTrue(UploadBackoff.due(nextAt = 100, now = 100))
        assertFalse(UploadBackoff.due(nextAt = 101, now = 100))
        assertTrue("часы ушли назад на год", UploadBackoff.due(clock + 365 * 86_400_000L, clock))
        val offline = UploadException(UploadFault.NO_CONNECT, "")
        assertEquals("нет сети — не дольше 15 мин", 15 * 60_000L, UploadBackoff.pauseMs(9, offline))
    }

    @Test
    fun diskLimitDropsSentTripsFirst() {
        val all = (1..14).map { trip(it, 1_000) }
        TripStore.writeAtomic(TripUploadPlan.marker(all[2]), "k")
        TripStore.writeAtomic(TripUploadPlan.rejectMark(all[0]), "k")
        File(trips, "trip_0.csv.rejected").writeText("сирота")
        File(trips, "trip_9.stats.tmp").apply { writeText("x"); setLastModified(1_000L) }
        assertEquals(listOf("trip_1.csv"), TripStore.pruneDir(trips, keep = 100, maxBytes = 12_000))
        assertFalse(all[0].exists() || all[2].exists() || TripUploadPlan.rejectMark(all[0]).exists())
        assertTrue(all[1].exists())
        assertFalse(File(trips, "trip_0.csv.rejected").exists() || File(trips, "trip_9.stats.tmp").exists())
        TripStore.pruneDir(trips, keep = 100, maxBytes = 1)
        assertEquals("последние остаются", 10, TripUploadPlan.tripFiles(trips).size)
    }
}
