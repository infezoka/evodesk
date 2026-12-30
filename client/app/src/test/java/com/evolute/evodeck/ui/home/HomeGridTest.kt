package com.evolute.evodeck.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Сетка главного: размер карточек, папки приложений, иконки пакетов. */
class HomeGridTest {

    private fun app(id: String, pkg: String, col: Int, row: Int, sx: Int = 3, sy: Int = 2, ours: Boolean = false) =
        HomeWidget(id, WidgetKind.APP, id, "", "A", pkg, col, row, sx, sy, ours = ours)

    private fun folder(id: String, col: Int, row: Int, packages: List<String> = emptyList()) =
        HomeWidget(id, WidgetKind.FOLDER, "Папка", "", "▦", null, col, row, 3, 2, packages = packages)

    @Test
    fun climateCannotShrinkBelowThreeByTwo() {
        val c = HomeWidget("climate", WidgetKind.CLIMATE, "Климат", "", "❄", null, 0, 0, 4, 2)
        assertNull(HomeGrid.resize(listOf(c), c, 2, 2))
        assertNull(HomeGrid.resize(listOf(c), c, 3, 1))
        assertNotNull(HomeGrid.resize(listOf(c), c, 3, 2))
        // Остальные карточки — как раньше.
        val a = app("pkg:a", "a", 0, 0)
        assertNotNull(HomeGrid.resize(listOf(a), a, 1, 1))
    }

    @Test
    fun seatCannotShrinkBelowTwoByTwo() {
        val s = HomeWidget("seat_fl", WidgetKind.SEAT, "Сиденье водителя", "", "♨", null, 0, 0, 4, 2)
        assertNull(HomeGrid.resize(listOf(s), s, 2, 1))
        assertNull(HomeGrid.resize(listOf(s), s, 1, 2))
        assertNotNull(HomeGrid.resize(listOf(s), s, 2, 2))
    }

    @Test
    fun brakeCannotShrinkBelowTwoByTwo() {
        assertEquals(2 to 2, HomeGrid.minSpan(WidgetKind.BRAKE))
        val b = HomeWidget("brake", WidgetKind.BRAKE, "Педаль тормоза", "", "◉", null, 0, 0, 3, 2)
        assertNull(HomeGrid.resize(listOf(b), b, 1, 1))
        assertNull(HomeGrid.resize(listOf(b), b, 2, 1))
        assertNull(HomeGrid.resize(listOf(b), b, 1, 2))
        assertNotNull(HomeGrid.resize(listOf(b), b, 2, 2))
        assertNotNull(HomeGrid.resize(listOf(b), b, 4, 3))
    }

    @Test
    fun quickCannotShrinkBelowFourByTwo() {
        assertEquals(4 to 2, HomeGrid.minSpan(WidgetKind.QUICK))
        val q = HomeWidget("quick", WidgetKind.QUICK, "Быстрые тумблеры", "", "⚙", null, 0, 0, 6, 3)
        // 3×2: два слайдера сжимают плитки Wi-Fi/BT/ADB меньше 48 dp.
        assertNull(HomeGrid.resize(listOf(q), q, 3, 2))
        assertNull(HomeGrid.resize(listOf(q), q, 4, 1))
        assertNull(HomeGrid.resize(listOf(q), q, 2, 2))
        assertNotNull(HomeGrid.resize(listOf(q), q, 4, 2))
        assertNotNull(HomeGrid.resize(listOf(q), q, 6, 3))
        // Дубликат/новая карточка в тесной сетке не уменьшается до 2×2.
        val placed = HomeGrid.place(emptyList(), q.copy(spanX = 1, spanY = 1))!!
        assertEquals(4 to 2, placed.spanX to placed.spanY)
    }

    @Test
    fun brakePlacedAtLeastTwoByTwo() {
        val b = HomeWidget("brake", WidgetKind.BRAKE, "Педаль тормоза", "", "◉", null, 0, 0, 1, 1)
        val placed = HomeGrid.place(emptyList(), b)!!
        assertEquals(2 to 2, placed.spanX to placed.spanY)
    }

    @Test
    fun brakeResizesUpToSixByThree() {
        val b = HomeWidget("brake", WidgetKind.BRAKE, "Педаль тормоза", "", "◉", null, 0, 0, 2, 2)
        for ((sx, sy) in listOf(2 to 2, 3 to 2, 4 to 2, 6 to 3)) {
            val r = HomeGrid.resize(listOf(b), b, sx, sy)
            assertNotNull("${sx}x$sy", r)
            assertEquals(sx to sy, r!!.spanX to r.spanY)
        }
    }

    @Test
    fun resizeInPlaceWhenFree() {
        val a = app("pkg:a", "a", 0, 0)
        val r = HomeGrid.resize(listOf(a), a, 4, 3)!!
        assertEquals(0, r.col); assertEquals(0, r.row)
        assertEquals(4, r.spanX); assertEquals(3, r.spanY)
    }

    @Test
    fun shrinkAlwaysFitsInPlace() {
        val a = app("pkg:a", "a", 3, 2)
        val b = app("pkg:b", "b", 6, 2)
        val r = HomeGrid.resize(listOf(a, b), a, 2, 1)!!
        assertEquals(3 to 2, r.col to r.row)
        assertEquals(2 to 1, r.spanX to r.spanY)
    }

    @Test
    fun growMovesToNearestFreeSpotWhenBlocked() {
        val a = app("pkg:a", "a", 0, 0)
        val b = app("pkg:b", "b", 3, 0)
        // Ширина 6 на месте (0,0) упирается в b — карточка переезжает, но не пересекается.
        val r = HomeGrid.resize(listOf(a, b), a, 6, 2)!!
        assertEquals(6, r.spanX)
        assertTrue(HomeGrid.fits(r, listOf(b)))
    }

    @Test
    fun placeRespectsMinSpanInTightGrid() {
        // Занимаем всю сетку, кроме узкой полосы 2×2: климат туда не влезает, сиденье — да.
        val full = (0 until 6).map { r ->
            HomeWidget("a$r", WidgetKind.APP, "a", "", "A", null, 0, r, 12, 1)
        }
        val free = full.map { it.copy(col = 0, spanX = 10) }
        val climate = HomeWidget("c", WidgetKind.CLIMATE, "Климат", "", "❄", null, 0, 0, 3, 2)
        assertNull(HomeGrid.place(free, climate))
        val seat = HomeWidget("s", WidgetKind.SEAT, "Сиденье", "", "♨", null, 0, 0, 3, 2)
        val placed = HomeGrid.place(free, seat)!!
        assertEquals(2, placed.spanX); assertEquals(2, placed.spanY)
        assertTrue(HomeGrid.fits(placed, free))
    }

    @Test
    fun growClampedToGridEdge() {
        val a = app("pkg:a", "a", 10, 0, sx = 2)
        val r = HomeGrid.resize(listOf(a), a, 4, 2)!!
        assertEquals(8, r.col)
        assertEquals(4, r.spanX)
    }

    @Test
    fun resizeImpossibleOnFullGrid() {
        val cells = (0 until HomeGrid.ROWS).flatMap { r ->
            (0 until HomeGrid.COLS).map { c -> app("pkg:$c-$r", "p$c$r", c, r, 1, 1) }
        }
        assertNull(HomeGrid.resize(cells, cells.first(), 2, 1))
        assertNull(HomeGrid.applyResize(cells, cells.first(), 2, 1))
    }

    @Test
    fun applyResizePersistsSpanInList() {
        val a = app("pkg:a", "a", 0, 0)
        val b = app("pkg:b", "b", 6, 0)
        val out = HomeGrid.applyResize(listOf(a, b), a, 2, 1)!!
        assertEquals(2, out.first { it.id == "pkg:a" }.spanX)
        assertEquals(b, out.first { it.id == "pkg:b" })
    }

    @Test
    fun iconOnlyForUserAddedApps() {
        assertEquals("ru.vk.store", HomeGrid.iconPackage(app("pkg:ru.vk.store", "ru.vk.store", 0, 0)))
        assertEquals("x", HomeGrid.iconPackage(app("pkg:x_123", "x", 0, 0)))
        // Штатные карточки — с отдельными линейными иконками.
        assertNull(HomeGrid.iconPackage(app("music", "ru.yandex.music", 0, 0)))
        assertNull(HomeGrid.iconPackage(app("pkg:ours", "o", 0, 0, ours = true)))
        assertNull(HomeGrid.iconPackage(folder("f", 0, 0, listOf("a"))))
    }

    @Test
    fun makeFolderFromApp() {
        val a = app("pkg:a", "com.a", 3, 2)
        val f = HomeGrid.toFolder(a, "folder_1")!!
        assertEquals(WidgetKind.FOLDER, f.kind)
        assertEquals(listOf("com.a"), f.packages)
        assertEquals(3 to 2, f.col to f.row)
        assertNull(f.packageName)
        assertNull(HomeGrid.toFolder(folder("x", 0, 0), "y"))
    }

    @Test
    fun moveSwapRejectsOverlappingNeighbour() {
        // Стандартная раскладка: Навигатор (0,0,3x2) и Музыка (3,0,3x2) стоят рядом.
        val nav = app("nav", "ru.yandex.yandexnavi", 0, 0, 3, 2)
        val music = app("music", "ru.yandex.music", 3, 0, 3, 2)
        val layout = listOf(nav, music)
        // Сдвиг на 1 клетку вправо: обмен поставил бы music в (0,0), а nav в (3,0) —
        // без проверки пересечения Навигатор перекрыл бы Музыку; ход должен быть отклонён.
        assertNull(HomeGrid.move(layout, nav, 1, 0))
        // Сдвиг ровно на ширину карточки — корректный обмен.
        val swapped = HomeGrid.move(layout, nav, 3, 0)!!
        assertEquals(0, swapped.first { it.id == "music" }.col)
        assertEquals(3, swapped.first { it.id == "nav" }.col)
        assertTrue(swapped.none { it.id == "nav" } == false)
        assertTrue(!HomeGrid.overlaps(swapped[0], swapped[1]))
    }

    @Test
    fun moveIntoFreeCellAndFolderDrop() {
        val a = app("pkg:a", "com.a", 0, 0, 1, 1)
        val moved = HomeGrid.move(listOf(a), a, 1, 0)!!
        assertEquals(1, moved.single().col)
        val f = folder("folder_1", 3, 0, listOf("com.a"))
        val b = app("pkg:b", "com.b", 0, 0, 3, 2)
        val dropped = HomeGrid.move(listOf(f, b), b, 1, 0)!!
        assertEquals(1, dropped.size)
        assertEquals(listOf("com.a", "com.b"), dropped.single().packages)
    }

    @Test
    fun dropAppIntoFolderRemovesCard() {
        val f = folder("folder_1", 0, 0, listOf("com.a"))
        val b = app("pkg:b", "com.b", 3, 0)
        val out = HomeGrid.dropIntoFolder(listOf(f, b), b, f)!!
        assertEquals(1, out.size)
        assertEquals(listOf("com.a", "com.b"), out.single().packages)
    }

    @Test
    fun dropDuplicateKeepsSinglePackage() {
        val f = folder("folder_1", 0, 0, listOf("com.a"))
        val a2 = app("pkg:a_2", "com.a", 3, 0)
        val out = HomeGrid.dropIntoFolder(listOf(f, a2), a2, f)!!
        assertEquals(listOf("com.a"), out.single().packages)
    }

    @Test
    fun dropRejectedForNonAppsAndFullFolder() {
        val full = folder("f", 0, 0, (1..HomeGrid.FOLDER_MAX).map { "p$it" })
        val b = app("pkg:b", "com.b", 3, 0)
        assertNull(HomeGrid.dropIntoFolder(listOf(full, b), b, full))
        val ours = app("apk", "x", 3, 0, ours = true)
        assertNull(HomeGrid.dropIntoFolder(listOf(full, ours), ours, full))
        val notFolder = app("pkg:c", "com.c", 6, 0)
        assertNull(HomeGrid.dropIntoFolder(listOf(notFolder, b), b, notFolder))
    }

    @Test
    fun setFolderAppsKeepsOrderAndAppendsNew() {
        val f = folder("f", 0, 0, listOf("c", "a"))
        val out = HomeGrid.setFolderApps(f, listOf("a", "b", "c"))
        assertEquals(listOf("c", "a", "b"), out.packages)
        assertEquals(listOf("a"), HomeGrid.setFolderApps(f, listOf("a")).packages)
    }

    @Test
    fun folderSubtitlePlural() {
        assertEquals("1 приложение", HomeGrid.folderSubtitle(folder("f", 0, 0, listOf("a"))))
        assertEquals("3 приложения", HomeGrid.folderSubtitle(folder("f", 0, 0, listOf("a", "b", "c"))))
        assertEquals("5 приложений", HomeGrid.folderSubtitle(folder("f", 0, 0, listOf("a", "b", "c", "d", "e"))))
        assertNotNull(HomeGrid.folderSubtitle(folder("f", 0, 0)))
    }

    // ---- сетка иконок папки (масштабирование от размера карточки) ----

    @Test
    fun folderGridFillsLargeCardWithAllApps() {
        // Карточка 3×2 (~326×182 dp под иконки): все 12 видны, иконка крупная.
        val g = HomeGrid.folderGrid(326f, 182f, 12, 6f)
        assertEquals(12, g.shown)
        assertEquals(12, g.cols * g.rows)
        assertTrue("иконка мелкая: ${g.iconDp}", g.iconDp >= 40f)
        // Сетка заполняет область: иконки + зазоры ≈ высота/ширина.
        val usedH = g.rows * g.iconDp + 6f * (g.rows - 1)
        val usedW = g.cols * g.iconDp + 6f * (g.cols - 1)
        assertTrue(usedH <= 182f && usedH >= 140f)
        assertTrue(usedW <= 326f && usedW >= 230f)
    }

    @Test
    fun folderGridFewAppsGrowInsteadOfTinyGrid() {
        // Два приложения в большой карточке — две крупные иконки, а не 2×2 с пустотой.
        val g = HomeGrid.folderGrid(326f, 182f, 2, 8f)
        assertEquals(2, g.shown)
        assertEquals(2, g.cols * g.rows)
        assertTrue("иконка должна расти: ${g.iconDp}", g.iconDp >= 80f)
    }

    @Test
    fun folderGridSmallCardShowsFewerButReadableIcons() {
        val g = HomeGrid.folderGrid(76f, 52f, 12, 4f)
        assertTrue("иконка меньше 22 dp: ${g.iconDp}", g.iconDp >= 22f)
        assertTrue("показали слишком много: ${g.shown}", g.shown in 1..6)
        assertEquals(0, HomeGrid.folderGrid(76f, 52f, 0, 4f).shown)
    }
}
