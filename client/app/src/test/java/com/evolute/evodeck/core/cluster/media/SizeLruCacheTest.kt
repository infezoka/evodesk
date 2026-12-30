package com.evolute.evodeck.core.cluster.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SizeLruCacheTest {

    @Test
    fun evictsOldestWhenBudgetExceeded() {
        val c = SizeLruCache<String, String>(10)
        c.put("a", "A", 4)
        c.put("b", "B", 4)
        c.put("c", "C", 4) // 12 > 10 → вытесняется "a"
        assertNull(c.get("a"))
        assertEquals("B", c.get("b"))
        assertEquals("C", c.get("c"))
        assertEquals(8, c.usedBytes)
        assertEquals(2, c.size)
    }

    @Test
    fun getRefreshesRecency() {
        val c = SizeLruCache<String, String>(8)
        c.put("a", "A", 4)
        c.put("b", "B", 4)
        assertEquals("A", c.get("a")) // "a" стал свежим
        c.put("c", "C", 4) // вытесняется "b"
        assertEquals("A", c.get("a"))
        assertNull(c.get("b"))
    }

    @Test
    fun replacingKeyUpdatesBytes() {
        val c = SizeLruCache<String, String>(10)
        c.put("a", "A", 8)
        assertEquals(8, c.usedBytes)
        c.put("a", "A2", 2)
        assertEquals(2, c.usedBytes)
        assertEquals("A2", c.get("a"))
    }

    @Test
    fun singleEntryBiggerThanBudgetIsDropped() {
        val c = SizeLruCache<String, String>(10)
        c.put("big", "BIG", 100)
        assertNull(c.get("big"))
        assertEquals(0, c.usedBytes)
    }

    @Test
    fun clearResets() {
        val c = SizeLruCache<String, String>(10)
        c.put("a", "A", 5)
        c.clear()
        assertEquals(0, c.usedBytes)
        assertEquals(0, c.size)
        assertNull(c.get("a"))
    }
}
