package com.evolute.evodeck.feature

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureCatalogSectionsTest {

    @Test
    fun everyFeatureBelongsToKnownSection() {
        FeatureCatalog.features.forEach {
            assertTrue("${it.id}: ${it.section}", it.section in FeatureCatalog.sections)
        }
    }
}
