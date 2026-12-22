package dev.amenhancer.player

import android.app.Activity
import android.content.ContextWrapper
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.ExoPlayer
import dev.amenhancer.module.hook.PlaybackEditorialArtwork
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class EditorialVideoCacheTest {
    // Robolectric replaces cacheDir between tests while retaining Kotlin objects.
    @After fun endProcess() {
        val type = EditorialVideoCache::class.java
        val factory = ReflectionHelpers.getStaticField<DataSource.Factory?>(type, "shared")
        (factory as? CacheDataSource.Factory)?.cache?.release()
        ReflectionHelpers.setStaticField(type, "shared", null)
    }

    @Test fun recreatedActivitiesShareTheProcessCache() {
        val first = Robolectric.buildActivity(Activity::class.java).setup()
        val factory = EditorialVideoCache.factory(first.get())
        assertTrue(factory is CacheDataSource.Factory)
        val segment = File.createTempFile("segment", ".ts", first.get().cacheDir)
        val bytes = ByteArray(8192) { it.toByte() }
        segment.writeBytes(bytes)
        fun readSegment(activity: Activity): ByteArray {
            val source = EditorialVideoCache.factory(activity).createDataSource()
            return try {
                source.open(DataSpec(Uri.fromFile(segment)))
                DataSourceUtil.readToEnd(source)
            } finally { source.close() }
        }
        assertArrayEquals(bytes, readSegment(first.get()))
        assertTrue(segment.delete())
        first.pause().stop().destroy()
        val next = Robolectric.buildActivity(Activity::class.java).setup().get()
        assertSame(factory, EditorialVideoCache.factory(next))
        assertTrue(File(next.cacheDir, "am_plus_editorial_video").isDirectory)
        assertArrayEquals(bytes, readSegment(next))
        endProcess()
        assertArrayEquals(bytes, readSegment(next))
    }

    @Test fun unusableCacheDirectoryFallsBackToUpstream() {
        val app = RuntimeEnvironment.getApplication()
        val file = File.createTempFile("blocked", ".tmp", app.cacheDir)
        val blocked = object : ContextWrapper(app) {
            override fun getApplicationContext() = this
            override fun getCacheDir() = file
        }
        val fallback = EditorialVideoCache.factory(blocked)
        assertTrue(fallback is DefaultDataSource.Factory)
        assertSame(fallback, EditorialVideoCache.factory(app))
    }

    @Test
    fun lateArtworkBindsAndStartsWhenTheNativeRegistryBecomesReady() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val art = PlaybackEditorialArtwork("data:video/mp4;base64,AAAA", null)
        var attempts = 0
        val player = EditorialArtworkPlayer(activity, { _, _ -> ++attempts > 1 }, { true })
        try {
            player.warm(41, null, portrait = true, prepareNow = true)
            player.warm(41, art, portrait = true, prepareNow = true)
            val main = shadowOf(Looper.getMainLooper())
            main.idle()
            assertEquals(1, attempts)
            val view = EditorialTextureView(activity, player, art.source(41, true)!!)
            activity.setContentView(view)
            main.idle()
            view.layout(0, 0, 300, 400)
            val info = ReflectionHelpers.getField<Any>(view, "mAttachInfo")
            ReflectionHelpers.setField(info, "mHasWindowFocus", true)
            ReflectionHelpers.setField(info, "mHardwareAccelerated", true)
            ReflectionHelpers.setField(info, "mWindowVisibility", 0)
            view.showPlayback(present = true, play = true)
            assertTrue(view.canShow())
            // Stop at prepare, before the loader reports the deliberately empty local stream.
            while (attempts < 2 && !main.isIdle) main.runOneTask()
            assertEquals(2, attempts)
            val decoder = ReflectionHelpers.getField<ExoPlayer>(player, "decoder")
            assertTrue(decoder.playWhenReady)
            view.showPlayback(present = false, play = false)
            assertFalse(decoder.playWhenReady)
        } finally { player.release() }
    }

    @Test fun lateArtworkPreparesWhileAlreadyOpenAndOnlyRetriesFailureOnce() {
        val art = PlaybackEditorialArtwork("https://example.test/tall.m3u8", null)
        val source = art.source(41, true)!!
        val attempts = mutableListOf<Long>()
        val player = EditorialArtworkPlayer(RuntimeEnvironment.getApplication(), { id, _ ->
            attempts += id
            error("Transient preparation failure")
        }, { true })
        fun publish(opening: Boolean = false) {
            player.warm(41, art, portrait = true, prepareNow = true, opening = opening)
            shadowOf(Looper.getMainLooper()).idle()
        }
        player.warm(41, null, portrait = true, prepareNow = true)
        assertNull(player.visitFor(source))
        publish()
        assertEquals(listOf(41L), attempts)
        repeat(3) { publish() }
        assertNull(player.visitFor(source))
        repeat(3) { publish(opening = true) }
        assertEquals(listOf(41L, 41L), attempts)
        player.warm(42, art, portrait = true, prepareNow = true)
        assertNotNull(player.visitFor(source.copy(queueId = 42)))
        assertNull(player.visitFor(source))
        player.release()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, attempts.size)
    }
}
