package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Чистый фильтр каталога: ALL / INSTALLED / UPDATES.
 * `installed` — версия на ГУ, `null` — пакет не установлен.
 */
class CatalogFilterTest {

    private fun app(pkg: String, version: String) = CatalogApp(
        name = pkg,
        pkg = pkg,
        version = version,
        url = "https://example.com/$pkg.apk",
        desc = "",
        about = "",
        whatsNew = "",
        updated = "",
        company = ""
    )

    private val apps = listOf(app("a", "1.0"), app("b", "2.0"), app("c", "3.0"))
    private val installed = mapOf<String, String?>(
        "a" to "1.0",   // установлено ровно то же
        "b" to "1.5",   // установлено старее каталога
        "c" to null     // не установлено
    )

    @Test
    fun allReturnsEverything() {
        assertEquals(apps.map { it.pkg }, filter(apps, installed, CatalogFilter.ALL).map { it.pkg })
    }

    @Test
    fun installedKeepsOnlyPresentPackages() {
        val out = filter(apps, installed, CatalogFilter.INSTALLED)
        assertEquals(listOf("a", "b"), out.map { it.pkg })
    }

    @Test
    fun updatesKeepsOnlyDifferentVersions() {
        val out = filter(apps, installed, CatalogFilter.UPDATES)
        assertEquals(listOf("b"), out.map { it.pkg })
    }

    @Test
    fun missingPackageIsNeitherInstalledNorUpdate() {
        val onlyMissing = listOf(app("x", "9.9"))
        assertEquals(emptyList<CatalogApp>(), filter(onlyMissing, installed, CatalogFilter.INSTALLED))
        assertEquals(emptyList<CatalogApp>(), filter(onlyMissing, installed, CatalogFilter.UPDATES))
    }

    @Test
    fun blankInstalledVersionCountsAsInstalledButNotUpToDate() {
        // versionName иногда приходит пустым — пакет установлен, но версия не совпадает.
        val versions = mapOf<String, String?>("a" to "")
        val out = filter(listOf(app("a", "1.0")), versions, CatalogFilter.UPDATES)
        assertEquals(listOf("a"), out.map { it.pkg })
    }

    @Test
    fun versionCompareIsNumericAndIgnoresTrailingZeros() {
        assertEquals(0, versionCompare("1.2", "1.2.0"))
        assertEquals(1, versionCompare("1.10", "1.9"))
        assertEquals(-1, versionCompare("2.0", "2.1"))
        assertEquals(1, versionCompare("2026.11.3", "2026.9"))
    }

    @Test
    fun catalogVersionOlderThanInstalledIsNotUpdate() {
        val out = filter(
            listOf(app("a", "1.0")),
            mapOf<String, String?>("a" to "1.2"),
            CatalogFilter.UPDATES
        )
        assertEquals(emptyList<CatalogApp>(), out)
    }

    @Test
    fun cacheFromFutureIsNotFresh() {
        val ttl = CatalogClient.CACHE_TTL_MS
        assertTrue(cacheFresh(0L, ttl))
        assertTrue(cacheFresh(ttl, ttl))
        assertFalse(cacheFresh(ttl + 1, ttl))
        assertFalse(cacheFresh(null, ttl))
        // mtime впереди часов (часы ГУ ушли назад): раньше возраст зажимался в 0 и кэш «вечно свежий».
        assertFalse(cacheFresh(-60_000L, ttl))
    }
}
