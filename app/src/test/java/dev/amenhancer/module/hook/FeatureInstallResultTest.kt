package dev.amenhancer.module.hook

import dev.amenhancer.module.model.FeatureState
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureInstallResultTest {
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

    @Test
    fun `entry delegates both installation phases to the complete module`() {
        val entry = source("dev/amenhancer/module/hook/HookEntry.kt")
        val installation = source("dev/amenhancer/module/hook/FeatureInstallation.kt")

        assertTrue(entry.contains("FeatureInstallation.installEmbedded("))
        listOf(
            "PhoneLiquidGlassResourceHook.install",
            "LayoutInflationRegistry.install",
            "FeatureHook",
        ).forEach { leaked -> assertFalse("entry leaked $leaked", entry.contains(leaked)) }

        val orderedFeatures = listOf(
            "AutoMixFeature()",
            "PhoneLiquidGlassFeature()",
            "CustomLyricsFeature()",
        ).map(installation::indexOf)
        assertTrue(orderedFeatures.all { it >= 0 })
        assertEquals(orderedFeatures.sorted(), orderedFeatures)
        assertTrue(installation.contains("PhoneLiquidGlassResourceHook::install"))
        assertTrue(installation.contains("AppleMusicHostFactory::installLayoutCallbacks"))
    }

    @Test
    fun `embedded installation shares the resource and target lyric typeface session`() {
        val installation = source("dev/amenhancer/module/hook/FeatureInstallation.kt")
        val adaptation = source("dev/amenhancer/module/hook/AppleMusicHostFactory.kt")

        assertTrue(installation.contains("private val lyricsTypefaceSession by lazy"))
        assertTrue(installation.contains("productionFeatureInstallationModule(lyricsTypefaceSession)"))
        assertTrue(installation.contains("lyricsTypefaceSession = lyricsTypefaceSession"))
        assertTrue(adaptation.contains("lyricsTypefaceSession: LyricsTypefaceResourceBinding,"))
        assertFalse(adaptation.contains("?: LyricsTypefaceSession()"))
    }

}
