package com.evolute.evodeck.ui.home

import com.evolute.evodeck.feature.FeatureCatalog
import com.evolute.evodeck.feature.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Левое меню: один список пунктов для главного экрана и разделов. */
class AppRailModelTest {

    @Test
    fun orderAndLabels() {
        assertEquals(
            listOf(
                "Главная", "Программы", "Обслуживание", "Звук и голос", "Приборка",
                "Машина", "Статистика", "Автоматизация", "О программе"
            ),
            AppRailModel.all.map { it.label }
        )
    }

    @Test
    fun targets() {
        val t = AppRailModel.all.map { it.target }
        assertEquals(RailTarget.Home, t.first())
        assertEquals(RailTarget.About, t.last())
        assertEquals(RailTarget.TripStats, t[6])
        assertEquals(
            FeatureCatalog.sections.map { RailTarget.Section(it) },
            t.filterIsInstance<RailTarget.Section>()
        )
        assertEquals(RailTarget.Section(FeatureCatalog.S_DATA), t[7])
    }

    @Test
    fun icons() {
        assertEquals(
            listOf(
                RailIcon.HOME, RailIcon.APPS, RailIcon.TOOL, RailIcon.SOUND, RailIcon.GAUGE,
                RailIcon.CAR, RailIcon.STATS, RailIcon.SPARK, RailIcon.THANKS
            ),
            AppRailModel.all.map { it.icon }
        )
    }

    @Test
    fun activeHomeOnHomeScreen() {
        val active = AppRailModel.all.filter { AppRailModel.isActive(it, null) }
        assertEquals(listOf("Главная"), active.map { it.label })
    }

    @Test
    fun activeSectionOnDashboard() {
        FeatureCatalog.sections.forEach { s ->
            val active = AppRailModel.all.filter { AppRailModel.isActive(it, s) }
            assertEquals(listOf(RailTarget.Section(s)), active.map { it.target })
        }
        assertFalse(AppRailModel.isActive(AppRailModel.bottom, FeatureCatalog.S_DATA))
    }

    @Test
    fun metricsSameRulesForBothScreens() {
        // 1920×1080 mdpi, панель с отступом 10 dp.
        val wide = AppRailModel.metrics(1900f, 1060f)
        assertFalse(wide.compact); assertFalse(wide.dense); assertEquals(244, wide.widthDp)
        assertEquals(88, wide.itemHeightDp); assertEquals(12, wide.gapDp)
        // 1280×720 hdpi ≈ 853×480 dp.
        val small = AppRailModel.metrics(833f, 460f)
        assertTrue(small.compact); assertTrue(small.dense); assertEquals(84, small.widthDp)
        assertEquals(48, small.itemHeightDp); assertEquals(4, small.gapDp)
    }

    /** Высота колонки рельсы: отступы, шапка, пункты, зазоры (распорка — ноль). */
    private fun columnDp(m: RailMetrics): Int {
        val items = AppRailModel.all.size
        return m.verticalPaddingDp * 2 + AppRailModel.headerDp(m.compact, m.dense) +
            items * m.itemHeightDp + (items + 1) * m.gapDp
    }

    @Test
    fun railFitsHeightAndTargetsAreLarger() {
        for (w in listOf(833f, 1900f)) for (h in 580..1060) {
            val m = AppRailModel.metrics(w, h.toFloat())
            assertTrue("w=$w h=$h: ${columnDp(m)}", columnDp(m) <= h)
            // Раньше: 48 dp при dense, иначе 56 (compact) / 58 dp.
            val before = if (m.dense) 48 else if (m.compact) 56 else 58
            assertTrue("w=$w h=$h: ${m.itemHeightDp}", m.itemHeightDp >= before)
            assertTrue(m.itemHeightDp <= AppRailModel.MAX_ITEM_DP)
            assertTrue(m.iconBoxDp < m.itemHeightDp)
        }
    }

    @Test
    fun itemHeightFollowsAvailableHeight() {
        // Полосы SystemUI видны — пункты ниже, но крупнее прежних 58/48 dp.
        assertEquals(74, AppRailModel.metrics(1900f, 860f).itemHeightDp)
        assertEquals(61, AppRailModel.metrics(1900f, 700f).itemHeightDp)
    }

    @Test
    fun railKeepsHomeGridWidth() {
        // Рельса + поля сетки: 214 + 26 + 34 и 84 + 26 + 34, как до увеличения пунктов.
        val wide = AppRailModel.metrics(1900f, 1060f)
        assertEquals(274, wide.widthDp + wide.contentStartDp + wide.contentEndDp)
        val small = AppRailModel.metrics(833f, 460f)
        assertEquals(144, small.widthDp + small.contentStartDp + small.contentEndDp)
    }

    @Test
    fun badgesEmptyWhenNothingOn() {
        assertEquals(emptyMap<String, String>(), AppRailModel.badges(emptyMap()))
        val allOff = FeatureCatalog.features.associate { it.id to false }
        assertEquals(emptyMap<String, String>(), AppRailModel.badges(allOff))
    }

    @Test
    fun badgesCountOnlyEnabledToggles() {
        val toggles = FeatureCatalog.features.filter { it.kind == Kind.TOGGLE }
        val section = toggles.groupBy { it.section }.maxByOrNull { it.value.size }!!
        assertTrue("нужен раздел минимум с 2 тумблерами", section.value.size >= 2)
        val (a, b) = section.value
        // Не-тумблеры с true не считаются.
        val nonToggles = FeatureCatalog.features.filter { it.kind != Kind.TOGGLE }.associate { it.id to true }
        val states = nonToggles + mapOf(a.id to true, b.id to false)
        assertEquals(mapOf(section.key to "1"), AppRailModel.badges(states))
        assertEquals(mapOf(section.key to "2"), AppRailModel.badges(states + (b.id to true)))
    }

    @Test
    fun badgesAllTogglesOn() {
        val toggles = FeatureCatalog.features.filter { it.kind == Kind.TOGGLE }
        val expected = toggles.groupBy { it.section }
            .filterKeys { it in FeatureCatalog.sections }
            .mapValues { "${it.value.size}" }
        assertEquals(expected, AppRailModel.badges(toggles.associate { it.id to true }))
    }

    @Test
    fun homeBadgeSourcesMatchDashboard() {
        // Главный экран (AppRailState) читает тумблеры из тех же источников, что Dashboard.
        fun src(path: String): String =
            (listOf(File(path), File("app", path)).firstOrNull { it.exists() }
                ?: error("не найден $path")).readText()
        val rail = src("src/main/java/com/evolute/evodeck/ui/home/AppRail.kt")
        val dash = src("src/main/java/com/evolute/evodeck/DashboardActivity.kt")
        listOf("SelfLaunch", "InstallAllowBridge", "LogFixBridge", "CoverBridge").forEach { name ->
            val dashHas = Regex("""toggleStates\[(\S+\.)?$name\.FEATURE_ID]""").containsMatchIn(dash)
            val railHas = rail.contains("m[$name.FEATURE_ID] = $name.isEnabled(ctx)")
            assertEquals("источник $name", dashHas, railHas)
            assertTrue("источник $name", railHas)
        }
        assertTrue(dash.contains("AppRailModel.badges(toggleStates)"))
        assertTrue(src("src/main/java/com/evolute/evodeck/ui/home/HomeActivity.kt").contains("badges = railBadges"))
    }

    @Test
    fun versionLabel() {
        assertEquals("v1.80 · test", AppRailModel.versionLabel("1.80", "test"))
    }

    @Test
    fun coverBadgeCountsEvodeckAndHiddenButNotStock() {
        val id = com.evolute.evodeck.core.CoverBridge.FEATURE_ID
        val section = FeatureCatalog.byId(id)!!.section
        assertEquals(mapOf(section to "1"), AppRailModel.badges(mapOf(id to true)))
        assertEquals(emptyMap<String, String>(), AppRailModel.badges(mapOf(id to false)))
    }
}
