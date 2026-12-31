package dev.amenhancer.module.lyrics

import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.lyrics.source.AutoLyricsSourceResolver
import dev.amenhancer.module.lyrics.source.LyricHttpTransport
import dev.amenhancer.module.lyrics.source.PlatformLyricsClient
import dev.amenhancer.module.model.CustomLyricsSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class QqArtistMatchTest {
    @Test fun qqComparesHanNamesWithoutChangingQueryOrAcceptingOtherRecordings() {
        val title = "名も無き詩人のように"
        val song = CurrentSongDetails(42L, title, "中島 美嘉", 274_500L)
        val mid = "002RGQGi1HkAdE"
        val http = object : LyricHttpTransport {
            override fun get(url: String) = when {
                "smartbox_new" in url ->
                    """{"code":0,"data":{"song":{"itemlist":[{"name":"$title","mid":"$mid","singer":"中岛美嘉"}]}}}"""
                "get_song_detail_yqq" in url ->
                    """{"code":0,"song0":{"code":0,"data":{"track_info":{"mid":"$mid","interval":275}}}}"""
                "GetPlayLyricInfo" in url ->
                    """{"code":0,"req":{"code":0,"data":{"lyric":"[1000,900]A(1000,400)B(1400,500)"}}}"""
                else -> null
            }
        }
        val client = PlatformLyricsClient(http, { true }, qqArtistKey = ::qqArtistKey)
        val resolver = AutoLyricsSourceResolver(emptyList(), client)
        fun match(details: CurrentSongDetails) =
            resolver.fetch(42L, listOf(CustomLyricsSources.QQ_MUSIC), details)

        val hit = match(song)
        assertEquals(mid, hit?.platformId)
        assertEquals(song.artist, hit?.textMatch?.artist)
        assertNull(match(song.copy(artist = "中島 美香")))
        assertNull(match(song.copy(artist = "中島 / 美嘉")))
        assertNull(match(song.copy(title = "$title (Live)")))
        assertNull(match(song.copy(durationMs = 270_000L)))
        assertEquals("A B", qqArtistKey("A B"))
    }
}
