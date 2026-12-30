package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class JournalFileTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun rotateOnlyWhenNonEmptyAndOverLimit() {
        assertFalse(JournalFile.shouldRotate(0L, 10_000L, max = 100L))
        assertFalse(JournalFile.shouldRotate(50L, 50L, max = 100L))
        assertTrue(JournalFile.shouldRotate(60L, 50L, max = 100L))
    }

    @Test
    fun appendWritesLines() {
        val f = File(tmp.root, JournalFile.NAME)
        assertTrue(JournalFile.append(f, listOf("a", "b")))
        assertTrue(JournalFile.append(f, listOf("c")))
        assertEquals("a\nb\nc\n", f.readText())
    }

    @Test
    fun appendRotatesIntoSingleBackup() {
        val f = File(tmp.root, JournalFile.NAME)
        val bak = JournalFile.backupOf(f)
        JournalFile.append(f, listOf("x".repeat(80)), max = 100L)
        JournalFile.append(f, listOf("y".repeat(80)), max = 100L)
        assertEquals("x".repeat(80) + "\n", bak.readText())
        assertEquals("y".repeat(80) + "\n", f.readText())
        JournalFile.append(f, listOf("z".repeat(80)), max = 100L)
        // Старая копия заменяется: на диске не больше двух файлов.
        assertEquals("y".repeat(80) + "\n", bak.readText())
        assertEquals("z".repeat(80) + "\n", f.readText())
    }

    @Test
    fun emptyBatchIsNoop() {
        val f = File(tmp.root, JournalFile.NAME)
        assertTrue(JournalFile.append(f, emptyList()))
        assertFalse(f.exists())
    }
}
