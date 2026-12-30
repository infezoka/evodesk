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

    /** Зависшая команда: снять сразу и посмотреть через 8 с. Приложение ожило — расхождение подтверждаем заново. */
    @Test
    fun stuckCommandsAreReapedAtOnce() {
        val p = SpeedupKeepPolicy()
        val stuck = SpeedupKeepPolicy.parse("SPEEDUP_STUCK n=1 cmd=settings")
        val reaped = SpeedupKeepPolicy.parse("SPEEDUP_REAPED n=1 cmd=settings")
        assertEquals("не расхождение", Kind.STUCK, stuck.kind)
        assertFalse(p.record(drift, t0))
        assertTrue(p.record(stuck, t0 + min))
        assertFalse(p.record(reaped, t0 + min))
        assertTrue(SpeedupKeepPolicy.reaped(reaped))
        assertFalse(SpeedupKeepPolicy.reaped(stuck) || SpeedupKeepPolicy.reaped(drift))
        assertFalse("ответила сама", SpeedupKeepPolicy.reaped(SpeedupKeepPolicy.parse("SPEEDUP_REAPED n=0")))
        val step = SpeedupKeepPolicy.STUCK_MS
        assertFalse(p.due(t0 + min + step - 1))
        assertTrue(p.due(t0 + min + step))
        assertFalse("приложение только что пошло дальше", p.record(drift, t0 + min + step))
        assertTrue(p.record(drift, t0 + 2 * min + step))
    }

    /** Экран ускорителя открыт: починка ждёт и не тратит попыток, watchdog поднимаем один раз, закрыли — чиним сразу. */
    @Test
    fun openScreenDefersRepairWithoutSpendingTries() {
        fun d(tail: String) = SpeedupKeepPolicy.parse("SPEEDUP_DRIFT boot=42 active=41 $tail")
        val p = SpeedupKeepPolicy()
        val step = SpeedupKeepPolicy.STUCK_MS
        var now = t0
        assertFalse("одной находки мало", p.record(d("watch=0 app=1 front=1"), now))
        assertFalse(p.due(now + step - 1))
        assertTrue("на его экране смотрим чаще", p.due(now + step))
        now += min
        assertTrue("поднять watchdog", p.record(d("watch=0 app=1 front=1"), now))
        assertFalse(p.record(d("watch=1 app=1 deferred=1"), now))
        repeat(60) {
            now += step
            assertFalse(p.record(d("watch=1 app=1 front=1"), now))
        }
        now += step
        assertTrue("закрыли", p.record(d("watch=1 app=1"), now))
        // Открыли снова, пока запускался ensure: скрипт отложил сам — попытка возвращается.
        repeat(5) {
            assertFalse(p.record(d("watch=1 app=1 deferred=1"), now))
            now += step
            assertTrue("попытка ${it + 1}", p.record(d("watch=1 app=1"), now))
        }
        // А настоящие починки по-прежнему считаются.
        now += min
        assertFalse(p.record(d("watch=1 app=1"), now))
        now += min
        assertTrue("вторая", p.record(d("watch=1 app=1"), now))
        now += min
        assertFalse(p.record(d("watch=1 app=1"), now))
        now += min
        assertFalse("лимит за загрузку", p.record(d("watch=1 app=1"), now))
    }

    /** Попытку тратит только починка, дошедшая до остановки приложения. */
    @Test
    fun onlyRealStopSpendsTry() {
        val boot = "boot=42 active=41 watch=0 app=1"
        fun repairs(reply: String): Int {
            val p = SpeedupKeepPolicy()
            var now = t0
            var n = 0
            repeat(20) {
                // Конец его автозапуска подтверждает находку сразу, иначе — вторая через минуту.
                if (p.record(drift, now) || p.record(drift, (now + min).also { now = it })) {
                    n++
                    p.record(SpeedupKeepPolicy.parse(reply), now)
                }
                // Дольше любой паузы после ошибки, но не дольше лимита починок.
                now += 16 * min
            }
            return n
        }
        for (reply in listOf(
            "SPEEDUP_REAPED n=1 cmd=appops", "SPEEDUP_REAPED n=0", "SPEEDUP_DRIFT $boot op=1", "SPEEDUP_DRIFT $boot booting=1",
            "SPEEDUP_DRIFT $boot deferred=1", "SPEEDUP_DRIFT $boot deferred=1 focus=0", "SPEEDUP_SKIP ok boot=42"
        )) assertEquals(reply, 20, repairs(reply))
        for (reply in listOf("SPEEDUP_OK boot=42 active=41", "SPEEDUP_FAIL stop", "SPEEDUP_FAIL services", "Read timed out")) {
            assertEquals(reply, SpeedupKeepPolicy.MAX_REPAIRS, repairs(reply))
        }
    }

    /** Рано чинить — только watchdog; иначе закрытый в тот же миг экран стоил бы остановки мимо лимита. */
    @Test
    fun modeMatchesFinding() {
        fun mode(line: String) = SpeedupKeepPolicy.mode(SpeedupKeepPolicy.parse(line))
        assertEquals(SpeedupKeepPolicy.Mode.REAP, mode("SPEEDUP_STUCK n=1 cmd=appops front=1"))
        assertEquals(SpeedupKeepPolicy.Mode.WATCH, mode("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 booting=1"))
        assertEquals(SpeedupKeepPolicy.Mode.WATCH, mode("SPEEDUP_DRIFT boot=42 active=missing watch=0 app=1 front=1"))
        assertEquals("приложение и так не останавливается", SpeedupKeepPolicy.Mode.ENSURE,
            mode("SPEEDUP_DRIFT boot=42 active=42 watch=0 app=1 front=1"))
        assertEquals(SpeedupKeepPolicy.Mode.ENSURE, mode("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1"))
    }

    /** Команду сняли во время его автозапуска: конец автозапуска после этого — ещё не подтверждение. */
    @Test
    fun reapDuringOwnStartNeedsTwoFindings() {
        val p = SpeedupKeepPolicy()
        assertFalse(p.record(SpeedupKeepPolicy.parse("SPEEDUP_DRIFT boot=42 active=41 watch=1 app=1 booting=1"), t0))
        assertTrue(p.record(SpeedupKeepPolicy.parse("SPEEDUP_STUCK n=1 cmd=settings"), t0 + 30_000))
        p.record(SpeedupKeepPolicy.parse("SPEEDUP_REAPED n=1 cmd=settings"), t0 + 30_000)
        assertFalse("приложение ещё пишет итог", p.record(drift, t0 + 38_000))
        assertTrue(p.record(drift, t0 + 38_000 + min))
    }

    /** Вместо подъёма watchdog скрипт снял команду: попытка подъёма не потрачена. */
    @Test
    fun watchIsRetriedWhenReapedInstead() {
        val reaped = SpeedupKeepPolicy.parse("SPEEDUP_REAPED n=1 cmd=settings")
        val booting = SpeedupKeepPolicy.parse("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 booting=1")
        val p = SpeedupKeepPolicy()
        assertTrue(p.record(booting, t0))
        p.record(reaped, t0)
        assertTrue(p.record(booting, t0 + 8_000))
        p.record(booting, t0 + 8_000)
        assertFalse(p.record(booting, t0 + 38_000))

        val front = SpeedupKeepPolicy.parse("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 front=1")
        val q = SpeedupKeepPolicy()
        q.record(front, t0)
        assertTrue(q.record(front, t0 + min))
        q.record(reaped, t0 + min)
        assertFalse("снова две находки", q.record(front, t0 + min + 8_000))
        assertTrue(q.record(front, t0 + 2 * min + 8_000))
    }

    /** Экран закрыли — дальше не реже раза в минуту, даже если сама проверка шла долго: срок — от её начала. */
    @Test
    fun closedScreenIsCheckedEveryMinute() {
        val p = SpeedupKeepPolicy()
        p.record(SpeedupKeepPolicy.parse("SPEEDUP_SKIP ok boot=42 front=1"), t0)
        assertTrue(p.due(t0 + SpeedupKeepPolicy.STUCK_MS))
        for (line in listOf("SPEEDUP_SKIP ok boot=42", "SPEEDUP_SKIP user off boot=42", "SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1",
            "SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 op=1", "SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 deferred=1")) {
            p.record(SpeedupKeepPolicy.parse(line), t0 + min)
            assertTrue(line, p.due(t0 + min + com.evolute.evodeck.core.keep.KeeperPlan.TICK_MS))
        }
        val src = listOf("src/main/java", "app/src/main/java")
            .map { java.io.File(it, "com/evolute/evodeck/core/speedup/SpeedupKeep.kt") }.first { it.isFile }.readText()
        assertTrue(src.indexOf("val started = SystemClock") in 1 until src.indexOf("run(shell, \"check\")"))
    }

    /** На экране — один раз за загрузку, даже если процесс перезапустился; после ребута — снова можно. */
    @Test
    fun toastIsShownOncePerBoot() {
        val p = SpeedupKeepPolicy()
        assertTrue(p.toast(42, -1))
        assertFalse(p.toast(42, 42))
        assertFalse("запись не сохранилась", p.toast(42, -1))
        assertFalse("новый процесс, та же загрузка", SpeedupKeepPolicy().toast(42, 42))
        assertTrue("новая загрузка", SpeedupKeepPolicy().toast(43, 42))
        val q = SpeedupKeepPolicy()
        assertTrue("номера загрузки нет", q.toast(null, -1))
        assertFalse(q.toast(null, -1))
    }

    /** Сообщение на экране реже, а снимаем по-прежнему каждую зависшую команду. */
    @Test
    fun quietToastDoesNotStopReaping() {
        val p = SpeedupKeepPolicy()
        val stuck = SpeedupKeepPolicy.parse("SPEEDUP_STUCK n=1 cmd=appops front=1")
        val reaped = SpeedupKeepPolicy.parse("SPEEDUP_REAPED n=1 cmd=appops")
        var toasts = 0
        repeat(20) {
            val now = t0 + it * SpeedupKeepPolicy.STUCK_MS
            assertTrue("снятие $it", p.due(now) && p.record(stuck, now))
            assertEquals(SpeedupKeepPolicy.Mode.REAP, SpeedupKeepPolicy.mode(stuck))
            p.record(reaped, now)
            if (p.toast(42, -1)) toasts++
        }
        assertEquals(1, toasts)
    }

    /** Команды виснут одна за другой: о расхождении — одна строка, о снятии — ни одной с `SPEEDUP_DRIFT`. */
    @Test
    fun journalIsNotFloodedWhileCommandsHang() {
        val p = SpeedupKeepPolicy()
        fun j(line: String) = p.journal(SpeedupKeepPolicy.parse(line))
        val op = "SPEEDUP_DRIFT boot=25 active=24 watch=0 app=1 op=1"
        assertEquals(null, j("SPEEDUP_STUCK n=1 cmd=settings"))
        assertEquals(null, j("SPEEDUP_REAPED n=1 cmd=settings"))
        assertTrue(j("$op pending=1")!!.contains("операцию"))
        repeat(3) {
            assertEquals(null, j("SPEEDUP_STUCK n=1 cmd=settings front=1"))
            assertEquals(null, j("SPEEDUP_REAPED n=1 cmd=settings"))
            assertEquals(null, j(op))
        }
        assertTrue(j("SPEEDUP_DRIFT boot=25 active=24 watch=0 app=1")!!.startsWith("speedup: SPEEDUP_DRIFT boot=25"))
        assertEquals("обычная работа — без строки", null, j("SPEEDUP_SKIP ok boot=25"))
        assertTrue("после неё та же находка — новая", j("SPEEDUP_DRIFT boot=25 active=24 watch=0 app=1") != null)
    }

    /** Watchdog не встал: на открытом экране пробуем снова не чаще раза в 5 минут. */
    @Test
    fun watchdogOnOpenScreenIsNotRetriedEachCheck() {
        val p = SpeedupKeepPolicy()
        val front = SpeedupKeepPolicy.parse("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 front=1")
        p.record(front, t0)
        assertTrue(p.record(front, t0 + min))
        assertFalse(p.record(SpeedupKeepPolicy.parse("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1 deferred=1"), t0 + min))
        assertFalse(p.record(front, t0 + min + SpeedupKeepPolicy.STUCK_MS))
        assertTrue(p.record(front, t0 + min + SpeedupKeepPolicy.INTERVAL_MS))
    }

    /** Остаёмся в заходе, пока экран открыт, команда идёт или только что снята; ошибка его кончает. */
    @Test
    fun stepGoesOnWhileSomethingMayHang() {
        fun again(c: String, l: String = c) = SpeedupKeepPolicy.again(SpeedupKeepPolicy.parse(c), SpeedupKeepPolicy.parse(l))
        assertTrue(again("SPEEDUP_SKIP ok boot=42 front=1"))
        assertTrue(again("SPEEDUP_SKIP status off pending=1"))
        assertTrue(again("SPEEDUP_STUCK n=1 cmd=appops", "SPEEDUP_REAPED n=1 cmd=appops"))
        assertFalse(again("SPEEDUP_STUCK n=1 cmd=appops", "SPEEDUP_REAPED n=0"))
        assertFalse(again("SPEEDUP_SKIP ok boot=42"))
        val d = "SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1"
        assertTrue("экран открыли, пока запускался ensure", again(d, "$d deferred=1"))
        assertFalse("система не отвечает — чаще не спрашиваем", again(d, "$d deferred=1 focus=0"))
        assertFalse(again("SPEEDUP_DRIFT boot=42 active=41 watch=0 app=1", "SPEEDUP_OK boot=42 active=41"))
        assertFalse("нет ответа ADB", again("SPEEDUP_SKIP ok boot=42 front=1", "Read timed out"))
        assertEquals("SPEEDUP_SKIP user off boot=42",
            SpeedupKeepPolicy.state(SpeedupKeepPolicy.parse("SPEEDUP_SKIP user off boot=42 front=1 pending=1")))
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
        val stuck = SpeedupKeepPolicy.parse("SPEEDUP_STUCK n=1 cmd=appops")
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

    /** В журнале видно, какие команды и сколько; промолчали — досчитаем в следующей строке. */
    @Test
    fun reapedJournalKeepsDetails() {
        val p = SpeedupKeepPolicy()
        fun line(s: String, at: Long) = p.reapedLine(SpeedupKeepPolicy.parse(s), at)
        val first = line("SPEEDUP_REAPED n=1 cmd=appops", t0)!!
        assertTrue(first, first.contains("(appops), всего с запуска EvoDeck: 1") && first.contains("а не EvoDeck"))
        assertEquals(null, line("SPEEDUP_REAPED n=2 cmd=settings,force-stop", t0 + SpeedupKeepPolicy.NOTICE_MS - 1))
        assertEquals("speedup: сняты зависшие команды ускорителя (settings, force-stop, grant), всего с запуска EvoDeck: 4",
            line("SPEEDUP_REAPED n=1 cmd=grant", t0 + SpeedupKeepPolicy.NOTICE_MS))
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
        assertEquals(null, why("SPEEDUP_SKIP ok boot=42 front=1"))
        assertTrue(why("SPEEDUP_DRIFT boot=42 active=41 watch=1 app=1 deferred=1")!!.contains("экран открыт"))
        assertTrue(why("SPEEDUP_DRIFT boot=42 active=41 watch=1 app=1 op=1 front=1")!!.contains("операцию"))
        assertTrue(why("SPEEDUP_DRIFT boot=42 active=41 watch=1 app=1 deferred=1 focus=0")!!.contains("не ответила"))
        assertTrue(why("SPEEDUP_DRIFT boot=25 active=24 watch=0 app=1")!!.contains("не доделан"))
        assertTrue(why("SPEEDUP_SKIP ok boot=42 inject=denied front=1")!!.contains("автор ускорителя"))
        assertTrue(why("SPEEDUP_OK boot=42 active=41 inject=failed")!!.contains("не загрузилась"))
        for (line in listOf("SPEEDUP_SKIP ok boot=42 inject=denied", "SPEEDUP_OK boot=42 active=41 inject=denied", "SPEEDUP_SKIP ok boot=42 inject=failed")) {
            assertTrue(line, why(line)!!.startsWith("проблема ускорителя, не EvoDeck"))
        }
        assertTrue(SpeedupKeepPolicy.inFront(SpeedupKeepPolicy.parse("SPEEDUP_STUCK n=1 cmd=appops front=1")))
        assertFalse(SpeedupKeepPolicy.inFront(SpeedupKeepPolicy.parse("SPEEDUP_STUCK n=1 cmd=appops")))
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
        for (why in listOf("active not a number", "prefs", "nowatch", "usage: check|reap|ensure")) {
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

    /** Оборванная или похожая строка — это «нет ответа», а не находка. */
    @Test
    fun brokenLinesAreNoAnswer() {
        fun parse(s: String) = SpeedupKeepPolicy.parse(s)
        for (s in listOf("SPEEDUP_DRI", "SPEEDUP_DRIFT", "SPEEDUP_DRIFT boot=", "SPEEDUP_STUCK", "SPEEDUP_SKIP ", "SPEEDUP_DRIFTED boot=1",
            "MY_SPEEDUP_OK boot=1", "/tmp/SPEEDUP_OK boot=1", "SPEEDUP_LOST x")) {
            val o = parse(s)
            assertEquals(s, Kind.FAIL, o.kind)
            assertTrue(s, o.line.startsWith("SPEEDUP_FAIL run:"))
        }
        assertEquals("мусор после ответа не мешает", "SPEEDUP_STUCK n=2 cmd=appops,settings front=1",
            parse("SPEEDUP_STUCK n=2 cmd=appops,settings front=1\r\nSPEEDUP_\r\nwarning: null byte\n").line)
        assertEquals("последний ответ", Kind.OK, parse("SPEEDUP_DRIFT boot=1 active=0\nSPEEDUP_OK boot=1 active=0").kind)
        assertEquals(2, parse("SPEEDUP_REAPED n=2 cmd=appops").line.substringAfter("n=").substringBefore(' ').toInt())
    }
}
