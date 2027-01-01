package dev.amenhancer.module.hook

import dev.amenhancer.module.model.FeatureState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class FeatureInstallResultTest {
    @Test
    fun `factories preserve distinct install outcomes`() {
        assertEquals(FeatureState.ACTIVE, FeatureInstallResult.active("installed").state)
        assertEquals(FeatureState.DISABLED, FeatureInstallResult.disabled().state)
        assertEquals(
            FeatureState.UNSUPPORTED,
            FeatureInstallResult.unsupported("requires Android 12").state,
        )
        assertEquals(FeatureState.DEGRADED, FeatureInstallResult.degraded("fallback").state)
        assertEquals(FeatureState.FAILED, FeatureInstallResult.failed("boom").state)
    }

    @Test
    fun `install outcomes reject blank diagnostics`() {
        assertThrows(IllegalArgumentException::class.java) {
            FeatureInstallResult.active("   ")
        }
    }
}
