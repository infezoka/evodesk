package com.evolute.evodeck.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Единое правило активного профиля: `ProfileStore.active` (основной процесс) и
 * `peekActiveId` (:cluster) обязаны выбирать один и тот же профиль.
 */
class ProfileStoreResolveTest {

    @Test
    fun storedIdInListWins() {
        assertEquals("p2", ProfileStore.resolveActiveId(listOf("p1", "p2"), "p2"))
    }

    @Test
    fun withoutStoredIdFirstProfile() {
        // p1 удалён, KEY_ACTIVE не было: оба процесса берут первый оставшийся, а не "p1".
        assertEquals("pA", ProfileStore.resolveActiveId(listOf("pA", "pB"), null))
        assertEquals("pA", ProfileStore.resolveActiveId(listOf("pA", "pB"), ""))
    }

    @Test
    fun deletedStoredIdFallsBackToFirst() {
        assertEquals("pA", ProfileStore.resolveActiveId(listOf("pA", "pB"), "p1"))
    }

    @Test
    fun noListKeepsStoredId() {
        // :cluster до первого запуска UI: списка ещё нет — верим записанному id.
        assertEquals("p7", ProfileStore.resolveActiveId(emptyList(), "p7"))
        assertNull(ProfileStore.resolveActiveId(emptyList(), null))
    }

    @Test
    fun defaultIdMatchesDefaultProfile() {
        assertEquals("p1", ProfileStore.DEFAULT_ID)
    }
}
