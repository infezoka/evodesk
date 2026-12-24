package com.evolute.evodeck.core.dim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Восстановление затемнения и запись bar.dim (чистые функции). */
class ScreenDimRestoreTest {

    @Test
    fun `start restore only when process has not applied dim yet`() {
        assertEquals("start", ScreenDim.RESTORE_START)
        // Переустановка/перезапуск процесса: восстанавливаем.
        assertTrue(ScreenDim.shouldRestore(ScreenDim.RESTORE_START, appliedInProcess = false))
        // Пользователь уже выбрал процент (или будильник применил) — onResume не перебивает.
        assertFalse(ScreenDim.shouldRestore(ScreenDim.RESTORE_START, appliedInProcess = true))
    }

    @Test
    fun `boot restore always runs`() {
        assertTrue(ScreenDim.shouldRestore("boot", appliedInProcess = false))
        assertTrue(ScreenDim.shouldRestore("boot", appliedInProcess = true))
    }

    @Test
    fun `bar dim value text`() {
        assertEquals("off", BarDim.valueText(0))
        assertEquals("off", BarDim.valueText(-2))
        assertEquals("1", BarDim.valueText(1))
        assertEquals("60", BarDim.valueText(60))
        assertEquals("90", BarDim.valueText(150))
    }

    @Test
    fun `bar dim write keeps inode`() {
        val cmd = BarDim.writeCommand(40)
        // Запись на месте (printf > file), без mv/rm: агент держит fd открытым.
        assertTrue(cmd.contains("printf '%s' '40' > /data/local/tmp/evodeck/bar.dim"))
        assertFalse(cmd.contains("mv "))
        assertFalse(cmd.contains("rm "))
        assertTrue(BarDim.writeCommand(0).contains("'off'"))
    }

    @Test
    fun `leftover bar dim is cleared when there is nothing to show`() {
        val src = listOf(java.io.File("src/main/java"), java.io.File("app/src/main/java")).first { it.isDirectory }
            .let { java.io.File(it, "com/evolute/evodeck/core/dim/ScreenDim.kt").readText() }
        val restore = src.substringAfter("fun restore(ctx: Context")
        assertTrue(restore.substringAfter("if (!isActive(p))").substringBefore("return Result.OFF").contains("BarDim.clearLeftover(app)"))
        assertTrue(restore.substringAfter("if (!canOverlay(app))").substringBefore("return Result.NO_PERMISSION").contains("BarDim.clearLeftover(app)"))
    }
}
