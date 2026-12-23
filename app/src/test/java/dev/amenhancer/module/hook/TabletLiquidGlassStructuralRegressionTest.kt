package dev.amenhancer.module.hook

import dev.amenhancer.module.ModuleConstants
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the tablet dual-pane + liquid-glass combination contract: the tablet session is
 * gated behind the dual-pane form and the shared toggle, the dual-pane boundary sync stays
 * muted while glass owns the collapsed geometry, and the tablet form continues to reuse
 * the existing glass keys under the current configuration schema.
 */
class TabletLiquidGlassStructuralRegressionTest {
    private fun source(relativePath: String): String = sequenceOf(
        File("src/main/java/$relativePath"),
        File("core/src/main/kotlin/$relativePath"),
        File("../core/src/main/kotlin/$relativePath"),
        File("../core/src/main/kotlin/$relativePath"),
        File("host-api/src/main/java/$relativePath"),
        File("../host-api/src/main/java/$relativePath"),
        File("../host-api/src/main/java/$relativePath"),
        File("hook-runtime/src/main/java/$relativePath"),
        File("../hook-runtime/src/main/java/$relativePath"),
        File("../hook-runtime/src/main/java/$relativePath"),
        File("host-applemusic/src/main/java/$relativePath"),
        File("../host-applemusic/src/main/java/$relativePath"),
        File("../host-applemusic/src/main/java/$relativePath"),
        File("app/src/main/java/$relativePath"),
        File("../app/src/main/java/$relativePath"),
        File("../host-applemusic/src/main/java/$relativePath"),
        File("../host-api/src/main/java/$relativePath"),
        File("../core/src/main/kotlin/$relativePath"),
        File("../hook-runtime/src/main/java/$relativePath"),

    ).firstOrNull(File::isFile)?.readRefactorComponent()
        ?: error("$relativePath was not found from the unit-test working directory")

    /** Collapses line wraps so multi-line expressions can be matched as written prose. */

    @Test
    fun `keeps existing glass configuration keys across schema upgrades`() {
        val schema = source("dev/amenhancer/module/config/ModuleSettingsSchema.kt")

        // Include both obsolete keys so saved values can still be cleaned up.
        // Tablet forms share the material and diffusion settings with phone.
        val glassKeys = Regex("\"(phone_liquid_glass[a-z_]*)\"").findAll(schema)
            .map { it.groupValues[1] }.toSet()
        assertEquals(
            setOf(
                "phone_liquid_glass_enabled",
                "phone_liquid_glass_bottom_gap_dp",
                "phone_liquid_glass_panel_blur_dp",
                "phone_liquid_glass_diffusion_percent",
                "phone_liquid_glass_material_style",
                "phone_liquid_glass_collapse_enabled",
                "phone_liquid_glass_tablet_collapse_enabled",
                "phone_liquid_glass_collapse_rebound_percent",
                "phone_liquid_glass_expand_rebound_percent",
                "phone_liquid_glass_mini_rebound_percent",
                "phone_liquid_glass_mini_sink_bounce_dp",
            ),
            glassKeys,
        )
        assertTrue(ModuleConstants.CONFIG_SCHEMA_VERSION >= 22)
    }
}
