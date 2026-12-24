package com.evolute.sleepfix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SleepLogTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun newLog(maxBytes: Int = SleepLog.MAX_BYTES): Pair<SleepLog, File> {
        val file = File(tmp.root, "sleepfix.log")
        return SleepLog(file, maxBytes) to file
    }

    @Test
    fun `line starts with device time`() {
        val (log, file) = newLog()
        log.line("  задание 808 отменено  ")
        val line = file.readLines().single()
        assertTrue(line, Regex("^\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}  задание 808 отменено$").matches(line))
    }

    @Test
    fun `blank lines are skipped`() {
        val (log, file) = newLog()
        log.line("   ")
        log.line("\n")
        assertFalse(file.exists())
    }

    @Test
    fun `stack trace continues with indentation and is cut`() {
        val (log, _) = newLog()
        log.err("boot", IllegalStateException("boom"))
        val lines = log.tail(100)
        assertEquals(0, lines.indexOfFirst { it.contains("ОШИБКА boot: boom") })
        // Строка с типом исключения и кадры стека — в одной записи журнала.
        val stack = lines.drop(1).flatMap { it.lines() }
        assertTrue(stack.first(), stack.first().endsWith("java.lang.IllegalStateException: boom"))
        val frames = stack.drop(1)
        assertTrue(frames.isNotEmpty())
        assertTrue(frames.size <= SleepLog.STACK_LINES)
        assertTrue(frames.all { it.startsWith("      at ") })
    }

    @Test
    fun `tail returns only the last lines and empty list without a file`() {
        val (log, _) = newLog()
        assertTrue(log.tail(5).isEmpty())
        (1..10).forEach { log.line("строка $it") }
        val tail = log.tail(3)
        assertEquals(3, tail.size)
        assertTrue(tail.last().endsWith("строка 10"))
    }

    @Test
    fun `journal is capped and keeps the newest half`() {
        val (log, file) = newLog(maxBytes = 400)
        (1..200).forEach { log.line("строка номер $it") }
        val lines = file.readLines()
        assertEquals(SleepLog.MARK, lines.first())
        assertTrue(lines.last().endsWith("строка номер 200"))
        assertTrue("размер ${file.length()}", file.length() <= 400L + 64L)
        // После обрезки остаются только свежие строки, старая половина удалена.
        fun number(line: String) = Regex("(\\d+)$").find(line)?.groupValues?.get(1)?.toInt() ?: 0
        assertTrue(lines.toString(), lines.drop(1).map(::number).all { it > 100 })
    }

    @Test
    fun `clear removes the file`() {
        val (log, file) = newLog()
        log.line("x")
        assertTrue(file.exists())
        log.clear()
        assertFalse(file.exists())
    }

    @Test
    fun `format puts every continuation on its own indented line`() {
        val s = SleepLog.format(0L, "первая\r\nвторая\rтретья\n")
        assertTrue(s, s.substring(0, 14).all { it.isDigit() || it == '-' || it == ' ' || it == ':' })
        assertEquals("  первая\n      вторая\n      третья", s.substring(14))
    }
}
