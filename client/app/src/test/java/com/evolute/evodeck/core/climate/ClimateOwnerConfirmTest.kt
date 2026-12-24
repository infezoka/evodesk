package com.evolute.evodeck.core.climate

import com.evolute.evodeck.core.ShellResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/** Разрешение владельцем управления климатом из UI. */
class ClimateOwnerConfirmTest {

    private val file = ClimateRuntime.CONFIRM_FILE

    @Test
    fun tokensAreCommandControlsOnly() {
        assertEquals(
            listOf("temp", "fan", "auto", "ac", "airflow", "defrost", "power", "rear_defrost", "recirc"),
            ClimateOwnerConfirm.TOKENS
        )
        assertFalse("heat" in ClimateOwnerConfirm.TOKENS)
        // Записанные токены читаются политикой ровно как полный набор.
        assertEquals(
            ClimateOwnerConfirm.EXPECTED,
            ClimatePolicy.parseConfirmed(ClimateOwnerConfirm.TOKENS.joinToString(" "))
        )
    }

    @Test
    fun grantCommandWritesFileWithRights() {
        val cmd = ClimateOwnerConfirm.grantCommand()
        assertEquals(
            "mkdir -p /data/local/tmp/evodeck && echo " +
                "'temp fan auto ac airflow defrost power rear_defrost recirc' > $file " +
                "&& chmod 666 $file && cat $file",
            cmd
        )
    }

    @Test
    fun revokeCommandDeletesAndChecks() {
        val cmd = ClimateOwnerConfirm.revokeCommand()
        assertTrue(cmd.startsWith("rm -f $file;"))
        assertTrue(cmd.contains("REVOKED"))
    }

    @Test
    fun grantOkWhenReadbackFull() {
        var sent = ""
        val r = ClimateOwnerConfirm.execute(grant = true, run = { c ->
            sent = c
            ShellResult(0, "temp fan auto ac airflow defrost power rear_defrost recirc\n")
        })
        assertEquals(ClimateOwnerConfirm.grantCommand(), sent)
        assertEquals(ClimateOwnerConfirm.Result.Ok(ClimateOwnerConfirm.EXPECTED), r)
    }

    @Test
    fun grantFailsOnErrorOrPartialReadback() {
        val denied = ClimateOwnerConfirm.execute(grant = true, run = {
            ShellResult(1, "sh: can't create /data/local/tmp/evodeck/climate-confirmed: Permission denied")
        })
        assertTrue(denied is ClimateOwnerConfirm.Result.Failed)
        assertTrue((denied as ClimateOwnerConfirm.Result.Failed).reason.contains("код 1"))
        val partial = ClimateOwnerConfirm.execute(grant = true, run = { ShellResult(0, "temp fan") })
        assertTrue(partial is ClimateOwnerConfirm.Result.Failed)
    }

    @Test
    fun noAdbGivesReasonWithoutCrash() {
        val r = ClimateOwnerConfirm.execute(grant = true, run = { throw IOException("Connection refused") })
        assertTrue(r is ClimateOwnerConfirm.Result.Failed)
        assertTrue((r as ClimateOwnerConfirm.Result.Failed).reason.contains("ADB недоступен"))
        assertTrue(r.reason.contains("Connection refused"))
        val rv = ClimateOwnerConfirm.execute(grant = false, run = { throw IllegalStateException("ADB не подключён") })
        assertTrue(rv is ClimateOwnerConfirm.Result.Failed)
    }

    /** Обрыв ADB (перезапуск adbd) повторяется; ответ shell — нет. */
    @Test
    fun grantRetriesOnlyOnAdbDrop() {
        var calls = 0
        val pauses = ArrayList<Long>()
        val ok = ClimateOwnerConfirm.execute(
            grant = true,
            run = {
                calls++
                if (calls < 3) throw IOException("Connection reset")
                ShellResult(0, ClimateOwnerConfirm.TOKENS.joinToString(" "))
            },
            attempts = 3,
            pause = { pauses += it }
        )
        assertEquals(ClimateOwnerConfirm.Result.Ok(ClimateOwnerConfirm.EXPECTED), ok)
        assertEquals(3, calls)
        assertEquals(listOf(ClimateOwnerConfirm.RETRY_PAUSE_MS, ClimateOwnerConfirm.RETRY_PAUSE_MS), pauses)

        calls = 0
        val denied = ClimateOwnerConfirm.execute(
            grant = true,
            run = { calls++; ShellResult(1, "Permission denied") },
            attempts = 3
        )
        assertTrue(denied is ClimateOwnerConfirm.Result.Failed)
        assertEquals(1, calls)

        calls = 0
        val down = ClimateOwnerConfirm.execute(
            grant = true,
            run = { calls++; throw IOException("Connection refused") },
            attempts = 3
        )
        assertEquals(3, calls)
        assertTrue((down as ClimateOwnerConfirm.Result.Failed).reason.contains("Connection refused"))
    }

    /** Регрессия 1.114: сбой чтения после «Разрешить» сбрасывал разрешение в пустое. */
    @Test
    fun failedReadKeepsKnownConfirmation() {
        val full = ClimateOwnerConfirm.EXPECTED
        assertEquals(full, ClimateOwnerConfirm.afterRead(full, null))
        assertEquals(emptySet<ClimateControl>(), ClimateOwnerConfirm.afterRead(emptySet(), null))
        // Файла нет (cat молчит) — честный сброс.
        assertEquals(emptySet<ClimateControl>(), ClimateOwnerConfirm.afterRead(full, ""))
        assertEquals(setOf(ClimateControl.TEMP), ClimateOwnerConfirm.afterRead(full, "temp\n"))
    }

    @Test
    fun writeResultAppliesImmediately() {
        val okGrant = ClimateOwnerConfirm.Result.Ok(ClimateOwnerConfirm.EXPECTED)
        assertEquals(ClimateOwnerConfirm.EXPECTED, ClimateOwnerConfirm.afterWrite(emptySet(), true, okGrant))
        assertEquals(
            emptySet<ClimateControl>(),
            ClimateOwnerConfirm.afterWrite(ClimateOwnerConfirm.EXPECTED, false, ClimateOwnerConfirm.Result.Ok(emptySet()))
        )
        val failed = ClimateOwnerConfirm.Result.Failed("x")
        assertEquals(setOf(ClimateControl.FAN), ClimateOwnerConfirm.afterWrite(setOf(ClimateControl.FAN), true, failed))
        // После записи карточка сразу активна (свежие данные, климат включён).
        val now = 10_000L
        val s = ClimateState(targetTemp = 22.0, fan = 3, power = true, receivedAt = now - 100)
        val set = ClimateOwnerConfirm.afterWrite(emptySet(), true, okGrant)
        assertTrue(ClimateCardModel.temp(22.0, true, set, s, now).up != null)
    }

    @Test
    fun revokeParsing() {
        assertEquals(
            ClimateOwnerConfirm.Result.Ok(emptySet()),
            ClimateOwnerConfirm.execute(grant = false, run = { ShellResult(0, "REVOKED\n") })
        )
        assertTrue(ClimateOwnerConfirm.execute(grant = false, run = { ShellResult(0, "STILL_EXISTS") })
            is ClimateOwnerConfirm.Result.Failed)
        assertTrue(ClimateOwnerConfirm.execute(grant = false, run = { ShellResult(0, "") })
            is ClimateOwnerConfirm.Result.Failed)
    }

    @Test
    fun uiStateFileIsSourceOfTruth() {
        val full = ClimateOwnerConfirm.EXPECTED
        assertEquals(ClimateOwnerConfirm.UiState.CONFIRMED, ClimateOwnerConfirm.uiState(full, false))
        assertEquals(ClimateOwnerConfirm.UiState.CONFIRMED, ClimateOwnerConfirm.uiState(full, true))
        assertEquals(ClimateOwnerConfirm.UiState.PARTIAL, ClimateOwnerConfirm.uiState(setOf(ClimateControl.TEMP), false))
        assertEquals(ClimateOwnerConfirm.UiState.NOT_CONFIRMED, ClimateOwnerConfirm.uiState(emptySet(), false))
        // Флаг есть, файла нет (например, очистили /data/local/tmp) — честно говорим, что пропало.
        assertEquals(ClimateOwnerConfirm.UiState.LOST, ClimateOwnerConfirm.uiState(emptySet(), true))
    }

    @Test
    fun confirmedEnablesCardButtons() {
        val now = 10_000L
        val s = ClimateState(targetTemp = 22.0, ac = false, power = true, receivedAt = now - 100)
        val before = ClimateCardModel.button(ClimateCardKey.AC, true, emptySet(), s, now)
        val after = ClimateCardModel.button(ClimateCardKey.AC, true, ClimateOwnerConfirm.EXPECTED, s, now)
        assertFalse(before.enabled)
        assertTrue(after.enabled)
        assertFalse(ClimateCardModel.button(ClimateCardKey.HEAT, true, ClimateOwnerConfirm.EXPECTED, s, now).enabled)
    }

    /** 1.50: старый полный набор (6) дописывается до 9; ручной частичный — нет. */
    @Test
    fun migrationOnlyExtendsLegacyFullGrant() {
        assertEquals(6, ClimateOwnerConfirm.LEGACY.size)
        assertTrue(ClimateOwnerConfirm.EXPECTED.containsAll(ClimateOwnerConfirm.LEGACY))
        assertTrue(ClimateOwnerConfirm.needsMigration(ClimateOwnerConfirm.LEGACY, ownerPref = true))
        // Без флага владельца в prefs — не трогаем.
        assertFalse(ClimateOwnerConfirm.needsMigration(ClimateOwnerConfirm.LEGACY, ownerPref = false))
        // Уже полный — нечего дописывать.
        assertFalse(ClimateOwnerConfirm.needsMigration(ClimateOwnerConfirm.EXPECTED, ownerPref = true))
        // Ручной частичный набор (`temp fan`) — решение владельца, не расширяем.
        assertFalse(
            ClimateOwnerConfirm.needsMigration(setOf(ClimateControl.TEMP, ClimateControl.FAN), ownerPref = true)
        )
        assertFalse(ClimateOwnerConfirm.needsMigration(emptySet(), ownerPref = true))
    }

    /** Двойной тап: тумблеры защищены, состояние каждого читается из снимка. */
    @Test
    fun toggleControlsAndTheirState() {
        assertEquals(
            setOf(
                ClimateControl.POWER, ClimateControl.AUTO, ClimateControl.AC,
                ClimateControl.DEFROST, ClimateControl.REAR_DEFROST, ClimateControl.RECIRC
            ),
            ClimateCardModel.TOGGLE_CONTROLS
        )
        val s = ClimateState(power = true, auto = false, ac = true, defrost = false, rearDefrost = true, recirc = false)
        assertEquals(true, ClimateCardModel.toggleState(s, ClimateControl.POWER))
        assertEquals(false, ClimateCardModel.toggleState(s, ClimateControl.AUTO))
        assertEquals(true, ClimateCardModel.toggleState(s, ClimateControl.AC))
        assertEquals(false, ClimateCardModel.toggleState(s, ClimateControl.DEFROST))
        assertEquals(true, ClimateCardModel.toggleState(s, ClimateControl.REAR_DEFROST))
        assertEquals(false, ClimateCardModel.toggleState(s, ClimateControl.RECIRC))
        // Вентилятор/обдув/уставка — не тумблеры: повтор нажатия законен.
        assertEquals(null, ClimateCardModel.toggleState(s, ClimateControl.FAN))
        assertFalse(ClimateControl.FAN in ClimateCardModel.TOGGLE_CONTROLS)
        assertFalse(ClimateControl.AIRFLOW in ClimateCardModel.TOGGLE_CONTROLS)
        // Заднее стекло можно включить и при неизвестном статусе (кнопка всегда активна).
        assertEquals("1", ClimateCommands.rearDefrost(ClimateState(), true)!!.value)
        assertEquals(null, ClimateCommands.recirc(s, false))
        assertEquals("1", ClimateCommands.recirc(s, true)!!.value)
    }

    @Test
    fun readDistinguishesNoFileFromFailure() {
        fun read(out: String) = ClimateOwnerConfirm.parseRead(ShellResult(0, out))
        assertEquals("temp fan", read("temp fan\n\nEVO_READ_OK\n"))
        assertEquals("файла нет", "", read("EVO_READ_NONE\n"))
        assertEquals("файл пуст", "", read("\nEVO_READ_OK\n"))
        // Раньше всё это считалось «файла нет» и сбрасывало разрешение.
        assertEquals(null, read(""))
        assertEquals(null, read("temp fan auto"))
        assertEquals(null, read("cat: climate-confirmed: Permission denied"))
        val full = ClimateOwnerConfirm.EXPECTED
        assertEquals(full, ClimateOwnerConfirm.afterRead(full, read("")))
        assertEquals(emptySet<ClimateControl>(), ClimateOwnerConfirm.afterRead(full, read("EVO_READ_NONE")))
    }

    /** Те же команды, что уходят в adb, — в настоящем sh (Linux; на Windows пропускается). */
    @Test
    fun commandsWorkInRealShell() {
        val sh = File(System.getenv("EVODECK_SH") ?: "/bin/sh")
        assumeTrue("нужен sh", sh.canExecute())
        val dir = File.createTempFile("climate", "").apply { delete() }
        val f = File(dir, "climate-confirmed").path
        fun run(cmd: String): ShellResult {
            val p = ProcessBuilder(sh.path, "-c", cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            return ShellResult(p.waitFor(), out)
        }
        try {
            assertEquals("", ClimateOwnerConfirm.parseRead(run(ClimateOwnerConfirm.readCommand(f))))
            val granted = ClimateOwnerConfirm.parseGrant(run(ClimateOwnerConfirm.grantCommand(f)))
            assertEquals(ClimateOwnerConfirm.Result.Ok(ClimateOwnerConfirm.EXPECTED), granted)
            val text = ClimateOwnerConfirm.parseRead(run(ClimateOwnerConfirm.readCommand(f)))
            assertEquals(ClimateOwnerConfirm.EXPECTED, ClimatePolicy.parseConfirmed(text))
            // Правили вручную, без перевода строки в конце.
            File(f).writeText("temp fan")
            assertEquals("temp fan", ClimateOwnerConfirm.parseRead(run(ClimateOwnerConfirm.readCommand(f))))
            assertEquals(
                ClimateOwnerConfirm.Result.Ok(emptySet()),
                ClimateOwnerConfirm.parseRevoke(run(ClimateOwnerConfirm.revokeCommand(f)))
            )
            // Записать нельзя (вместо каталога — файл): отказ с причиной, а не «ok».
            dir.deleteRecursively()
            dir.writeText("")
            val denied = ClimateOwnerConfirm.parseGrant(run(ClimateOwnerConfirm.grantCommand(f)))
            assertTrue(denied.toString(), (denied as ClimateOwnerConfirm.Result.Failed).reason.contains("запись не удалась"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rightsGoToJournalAsOneLine() {
        assertEquals(
            "0 | u:r:su:s0 | drwxr-xr-x 9 root root evodeck",
            ClimateOwnerConfirm.rightsLine(ShellResult(0, "0\nu:r:su:s0\u0000\ndrwxr-xr-x 9 root root evodeck\n"))
        )
    }
}
