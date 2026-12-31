package com.evolute.evodeck.core.keep

import com.evolute.evodeck.core.LogFixPlan
import com.evolute.evodeck.core.keep.KeeperPlan.Action
import com.evolute.evodeck.core.keep.KeeperPlan.Probe
import com.evolute.evodeck.feature.FeatureCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class KeeperPlanTest {

    @Test
    fun agentsMatchCatalogAndScripts() {
        val assets = listOf(File("src/main/assets/evodeck"), File("app/src/main/assets/evodeck")).first { it.exists() }
        for (s in KeeperPlan.AGENTS) {
            val f = FeatureCatalog.byId(s.featureId)
            assertTrue("нет тумблера ${s.featureId}", f != null)
            assertEquals(s.featureId, f!!.script, s.script)
            val script = File(assets, s.script).readText()
            // Хост и маркер — те же, что в apply-скрипте (иначе хранитель смотрит не туда).
            assertTrue("${s.script}: TARGET", script.contains("TARGET=${s.host}"))
            val markName = s.marker.substringAfterLast('/')
            assertTrue("${s.script}: MARK", script.contains("MARK=\$PIDS/$markName"))
        }
        val camrest = File(assets, "evo-camrest.sh").readText()
        assertTrue(camrest.contains("PIDFILE=\"\$PIDS/evo-camrest.pid\""))
    }

    @Test
    fun probeParse() {
        val out = """
            A mute_voice p=1234 m=1234
            A dial_plus p=2222 m=
            A install_allow p= m=999
            C 4321
            KEEP_END
        """.trimIndent()
        val s = KeeperPlan.parseProbe(out)
        assertTrue(s.ok)
        assertTrue(s.camrestAlive)
        assertEquals(Probe("1234", "1234"), s.agents["mute_voice"])
        assertEquals(Probe("2222", ""), s.agents["dial_plus"])
        assertEquals(Probe("", "999"), s.agents["install_allow"])
        val partial = KeeperPlan.parseProbe("A mute_voice p=1 m=1\nC -")
        assertFalse("без KEEP_END ответ неполный", partial.ok)
        assertFalse(partial.camrestAlive)
    }

    @Test
    fun heartbeatParseAndStaleRevive() {
        val out = """
            T 1000
            A cluster_cover p=500 m=500 h=500:995
            A mute_voice p=1 m=1
            KEEP_END
        """.trimIndent()
        val s = KeeperPlan.parseProbe(out)
        assertEquals(Probe("500", "500", true), s.agents["cluster_cover"])
        assertEquals("без h= heartbeat не ведётся", Probe("1", "1"), s.agents["mute_voice"])
        // Протух, чужой pid, пустой файл; без T — неизвестно.
        assertEquals(false, KeeperPlan.hbFresh("500:900", "500", 1000))
        assertEquals(false, KeeperPlan.hbFresh("499:999", "500", 1000))
        assertEquals(false, KeeperPlan.hbFresh("", "500", 1000))
        assertNull(KeeperPlan.hbFresh("500:999", "500", null))
        assertEquals(false, KeeperPlan.parseProbe("T 1000\nA cluster_cover p=500 m=500 h=\nKEEP_END")
            .agents["cluster_cover"]!!.hbFresh)

        val now = 10_000_000L
        val stale = Probe("500", "500", false)
        // Маркер совпадает, цикл мёртв: оживляем, даже если попытки на pid «исчерпаны» успехом.
        assertEquals(Action.REAPPLY, KeeperPlan.decide(true, stale, null, now))
        val ok = KeeperPlan.recordSuccess("500", now)
        assertEquals(Action.BACKOFF, KeeperPlan.decide(true, stale, ok, now + 60_000L))
        assertEquals(Action.REAPPLY, KeeperPlan.decide(true, stale, ok, now + KeeperPlan.RETRY_GAP_MS))
        assertEquals(Action.RESIDENT, KeeperPlan.decide(true, Probe("500", "500", true), ok, now))
        assertEquals(Action.RESIDENT, KeeperPlan.decide(true, Probe("500", "500", null), ok, now))
    }

    @Test
    fun coverProbeIsGone() {
        val cmd = KeeperPlan.probeCommand(KeeperPlan.AGENTS)
        assertTrue(cmd.contains("/proc/uptime"))
        assertFalse(cmd.contains("cover-hb"))
        val assets = listOf(File("src/main/assets/evodeck"), File("app/src/main/assets/evodeck")).first { it.exists() }
        // Скрипт хука штатной карточки есть в ассетах; в probe AGENTS его нет.
        assertTrue(File(assets, "evo-cover-apply.sh").exists())
    }

    @Test
    fun probeCommandIsReadOnly() {
        val cmd = KeeperPlan.probeCommand(KeeperPlan.AGENTS)
        assertTrue(cmd.contains("KEEP_END"))
        assertTrue(cmd.contains("evo-camrest.pid"))
        assertFalse(cmd.contains("-apply.sh"))
        assertFalse(cmd.contains("evo-inject"))
    }

    @Test
    fun decideByPidAndMarker() {
        val now = 1_000_000L
        assertEquals(Action.OFF, KeeperPlan.decide(false, Probe("1", ""), null, now))
        assertEquals(Action.NO_HOST, KeeperPlan.decide(true, null, null, now))
        assertEquals(Action.NO_HOST, KeeperPlan.decide(true, Probe("", "5"), null, now))
        assertEquals(Action.RESIDENT, KeeperPlan.decide(true, Probe("5", "5"), null, now))
        // Ребут/сон: хост с новым pid, маркер старый или пустой.
        assertEquals(Action.REAPPLY, KeeperPlan.decide(true, Probe("7", "5"), null, now))
        assertEquals(Action.REAPPLY, KeeperPlan.decide(true, Probe("7", ""), null, now))
    }

    @Test
    fun noRepeatedInjectIntoSamePid() {
        var now = 1_000_000L
        val p = Probe("7", "")
        var t = KeeperPlan.recordTry(null, "7", now)
        assertEquals(Action.BACKOFF, KeeperPlan.decide(true, p, t, now + 60_000L))
        now += KeeperPlan.RETRY_GAP_MS
        assertEquals(Action.REAPPLY, KeeperPlan.decide(true, p, t, now))
        t = KeeperPlan.recordTry(t, "7", now)
        assertEquals(2, t.count)
        // Лимит на pid исчерпан — ждём смены процесса, сколько бы ни прошло.
        assertEquals(Action.BACKOFF, KeeperPlan.decide(true, p, t, now + 100 * KeeperPlan.RETRY_GAP_MS))
        // Хост перезапустился — снова можно.
        assertEquals(Action.REAPPLY, KeeperPlan.decide(true, Probe("8", "7"), t, now + 1))
        assertEquals(1, KeeperPlan.recordTry(t, "8", now).count)
        // Успех: даже если маркер потом пропал, второй инжект в тот же pid не делаем.
        val ok = KeeperPlan.recordSuccess("9", now)
        assertEquals(Action.BACKOFF, KeeperPlan.decide(true, Probe("9", ""), ok, now + 100 * KeeperPlan.RETRY_GAP_MS))
    }

    @Test
    fun camrest() {
        val alive = KeeperPlan.Snapshot(emptyMap(), camrestAlive = true, ok = true)
        val dead = KeeperPlan.Snapshot(emptyMap(), camrestAlive = false, ok = true)
        val broken = KeeperPlan.Snapshot(emptyMap(), camrestAlive = false, ok = false)
        assertFalse(KeeperPlan.camrestNeedsStart(true, alive))
        assertTrue(KeeperPlan.camrestNeedsStart(true, dead))
        assertFalse(KeeperPlan.camrestNeedsStart(false, dead))
        assertFalse("неполная проба — не стартуем", KeeperPlan.camrestNeedsStart(true, broken))
    }

    @Test
    fun wakeDetection() {
        assertTrue("старт хранителя = пробуждение", KeeperPlan.isWake(null, true))
        assertTrue(KeeperPlan.isWake(false, true))
        assertFalse(KeeperPlan.isWake(true, true))
        assertFalse(KeeperPlan.isWake(false, false))
    }

    @Test
    fun adbHealIsRare() {
        val now = 10_000_000L
        assertFalse(KeeperPlan.shouldHealAdb(KeeperPlan.ADB_HEAL_AFTER_FAILS - 1, 0L, now))
        assertTrue(KeeperPlan.shouldHealAdb(KeeperPlan.ADB_HEAL_AFTER_FAILS, 0L, now))
        assertFalse(KeeperPlan.shouldHealAdb(10, now - 1_000L, now))
        assertTrue(KeeperPlan.shouldHealAdb(10, now - KeeperPlan.ADB_HEAL_GAP_MS, now))
    }

    @Test
    fun logDedup() {
        assertTrue(KeeperPlan.shouldLog(null, "down"))
        assertFalse(KeeperPlan.shouldLog("down", "down"))
        assertTrue(KeeperPlan.shouldLog("down", "up"))
    }

    @Test
    fun probeParsesCoverAndInstallAllow() {
        val out = """
            T 1000
            C -
            CV 995
            IA 1
            KEEP_END
        """.trimIndent()
        val s = KeeperPlan.parseProbe(out)
        assertTrue(s.ok)
        assertTrue("cover.alive свежий (1000-995=5 ≤ 60)", s.coverAlive)
        assertTrue("bind-mount на месте", s.installAllowMounted)
    }

    @Test
    fun coverAliveStale() {
        val out = "T 1000\nCV 900\nIA 0\nC -\nKEEP_END"
        val s = KeeperPlan.parseProbe(out)
        assertFalse("cover.alive протух (100 > 60)", s.coverAlive)
        assertFalse(s.installAllowMounted)
    }

    @Test
    fun coverAliveEmptyOrMissing() {
        val empty = "T 1000\nCV \nIA 0\nC -\nKEEP_END"
        assertFalse(KeeperPlan.parseProbe(empty).coverAlive)
        val noCV = "T 1000\nC -\nKEEP_END"
        assertFalse(KeeperPlan.parseProbe(noCV).coverAlive)
        assertFalse(KeeperPlan.parseProbe(noCV).installAllowMounted)
    }

    // ── «Выкл» пользователя и повторы ───────────────────────────────────────────────────

    /** Тумблер выключили, пока фоновое «вкл» ждало ADB: последним должно лечь «выкл». */
    @Test
    fun lateOnDoesNotOverrideUserOff() {
        val calls = ArrayList<String>()
        var enabled = true
        fun go(on: () -> String) = KeeperPlan.applyUnlessOff({ enabled }, on) { calls += "off" }
        assertEquals("OK", go { calls += "on"; "OK" })
        assertEquals("тумблер на месте — только вкл", listOf("on"), calls)
        assertEquals("OK", go { calls += "on"; enabled = false; "OK" })
        assertEquals(listOf("on", "on", "off"), calls)
        assertNull("выключено заранее — ничего", go { error("не должно вызываться") })
        enabled = true
        val failed = runCatching { go { enabled = false; error("нет ADB") } }
        assertEquals("ошибка не теряется", "нет ADB", failed.exceptionOrNull()?.message)
        assertEquals("скрипт мог успеть: всё равно выкл", 2, calls.count { it == "off" })
        enabled = true
        val offFails = runCatching { KeeperPlan.applyUnlessOff({ enabled }, { enabled = false; "OK" }) { error("нет ADB") } }
        assertEquals("OK", offFails.getOrNull())
    }

    /** Чистка дампов — раз за загрузку, хотя процесс EvoDeck за неё стартует много раз; загрузка не дублирует хранителя. */
    @Test
    fun logFixRunsOncePerBoot() {
        assertTrue(LogFixPlan.cleanedThisBoot(savedBoot = 104, boot = 104))
        assertFalse("новая загрузка", LogFixPlan.cleanedThisBoot(savedBoot = 104, boot = 105))
        assertFalse("номера загрузки нет — как раньше, раз за процесс", LogFixPlan.cleanedThisBoot(savedBoot = 0, boot = 0))
        assertFalse("ещё не применяли", LogFixPlan.fresh(0L, 30_000L))
        assertTrue(LogFixPlan.fresh(20_000L, 30_000L))
        assertFalse(LogFixPlan.fresh(20_000L, 20_000L + LogFixPlan.REAPPLY_GAP_MS))
    }

    private fun code(path: String) = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        .let { File(it, "com/evolute/evodeck/$path").readText() }.lines().joinToString("\n") { it.substringBefore("//") }

    /** Каждый включённый тумблер загрузка либо возвращает сама, либо у него есть свой хозяин; двойного запуска нет. */
    @Test
    fun everyToggleHasExactlyOneBootOwner() {
        val toggles = FeatureCatalog.features.filter { it.kind == com.evolute.evodeck.feature.Kind.TOGGLE }.map { it.id }.toSet()
        val own = com.evolute.evodeck.api.BOOT_OWN_PATH
        assertTrue("лишние в списке: ${own - toggles}", toggles.containsAll(own))
        assertEquals(
            setOf("self_launch", "evodeck_fullscreen", "acc_camrest", "script_logs", "dial_plus", "mute_voice"),
            toggles - own
        )
        val keeper = code("core/keep/FeatureKeeper.kt")
        for (owner in listOf("CoverBridge.ensureAsync(app, \"start\")", "AvasKeeper.start(app)", "CarVoiceBridge.keep(app)", "LogFixBridge.keep(app",
            "InstallAllowBridge.ensureAsync(app, \"keeper\")", "WheelKeyService.ensure(app)")) assertTrue(owner, keeper.contains(owner))
        assertTrue("обложка — один раз на старте", keeper.indexOf("started.compareAndSet(false, true)") < keeper.indexOf("CoverBridge.ensureAsync(app, \"start\")"))
    }

    /** Загрузка не выключает то, что не смогла вернуть, а внешний «выкл» виден хранителю до запуска скрипта. */
    @Test
    fun failuresNeverFlipTheUsersChoice() {
        val rollback = code("core/CapabilityExecutor.kt").substringAfter("private fun rollback(")
        assertTrue(rollback.indexOf("source == SOURCE_BOOT) return null") in 0 until rollback.indexOf("Applier.applyFeature(ctx, feature, false"))
        val api = code("api/EvoApiReceiver.kt")
        assertTrue(api.indexOf("if (!on) prefs.edit().putBoolean(key, false).commit()") in 0 until api.indexOf("CapabilityExecutor.apply("))
        assertTrue("отказ возвращает прежнее", api.substringAfter("catch (t: Throwable)").contains("if (before == null) remove(key) else putBoolean(key, before)"))
    }

    /** После обновления и раннего перезапуска процесса восстановление не ждёт открытия EvoDeck. */
    @Test
    fun updateAndEarlyRestartAreCaughtUp() {
        assertTrue(code("core/UpdateReplacedReceiver.kt").contains("ScreenDim.restore(context.applicationContext, ScreenDim.RESTORE_START)"))
        val app = code("EvoApplication.kt")
        assertTrue(app.contains("postDelayed({ whenUnlocked { FeatureKeeper.start(this) } }, calm)"))
        // Служба доступности после обновления бывает включена, но мертва (28.12.2026).
        assertTrue(code("core/keep/FeatureKeeper.kt").contains("NaviA11yGuard.check(app, \"хранитель\")"))
    }
}
