package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.layout.LayoutSpec
import com.evolute.evodeck.layout.Zone
import com.evolute.evodeck.layout.ZoneValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterDefaultsTest {

    private val spec = LayoutSpec.CLUSTER
    private val defaults = ClusterLayoutStore.defaults

    /**
     * Два столбца по бокам от штатной машины (520…760), симметрично середине экрана: карточки 120×88,
     * зазор 8, сетка 8.
     */
    private val expected = mapOf(
        "power" to Zone(400, 96, 520, 184),
        "battery" to Zone(400, 192, 520, 280),
        "energy" to Zone(400, 288, 520, 376),
        "rpm" to Zone(760, 96, 880, 184),
        "doors" to Zone(760, 192, 880, 280),
        "brake" to Zone(760, 288, 880, 376)
    )

    @Test
    fun defaultsAreNotEmptyAndWithinLimit() {
        assertTrue(defaults.isNotEmpty())
        assertTrue(defaults.size <= spec.maxWidgets)
    }

    @Test
    fun idsAreUnique() {
        val ids = defaults.map { it.id }
        assertEquals(ids.toString(), ids.size, ids.toSet().size)
    }

    @Test
    fun defaultsPassZoneValidator() {
        val r = ZoneValidator.validate(spec, defaults.map { it.placement() })
        assertTrue(r.violations.toString(), r.ok)
    }

    @Test
    fun sixDefaultsCoverEnergyBrakeAndDoors() {
        assertEquals(11, spec.maxWidgets)
        assertEquals(6, defaults.size)
        assertEquals(expected, defaults.associate { it.id to it.rect })
        assertTrue("все включены", defaults.all { it.enabled })
    }

    @Test
    fun brakeWidgetIsInDefaultsAndSafe() {
        val brake = defaults.single { it.kind == ClusterWidget.Kind.BRAKE }
        assertEquals("brake", brake.id)
        assertEquals(expected["brake"], brake.rect)
        assertTrue(spec.allowed.any { it.contains(brake.rect) })
        for (f in spec.forbidden) {
            assertFalse("brake touches $f", f.inflated(spec.marginPx).intersects(brake.rect))
        }
        val alone = ZoneValidator.validate(spec, listOf(brake.placement()))
        assertTrue(alone.violations.toString(), alone.ok)
    }

    @Test
    fun brakeKindParsesByName() {
        assertEquals(ClusterWidget.Kind.BRAKE, ClusterWidget.Kind.parse("BRAKE"))
    }

    @Test
    fun everyRectIsInsideScreen() {
        val screen = Zone(0, 0, 1280, 480)
        for (w in defaults) {
            assertTrue("${w.id} outside screen: ${w.rect}", screen.contains(w.rect))
        }
    }

    @Test
    fun noRectTouchesForbiddenZonesWithMargin() {
        val margin = 16
        for (w in defaults) {
            for (f in spec.forbidden) {
                assertFalse(
                    "${w.id} ${w.rect} intersects forbidden $f with margin $margin",
                    f.inflated(margin).intersects(w.rect)
                )
            }
        }
    }

    @Test
    fun widgetsDoNotOverlapEachOther() {
        for (i in defaults.indices) {
            for (j in (i + 1) until defaults.size) {
                assertFalse(
                    "${defaults[i].id} overlaps ${defaults[j].id}",
                    defaults[i].rect.intersects(defaults[j].rect)
                )
            }
        }
    }

    @Test
    fun decorativeDefaultsAreAnimated() {
        for (id in listOf("battery", "rpm", "power", "energy", "brake")) assertTrue(id, defaults.single { it.id == id }.animated)
        for (k in listOf(ClusterWidget.Kind.SPEED, ClusterWidget.Kind.GEAR)) assertFalse("$k", ClusterWidget.hasMotion(k))
        // Рядом с картой — выключены, но включить можно.
        for (k in listOf(ClusterWidget.Kind.FUEL, ClusterWidget.Kind.RANGE)) {
            assertFalse("$k", ClusterWidget.defaultAnimated(k))
            assertTrue("$k", ClusterWidget.hasMotion(k))
        }
        // Двери пульсируют только при открытой части; флаг включён по умолчанию.
        assertTrue(defaults.single { it.id == "doors" }.animated)
        assertTrue(ClusterWidget.hasMotion(ClusterWidget.Kind.DOORS))
    }

    /** До значков у мощности движения не было, но `anim: false` писался: такая запись не выключает новую анимацию. */
    @Test
    fun oldFlagOfStillKindsIsNotAChoice() {
        val saved = ClusterWidget.Companion::savedAnim
        assertEquals(null, saved(ClusterWidget.Kind.POWER, false, 1))
        assertEquals("новая запись — выбор человека", false, saved(ClusterWidget.Kind.POWER, false, ClusterWidget.MOTION_VERSION))
        assertEquals("у заряда переключатель работал и раньше", false, saved(ClusterWidget.Kind.BATTERY, false, 1))
        assertEquals(true, saved(ClusterWidget.Kind.FUEL, true, 1))
    }

    @Test
    fun doorsWidgetIsInDefaultsAndSafe() {
        val doors = defaults.single { it.kind == ClusterWidget.Kind.DOORS }
        assertEquals("doors", doors.id)
        assertEquals(expected["doors"], doors.rect)
        assertTrue(doors.enabled)
        assertTrue(spec.allowed.any { it.contains(doors.rect) })
        for (f in spec.forbidden) {
            assertFalse("doors touches $f", f.inflated(spec.marginPx).intersects(doors.rect))
        }
        val brake = defaults.single { it.kind == ClusterWidget.Kind.BRAKE }
        assertFalse(doors.rect.intersects(brake.rect))
        assertTrue(ZoneValidator.validate(spec, listOf(doors.placement())).ok)
        assertEquals(ClusterWidget.Kind.DOORS, ClusterWidget.Kind.parse("DOORS"))
    }

    @Test
    fun savedLayoutWithoutDoorsGetsDoorsOnce() {
        val old = defaults.filter { it.kind != ClusterWidget.Kind.DOORS }
        assertEquals(5, old.size)
        val migrated = ClusterLayoutStore.withDoors(old)!!
        assertEquals(6, migrated.size)
        assertEquals(
            ClusterLayoutStore.DOORS_RECT,
            migrated.single { it.kind == ClusterWidget.Kind.DOORS }.rect
        )
        assertTrue(ZoneValidator.validate(spec, migrated.map { it.placement() }).ok)
        // Уже есть двери — повторно не добавляются.
        assertEquals(null, ClusterLayoutStore.withDoors(migrated))
    }

    @Test
    fun doorsNotAddedWhenPlaceIsTaken() {
        val old = defaults.filter { it.kind != ClusterWidget.Kind.DOORS } +
            ClusterWidget("v", ClusterWidget.Kind.VOLTAGE, ClusterLayoutStore.DOORS_RECT)
        assertEquals(null, ClusterLayoutStore.withDoors(old))
    }

    @Test
    fun brakeKeepsReadableWidth() {
        assertTrue(defaults.single { it.kind == ClusterWidget.Kind.BRAKE }.rect.width >= 100)
    }

    @Test
    fun oldLargeDefaultsMigrateToCompactAroundCar() {
        val old = defaults.map { w ->
            when (w.id) {
                "power" -> w.copy(rect = Zone(400, 120, 620, 210))
                "battery" -> w.copy(rect = Zone(400, 218, 620, 308))
                "energy" -> w.copy(rect = Zone(400, 316, 620, 406))
                "rpm" -> w.copy(rect = Zone(630, 120, 850, 210))
                "doors" -> w.copy(rect = Zone(630, 218, 850, 308))
                "brake" -> w.copy(rect = Zone(630, 316, 850, 406))
                else -> w
            }
        }
        val migrated = ClusterLayoutStore.compactDefaults(old)!!
        assertEquals(defaults.associate { it.id to it.rect }, migrated.associate { it.id to it.rect })
        assertTrue(ZoneValidator.validate(spec, migrated.map { it.placement() }).ok)
        assertEquals(null, ClusterLayoutStore.compactDefaults(migrated))
    }

    @Test
    fun compactMigrationDoesNotCoverUserWidget() {
        val old = listOf(
            ClusterWidget("power", ClusterWidget.Kind.POWER, Zone(400, 120, 620, 210)),
            ClusterWidget("mine", ClusterWidget.Kind.CLOCK, Zone(380, 90, 500, 118))
        )
        assertEquals(null, ClusterLayoutStore.compactDefaults(old))
    }

    @Test
    fun savedCompactLayoutIsNotMovedSilently() {
        // Дефолты 1.80–1.108, сохранённые человеком: остаются на месте, новая раскладка — кнопкой «Сброс».
        val saved = listOf(
            ClusterWidget("power", ClusterWidget.Kind.POWER, Zone(378, 100, 508, 158)),
            ClusterWidget("rpm", ClusterWidget.Kind.RPM, Zone(764, 100, 872, 158))
        )
        assertTrue(ZoneValidator.validate(spec, saved.map { it.placement() }).ok)
        assertEquals(null, ClusterLayoutStore.compactDefaults(saved))
    }

    @Test
    fun scaleShrinksToCenterAndKeepsBounds() {
        val z = Zone(378, 100, 508, 158)
        val s = ClusterScale.scaled(z, 0.6f)
        assertTrue(s.width < z.width && s.height < z.height)
        assertTrue(z.contains(s))
        assertEquals(ClusterScale.DEFAULT, ClusterScale.normalize(Float.NaN))
        assertEquals(85, ClusterScale.percent(ClusterScale.DEFAULT))
    }

    @Test
    fun oldSavedLayoutMigratesToEnabled() {
        // Запись без ключей "on"/"anim" (раскладки до флагов).
        val old = ClusterWidget.restore("x", ClusterWidget.Kind.CLOCK, Zone(420, 8, 700, 72), null, null)
        assertTrue(old.enabled)
        assertTrue(old.animated)
        val oldSpeed = ClusterWidget.restore("s", ClusterWidget.Kind.SPEED, Zone(681, 8, 845, 72), null, null)
        assertTrue(oldSpeed.enabled)
        assertFalse(oldSpeed.animated)
        // Сохранённые флаги читаются как есть.
        val off = ClusterWidget.restore("x", ClusterWidget.Kind.CLOCK, Zone(420, 8, 700, 72), false, false)
        assertFalse(off.enabled)
        assertFalse(off.animated)
    }

    @Test
    fun disabledWidgetStillValidatedAndCounted() {
        // Отключение не меняет геометрию: раскладка валидна, место занято.
        val list = defaults.map { if (it.id == "energy") it.copy(enabled = false) else it }
        assertTrue(ZoneValidator.validate(spec, list.map { it.placement() }).ok)
        assertEquals(expected, list.associate { it.id to it.rect })
    }

    @Test
    fun mediaWidgetIsRemovedFromDefaultsAndDecode() {
        // Карточка EvoDeck MEDIA убрана из раскладки: обложка — штатная media.listen (хук).
        assertTrue(defaults.none { it.kind == ClusterWidget.Kind.MEDIA })
        assertEquals(ClusterWidget.Kind.MEDIA, ClusterWidget.Kind.parse("MEDIA"))
        // Старая зона MEDIA по-прежнему валидна как свободное место (виджеты можно ставить и там).
        assertTrue(ZoneValidator.validate(spec, listOf(ClusterWidget("m", ClusterWidget.Kind.CLOCK, ClusterLayoutStore.MEDIA_RECT).placement())).ok)
    }

    @Test
    fun savedLayoutWithoutMediaGetsMediaOnce() {
        val old = defaults.filter { it.kind != ClusterWidget.Kind.MEDIA }
        assertEquals(6, old.size)
        val migrated = ClusterLayoutStore.withMedia(old)!!
        assertEquals(7, migrated.size)
        val media = migrated.single { it.kind == ClusterWidget.Kind.MEDIA }
        assertEquals("media", media.id)
        assertEquals(ClusterLayoutStore.MEDIA_RECT, media.rect)
        assertTrue(ZoneValidator.validate(spec, migrated.map { it.placement() }).ok)
        // Уже есть медиа — повторно не добавляется.
        assertEquals(null, ClusterLayoutStore.withMedia(migrated))
    }

    @Test
    fun mediaNotAddedWhenPlaceIsTakenOrLimitReached() {
        val taken = defaults.filter { it.kind != ClusterWidget.Kind.MEDIA } +
            ClusterWidget("v", ClusterWidget.Kind.VOLTAGE, Zone(100, 404, 300, 470))
        assertEquals(null, ClusterLayoutStore.withMedia(taken))
        // 11 виджетов (лимит) — двенадцатый не добавляется.
        val full = (0 until spec.maxWidgets).map { i ->
            ClusterWidget("c$i", ClusterWidget.Kind.CLOCK, Zone(400 + (i % 5) * 88, 120 + (i / 5) * 60, 480 + (i % 5) * 88, 170 + (i / 5) * 60))
        }
        assertTrue(ZoneValidator.validate(spec, full.map { it.placement() }).ok)
        assertEquals(null, ClusterLayoutStore.withMedia(full))
    }

    @Test
    fun mediaMigrationKeepsIdUniqueAndDoesNotOverlapDoors() {
        // Старая раскладка дверей (DOORS_RECT справа внизу) + чужой виджет с id "media".
        val old = listOf(
            ClusterWidget("media", ClusterWidget.Kind.CLOCK, Zone(420, 8, 700, 72)),
            ClusterWidget("doors", ClusterWidget.Kind.DOORS, ClusterLayoutStore.DOORS_RECT)
        )
        val migrated = ClusterLayoutStore.withMedia(old)!!
        val ids = migrated.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertFalse(ClusterLayoutStore.MEDIA_RECT.intersects(ClusterLayoutStore.DOORS_RECT))
    }

    // ---- свободное размещение (1.82) ----

    @Test
    fun widgetsOverStockMapAndMediaAreValidLayout() {
        // Пользователь ставит виджеты поверх карты, медиа и друг на друга — раскладка валидна,
        // значит save() её сохранит, а load() не откатит к значениям по умолчанию.
        val list = defaults + listOf(
            ClusterWidget("overMap", ClusterWidget.Kind.SPEED, Zone(100, 100, 300, 180)),
            ClusterWidget("overMedia", ClusterWidget.Kind.CLOCK, Zone(950, 130, 1150, 210)),
            ClusterWidget("stacked", ClusterWidget.Kind.GEAR, Zone(380, 110, 460, 170))
        )
        val r = ZoneValidator.validate(spec, list.map { it.placement() })
        assertTrue(r.violations.toString(), r.ok)
        // В строгом режиме B1 та же раскладка была бы отвергнута.
        assertFalse(ZoneValidator.validate(LayoutSpec.CLUSTER_STRICT, list.map { it.placement() }).ok)
    }

    @Test
    fun overlaySafetyCheckNoLongerDropsWidgetsOverStockZones() {
        // ClusterOverlayService.isSafe раньше отсекал виджет над картой — он пропадал при запуске.
        assertTrue(ClusterOverlayService.isSafe(Zone(100, 100, 300, 180)))
        assertTrue(ClusterOverlayService.isSafe(LayoutSpec.STOCK_MEDIA))
        assertTrue(ClusterOverlayService.isSafe(Zone(0, 0, 1280, 480)))
        assertFalse(ClusterOverlayService.isSafe(Zone(1200, 0, 1300, 60)))
        assertFalse(ClusterOverlayService.isSafe(Zone(10, 10, 10, 60)))
    }

    @Test
    fun migrationsDoNotStackOverUserWidgetEvenIfOverlapAllowed() {
        val blocker = ClusterWidget("v", ClusterWidget.Kind.VOLTAGE, Zone(20, 410, 220, 470))
        val old = defaults.filter { it.kind != ClusterWidget.Kind.MEDIA } + blocker
        assertEquals(null, ClusterLayoutStore.withMedia(old))
        // Место свободно, а остальные виджеты стоят поверх карты — медиа добавляется.
        val free = defaults.filter { it.kind != ClusterWidget.Kind.MEDIA } +
            ClusterWidget("m", ClusterWidget.Kind.SPEED, Zone(100, 100, 300, 180))
        val migrated = ClusterLayoutStore.withMedia(free)!!
        assertEquals(ClusterLayoutStore.MEDIA_RECT, migrated.single { it.kind == ClusterWidget.Kind.MEDIA }.rect)
    }

    @Test
    fun backdropLeavesStockMapAndCallTransparent() {
        // Карта и звонок — прозрачные окна; медиа-зона закрашивается фоном поверх QNX-плашки.
        assertTrue(LayoutSpec.STOCK_MAP in ClusterBackdropSpec.HOLES)
        assertTrue(LayoutSpec.STOCK_CALL in ClusterBackdropSpec.HOLES)
    }

    @Test
    fun onlyMapModePutsWidgetsIntoTheCentre() {
        // Штатная 3D-машина в центре ~520..760: мелкие карточки по бокам, не поверх неё.
        val car = Zone(520, 96, 760, 410)
        for (w in defaults.filter { it.kind != ClusterWidget.Kind.MEDIA }) {
            assertFalse("${w.id} overlaps stock car ${w.rect}", w.rect.intersects(car))
            val leftStrip = w.rect.left >= 374 && w.rect.right <= 520
            val rightStrip = w.rect.left >= 760 && w.rect.right <= 880
            assertTrue("${w.id} ${w.rect} not in side strips", leftStrip || rightStrip)
        }
    }
}
