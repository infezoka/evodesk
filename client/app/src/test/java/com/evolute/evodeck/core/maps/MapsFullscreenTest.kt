package com.evolute.evodeck.core.maps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Чистая логика «Карты → Полный экран» (`policy_control`).
 *
 * Реальный формат AOSP 11: пары `name=value` разделяются **двоеточием**, а запятая —
 * список пакетов внутри одной пары:
 *
 * ```
 * immersive.status=apps:immersive.full=com.a,com.b
 * ```
 *
 * Проверяем на таких строках, что включение/выключение не портит чужие пары и
 * чужие пакеты, идемпотентно и возвращает исходное значение.
 */
class MapsFullscreenTest {

    private val navi = MapsRuntime.NAVI
    private val other = "com.example.other"

    private fun parse(raw: String?) = MapsFullscreen.parse(raw).map { it.render() }

    @Test
    fun `empty and null settings normalize to empty`() {
        assertEquals("", MapsFullscreen.value(null))
        assertEquals("", MapsFullscreen.value(""))
        assertEquals("", MapsFullscreen.value("null"))
        assertEquals("", MapsFullscreen.value("  !null  "))
        assertEquals("immersive.status=apps", MapsFullscreen.value("immersive.status=apps"))
    }

    @Test
    fun `several pairs are separated by colon`() {
        assertEquals(
            listOf("immersive.status=apps", "immersive.navigation=*", "immersive.full=$other"),
            parse("immersive.status=apps:immersive.navigation=*:immersive.full=$other")
        )
        // Пробелы вокруг пар не ломают разбор.
        assertEquals(
            listOf("immersive.status=apps", "immersive.full=$other"),
            parse(" immersive.status=apps : immersive.full=$other ")
        )
    }

    @Test
    fun `comma is a package list inside one pair`() {
        assertEquals(
            listOf(other, "com.b"),
            MapsFullscreen.fullPackages("immersive.full=$other,com.b")
        )
        assertTrue(MapsFullscreen.hasFullscreen("immersive.full=$other,com.b", "com.b"))
        assertFalse(MapsFullscreen.hasFullscreen("immersive.full=$other,com.b", navi))
    }

    @Test
    fun `empty value is preserved and can be filled`() {
        assertEquals(listOf("immersive.header="), parse("immersive.header="))
        assertEquals(
            "immersive.header=:immersive.full=$navi",
            MapsFullscreen.enable("immersive.header=", navi)
        )
        assertEquals("immersive.full=$navi", MapsFullscreen.enable("immersive.full=", navi))
    }

    @Test
    fun `enable on a clean system writes only our package`() {
        assertEquals("immersive.full=$navi", MapsFullscreen.enable("", navi))
        assertEquals("immersive.full=$navi", MapsFullscreen.enable("null", navi))
    }

    @Test
    fun `enable keeps foreign pairs and adds our package to the list`() {
        val current = "immersive.status=apps:immersive.full=$other,com.b"
        assertEquals(
            "immersive.status=apps:immersive.full=$other,com.b,$navi",
            MapsFullscreen.enable(current, navi)
        )
        assertEquals(
            "immersive.status=apps:immersive.full=$navi",
            MapsFullscreen.enable("immersive.status=apps", navi)
        )
    }

    @Test
    fun `enable is idempotent`() {
        val once = MapsFullscreen.enable("immersive.status=apps:immersive.full=$other", navi)
        assertEquals(once, MapsFullscreen.enable(once, navi))
        assertEquals(once, MapsFullscreen.enable(once, navi))
    }

    @Test
    fun `wildcard already covers our package`() {
        assertTrue(MapsFullscreen.hasFullscreen("immersive.full=*", navi))
        assertEquals("immersive.full=*", MapsFullscreen.enable("immersive.full=*", navi))
        assertEquals("immersive.full=*", MapsFullscreen.disable("immersive.full=*", navi, ""))
    }

    @Test
    fun `disable removes only our package and restores the foreign list`() {
        val original = "immersive.status=apps:immersive.full=$other,com.b"
        val on = MapsFullscreen.enable(original, navi)
        assertEquals(
            "immersive.status=apps:immersive.full=$other,com.b,$navi",
            on
        )
        assertEquals(original, MapsFullscreen.disable(on, navi, original))
    }

    @Test
    fun `disable restores a foreign full entry saved before enabling`() {
        // Прошлая версия тумблера заменяла чужую запись ; при выключении
        // возвращаем сохранённое значение.
        val original = "immersive.full=$other"
        assertEquals(original, MapsFullscreen.disable("immersive.full=$navi", navi, original))
    }

    @Test
    fun `disable deletes the setting when our package was the only entry`() {
        val on = MapsFullscreen.enable("immersive.status=apps", navi)
        assertEquals("immersive.status=apps", MapsFullscreen.disable(on, navi, "immersive.status=apps"))
        assertEquals("", MapsFullscreen.disable(MapsFullscreen.enable(null, navi), navi, ""))
        assertEquals("settings delete global policy_control", MapsFullscreen.writeCommand(""))
    }

    @Test
    fun `disable keeps a foreign full entry added later`() {
        val changed = "immersive.full=$navi:immersive.full=com.example.third"
        assertEquals("immersive.full=com.example.third", MapsFullscreen.disable(changed, navi, ""))

        val addedToOurList = "immersive.full=$navi,com.example.third"
        assertEquals("immersive.full=com.example.third", MapsFullscreen.disable(addedToOurList, navi, ""))
    }

    @Test
    fun `disable leaves the setting untouched when nothing was enabled`() {
        assertEquals(
            "immersive.status=apps:immersive.full=$other",
            MapsFullscreen.disable("immersive.status=apps:immersive.full=$other", navi, "immersive.full=*")
        )
        assertEquals(
            "immersive.status=apps",
            MapsFullscreen.disable("immersive.status=apps", navi, null)
        )
    }

    @Test
    fun `fullscreen state is read from the parsed structure`() {
        assertTrue(MapsFullscreen.hasFullscreen("immersive.full=$navi", navi))
        assertTrue(MapsFullscreen.hasFullscreen("immersive.status=apps:immersive.full=$navi", navi))
        assertTrue(MapsFullscreen.hasFullscreen("immersive.full=$other,$navi", navi))
        assertFalse(MapsFullscreen.hasFullscreen("immersive.full=$other", navi))
        assertFalse(MapsFullscreen.hasFullscreen(null, navi))
        assertFalse(MapsFullscreen.hasFullscreen("immersive.full=ru.yandex.yandexmaps", navi))
        // Пакет EvoDeck в чужом списке статус-бара — это не полный экран.
        assertFalse(MapsFullscreen.hasFullscreen("immersive.status=$navi", navi))
    }

    @Test
    fun `foreign pairs survive enable and disable`() {
        val current = "immersive.status=apps:immersive.navigation=*:unparsed"
        val on = MapsFullscreen.enable(current, navi)
        assertEquals(
            listOf("immersive.status=apps", "immersive.navigation=*", "unparsed"),
            MapsFullscreen.foreign(on)
        )
        assertEquals(
            listOf("immersive.status=apps", "immersive.navigation=*", "unparsed"),
            MapsFullscreen.foreign(MapsFullscreen.disable(on, navi, current))
        )
    }

    @Test
    fun `write command quotes values and deletes empty ones`() {
        assertEquals(
            "settings put global policy_control 'immersive.full=ru.yandex.yandexnavi'",
            MapsFullscreen.writeCommand("immersive.full=ru.yandex.yandexnavi")
        )
        assertEquals(
            "settings put global policy_control 'a=b'\\''c'",
            MapsFullscreen.writeCommand("a=b'c")
        )
        assertEquals("settings delete global policy_control", MapsFullscreen.writeCommand("   "))
    }

    @Test
    fun `immersive confirmation is restored from the saved value`() {
        assertEquals(
            "settings put secure immersive_mode_confirmations 'confirmed'",
            MapsFullscreen.confirmationCommand("confirmed")
        )
        assertEquals(
            "settings delete secure immersive_mode_confirmations",
            MapsFullscreen.confirmationCommand(null)
        )
    }
}
