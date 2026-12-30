package com.evolute.sleepfix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Поведение BootReceiver по тумблеру «Автозапуск при загрузке»: включён — исправление
 * выполняется само, выключен — машина не получает ни одной команды, а в журнале есть
 * причина. Экран приложение при этом не открывает (открывать нечем: `SelfOpen` удалён).
 */
class BootFixTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val machine = FakeShell()
    private val log by lazy { SleepLog(File(tmp.root, "sleepfix.log")) }
    private val journal: String get() = log.tail(500).joinToString("\n")

    /** Тот же вызов, что делает BootReceiver после загрузки, только с фейковой машиной. */
    private fun boot(enabled: Boolean): Boolean = BootFix.run(enabled, log) {
        Maintenance.apply(machine, force = false, log = log, reason = "boot")
    }

    @Test
    fun `autostart is on by default`() {
        assertTrue("свежая установка исправляет сама", Settings.autostartFrom(null))
        assertTrue(Settings.autostartFrom(true))
        assertFalse(Settings.autostartFrom(false))
        assertEquals(true, Settings.DEFAULT_AUTOSTART)
    }

    @Test
    fun `toggle off leaves the machine untouched`() {
        val ran = boot(enabled = false)

        assertFalse("работа не должна выполняться", ran)
        assertTrue("машина не должна получать команд: ${machine.commands}", machine.commands.isEmpty())
        assertTrue(journal, journal.contains(BootFix.SKIP_REASON))
        assertTrue(journal, journal.contains("только кнопкой"))
    }

    @Test
    fun `toggle on cancels job 808 and plans the trim`() {
        machine.sysStampSec = machine.nowSec - 4 * 24 * 3600L

        val ran = boot(enabled = true)

        assertTrue(ran)
        assertFalse("задание должно быть отменено", machine.jobPresent)
        assertEquals(FstrimFix.cancelCommand(), machine.commands.first())
        assertTrue(journal, journal.contains("fix[boot]: задание 808 → CANCELLED"))
        assertTrue(journal, journal.contains("trim[boot]: запланирована"))
    }

    @Test
    fun `enabled boot does not open the screen`() {
        boot(enabled = true)

        // Ни одной команды вне обрезки и отмены задания: am start/startActivity в коде нет.
        assertTrue(
            machine.commands.toString(),
            machine.commands.none { it.contains("am start") || it.contains("startActivity") }
        )
    }
}
