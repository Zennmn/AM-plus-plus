package dev.amenhancer.module.hook

import android.content.SharedPreferences
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.model.FeatureState
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TargetAdaptationBehaviorTest {
    @Test
    fun `capability results map to existing feature outcomes`() {
        val active = TargetCapabilityInstall.Active("installed").toFeatureInstallResult()
        val degraded = TargetCapabilityInstall.Degraded("missing symbol").toFeatureInstallResult()

        assertEquals(FeatureState.ACTIVE, active.state)
        assertEquals("installed", active.message)
        assertEquals(
            FeatureState.DEGRADED,
            degraded.state,
        )
        assertEquals("missing symbol", degraded.message)
    }

    @Test
    fun `capability results reject blank diagnostics`() {
        assertThrows(IllegalArgumentException::class.java) {
            TargetCapabilityInstall.Active("  ")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TargetCapabilityInstall.Degraded("")
        }
    }

    @Test
    fun `coordinator maps unexpected capability exception to failed`() {
        val context = context()
        val throwingFeature = object : FeatureHook {
            override val key = "throwing-feature"

            override fun install(context: HookContext): FeatureInstallResult =
                error("unexpected adapter failure")
        }
        var reportedKey = ""

        val result = throwingFeature.installSafely(context) { message, _ -> reportedKey = message }

        assertEquals(FeatureState.FAILED, result.state)
        assertEquals("StringBuilder: unexpected adapter failure", result.message)
        assertEquals("throwing-feature failed", reportedKey)
    }

    private fun context() = HookContext(
        config = TargetConfigClient(preferences()),
        target = TargetAdaptation(identity = "test target"),
    )

    private fun preferences(): SharedPreferences = Proxy.newProxyInstance(
        SharedPreferences::class.java.classLoader,
        arrayOf(SharedPreferences::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getAll" -> emptyMap<String, Any>()
            "toString" -> "target-adaptation-test-preferences"
            "hashCode" -> 1
            "equals" -> false
            else -> null
        }
    } as SharedPreferences
}
