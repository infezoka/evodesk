package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** Докачка OTA: смещение Range по уже скачанному файлу. */
class UpdaterResumeTest {

    @Test
    fun `resume from existing part`() {
        assertEquals(0L, Updater.resumeOffset(0L, 1000L))
        assertEquals(400L, Updater.resumeOffset(400L, 1000L))
        assertEquals(1000L, Updater.resumeOffset(1000L, 1000L))
    }

    @Test
    fun `oversized part restarts from zero`() {
        // Иначе Range за концом файла → HTTP 416 на все попытки.
        assertEquals(0L, Updater.resumeOffset(1500L, 1000L))
    }

    @Test
    fun `unknown size keeps existing part`() {
        assertEquals(700L, Updater.resumeOffset(700L, -1L))
        assertEquals(700L, Updater.resumeOffset(700L, 0L))
        assertEquals(0L, Updater.resumeOffset(-5L, -1L))
    }
}
