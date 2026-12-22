package dev.amenhancer.module.hook

import android.content.SharedPreferences
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.model.FeatureState
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Test

class DualPaneTargetBehaviorTest {
    @Test
    fun `historic dual pane installs with the retired preference set to false`() {
        var dualPaneCalls = 0
        var unrelatedCalls = 0
        val context = context(
            dualPane = DualPaneTarget {
                dualPaneCalls += 1
                TargetCapabilityInstall.Degraded("optional nav measure unavailable")
            },
            unrelated = {
                unrelatedCalls += 1
                TargetCapabilityInstall.Active("unexpected")
            },
        )

        val result = DualPaneFeature().install(context)

        assertEquals(1, dualPaneCalls)
        assertEquals(0, unrelatedCalls)
        assertEquals(FeatureState.DEGRADED, result.state)
        assertEquals("optional nav measure unavailable", result.message)
    }

    @Test
    fun `unsupported hosts still report unsupported`() {
        val context = context(
            dualPane = DualPaneTarget { TargetCapabilityInstall.Unsupported("no native dual pane") },
            unrelated = { error("unrelated target") },
        )

        val result = DualPaneFeature().install(context)

        assertEquals(FeatureState.UNSUPPORTED, result.state)
    }

    @Test
    fun `dual pane capability exposes only a parameterless semantic install operation`() {
        val methods = DualPaneTarget::class.java.declaredMethods.toList()

        assertEquals(listOf("install"), methods.map { it.name })
        assertEquals(0, methods.single().parameterCount)
        assertEquals(TargetCapabilityInstall::class.java, methods.single().returnType)
    }

    private fun context(
        dualPane: DualPaneTarget,
        unrelated: () -> TargetCapabilityInstall,
    ): HookContext = HookContext(
        config = TargetConfigClient(preferences()),
        target = TargetAdaptation(
            identity = "test target",
            dualPane = dualPane,
            editorialVideo = EditorialVideoTarget(unrelated),
            bidirectionalLyricBlur = BidirectionalLyricBlurTarget(unrelated),
        ),
    )

    private fun preferences(): SharedPreferences = Proxy.newProxyInstance(
        SharedPreferences::class.java.classLoader,
        arrayOf(SharedPreferences::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getAll" -> mapOf("dual_pane_enabled" to false)
            "toString" -> "dual-pane-test-preferences"
            "hashCode" -> 1
            "equals" -> false
            else -> null
        }
    } as SharedPreferences
}
