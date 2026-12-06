package io.github.proify.lyricon.amprovider.xposed

import android.widget.TextView
import java.lang.ref.WeakReference
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class PlaylistRowSubtitleTest {
    @Test
    fun `the selected artist view supplies the original subtitle for later aliases`() {
        val title = TextView(RuntimeEnvironment.getApplication()).apply { text = "Track" }
        val subtitle = TextView(title.context).apply { text = "Artist · Live" }
        val row = InAppPlaylistRowRef(
            root = WeakReference(title),
            title = WeakReference(title),
            subtitle = WeakReference(subtitle),
            entity = WeakReference(Any()),
            originalArtist = "Artist",
        )

        val corrected = artistProfileSubtitleWithArtist(row.originalSubtitle, row.originalArtist, "Original Artist")
        assertEquals("Original Artist · Live", corrected)
        subtitle.text = corrected
        assertEquals("Artist · Live", artistProfileSubtitleWithArtist(row.originalSubtitle, row.originalArtist, ""))
    }
}
