package com.evolute.evodeck.core.avas

import com.evolute.evodeck.core.avas.AvasPlan.Trigger
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Удержание «AVAS выключен»: расписание, поводы, обратная связь машины и связка в коде (docs/AVAS.md). */
class AvasBridgeTest {

    private val t0 = 1_000_000L

    /** Прогнать расписание как [AvasKeeper]: время → причина, пока не кончатся повторы до [until]. */
    private fun AvasSchedule.run(until: Long, driving: Boolean? = null, observed: Boolean = true, from: Long = t0,
                                 ok: (Int) -> Boolean = { true }): List<Pair<Long, Trigger>> {
        val out = ArrayList<Pair<Long, Trigger>>()
        while (true) {
            // Просроченное выполняется сейчас, а не в прошлом.
            val at = maxOf(nextAt(driving, observed) ?: break, from)
            if (at > until) break
            out += (at - t0) to take(at)
            result(ok(out.size), skip = false, now = at)
        }
        return out
    }

    @Test
    fun wakeThenRareSafetyNet() {
        val s = AvasSchedule().apply { on(Trigger.WAKE, t0) }
        assertEquals(
            listOf(5_000L to Trigger.WAKE, 30_000L to Trigger.WAKE, 120_000L to Trigger.WAKE, 300_000L to Trigger.PERIOD, 480_000L to Trigger.PERIOD),
            s.run(t0 + 500_000L)
        )
    }

    /** В P AVAS молчит: ни одного лишнего запуска, сколько ни стой. */
    @Test
    fun parkedMeansNoPolling() {
        val s = AvasSchedule().apply { on(Trigger.START, t0) }
        assertEquals(3, s.run(t0 + 3_600_000L, driving = false).size)
        assertNull(s.nextAt(driving = false, observed = true))
        assertTrue("поехали — страховка снова есть", s.nextAt(driving = true, observed = true) != null)
    }

    /** Раньше ответ ждал шага хранителя — до минуты. */
    @Test
    fun foreignResetIsAnsweredAtOnceAndConfirmed() {
        val s = AvasSchedule().apply { on(Trigger.MANUAL, t0) }
        s.run(t0 + 150_000L, driving = true)
        val at = t0 + 200_000L
        // Два ключа одной записи.
        s.on(Trigger.VENDOR, at)
        s.on(Trigger.VENDOR, at + 5L)
        assertEquals(listOf(200_300L to Trigger.VENDOR, 210_000L to Trigger.RETRY), s.run(at + 11_000L, driving = true))
        assertFalse(s.storm)
    }

    @Test
    fun endlessResetsDoNotSpin() {
        val s = AvasSchedule().apply { on(Trigger.MANUAL, t0) }
        s.run(t0 + 121_000L, driving = false)
        var runs = 0
        // Кто-то включает AVAS каждые 3 с в течение 5 минут.
        for (i in 0 until 100) {
            val now = t0 + 130_000L + i * 3_000L
            s.on(Trigger.VENDOR, now)
            runs += s.run(now + 2_999L, driving = false).size
        }
        assertTrue(s.storm)
        assertTrue("запусков $runs", runs in 6..20)
        // Прекратилось — через 10 минут снова отвечаем сразу.
        val later = t0 + 130_000L + 300_000L + AvasPlan.STORM_WINDOW_MS
        s.run(later, driving = false)
        s.on(Trigger.VENDOR, later)
        assertFalse(s.storm)
        assertEquals(later + AvasPlan.DEBOUNCE_MS, s.nextAt(false, true))
    }

    @Test
    fun leavingParkAppliesAtOnce() {
        val s = AvasSchedule().apply { on(Trigger.START, t0) }
        s.run(t0 + 600_000L, driving = false)
        s.on(Trigger.DRIVE, t0 + 600_000L)
        assertEquals(listOf(600_000L to Trigger.DRIVE, 610_000L to Trigger.DRIVE), s.run(t0 + 620_000L, driving = true, from = t0 + 600_000L))
    }

    @Test
    fun failuresBackOffAndSuccessResets() {
        val s = AvasSchedule().apply { on(Trigger.MANUAL, t0) }
        s.run(t0 + 121_000L, driving = false)
        s.on(Trigger.DRIVE, t0 + 200_000L)
        val at = s.run(t0 + 900_000L, driving = false) { false }.map { it.first }
        assertEquals("сразу, подтверждение, затем реже", listOf(200_000L, 210_000L), at.take(2))
        val gaps = at.drop(2).zipWithNext { a, b -> b - a }
        assertTrue("$gaps", gaps.last() >= gaps.first() && at.size <= 10)
        assertTrue(s.fails > 3)
        s.result(ok = true, skip = false, now = t0 + 900_000L)
        assertEquals(0, s.fails)
        assertEquals(listOf(15_000L, 30_000L, 60_000L, 120_000L, 300_000L), (1..5).map { AvasPlan.retryDelayMs(it) })
        assertEquals("аварийный выключатель", 300_000L, AvasPlan.retryDelayMs(1, skip = true))
    }

    /** Ручной тумблер отменяет старое расписание. */
    @Test
    fun manualToggleRestartsSchedule() {
        val s = AvasSchedule().apply { on(Trigger.WAKE, t0) }
        s.on(Trigger.MANUAL, t0 + 3_000L)
        assertEquals(listOf(13_000L to Trigger.MANUAL, 123_000L to Trigger.MANUAL), s.run(t0 + 200_000L, driving = false))
    }

    @Test
    fun withoutObserverPollsFaster() {
        val s = AvasSchedule().apply { on(Trigger.MANUAL, t0) }
        s.run(t0 + 121_000L, driving = true)
        assertEquals(AvasPlan.BLIND_PERIOD_MS, s.nextAt(true, false)!! - s.lastOkAt)
        assertEquals(AvasPlan.PERIOD_MS, s.nextAt(true, true)!! - s.lastOkAt)
    }

    @Test
    fun offToggleIsNeverOverridden() {
        assertFalse(AvasPlan.wanted(manual = null, pref = false))
        assertTrue(AvasPlan.wanted(manual = null, pref = true))
        assertFalse("выключили через API: prefs ещё не записаны", AvasPlan.wanted(manual = false, pref = true))
        assertTrue(AvasPlan.wanted(manual = true, pref = false))
    }

    @Test
    fun drivingKnowsWhatItDoesNotKnow() {
        assertEquals(false, AvasPlan.driving(0, 15, 100L))
        assertEquals(true, AvasPlan.driving(0, 14, 100L))
        assertEquals("скорость важнее передачи", true, AvasPlan.driving(5, 15, 100L))
        assertNull(AvasPlan.driving(0, null, 100L))
        assertNull("данные устарели", AvasPlan.driving(0, 15, 60_000L))
        assertNull(AvasPlan.driving(0, 15, null))
    }

    @Test
    fun onlyExplicitOkCounts() {
        assertFalse(AvasPlan.applied(null))
        assertFalse(AvasPlan.applied("error: ADB не отвечает"))
        assertFalse(AvasPlan.applied("APPLY_FAIL evo-avas AVAS_FAIL getService(default)=null"))
        assertTrue(AvasPlan.applied("APPLY_OK evo-avas on"))
        assertEquals("vendor:settings=1,car=1", AvasPlan.source(Trigger.VENDOR, "settings=1,car=1"))
        assertEquals("status:x__rm_-rf", AvasPlan.source(Trigger.STATUS, "x; rm -rf"))
    }

    /** Номера — только по имени из таблицы прошивки; перемена видна, повтор и ошибка чтения — нет. */
    @Test
    fun carFeedback() {
        val st = AvasStatus()
        assertNull(st.feed("EVOCAR_T t=1 0x2140040f=1"))
        assertEquals(listOf("0x214003df", "0x2140040f"),
            st.use(mapOf("0x2140040F" to "LSPM_LOWSPEEDWARNSTATE", "0x214003df" to "EPA_PED_ALARM_STATUS", "0x21400303" to "IVI_SUNSHADESWITCH")))
        assertNull("первое значение", st.feed("EVOCAR_T t=1 0x2140040f=2 0x214003df=0"))
        assertNull(st.feed("EVOCAR_T t=2 0x2140040f=2 0x214003df=ERR"))
        assertEquals("LSPM_LOWSPEEDWARNSTATE=2-1", st.feed("EVOCAR_T t=3 0x2140040f=1 0x214003df=0"))
        assertEquals("EPA_PED_ALARM_STATUS=0 LSPM_LOWSPEEDWARNSTATE=1", st.describe())
        st.use(emptyMap())
        assertNull(st.feed("EVOCAR_T t=4 0x2140040f=5"))
    }

    @Test
    fun statusChangesAreHintsNotSpam() {
        val s = AvasSchedule().apply { on(Trigger.MANUAL, t0) }
        s.run(t0 + 121_000L, driving = false)
        assertTrue(s.on(Trigger.STATUS, t0 + 130_000L))
        assertFalse(s.on(Trigger.STATUS, t0 + 140_000L))
        assertTrue(s.on(Trigger.STATUS, t0 + 191_000L))
        assertFalse("чужие записи от этого не считаются бурей", s.storm)
    }

    // ---- связка в коде ----

    private fun src(path: String): String =
        generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, path) }.first { it.exists() }.readText()

    private val main = "client/app/src/main/java/com/evolute/evodeck"

    /** Откат CapabilityExecutor (off) на загрузке сам включал AVAS и писал ключи «1». */
    @Test
    fun bootNeverRollsBackToSound() {
        val boot = src("$main/api/BootReceiver.kt")
        val skip = boot.substringAfter("filter { it.kind == Kind.TOGGLE }").substringBefore("return@forEach")
        assertTrue(skip.contains("if (f.id in BOOT_OWN_PATH)"))
        assertTrue(AvasBridge.FEATURE_ID in com.evolute.evodeck.api.BOOT_OWN_PATH)
        assertTrue(boot.indexOf("AvasKeeper.start(ctx)") in 0 until boot.indexOf("if (!bootToggleRunnable"))
    }

    @Test
    fun keeperIsEventDrivenAndSeparate() {
        assertFalse("цикл проверок агентов AVAS не задерживает", src("$main/core/keep/FeatureKeeper.kt").contains("AvasBridge"))
        assertTrue(src("$main/core/keep/FeatureKeeper.kt").contains("AvasKeeper.start(app)"))
        val bridge = src("$main/core/avas/AvasBridge.kt")
        assertFalse("окна, в котором терялись чужие записи, нет", bridge.contains("selfWriteUntil"))
        val keeper = src("$main/core/avas/AvasKeeper.kt")
        for (w in listOf("WakeLock", "AlarmManager", "CapabilityExecutor")) assertFalse(w, keeper.contains(w))
        assertTrue(src("$main/core/LogUploader.kt").contains("\"${AvasBridge.LOG}\""))
        assertTrue(src("$main/core/VehicleGateway.kt").contains("AvasKeeper.onVehicleLine(line)"))
    }

    /** AVAS трогаем только через setAvasMode; громкость, приглушение и CarProperty — нет. */
    @Test
    fun scriptOnlyUsesSetAvasMode() {
        val sh = src("client/app/src/main/assets/evodeck/evo-avas-apply.sh").lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        for (w in listOf("setenforce", "service call", "EvoCar", "EvoAudio", "settings put", "kill ")) assertFalse(w, sh.contains(w))
        assertTrue(sh.contains("on) CALL=\"set 0\"") && sh.contains("off) CALL=\"set 1\"") && sh.contains("check) CALL=get"))
        assertTrue("успех — только ответ HIDL", sh.indexOf("*AVAS_OK*") < sh.indexOf("evo_put on"))
    }

    @Test
    fun retryWaitsUntilFailedToggleIsRestored() {
        val s = AvasSchedule()
        s.on(Trigger.RETRY, 500_000L)
        assertEquals(500_000L + AvasPlan.MIN_GAP_MS, s.nextAt(false, true))
    }

    @Test
    fun repeatedApiOnIsNotRolledBackIntoSound() {
        val src = java.io.File("src/main/java/com/evolute/evodeck/core/CapabilityExecutor.kt").readText()
        val body = src.substring(src.indexOf("private fun rollback("))
        val guard = body.indexOf("AvasBridge.enabled(ctx)) return null")
        assertTrue(guard in 0 until body.indexOf("applyFeature(ctx, feature, false"))
    }
}
