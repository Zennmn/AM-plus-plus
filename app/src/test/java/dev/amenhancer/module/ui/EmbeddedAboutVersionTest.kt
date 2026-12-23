package dev.amenhancer.module.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddedAboutVersionTest {
    @Test fun releaseVersionComparisonHandlesTagsNumericSegmentsAndPrereleases() {
        assertEquals(0, compareReleaseVersion("v1.7.6", "1.7.6"))
        assertTrue(compareReleaseVersion("v1.7.7", "1.7.6") > 0)
        assertTrue(compareReleaseVersion("v1.10.0", "1.9.9") > 0)
        assertTrue(compareReleaseVersion("v1.7.5", "1.7.6") < 0)
        assertTrue(compareReleaseVersion("v1.8.0", "1.8.0-beta.1") > 0)
        assertTrue(compareReleaseVersion("v1.8.0-beta.1", "1.8.0") < 0)
        assertTrue(compareReleaseVersion("v1.8.0-beta.2", "1.8.0-beta.1") > 0)
    }
}
