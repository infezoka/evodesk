package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaArtTest {

    @Test
    fun sampleSizeKeepsBothSidesAtLeastTarget() {
        assertEquals(1, MediaArt.sampleSize(500, 500))
        assertEquals(1, MediaArt.sampleSize(1000, 1000))
        assertEquals(2, MediaArt.sampleSize(1024, 1024))
        assertEquals(4, MediaArt.sampleSize(3000, 3000))
        // Узкая сторона решает: 4000×600 не сжимаем ниже 512 по высоте.
        assertEquals(1, MediaArt.sampleSize(4000, 600))
        assertEquals(1, MediaArt.sampleSize(0, 1000))
        assertEquals(1, MediaArt.sampleSize(-1, -1))
        val s = MediaArt.sampleSize(5000, 5000)
        assertTrue(5000 / s >= MediaArt.TARGET_PX && 5000 / (s * 2) < MediaArt.TARGET_PX)
    }

    @Test
    fun failedSetIsBoundedLru() {
        val set = BoundedLruSet(3)
        set.add("a"); set.add("b"); set.add("c")
        assertTrue("a" in set) // обращение освежает «a»
        set.add("d")
        assertEquals(3, set.size())
        assertTrue("a" in set)
        assertFalse("b" in set)
        assertTrue("c" in set && "d" in set)
    }
}
