package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicPackagesTest {

    private val lite = MusicPackages.YANDEX_MUSIC_LITE
    private val full = MusicPackages.YANDEX_MUSIC
    private val none: (String) -> Boolean = { false }

    private fun installed(vararg pkgs: String): (String) -> Boolean = { it in pkgs }

    @Test
    fun packageIdsMatchDevice() {
        assertEquals("YandexMusicLite.KorenskoyR", lite)
        assertEquals("ru.yandex.music", full)
        assertEquals(full, MediaStarter.DEFAULT_PACKAGE)
        assertEquals(lite, MediaStarter.LITE_PACKAGE)
    }

    @Test
    fun preferredIsLiteWhenInstalled() {
        assertEquals(lite, MusicPackages.preferred(installed(lite, full)))
        assertEquals(lite, MusicPackages.preferred(installed(lite)))
        assertEquals(full, MusicPackages.preferred(installed(full)))
        // Ничего не найдено — старое поведение: полная версия.
        assertEquals(full, MusicPackages.preferred(none))
        // Падение PackageManager не роняет выбор.
        assertEquals(full, MusicPackages.preferred { throw IllegalStateException() })
    }

    @Test
    fun emptyRequestUsesPreferred() {
        assertEquals(lite, MusicPackages.resolve(null, none, installed(lite, full)))
        assertEquals(lite, MusicPackages.resolve("  ", none, installed(lite)))
        assertEquals(full, MusicPackages.resolve("", none, installed(full)))
    }

    @Test
    fun oldYandexRequestGoesToLiteIfInstalled() {
        assertEquals(lite, MusicPackages.resolve(full, none, installed(lite, full)))
        assertEquals(full, MusicPackages.resolve(full, none, installed(full)))
        // Lite запрошена, но не стоит — полная версия.
        assertEquals(full, MusicPackages.resolve(lite, none, installed(full)))
    }

    @Test
    fun activeSessionWins() {
        // Играет полная версия — не переключаем на Lite.
        assertEquals(full, MusicPackages.resolve(full, { it == full }, installed(lite, full)))
        // Запрошена полная, но сессия есть у Lite — продолжаем Lite.
        assertEquals(lite, MusicPackages.resolve(full, { it == lite }, installed(lite, full)))
        // Чужой плеер с сессией — как есть.
        assertEquals("com.other.player", MusicPackages.resolve("com.other.player", { true }, none))
    }

    @Test
    fun explicitOtherPackageIsKept() {
        assertEquals("com.zjinnova.zlink", MusicPackages.resolve("com.zjinnova.zlink", none, installed(lite)))
        assertEquals("ru.yandex.yandexnavi", MusicPackages.resolve(" ru.yandex.yandexnavi ", none, installed(lite)))
    }

    @Test
    fun familyCheck() {
        assertTrue(MusicPackages.isYandex(lite))
        assertTrue(MusicPackages.isYandex(full))
        assertFalse(MusicPackages.isYandex("ru.yandex.yandexnavi"))
        assertFalse(MusicPackages.isYandex(null))
        assertEquals(lite, MusicPackages.YANDEX_FAMILY.first())
    }

    @Test
    fun artUriNormalization() {
        assertNull(MediaArt.normalizeUri(null))
        assertNull(MediaArt.normalizeUri("   "))
        assertEquals(
            "https://avatars.yandex.net/get-music-content/123/abc/400x400",
            MediaArt.normalizeUri("avatars.yandex.net/get-music-content/123/abc/%%")
        )
        assertEquals("https://host.example/a.jpg", MediaArt.normalizeUri("//host.example/a.jpg"))
        assertEquals("content://media/external/1", MediaArt.normalizeUri("content://media/external/1"))
        assertEquals("https://x.y/400x400", MediaArt.normalizeUri("https://x.y/%%"))
        assertTrue(MediaArt.isRemote("https://x.y/a"))
        assertTrue(MediaArt.isRemote("HTTP://x.y/a"))
        assertFalse(MediaArt.isRemote("content://x/1"))
    }

    @Test
    fun artUriPicksFirstNonBlank() {
        assertEquals("content://a/1", MediaArt.pickUri(listOf(null, " ", "content://a/1", "content://b/2")))
        assertNull(MediaArt.pickUri(listOf(null, "")))
        assertEquals(
            "https://avatars.yandex.net/i/400x400",
            MediaArt.pickUri(listOf("", "avatars.yandex.net/i/%%"))
        )
    }
}
