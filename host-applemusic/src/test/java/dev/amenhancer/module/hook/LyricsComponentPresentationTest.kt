package dev.amenhancer.module.hook

import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsComponentPresentationTest {
    private enum class Layout { LYRICS, TRANSLITERATION, PRONUNCIATION, UNKNOWN }

    @Test
    fun `promotes only recognized layouts and available pronunciation`() {
        val available = LyricsComponentPresentation.Annotations(translation = true, pronunciation = true)
        assertTrue(available.pronunciationAsPrimary(Layout.TRANSLITERATION))
        assertTrue(available.pronunciationAsPrimary(Layout.PRONUNCIATION))
        assertFalse(available.pronunciationAsPrimary(Layout.LYRICS))
        assertFalse(available.pronunciationAsPrimary(Layout.UNKNOWN))
        assertFalse(available.pronunciationAsPrimary(null))

        val filtered = available.withPronunciationPolicy(hideChinese = true, chinese = true)
        assertEquals(available, available.withPronunciationPolicy(hideChinese = true, chinese = false))
        assertFalse(filtered.pronunciationAsPrimary(Layout.TRANSLITERATION))
        assertFalse(filtered.pronunciationAsPrimary(Layout.PRONUNCIATION))
        assertTrue(filtered.translation)
    }

    @Test
    fun `standalone annotations require only the two preference setters`() {
        for (profile in AppleMusicHostProfiles.all.filter { it.supportsPlayer }) {
            val presentation = profile.document.getJSONObject("lyricsComponentPresentation")
            val methods = presentation.getJSONObject("methods")
            assertEquals(setOf("setTranslationPreference", "setPronunciationPreference"),
                methods.keys().asSequence().toSet())
            for (name in methods.keys()) {
                val setter = methods.getJSONObject(name)
                assertTrue(setter.getBoolean("static"))
                assertEquals("void", setter.getString("returns"))
                assertEquals("boolean", setter.getJSONArray("parameters").getString(0))
            }
            assertFalse(presentation.has("pronunciationLayout"))
            assertFalse(presentation.has("fields"))
        }
    }
}
