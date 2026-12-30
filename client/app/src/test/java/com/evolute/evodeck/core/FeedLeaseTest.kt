package com.evolute.evodeck.core

import com.evolute.evodeck.core.FeedHandover.AfterEnd
import com.evolute.evodeck.core.FeedHandover.Release
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Владение потоком машины между процессами и экранами (журнал 26.12.2026, docs/PERFORMANCE.md). */
class FeedLeaseTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun src(path: String) = listOf("src/main/java", "app/src/main/java")
        .map { File(it, "com/evolute/evodeck/$path") }.first { it.isFile }.readText()

    /** Другой процесс (`:cluster`), который взял поток и держит его, пока жив. */
    private fun leader(dir: File, who: String): Process {
        val java = File(System.getProperty("java.home"), "bin/java").path
        // Только нужное: полный classpath тестов на Windows может не влезть в командную строку.
        val cp = listOf(FeedLock::class.java, FeedLeaderMain::class.java, Unit::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()).path }.distinct().joinToString(File.pathSeparator)
        val p = ProcessBuilder(
            java, "-cp", cp, "com.evolute.evodeck.core.FeedLeaderMain", dir.path, who
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        assertEquals("OWNED", p.inputStream.bufferedReader().readLine())
        return p
    }

    // ---- занятый поток и смерть лидера ----

    @Test
    fun busyFeedIsNotTaken_andLeaderIsNamed() {
        val p = leader(tmp.root, "cluster pid=42")
        try {
            val mine = FeedLock(tmp.root)
            repeat(3) { assertEquals(FeedLock.Result.BUSY, mine.acquire("evodeck pid=1")) }
            assertFalse(mine.held)
            assertEquals("cluster pid=42", mine.leader())
        } finally {
            p.destroyForcibly().waitFor()
        }
    }

    @Test
    fun killedLeaderDoesNotLeaveTheFeedStuck() {
        val p = leader(tmp.root, "cluster pid=42")
        val mine = FeedLock(tmp.root)
        assertEquals(FeedLock.Result.BUSY, mine.acquire("evodeck pid=1"))
        p.destroyForcibly().waitFor()
        // Файлы остались, блокировки нет: её держала ОС за умершим процессом.
        assertTrue(File(tmp.root, FeedLock.LOCK).isFile)
        var r = FeedLock.Result.BUSY
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (r != FeedLock.Result.OWNED && System.nanoTime() < until) {
            r = mine.acquire("evodeck pid=1")
            if (r != FeedLock.Result.OWNED) Thread.sleep(50)
        }
        assertEquals(FeedLock.Result.OWNED, r)
        assertEquals("evodeck pid=1", mine.leader())
        mine.release()
    }

    @Test
    fun repeatedAcquireAndReleaseAreHarmless() {
        val l = FeedLock(tmp.root)
        repeat(3) { assertEquals(FeedLock.Result.OWNED, l.acquire("a")) }
        repeat(3) { l.release() }
        assertFalse(l.held)
        val p = leader(tmp.root, "b")
        assertEquals(FeedLock.Result.BUSY, l.acquire("a"))
        // Уборка не владельца чужую блокировку не снимает.
        l.release()
        assertEquals(FeedLock.Result.BUSY, l.acquire("a"))
        p.destroyForcibly().waitFor()
    }

    @Test
    fun brokenDirIsAnErrorNotOwnership() {
        val l = FeedLock(File(tmp.root, "нет/такой"))
        assertEquals(FeedLock.Result.ERROR, l.acquire("a"))
        assertFalse(l.held)
        assertTrue(l.error.isNotEmpty())
    }

    // ---- уход и возврат экранов ----

    @Test
    fun threeHomeScreens_firstClosedDoesNotDropTheFeed() {
        val ids = List(3) { FeedOwners.unique("home") }
        assertEquals("у каждого экрана своё имя", 3, ids.toSet().size)
        var o = ids.fold(FeedOwners()) { acc, id -> acc.add(id) }
        val got = ids.map { id ->
            val before = o
            o = o.remove(id)
            FeedHandover.onRelease(before, o, running = true, awake = true, lingering = false)
        }
        assertEquals(listOf(Release.KEEP, Release.KEEP, Release.LINGER), got)
    }

    @Test
    fun repeatedOnDestroyDoesNotCutTheLinger() {
        val one = FeedOwners().add("home#1")
        val none = one.remove("home#1")
        assertEquals(Release.LINGER, FeedHandover.onRelease(one, none, true, true, lingering = false))
        assertEquals(Release.KEEP, FeedHandover.onRelease(none, none.remove("home#1"), true, true, lingering = true))
    }

    @Test
    fun clusterAndSleepReleaseAtOnce() {
        val none = FeedOwners()
        val one = none.add("home#1")
        assertEquals(":cluster отдаёт сразу", Release.STOP, FeedHandover.onRelease(none, none, true, true, false))
        assertEquals("сон", Release.STOP, FeedHandover.onRelease(one, none, true, false, false))
        assertEquals("поток ещё не получен", Release.STOP, FeedHandover.onRelease(one, none, false, true, false))
    }

    /** `:cluster` верит отметке `vehicle.ui-wanted` 10 с: срок ожидания обязан быть короче. */
    @Test
    fun lingerIsShorterThanMarkerLife() {
        assertTrue(FeedHandover.LINGER_MS < 10_000L)
        assertTrue(src("ui/cluster/ClusterOverlayService.kt").contains("it.lastModified() < 10_000L"))
    }

    @Test
    fun handoverRetryIsFastThenCalm() {
        assertEquals(listOf(500L, 1_000L, 2_000L, 3_000L, 3_000L), (0..4).map { FeedHandover.retryMs(it) })
        assertEquals(3_000L, FeedHandover.retryMs(100_000))
    }

    /** Цикл кончился сам: раньше блокировка оставалась у процесса без потока и поток не поднимал никто. */
    @Test
    fun feedEndedByItselfIsRaisedAgain() {
        assertEquals(AfterEnd.RESUME, FeedHandover.afterEnd(wanted = true, awake = true))
        assertEquals(AfterEnd.ON_WAKE, FeedHandover.afterEnd(wanted = true, awake = false))
        assertEquals(AfterEnd.NOTHING, FeedHandover.afterEnd(wanted = false, awake = true))
        assertTrue(src("core/VehicleGateway.kt").contains("started.invokeOnCompletion"))
    }

    // ---- закрыли и открыли: основной процесс и приборка вместе ----

    /** Журнал и передачи за сеанс: настоящие правила обоих процессов, время по 100 мс. [opens] — когда экран открыт. */
    private class Session(val opens: List<LongRange>, endMs: Long, clusterYields: Boolean = true) {
        val log = mutableListOf<String>()
        var uiStarts = 0
        var clusterStarts = 0

        init {
            var owners = FeedOwners()
            var feed = ""
            var lingerAt = -1L
            var marker = Long.MIN_VALUE / 2
            var data = 0L
            var tryAt = -1L
            var attempt = 0
            var name = ""
            val uiWait = FeedWait()
            val clusterWait = FeedWait()
            for (t in 0L..endMs step 100) {
                val open = opens.any { t in it }
                if (open && name.isEmpty()) {
                    name = FeedOwners.unique("home")
                    owners = owners.add(name)
                    lingerAt = -1L
                    if (feed != "ui") { tryAt = t; attempt = 0 }
                    marker = t
                }
                if (!open && name.isNotEmpty()) {
                    val before = owners
                    owners = owners.remove(name)
                    name = ""
                    when (FeedHandover.onRelease(before, owners, feed == "ui", true, lingerAt >= 0)) {
                        Release.LINGER -> lingerAt = t + FeedHandover.LINGER_MS
                        Release.STOP -> { tryAt = -1L; marker = Long.MIN_VALUE / 2; uiWait.reset() }
                        Release.KEEP -> Unit
                    }
                }
                if (lingerAt in 0..t) { feed = ""; lingerAt = -1L; marker = Long.MIN_VALUE / 2 }
                if (tryAt in 0..t && owners.wanted) {
                    marker = t
                    if (feed.isEmpty()) {
                        feed = "ui"; uiStarts++; tryAt = -1L
                        uiWait.owned(t)?.let { log += "принят от ${it.from}" }
                    } else {
                        uiWait.busy(t, feed)?.let { log += "уже ведёт другой процесс" }
                        tryAt = t + FeedHandover.retryMs(attempt++)
                    }
                }
                if (feed.isNotEmpty()) data = t
                if (feed == "ui" && owners.wanted && t % 1_000 == 0L) marker = t
                // ClusterOverlayService.updateFromVehicle, раз в секунду.
                if (t % 1_000 == 300L) {
                    if (t - marker < 10_000L) {
                        if (feed == "cluster" && clusterYields) feed = ""
                    } else if (t - data >= 6_000L) {
                        if (feed.isEmpty()) { feed = "cluster"; clusterStarts++; clusterWait.owned(t) }
                        else if (feed != "cluster") clusterWait.busy(t, feed)?.let { log += "уже ведёт другой процесс" }
                    }
                }
            }
        }
    }

    @Test
    fun quickReopenKeepsTheSameFeed() {
        val opens = (0L until 5L).map { it * 13_000L..it * 13_000L + 9_900L }
        val s = Session(opens, 63_000)
        assertEquals("EvoCar запущен один раз", 1, s.uiStarts)
        assertEquals(0, s.clusterStarts)
        assertEquals(emptyList<String>(), s.log)
    }

    /** Закрыли надолго: приборка взяла поток и отдала обратно. Это не сбой — одна строка о передаче, без «уже ведёт». */
    @Test
    fun longCloseIsAnOrdinaryHandover() {
        val s = Session(listOf(0L..10_000L, 60_000L..90_000L), 90_000)
        assertEquals(2, s.uiStarts)
        assertEquals(1, s.clusterStarts)
        assertEquals(listOf("принят от cluster"), s.log)
    }

    @Test
    fun stuckLeaderIsReportedOnce() {
        val s = Session(listOf(0L..10_000L, 60_000L..180_000L), 180_000, clusterYields = false)
        assertEquals(listOf("уже ведёт другой процесс"), s.log)
    }

    /** Ждали, ушли, вернулись через час: срок считается заново. */
    @Test
    fun oldWaitIsForgotten() {
        val w = FeedWait()
        assertEquals(null, w.busy(0, "a"))
        assertEquals(5_000L, w.busy(5_000, "a"))
        assertEquals("одна строка", null, w.busy(8_000, "a"))
        assertEquals("новое ожидание", null, w.busy(3_600_000, "b"))
        assertEquals(FeedWait.Got(500, "b"), w.owned(3_600_500))
        assertEquals("ждать не пришлось", null, w.owned(3_601_000))
        w.busy(4_000_000, "a")
        assertEquals("срок вышел без попыток", null, w.owned(5_000_000))
        assertTrue(FeedHandover.retryMs(100) < FeedWait.GAP_MS)
    }

    // ---- «экран закрыт» ----

    @Test
    fun threeClosedScreensGiveOneLine() {
        val s = OpenScreens()
        val ids = List(3) { FeedOwners.unique("home") }
        ids.forEach { id -> repeat(2) { s.enter(id) } }
        assertEquals("одна строка на три экрана", 1, ids.count { s.leave(it) })
        assertEquals("повторный onDestroy молчит", 0, ids.count { s.leave(it) })
        s.enter("home#x")
        assertTrue("после нового открытия — снова одна", s.leave("home#x"))
    }

    @Test
    fun homeUsesItsOwnNameEverywhere() {
        val home = src("ui/home/HomeActivity.kt")
        listOf(
            "VehicleGateway.start(ctx, owner = me)", "VehicleGateway.stop(me)", "MediaMonitor.start(ctx, me)",
            "ScenarioRuntime.start(ctx, screen = me)", "ScenarioRuntime.stop(me)"
        ).forEach { assertTrue(it, home.contains(it)) }
        assertNotEquals(FeedOwners.unique("home"), FeedOwners.unique("home"))
    }

    // ---- одна работа сценариев ----

    @Test
    fun repeatedStartRunsOnce() {
        val job = SoloJob(CoroutineScope(Dispatchers.IO))
        val runs = CopyOnWriteArrayList<Int>()
        val up = CountDownLatch(1)
        assertTrue(job.start { runs += 1; up.countDown(); awaitCancellation() })
        assertTrue(up.await(5, TimeUnit.SECONDS))
        repeat(3) { assertFalse(job.start { runs += 2 }) }
        assertTrue(job.active)
        Thread.sleep(100)
        assertEquals(listOf(1), runs.toList())
    }

    /** Смена профиля дважды подряд, пока старый шаг ещё в блокирующем вызове: вместе не работают никогда. */
    @Test
    fun replaceWaitsForTheBlockedStep_evenTwice() {
        val job = SoloJob(CoroutineScope(Dispatchers.IO))
        val log = CopyOnWriteArrayList<String>()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val done = CountDownLatch(1)
        job.start {
            entered.countDown()
            // Отмена блокирующий вызов не прерывает.
            gate.await(10, TimeUnit.SECONDS)
            log += "старый закончил"
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        job.replace { log += "промежуточный" }
        job.replace { log += "новый начал"; done.countDown() }
        Thread.sleep(150)
        assertEquals(emptyList<String>(), log.toList())
        gate.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("старый закончил", "новый начал"), log.toList())
    }
}

/** Точка входа дочерней JVM: берёт поток и живёт, пока не убьют. */
internal object FeedLeaderMain {
    @JvmStatic
    fun main(args: Array<String>) {
        println(FeedLock(File(args[0])).acquire(args[1]))
        System.out.flush()
        Thread.sleep(60_000)
    }
}
