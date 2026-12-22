package dev.amenhancer.module.hook

import android.content.ContextWrapper
import android.content.res.Resources
import android.graphics.Typeface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class AppleMusicLyricsTypefaceThemeTest {
    @Test
    @Suppress("DEPRECATION")
    fun hostFontsAreResolvedOnceAndAnImportedFontTakesPriority() {
        val application = RuntimeEnvironment.getApplication()
        val names = listOf("regular", "medium", "semibold", "bold")
        val weights = listOf(400, 500, 600, 700)
        val nativeFonts = weights.map { Typeface.create(Typeface.SERIF, it, false) }
        val lookups = mutableListOf<String>()
        val reads = mutableListOf<Int>()
        val applicationResources = application.resources
        val resources = object : Resources(
            applicationResources.assets, applicationResources.displayMetrics, applicationResources.configuration,
        ) {
            override fun getIdentifier(name: String, defType: String?, defPackage: String?): Int {
                assertEquals("font", defType)
                assertEquals("com.apple.android.music", defPackage)
                lookups += name
                return names.indexOf(name) + 1
            }

            override fun getFont(id: Int): Typeface {
                reads += id
                return nativeFonts[id - 1]
            }
        }
        val context = object : ContextWrapper(application) {
            override fun getPackageName() = "com.apple.android.music"
            override fun getResources() = resources
        }
        val session = LyricsTypefaceSession()
        val theme = AppleMusicLyricsTypefaceTheme(context, session)
        assertNull(session.typeface(700))
        repeat(2) {
            for ((index, weight) in weights.withIndex()) {
                assertSame(nativeFonts[index], theme.typeface(context, 17f, weight, exactWeight = false))
            }
        }
        assertSame(
            theme.typeface(context, 18f, 570, exactWeight = true),
            theme.typeface(context, 30f, 570, exactWeight = true),
        )
        assertEquals(names, lookups)
        assertEquals(listOf(1, 2, 3, 4), reads)

        @Suppress("UNCHECKED_CAST")
        val controller = session.javaClass.getDeclaredField("loadController").apply { isAccessible = true }
            .get(session) as LyricsTypefaceLoadController<Typeface>
        controller.start()
        var refreshes = 0
        session.observeTypeface { refreshes++ }
        session.observeTypeface { refreshes += 100 }.close()
        controller.succeed(Typeface.MONOSPACE)
        val notifyReady = session.javaClass.getDeclaredMethod("notifyTypefaceObservers").apply { isAccessible = true }
        repeat(2) { notifyReady.invoke(session) }
        assertEquals(1, refreshes)
        assertSame(session.typeface(700), theme.typeface(context, 34f, 700, exactWeight = false))
    }

    @Test
    fun missingHostResourcesReturnNull() {
        val context = RuntimeEnvironment.getApplication()
        val theme = AppleMusicLyricsTypefaceTheme(context, LyricsTypefaceSession())
        assertNull(theme.typeface(context, 34f, 700, exactWeight = false))
    }
}
