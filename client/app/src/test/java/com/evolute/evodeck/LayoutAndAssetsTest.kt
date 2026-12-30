package com.evolute.evodeck

import com.evolute.evodeck.feature.FeatureCatalog
import com.evolute.evodeck.feature.Kind
import com.evolute.evodeck.layout.LayoutSpec
import com.evolute.evodeck.layout.Zone
import com.evolute.evodeck.layout.ZoneValidator
import com.evolute.evodeck.ui.cluster.ClusterLayoutStore
import com.evolute.evodeck.ui.cluster.ClusterWidget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Контракт раскладки приборки и ассетов EvoDeck.
 */
class LayoutAndAssetsTest {

    private val spec = LayoutSpec.CLUSTER
    private val stockOnly = spec.copy(forbidden = LayoutSpec.STOCK_FORBIDDEN)

    /** Тесты Gradle идут из client/app; на всякий случай поддерживаем запуск из client/. */
    private fun moduleFile(path: String): File =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    private val assets by lazy { moduleFile("src/main/assets/evodeck") }

    // ---- раскладка приборки ----

    @Test
    fun forbiddenZonesAreUnchangedByRefactor() {
        assertEquals(
            listOf(
                Zone(121, 17, 176, 72),
                Zone(537, 434, 737, 478),
                Zone(88, 96, 358, 382),
                Zone(936, 124, 1176, 356),
                Zone(896, 72, 1216, 408)
            ),
            spec.forbidden
        )
    }

    @Test
    fun reservedZonesAreOnlyTwoOverlays() {
        assertEquals(2, LayoutSpec.RESERVED_OVERLAYS.size)
        with(LayoutSpec.RESERVED_INDICATOR) { assertEquals(55, width); assertEquals(55, height) }
        with(LayoutSpec.RESERVED_SCALE) { assertEquals(200, width); assertEquals(44, height) }
        for (z in LayoutSpec.RESERVED_OVERLAYS) {
            assertFalse("$z не должна быть в штатных зонах", z in LayoutSpec.STOCK_FORBIDDEN)
        }
    }

    @Test
    fun defaultLayoutIsValidWithAndWithoutReservedZones() {
        val placements = ClusterLayoutStore.defaults.map { it.placement() }
        val full = ZoneValidator.validate(spec, placements)
        val stock = ZoneValidator.validate(stockOnly, placements)
        assertTrue(full.violations.toString(), full.ok)
        assertTrue(stock.violations.toString(), stock.ok)
    }

    @Test
    fun ownWidgetsReplaceReservedClusterIndicators() {
        // Индикатор и шкалу заменяют BRAKE, POWER и ENERGY.
        val kinds = ClusterLayoutStore.defaults.filter { it.enabled }.map { it.kind }.toSet()
        assertTrue(ClusterWidget.Kind.BRAKE in kinds)
        assertTrue(ClusterWidget.Kind.POWER in kinds)
        assertTrue(ClusterWidget.Kind.ENERGY in kinds)
    }

    @Test
    fun defaultsDoNotDependOnReservedZonePixels() {
        for (w in ClusterLayoutStore.defaults) {
            for (z in LayoutSpec.RESERVED_OVERLAYS) {
                assertFalse("${w.id} пересекает $z", z.inflated(spec.marginPx).intersects(w.rect))
            }
        }
    }

    // ---- каталог функций и ассеты ----

    @Test
    fun everyFeatureScriptShipsInsideEvoDeck() {
        val scripts = FeatureCatalog.features
            .filter { it.kind == Kind.TOGGLE && it.script.isNotBlank() }
            .map { it.script }
            .distinct()
        assertTrue(scripts.isNotEmpty())
        for (s in scripts) {
            assertTrue("$s нет в assets/evodeck", File(assets, s).isFile)
        }
    }

    @Test
    fun stagedAssetsUseOwnNaming() {
        val files = assets.listFiles().orEmpty().filter { it.isFile }.map { it.name }
        assertTrue(files.isNotEmpty())
        for (name in files) {
            assertTrue(
                "ассет $name должен принадлежать EvoDeck (evo*)",
                name.startsWith("evo")
            )
        }
    }

    }
