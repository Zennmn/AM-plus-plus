package dev.amenhancer.module.hook

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomLyricsReadyLateStructuralRegressionTest {
    private fun projectFile(relativePath: String): String = sequenceOf(
        File(relativePath),
        File("../$relativePath"),
    ).firstOrNull(File::isFile)?.readRefactorComponent()
        ?: error("$relativePath was not found from the unit-test working directory")

    @Test
    fun `ready late publication hops to the main thread before reaching the result bridge`() {
        val target = projectFile(
            "host-applemusic/src/main/java/dev/amenhancer/module/hook/AppleMusicCustomLyricsTarget.kt",
        )

        assertTrue(target.contains("Handler(Looper.getMainLooper())"))
        assertTrue(target.contains("mainHandler.post {"))
        assertTrue(target.contains("resultBridge.onReplacementPublished(appleMusicId)"))
        assertTrue(target.contains("LyricsResultSubmissionBridge.create("))
        assertTrue(target.contains("currentSong.addListener"))
        assertTrue(target.contains("current?.details?.appleMusicId"))
        assertTrue(target.contains("session::ensureRequested"))
    }

    @Test
    fun `session publishes the callback only after the cache write`() {
        val session = projectFile(
            "core/src/main/kotlin/dev/amenhancer/module/hook/CustomLyricsReplacementSession.kt",
        )

        assertTrue(session.contains("onReplacementPublished"))
        assertTrue(
            session.indexOf("cache[key] = replacement") <
                session.indexOf("onReplacementPublished?.invoke(appleMusicId)"),
        )
    }
}
