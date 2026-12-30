package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Прогресс OTA: проценты/МБ, этапы, троттлинг, журнал без спама, Content-Range (docs/OTA.md). */
class UpdateProgressTest {

    private val total = (83.7 * 1048576).toLong()

    @Test
    fun `percent and size text`() {
        assertEquals(0, UpdateProgressFormat.percent(0, 1000))
        assertEquals(42, UpdateProgressFormat.percent(420, 1000))
        assertEquals(100, UpdateProgressFormat.percent(1000, 1000))
        assertEquals(100, UpdateProgressFormat.percent(1500, 1000))
        assertEquals(0, UpdateProgressFormat.percent(-5, 1000))
        assertNull(UpdateProgressFormat.percent(10, 0))
        assertNull(UpdateProgressFormat.percent(10, -1))
        assertEquals("0.0", UpdateProgressFormat.mb(0))
        assertEquals("1.5", UpdateProgressFormat.mb(1572864))
        assertEquals("12.0 МБ", UpdateProgressFormat.sizeText(12L * 1048576, -1))
    }

    @Test
    fun `journal lines per stage`() {
        val done = (total * 42) / 100 + 100   // без +100 целочисленное деление даёт 41%
        val s = UpdateState("1.78", UpdateStage.DOWNLOAD, done, total)
        assertEquals(42, s.percent)
        assertEquals("Обновление 1.78: скачивание 42% (35.2/83.7 МБ)", UpdateProgressFormat.journalLine(s))
        assertEquals(
            "Обновление 1.78: скачивание (2.0 МБ)",
            UpdateProgressFormat.journalLine(UpdateState("1.78", UpdateStage.DOWNLOAD, 2L * 1048576, -1))
        )
        assertEquals("Обновление 1.78: проверка sha256",
            UpdateProgressFormat.journalLine(UpdateState("1.78", UpdateStage.VERIFY)))
        assertEquals("Обновление 1.78: установка",
            UpdateProgressFormat.journalLine(UpdateState("1.78", UpdateStage.INSTALL)))
        assertEquals("Обновление 1.78: ошибка: HTTP 500",
            UpdateProgressFormat.journalLine(UpdateState("1.78", UpdateStage.ERROR, message = "HTTP 500")))
        assertEquals("Обновление 1.78: готово",
            UpdateProgressFormat.journalLine(UpdateState("1.78", UpdateStage.DONE)))
    }

    @Test
    fun `stages and titles`() {
        assertEquals(UpdateStage.VERIFY, UpdateStage.of("verify"))
        assertEquals(UpdateStage.INSTALL, UpdateStage.of("install"))
        assertEquals(UpdateStage.DOWNLOAD, UpdateStage.of("???"))
        assertNull(UpdateState("1.78", UpdateStage.VERIFY, 10, 100).percent)
        assertTrue(UpdateState("1.78", UpdateStage.ERROR).finished)
        assertFalse(UpdateState("1.78", UpdateStage.INSTALL).finished)
        assertEquals("Шаг 2 из 3 · Проверка sha256", UpdateProgressFormat.stepText(UpdateStage.VERIFY))
        assertEquals("", UpdateProgressFormat.stepText(UpdateStage.DONE))
        assertEquals("Обновление EvoDeck", UpdateProgressFormat.title(UpdateState("?", UpdateStage.DOWNLOAD)))
        assertEquals("Обновление EvoDeck 1.78", UpdateProgressFormat.title(UpdateState("1.78", UpdateStage.DOWNLOAD)))
    }

    @Test
    fun `throttle limits rate but passes stage change and 100`() {
        val t = ProgressThrottle(300)
        assertTrue(t.shouldEmit(UpdateStage.DOWNLOAD, 0, 1000))
        assertFalse(t.shouldEmit(UpdateStage.DOWNLOAD, 1, 1100))      // слишком часто
        assertTrue(t.shouldEmit(UpdateStage.DOWNLOAD, 2, 1300))
        assertFalse(t.shouldEmit(UpdateStage.DOWNLOAD, 2, 1700))      // процент тот же
        assertTrue(t.shouldEmit(UpdateStage.DOWNLOAD, 100, 1710))     // 100% — всегда
        assertTrue(t.shouldEmit(UpdateStage.VERIFY, null, 1720))      // смена этапа — всегда
        assertFalse(t.shouldEmit(UpdateStage.VERIFY, null, 1800))
        assertTrue(t.shouldEmit(UpdateStage.ERROR, null, 1801))       // финал — всегда
    }

    @Test
    fun `throttle at most about 3 per second on fast stream`() {
        val t = ProgressThrottle(300)
        var emitted = 0
        // 10 с скачивания, колбэк каждые 50 мс, процент растёт.
        for (i in 0 until 200) if (t.shouldEmit(UpdateStage.DOWNLOAD, i / 2, i * 50L)) emitted++
        assertTrue("emitted=$emitted", emitted in 30..40)
    }

    @Test
    fun `journal gate logs start every 10 percent and stage change`() {
        val g = JournalGate(10)
        val logged = (0..100).filter { g.shouldLog(UpdateStage.DOWNLOAD, it) }
        assertEquals(listOf(0, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100), logged)
        assertTrue(g.shouldLog(UpdateStage.VERIFY, null))
        assertFalse(g.shouldLog(UpdateStage.VERIFY, null))
        assertTrue(g.shouldLog(UpdateStage.INSTALL, null))
        assertTrue(g.shouldLog(UpdateStage.DONE, null))
    }

    @Test
    fun `journal gate resume starts from current bucket`() {
        val g = JournalGate(10)
        assertTrue(g.shouldLog(UpdateStage.DOWNLOAD, 47))   // докачка с 47% — одна строка начала
        assertFalse(g.shouldLog(UpdateStage.DOWNLOAD, 49))
        assertTrue(g.shouldLog(UpdateStage.DOWNLOAD, 50))
    }

    @Test
    fun `content range parsing`() {
        assertEquals(ContentRange(100, 999, 1000), ContentRange.parse("bytes 100-999/1000"))
        assertEquals(ContentRange(0, 9, -1), ContentRange.parse("bytes 0-9/*"))
        assertEquals(ContentRange(5, 5, 6), ContentRange.parse("  Bytes 5-5/6 "))
        assertNull(ContentRange.parse(null))
        assertNull(ContentRange.parse("bytes */1000"))
        assertNull(ContentRange.parse("bytes 9-5/10"))
        assertNull(ContentRange.parse("items 0-1/2"))
    }

    @Test
    fun `progress total from metadata or headers`() {
        assertEquals(1000L, Updater.progressTotal(1000, 206, 2000, 50, 10))  // метаданные главнее
        assertEquals(2000L, Updater.progressTotal(-1, 206, 2000, 50, 10))
        assertEquals(60L, Updater.progressTotal(-1, 206, -1, 50, 10))
        assertEquals(500L, Updater.progressTotal(0, 200, -1, 500, 0))
        assertEquals(-1L, Updater.progressTotal(-1, 200, -1, -1, 0))
    }
}
