package com.evolute.evodeck.core.trip

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Очередь загрузки: повторная отправка 20.12.2026 (`trip_20261220_205452.csv` каждые 2 мин). */
class TripUploadPlanTest {
    private lateinit var dir: File
    private val url = "https://example.invalid/v1/logs"

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("trips").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun csv(name: String, bytes: Int = 4_000, mtime: Long = 1_700_000_000_000L): File =
        File(dir, name).apply {
            writeText("h".repeat(bytes))
            setLastModified(mtime)
        }

    /** Как TripUploader.sendLocked после ответа 2xx. */
    private fun markUploaded(f: File, u: String = url) =
        TripUploadPlan.marker(f).writeText(TripUploadPlan.key(u, f))

    @Test
    fun uploadedFileIsNotQueuedAgain() {
        val f = csv("trip_20261220_205452.csv")
        assertEquals(listOf(f), TripUploadPlan.pending(dir, url))
        markUploaded(f)
        assertTrue(TripUploadPlan.isUploaded(url, f))
        // Повторные проходы очереди (раз в 2 мин) файл больше не берут.
        repeat(10) { assertTrue(TripUploadPlan.pending(dir, url).isEmpty()) }
    }

    @Test
    fun changedFileIsQueuedAgain() {
        val f = csv("trip_20261220_205452.csv", mtime = 1_700_000_000_000L)
        markUploaded(f)
        // Продолжение поездки после сна дописало CSV.
        f.appendText("more rows")
        f.setLastModified(1_700_000_600_000L)
        assertEquals(listOf(f), TripUploadPlan.pending(dir, url))
    }

    @Test
    fun otherServerQueuesAgain() {
        val f = csv("trip_a.csv")
        markUploaded(f)
        assertTrue(TripUploadPlan.pending(dir, url).isEmpty())
        assertEquals(listOf(f), TripUploadPlan.pending(dir, "https://other.invalid/up"))
    }

    @Test
    fun keyIgnoresUrlWhitespace() {
        val f = csv("trip_a.csv")
        markUploaded(f, "  $url ")
        assertTrue(TripUploadPlan.isUploaded(url, f))
    }

    @Test
    fun activeTripIsNeverQueued() {
        val old = csv("trip_20261220_172450.csv", mtime = 1_700_000_000_000L)
        val active = csv("trip_20261220_205452.csv", mtime = 1_700_000_900_000L)
        assertEquals(listOf(old), TripUploadPlan.pending(dir, url, active))
        // После закрытия поездки (active = null) она попадает в очередь — не теряется.
        assertEquals(listOf(old, active), TripUploadPlan.pending(dir, url, null))
    }

    @Test
    fun newFilesQueuedOldestFirstAndEmptySkipped() {
        val a = csv("trip_1.csv", mtime = 1_700_000_000_000L)
        val b = csv("trip_2.csv", mtime = 1_700_000_100_000L)
        csv("trip_3.csv", bytes = 100, mtime = 1_700_000_200_000L) // только заголовок
        File(dir, "trip_1.stats").writeText("x")
        File(dir, "live.stats").writeText("x")
        markUploaded(a)
        val c = csv("trip_4.csv", mtime = 1_700_000_300_000L)
        assertEquals(listOf(b, c), TripUploadPlan.pending(dir, url))
    }

    @Test
    fun corruptMarkerMeansNotUploaded() {
        val f = csv("trip_a.csv")
        TripUploadPlan.marker(f).writeText("garbage")
        assertFalse(TripUploadPlan.isUploaded(url, f))
        assertFalse(TripUploadPlan.isUploaded(null, "k"))
    }

    @Test
    fun replyOk() {
        assertTrue(TripUploadPlan.replyOk(200, """{"ok":true,"device":"F515","kind":"trip","saved":["a"]}"""))
        assertTrue(TripUploadPlan.replyOk(201, ""))
        assertTrue(TripUploadPlan.replyOk(204, null))
        assertTrue(TripUploadPlan.replyOk(200, "OK"))
        assertFalse(TripUploadPlan.replyOk(200, """{"ok": false, "error":"disk full"}"""))
        assertFalse(TripUploadPlan.replyOk(500, """{"ok":true}"""))
        assertFalse(TripUploadPlan.replyOk(401, "unauthorized"))
    }

    @Test
    fun pruneRemovesMarkersWithCsvAndOrphans() {
        val keep = csv("trip_2.csv", mtime = 1_700_000_100_000L)
        val drop = csv("trip_1.csv", mtime = 1_700_000_000_000L)
        markUploaded(keep)
        markUploaded(drop)
        File(dir, "trip_0.csv.uploaded").writeText("orphan")
        TripStore.pruneDir(dir, keep = 1)
        assertTrue(keep.isFile)
        assertTrue(TripUploadPlan.marker(keep).isFile)
        assertFalse(drop.exists())
        assertFalse(TripUploadPlan.marker(drop).exists())
        assertFalse(File(dir, "trip_0.csv.uploaded").exists())
    }
}
