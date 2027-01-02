package dev.amenhancer.module.hook

import android.content.SharedPreferences
import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.model.FeatureState
import dev.amenhancer.module.model.LyricsTextMatch
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CurrentSongIdentityTargetTest {

    @Test
    fun `seam resolves and reads the exact current item adam id`() {
        val seam = CurrentItemIdentitySeam(resolver(SongFragment::class.java))
        assertNull(seam.resolve(SongFragment.installMethod()))
        assertNotNull(seam.fieldSummary)

        assertEquals(12345L, seam.currentItemAdamIdOf(SongFragment(SongItem("12345"))))
    }

    @Test
    fun `seam reads item update argument without depending on I2`() {
        val seam = CurrentItemIdentitySeam(resolver(SongFragment::class.java))
        assertNull(seam.resolve(SongFragment.installMethod()))

        assertEquals(
            CurrentSongDetails(67890L, "No lyrics", "Artist"),
            seam.detailsOfItem(SongItem("67890", "No lyrics", "Artist")),
        )
    }

    @Test
    fun `seam can rebind a stale lyrics fragment to the verified current item`() {
        val seam = CurrentItemIdentitySeam(resolver(SongFragment::class.java))
        assertNull(seam.resolve(SongFragment.installMethod()))
        val fragment = SongFragment(SongItem("182861090"))

        assertTrue(seam.bindCurrentItemOf(fragment, SongItem("7335408332109193189")))
        assertEquals(7335408332109193189L, seam.currentItemAdamIdOf(fragment))
        assertTrue(!seam.bindCurrentItemOf(fragment, Any()))
    }

    @Test
    fun `seam reads fail closed when the current item is unavailable`() {
        val seam = CurrentItemIdentitySeam(resolver(SongFragment::class.java))
        seam.resolve(SongFragment.installMethod())

        assertNull(seam.currentItemAdamIdOf(null))
        assertNull(seam.currentItemAdamIdOf(SongFragment(null)))
        assertNull(seam.currentItemAdamIdOf(SongFragment(SongItem("0"))))
        assertNull(seam.currentItemAdamIdOf(SongFragment(SongItem("not-a-number"))))
    }

    @Test
    fun `seam reports a missing current item field`() {
        val seam = CurrentItemIdentitySeam(FakeIdentityResolver(field = null))
        val diagnostic = seam.resolve(SongFragment.installMethod())

        assertNotNull(diagnostic)
        assertTrue(diagnostic!!.contains("lyrics-current-item-field"))
        assertTrue(diagnostic.contains("was not found"))
    }

    @Test
    fun `seam reports an item type without the getId contract`() {
        val seam = CurrentItemIdentitySeam(resolver(WrongTypeFragment::class.java))
        val diagnostic = seam.resolve(WrongTypeFragment.installMethod())

        assertNotNull(diagnostic)
        assertTrue(diagnostic!!.contains("getId() was unavailable"))
    }

    @Test
    fun `seam rejects a field outside the I2 fragment hierarchy`() {
        val seam = CurrentItemIdentitySeam(
            resolver(owner = ForeignFieldOwner::class.java, installMethod = ForeignFragment.installMethod()),
        )
        val diagnostic = seam.resolve(ForeignFragment.installMethod())

        assertNotNull(diagnostic)
        assertTrue(diagnostic!!.contains("not in the I2 fragment hierarchy"))
    }

    @Test
    fun `lyrics lookup keeps the original identity and only uses same-song corrections`() {
        val seam = CurrentItemIdentitySeam(resolver(SongFragment::class.java))
        assertNull(seam.resolve(SongFragment.installMethod(), SongItem::class.java))
        val item = SongItem("42")
        val raw = requireNotNull(seam.detailsOfItem(item))
        assertEquals(175_000L, raw.durationMs)
        val cache = CurrentSongIdentityCache()
        cache.publish(item, raw)
        val names = LyricsTextMatch("Title", "Artist")
        cache.lyricsCorrection = { id ->
            assertEquals(42L, id)
            names
        }
        assertNull(cache.lyricsDetails(43L))
        assertEquals(raw.copy(corrected = names), cache.lyricsDetails(42L))
        cache.lyricsAlbumCorrection = { id ->
            assertEquals(42L, id)
            "Corrected Album"
        }
        assertEquals(raw.copy(corrected = names, correctedAlbum = "Corrected Album"), cache.lyricsDetails(42L))
        assertEquals(raw, cache.current()?.details)
        cache.lyricsCorrection = null
        cache.lyricsAlbumCorrection = null
        assertEquals(raw, cache.lyricsDetails(42L))
    }

    @Test
    fun `seam reads optional album title when available`() {
        val seam = CurrentItemIdentitySeam(resolver(AlbumSongFragment::class.java))
        assertNull(seam.resolve(AlbumSongFragment.installMethod(), AlbumSongItem::class.java))

        assertEquals(
            CurrentSongDetails(67890L, "Song", "Artist", 175_000L, album = "Album Title"),
            seam.detailsOfItem(AlbumSongItem("67890", "Song", "Artist", "Album Title")),
        )
    }

    @Test
    fun `cache stores the exact adam id`() {
        val cache = CurrentSongIdentityCache()
        val item = Any()

        cache.publish(item, CurrentSongDetails(12345L, "Song title", "Artist name"))

        assertEquals(
            CurrentSongDetails(12345L, "Song title", "Artist name"),
            cache.current()?.details,
        )
        assertTrue(cache.current()?.item === item)
    }

    @Test
    fun `cache fails closed for unavailable identities`() {
        val cache = CurrentSongIdentityCache()
        cache.publish(Any(), CurrentSongDetails(12345L))

        cache.publish(null, null)
        assertNull(cache.current())
        cache.publish(Any(), CurrentSongDetails(0L))
        assertNull(cache.current())
        cache.publish(Any(), CurrentSongDetails(-7L))
        assertNull(cache.current())
    }

    @Test
    fun `cache replays and publishes identity changes to listeners`() {
        val cache = CurrentSongIdentityCache()
        val first = Any()
        val second = Any()
        val events = mutableListOf<TargetCurrentSong?>()

        cache.publish(first, CurrentSongDetails(12345L))
        cache.addListener { events += it }
        cache.publish(second, CurrentSongDetails(67890L))
        cache.publish(null, null)

        assertEquals(3, events.size)
        assertTrue(events[0]?.item === first)
        assertTrue(events[1]?.item === second)
        assertNull(events[2])
    }

    @Test
    fun `cache only permits rebinding from a recently published identity`() {
        val cache = CurrentSongIdentityCache()

        cache.publish(Any(), CurrentSongDetails(182861090L))
        cache.publish(Any(), CurrentSongDetails(7335408332109193189L))

        assertTrue(cache.canRebind(182861090L, 7335408332109193189L))
        assertTrue(cache.canRebind(null, 7335408332109193189L))
        assertTrue(!cache.canRebind(999L, 7335408332109193189L))
    }





    private fun resolver(
        owner: Class<*>,
        installMethod: Method = owner.getDeclaredMethod("I2", Any::class.java),
    ): TargetSymbolResolver = FakeIdentityResolver(
        field = owner.getDeclaredField("c"),
        installMethod = installMethod,
    )


}

private class FakeIdentityResolver(
    private val field: Field?,
    private val installMethod: Method? = null,
) : TargetSymbolResolver {
    override fun <T : Any> resolve(symbol: TargetSymbolKey<T>): TargetResolution<T> {
        @Suppress("UNCHECKED_CAST")
        return when (symbol.id) {
            AppleMusicSymbols.LyricsCurrentItemField.id ->
                if (field != null) {
                    TargetResolution.Found(symbol.id, field, SymbolMatch.VERSION_PROFILE, "test")
                } else {
                    TargetResolution.Missing(symbol.id, "test")
                }
            AppleMusicSymbols.LyricsInstallMethod.id ->
                if (installMethod != null) {
                    TargetResolution.Found(
                        symbol.id,
                        installMethod,
                        SymbolMatch.VERSION_PROFILE,
                        "test",
                    )
                } else {
                    TargetResolution.Missing(symbol.id, "test")
                }
            else -> TargetResolution.Missing(symbol.id, "test")
        } as TargetResolution<T>
    }
}

private class SongItem(
    private val id: String,
    private val title: String = "Song title",
    private val artistName: String = "Artist name",
) {
    fun getId(): String = id
    fun getTitle(): String = title
    fun getArtistName(): String = artistName
    fun getPlaybackDuration(): Long = 175L
}

private class SongFragment(item: SongItem?) {
    @JvmField
    var c: SongItem? = item

    @Suppress("UNUSED_PARAMETER")
    fun I2(ptr: Any) = Unit

    companion object {
        fun installMethod(): Method =
            SongFragment::class.java.getDeclaredMethod("I2", Any::class.java)
    }
}

private class AlbumSongItem(
    private val id: String,
    private val title: String,
    private val artistName: String,
    private val albumTitle: String,
) {
    fun getId(): String = id
    fun getTitle(): String = title
    fun getArtistName(): String = artistName
    fun getAlbumTitle(): String = albumTitle
    fun getPlaybackDuration(): Long = 175L
}

private class AlbumSongFragment(item: AlbumSongItem?) {
    @JvmField
    var c: AlbumSongItem? = item

    @Suppress("UNUSED_PARAMETER")
    fun I2(ptr: Any) = Unit

    companion object {
        fun installMethod(): Method =
            AlbumSongFragment::class.java.getDeclaredMethod("I2", Any::class.java)
    }
}

private class WrongTypeFragment {
    @JvmField
    var c: String = ""

    @Suppress("UNUSED_PARAMETER")
    fun I2(ptr: Any) = Unit

    companion object {
        fun installMethod(): Method =
            WrongTypeFragment::class.java.getDeclaredMethod("I2", Any::class.java)
    }
}

private class ForeignFieldOwner {
    @JvmField
    var c: SongItem? = null
}

private class ForeignFragment {
    @Suppress("UNUSED_PARAMETER")
    fun I2(ptr: Any) = Unit

    companion object {
        fun installMethod(): Method =
            ForeignFragment::class.java.getDeclaredMethod("I2", Any::class.java)
    }
}
