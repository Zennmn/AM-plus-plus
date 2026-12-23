package dev.amenhancer.module.hook

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsTypefaceStructuralRegressionTest {
    @Test
    fun `uses the host private descriptor and not a provider or base64 preferences`() {
        val importer = source("../config/HostPrivateEmbeddedStorage.kt")
        val entry = source("HookEntry.kt")
        val runtime = source("LyricsTypefaceSession.kt")

        assertTrue(importer.contains("openFileDescriptor"))
        assertTrue(entry.contains("HostPrivateEmbeddedStorage"))
        assertFalse(importer.contains("takePersistableUriPermission"))
        assertFalse(importer.contains("Base64"))
        assertFalse(importer.contains("uri.toString()"))
        assertFalse(runtime.contains("TextView::class.java.getDeclaredMethod(\"setTypeface\""))
    }

    @Test
    fun `the sixteen mib read hash and typeface parse stay off the main thread`() {
        val session = source("LyricsTypefaceSession.kt")

        assertTrue(session.contains("LyricsTypefaceLoadController"))
        assertTrue(session.contains("backgroundExecutor.execute"))
        assertTrue(session.contains("isDaemon = true"))
        assertTrue(session.contains("Typeface.Builder(descriptor.fileDescriptor).build()"))
        assertTrue(session.contains("mainHandler.post { notifyTypefaceObservers() }"))
        assertTrue(session.contains("FontLoadRetryPolicy.shouldRetry"))
    }

    @Test
    fun `feature stays independent from blur and dual pane capabilities`() {
        val feature = source("LyricsTypefaceFeature.kt")

        assertTrue(feature.contains("context.target.lyricsTypeface.install()"))
        assertFalse(feature.contains("DualPane"))
        assertFalse(feature.contains("FutureLyricBlur"))
        assertFalse(feature.contains("setTypeface"))
    }

    private fun source(relative: String): String = sequenceOf(
        File("app/src/main/java/dev/amenhancer/module/hook/$relative"),
        File("../app/src/main/java/dev/amenhancer/module/hook/$relative"),
        File("../host-applemusic/src/main/java/dev/amenhancer/module/hook/$relative"),
        File("../host-api/src/main/java/dev/amenhancer/module/hook/$relative"),
        File("../core/src/main/kotlin/dev/amenhancer/module/hook/$relative"),
        File("../hook-runtime/src/main/java/dev/amenhancer/module/hook/$relative"),

        File("src/main/java/dev/amenhancer/module/hook/$relative"),
        File("app/src/main/java/dev/amenhancer/module/$relative"),
        File("../app/src/main/java/dev/amenhancer/module/$relative"),
        File("../host-applemusic/src/main/java/dev/amenhancer/module/$relative"),
        File("../host-api/src/main/java/dev/amenhancer/module/$relative"),
        File("../core/src/main/kotlin/dev/amenhancer/module/$relative"),
        File("../hook-runtime/src/main/java/dev/amenhancer/module/$relative"),

        File("src/main/java/dev/amenhancer/module/$relative"),
    ).firstOrNull(File::isFile)?.readRefactorComponent() ?: error("$relative was not found")
}
