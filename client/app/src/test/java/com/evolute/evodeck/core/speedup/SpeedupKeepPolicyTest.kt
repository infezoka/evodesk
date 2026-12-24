package com.evolute.evodeck.core.speedup

import com.evolute.evodeck.core.speedup.SpeedupKeepPolicy.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedupKeepPolicyTest {

    private val min = 60_000L
    private val t0 = SpeedupKeepPolicy.MIN_UPTIME_MS
    private val drift = SpeedupKeepPolicy.parse("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1")
    private val ok = SpeedupKeepPolicy.parse("SPEEDUP_OK boot=42 active=41")
    private val fail = SpeedupKeepPolicy.parse("SPEEDUP_FAIL services")

    @Test
    fun silentRightAfterBoot() {
        val p = SpeedupKeepPolicy()
        // Ранний запуск EvoDeck: HomeActivity.onResume на 10-й секунде.
        assertFalse(p.due(10_000L))
        assertFalse(p.due(t0 - 1))
        assertTrue(p.due(t0))
    }

    @Test
    fun repairsOnlyAfterTwoEqualFindings() {
        val p = SpeedupKeepPolicy()
        assertFalse("первая находка", p.record(drift, t0))
        assertFalse("раньше паузы не проверяем", p.due(t0 + min - 1))
        assertTrue(p.due(t0 + min))
        assertTrue("вторая такая же", p.record(drift, t0 + min))
    }

    @Test
    fun changedOrGoneDriftStartsOver() {
        val p = SpeedupKeepPolicy()
        assertFalse(p.record(drift, t0))
        val other = SpeedupKeepPolicy.parse("SPEEDUP_DRIFT boot=42 active=42 watch=0 app=0")
        assertFalse("speedup сам продвинулся", p.record(other, t0 + min))
        assertTrue(p.record(other, t0 + 2 * min))

        val q = SpeedupKeepPolicy()
        assertFalse(q.record(drift, t0))
        assertFalse(q.record(SpeedupKeepPolicy.parse("SPEEDUP_SKIP ok boot=42"), t0 + min))
        assertFalse("после «всё в порядке» счёт заново", q.record(drift, t0 + 6 * min))
    }

    /** Пока ускоритель сам стартует: один раз watchdog, дальше только проверки; кончился — чиним сразу. */
    @Test
    fun ownStartIsAwaited() {
        val p = SpeedupKeepPolicy()
        fun booting(watch: Int, boot: Int = 42) =
            SpeedupKeepPolicy.parse("SPEEDUP_DRIFT boot=$boot active=41 watch=$watch app=1 booting=1")
        val step = SpeedupKeepPolicy.BOOTING_MS
        assertTrue("поднять watchdog", p.record(booting(0), t0))
        assertFalse("ответ самого ensure", p.record(booting(0), t0))
        assertFalse(p.due(t0 + step - 1))
        assertTrue(p.due(t0 + step))
        assertFalse("watchdog пробуем один раз за загрузку", p.record(booting(0), t0 + step))
        assertFalse(p.record(booting(1), t0 + 2 * step))
        assertTrue("автозапуск кончился, расхождение осталось", p.record(drift, t0 + 3 * step))
        assertFalse("дальше — обычное подтверждение", p.record(drift, t0 + 3 * step + 1))

        val q = SpeedupKeepPolicy()
        assertFalse("watchdog уже жив", q.record(booting(1), t0))
        assertFalse(q.record(SpeedupKeepPolicy.parse("SPEEDUP_SKIP ok boot=42"), t0 + step))
        assertFalse("ускоритель справился сам: счёт заново", q.record(drift, t0 + 10 * min))
        assertTrue("новая загрузка", q.record(booting(0, boot = 43), t0 + 11 * min))
    }

    /** Зависшая команда: снять сразу, проверить через 15 с и не потерять подтверждение расхождения. */
    @Test
    fun stuckCommandsAreReapedAtOnce() {
        val p = SpeedupKeepPolicy()
        val stuck = SpeedupKeepPolicy.parse("SPEEDUP_DRIFT stuck=1")
        val reaped = SpeedupKeepPolicy.parse("SPEEDUP_DRIFT reaped=1")
        assertFalse(p.record(drift, t0))
        assertTrue(p.record(stuck, t0 + min))
        assertFalse(p.record(reaped, t0 + min))
        assertTrue(SpeedupKeepPolicy.reaped(reaped))
        assertFalse(SpeedupKeepPolicy.reaped(stuck) || SpeedupKeepPolicy.reaped(drift))
        assertFalse(p.due(t0 + min + SpeedupKeepPolicy.STUCK_MS - 1))
        assertTrue(p.due(t0 + min + SpeedupKeepPolicy.STUCK_MS))
        assertTrue("расхождение подтверждено прежней находкой", p.record(drift, t0 + min + SpeedupKeepPolicy.STUCK_MS))
    }

    /** Кнопку могут нажать в любой момент: пока ускоритель на месте, смотрим раз в минуту. */
    @Test
    fun presentAcceleratorIsWatchedEveryMinute() {
        for ((line, pause) in listOf(
            "SPEEDUP_SKIP ok boot=42" to SpeedupKeepPolicy.WATCH_MS, "SPEEDUP_SKIP user off boot=42" to SpeedupKeepPolicy.WATCH_MS,
            // Первое «Включить» после установки жмут именно в этих состояниях.
            "SPEEDUP_SKIP status off" to SpeedupKeepPolicy.WATCH_MS, "SPEEDUP_SKIP no prefs" to SpeedupKeepPolicy.WATCH_MS,
            "SPEEDUP_SKIP app stopped boot=42" to SpeedupKeepPolicy.WATCH_MS, "SPEEDUP_OK boot=42 active=41" to SpeedupKeepPolicy.WATCH_MS,
            "SPEEDUP_SKIP no app" to SpeedupKeepPolicy.INTERVAL_MS, "SPEEDUP_SKIP no boot_count" to SpeedupKeepPolicy.INTERVAL_MS
        )) {
            val p = SpeedupKeepPolicy()
            assertFalse(p.record(SpeedupKeepPolicy.parse(line), t0))
            assertFalse(line, p.due(t0 + pause - 1))
            assertTrue(line, p.due(t0 + pause))
        }
    }

    /** Срок считается от конца проверки: при паузе в целый шаг хранителя каждый второй шаг пропускался бы. */
    @Test
    fun watchPauseFitsKeeperTick() {
        assertTrue(SpeedupKeepPolicy.WATCH_MS + 5_000L <= com.evolute.evodeck.core.keep.KeeperPlan.TICK_MS)
    }

    /** Команда за снятой к следующей проверке должна успеть стать «зависшей», иначе заход кончается на первой. */
    @Test
    fun nextStuckCommandIsOldEnoughForScript() {
        val src = listOf("src/main/assets/evodeck", "app/src/main/assets/evodeck")
            .map { java.io.File(it, SpeedupKeep.SCRIPT) }.first { it.isFile }.readText()
        val hungS = Regex("(?m)^HUNG_S=(\\d+)$").find(src)!!.groupValues[1].toLong()
        assertTrue("возраст считается в целых секундах", SpeedupKeepPolicy.STUCK_MS >= (hungS + 2) * 1000)
    }

    /** Пользователь жмёт кнопку: не чиним, а после операции снова нужны две находки. */
    @Test
    fun runningOperationIsNeverRepaired() {
        val p = SpeedupKeepPolicy()
        val op = SpeedupKeepPolicy.parse("SPEEDUP_DRIFT boot=42 active=missing watch=0 app=1 op=1")
        val after = SpeedupKeepPolicy.parse("SPEEDUP_DRIFT boot=42 active=missing watch=0 app=1")
        assertFalse(p.record(after, t0))
        assertFalse("подтверждение прервано операцией", p.record(op, t0 + min))
        assertFalse(p.record(op, t0 + 2 * min))
        assertFalse("приложение ещё не записало итог", p.record(after, t0 + 3 * min))
        assertTrue(p.record(after, t0 + 4 * min))
    }

    /** Починка отложена на час, но зависшую кнопку снимаем как обычно. */
    @Test
    fun postponedRepairDoesNotStopReaping() {
        val stuck = SpeedupKeepPolicy.parse("SPEEDUP_DRIFT stuck=1")
        val nowatch = SpeedupKeepPolicy.parse("SPEEDUP_FAIL nowatch")
        val p = SpeedupKeepPolicy()
        p.record(nowatch, t0)
        assertTrue(p.due(t0 + SpeedupKeepPolicy.WATCH_MS))
        assertFalse("та же ошибка срок не продлевает", p.record(nowatch, t0 + min))
        assertTrue(p.record(stuck, t0 + 2 * min))
        assertFalse(p.record(drift, t0 + 3 * min))
        assertFalse(p.record(drift, t0 + 5 * min))
        val end = t0 + SpeedupKeepPolicy.PERMANENT_BACKOFF_MS
        assertFalse(p.record(drift, end))
        assertTrue(p.record(drift, end + min))
    }

    /** Скрипт не ответил: поднимать ADB раз в минуту незачем. */
    @Test
    fun noAnswerWaitsWholeBackoff() {
        val p = SpeedupKeepPolicy()
        val none = SpeedupKeepPolicy.parse("timeout")
        p.record(none, t0)
        p.record(none, t0 + min)
        assertFalse(p.due(t0 + 6 * min - 1))
        assertTrue(p.due(t0 + 6 * min))
    }

    @Test
    fun noticeIsNotRepeatedTooOften() {
        val p = SpeedupKeepPolicy()
        assertTrue(p.notice(t0))
        assertFalse(p.notice(t0 + SpeedupKeepPolicy.NOTICE_MS - 1))
        assertTrue(p.notice(t0 + SpeedupKeepPolicy.NOTICE_MS))
    }

    @Test
    fun statesAreExplainedInPlainWords() {
        fun why(line: String) = SpeedupKeepPolicy.explain(SpeedupKeepPolicy.parse(line))
        assertTrue(why("SPEEDUP_SKIP user off boot=42")!!.contains("«Выключить»"))
        assertTrue(why("SPEEDUP_SKIP status off")!!.contains("выключено в ускорителе"))
        assertTrue(why("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 booting=1")!!.contains("запускается сам"))
        assertTrue(why("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 op=1")!!.contains("операцию"))
        assertTrue("таймаут и обрыв ADB", why("Read timed out")!!.contains("вышел срок"))
        assertEquals("обычная работа — без строки", null, why("SPEEDUP_SKIP ok boot=42"))
        assertTrue(SpeedupKeepPolicy.inFront(SpeedupKeepPolicy.parse("SPEEDUP_DRIFT stuck=1 front=1")))
        assertFalse(SpeedupKeepPolicy.inFront(SpeedupKeepPolicy.parse("SPEEDUP_DRIFT stuck=1")))
    }

    @Test
    fun failuresBackOff() {
        val p = SpeedupKeepPolicy()
        // active = boot: лимит починок с остановкой здесь ни при чём.
        val drift = SpeedupKeepPolicy.parse("SPEEDUP_DRIFT boot=42 active=42 watch=0 app=1")
        var now = t0
        for (pause in listOf(1, 5, 15, 15)) {
            p.record(fail, now)
            // Смотрим по-прежнему раз в минуту, но не чиним.
            assertFalse(p.record(drift, now + pause * min - 2))
            assertFalse("пауза $pause мин", p.record(drift, now + pause * min - 1))
            now += pause * min
            assertTrue("пауза $pause мин", p.due(now + SpeedupKeepPolicy.WATCH_MS))
            // Находка перед следующей починкой не сбрасывает нарастание.
            assertFalse(p.record(drift, now))
            now += min
            assertTrue("пауза $pause мин кончилась", p.record(drift, now))
        }
        p.record(ok, now)
        now += SpeedupKeepPolicy.INTERVAL_MS
        p.record(fail, now)
        assertFalse(p.record(drift, now + min))
        assertTrue("успех сбросил серию", p.record(drift, now + 2 * min))
    }

    @Test
    fun unusableInputWaitsLongButNotForever() {
        val long = SpeedupKeepPolicy.PERMANENT_BACKOFF_MS
        for (why in listOf("active not a number", "prefs", "nowatch", "usage: check|ensure")) {
            val p = SpeedupKeepPolicy()
            p.record(SpeedupKeepPolicy.parse("SPEEDUP_FAIL $why"), t0)
            assertFalse(p.record(drift, t0 + long / 2))
            assertFalse(why, p.record(drift, t0 + long - 1))
            assertFalse(p.record(drift, t0 + long))
            assertTrue("$why: не навсегда", p.record(drift, t0 + long + min))
        }
        for (why in listOf("patch services=1", "stop", "patch-reverted active=41 services=1")) {
            val p = SpeedupKeepPolicy()
            p.record(SpeedupKeepPolicy.parse("SPEEDUP_FAIL $why"), t0)
            assertTrue("$why: сбой при починке повторяем", p.due(t0 + min))
        }
    }

    @Test
    fun repairsWithStopAreLimitedPerBoot() {
        val p = SpeedupKeepPolicy()
        var now = t0
        fun confirm(line: String): Boolean {
            val d = SpeedupKeepPolicy.parse(line)
            p.record(d, now)
            now += min
            return p.record(d, now).also { now += min }
        }
        val stale = "SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1"
        repeat(SpeedupKeepPolicy.MAX_REPAIRS) { assertTrue("починка ${it + 1}", confirm(stale)) }
        assertFalse("лимит за загрузку", confirm(stale))
        assertFalse(p.record(SpeedupKeepPolicy.parse("SPEEDUP_DRIFT boot=42 active=42 watch=0 app=1"), now))
        now += SpeedupKeepPolicy.GIVE_UP_MS
        assertTrue("без force-stop (только watchdog) лимита нет",
            confirm("SPEEDUP_DRIFT boot=42 active=42 watch=0 app=1"))
        assertTrue("новая загрузка — новый счёт", confirm("SPEEDUP_DRIFT boot=43 active=42 watch=0 app=1"))
    }

    /** Записи speedup_active_boot нет: чиним, но с тем же лимитом force-stop за загрузку. */
    @Test
    fun missingActiveIsRepairedWithLimit() {
        for (tail in listOf("", " autostart=0")) {
            val d = SpeedupKeepPolicy.parse("SPEEDUP_DRIFT boot=42 active=missing watch=0 app=1$tail")
            assertEquals(Kind.DRIFT, d.kind)
            val p = SpeedupKeepPolicy()
            var now = t0
            repeat(SpeedupKeepPolicy.MAX_REPAIRS) {
                assertFalse("первая находка", p.record(d, now))
                now += min
                assertTrue("починка ${it + 1}", p.record(d, now))
                now += min
            }
            p.record(d, now)
            now += min
            assertFalse("лимит за загрузку", p.record(d, now))
            assertFalse(p.record(d, now + SpeedupKeepPolicy.GIVE_UP_MS - 1))
        }
        assertEquals(Kind.OK, SpeedupKeepPolicy.parse("SPEEDUP_OK boot=42 active=missing").kind)
        // Откат добавленной записи — сбой починки (backoff), а не «непригодные данные».
        val p = SpeedupKeepPolicy()
        p.record(SpeedupKeepPolicy.parse("SPEEDUP_FAIL patch-reverted active=missing services=1"), t0)
        assertTrue(p.due(t0 + min))
    }

    @Test
    fun parsesScriptOutputAndExceptionText() {
        assertEquals(Kind.OK, SpeedupKeepPolicy.parse("noise\nSPEEDUP_OK boot=1 active=0\n").kind)
        assertEquals(Kind.SKIP, SpeedupKeepPolicy.parse("SPEEDUP_SKIP status off").kind)
        // Так ненулевой код возврата приходит из AdbShell.apply.
        val f = SpeedupKeepPolicy.parse("evo-speedup-keep.sh: SPEEDUP_FAIL watch services=1")
        assertEquals(Kind.FAIL, f.kind)
        assertEquals("SPEEDUP_FAIL watch services=1", f.line)
        assertEquals(Kind.FAIL, SpeedupKeepPolicy.parse("ADB не подключён").kind)
        assertEquals(Kind.FAIL, SpeedupKeepPolicy.parse("").kind)
    }
}
