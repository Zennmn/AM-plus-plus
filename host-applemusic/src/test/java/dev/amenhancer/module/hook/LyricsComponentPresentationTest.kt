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
    fun `production profiles declare the typed layout observer and its fragment`() {
        val fragment = "com.apple.android.music.player.fragment.PlayerLyricsViewFragment"
        val observer = "$fragment\$40"
        val builds = listOf(
            Triple("7.0.0", 1614L, "com.apple.android.music.player.L"),
            Triple("7.0.1", 1622L, "com.apple.android.music.player.O"),
            Triple("7.0.2", 1624L, "com.apple.android.music.player.O"),
            Triple("7.0.3", 1626L, "com.apple.android.music.player.O"),
            Triple("7.1.0-beta", 1629L, "s6c"),
            Triple("7.1.0-beta", 1631L, "v7c"),
            Triple("7.1.0", 1635L, "z6c"),
        )
        for ((version, code, enum) in builds) {
            val presentation = AppleMusicHostProfiles.find("com.apple.android.music", version, code)!!
                .document.getJSONObject("lyricsComponentPresentation")
            assertEquals(2, presentation.getInt("contractVersion"))
            val layout = presentation.getJSONObject("pronunciationLayout")
            val methods = layout.getJSONObject("methods")
            val getter = methods.getJSONObject("getOption")
            val getterOwner = when (code) {
                1635L -> "o7c"
                1631L -> "k8c"
                1629L -> "h7c"
                else -> "ja.i0"
            }
            assertEquals(getterOwner, getter.getString("owner"))
            assertEquals("c", getter.getString("name"))
            assertEquals(enum, getter.getString("returns"))
            assertEquals(0, getter.getJSONArray("parameters").length())
            assertTrue(getter.getBoolean("static"))

            val changed = methods.getJSONObject("optionChanged")
            assertEquals(observer, changed.getString("owner"))
            assertEquals("onChanged", changed.getString("name"))
            assertEquals("void", changed.getString("returns"))
            assertEquals(1, changed.getJSONArray("parameters").length())
            assertEquals(enum, changed.getJSONArray("parameters").getString(0))
            assertFalse(changed.getBoolean("static"))

            val owner = layout.getJSONObject("fields").getJSONObject("observerFragment")
            assertEquals(observer, owner.getString("owner"))
            assertEquals("this\$0", owner.getString("name"))
            assertEquals(fragment, owner.getString("type"))
            assertFalse(owner.optBoolean("static"))
        }
    }
}
