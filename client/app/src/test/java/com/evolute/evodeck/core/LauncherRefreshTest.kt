package com.evolute.evodeck.core

import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LauncherRefreshTest {

    @Test
    fun `один раз на каждую установку`() {
        assertTrue("первая установка", LauncherRefreshPolicy.needed(0L, 1_000L))
        assertFalse("повторный старт процесса", LauncherRefreshPolicy.needed(1_000L, 1_000L))
        assertTrue("обновление", LauncherRefreshPolicy.needed(1_000L, 2_000L))
        assertTrue("часы ушли назад", LauncherRefreshPolicy.needed(2_000L, 1_000L))
        assertFalse("время не прочитано", LauncherRefreshPolicy.needed(0L, 0L))
    }

    @Test
    fun `состояние всегда меняется и никогда не выключает компонент`() {
        val on = setOf(
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        )
        for (current in 0..4) {
            val next = LauncherRefreshPolicy.nextState(current)
            assertNotEquals("без смены рассылки не будет", current, next)
            assertTrue(next in on)
        }
    }

    @Test
    fun `строка журнала отличает лаунчер от системы`() {
        assertEquals(
            "лаунчер: запрошено обновление перечня, com.seres.launcher X_658 (658), точек входа EvoDeck: 1",
            LauncherRefreshPolicy.line("X_658", 658L, 1)
        )
        assertTrue(LauncherRefreshPolicy.line(null, 0L, 0).endsWith("EvoDeck: 0"))
        assertTrue(LauncherRefreshPolicy.line(null, 0L, -1).endsWith("не прочитано"))
    }

    /** DEFAULT = «как в манифесте»: переключение безвредно, только пока компонент там включён. */
    @Test
    fun `компонент включён в манифесте и это не точка входа`() {
        val app = manifest().getElementsByTagName("application").item(0) as Element
        val name = LauncherRefresh.COMPONENT.name.removePrefix("com.evolute.evodeck")
        val found = children(app, "receiver").filter { it.getAttribute("android:name") == name }
        assertEquals(1, found.size)
        assertNotEquals("false", found.single().getAttribute("android:enabled"))
    }

    /** Лаунчер ищет строку по паре «пакет + activity»: смена класса сбросит место иконки в конец. */
    @Test
    fun `точка входа одна и прежняя`() {
        val app = manifest().getElementsByTagName("application").item(0) as Element
        val launchers = (children(app, "activity") + children(app, "activity-alias")).filter { a ->
            val c = a.getElementsByTagName("category")
            (0 until c.length).any {
                (c.item(it) as Element).getAttribute("android:name") == "android.intent.category.LAUNCHER"
            }
        }
        assertEquals(listOf(".ui.home.HomeActivity"), launchers.map { it.getAttribute("android:name") })
    }

    private fun children(e: Element, tag: String): List<Element> =
        e.getElementsByTagName(tag).let { n -> (0 until n.length).map { n.item(it) as Element } }

    private fun manifest(): Element {
        val file = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml")
            .map(::File).first { it.isFile }
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
    }
}
