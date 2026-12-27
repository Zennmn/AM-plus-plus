package dev.amenhancer.player

import android.app.Activity
import android.content.ContextWrapper
import android.graphics.SurfaceTexture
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
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    private fun awaitFactory(): DataSource.Factory {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            ReflectionHelpers.getStaticField<DataSource.Factory?>(EditorialVideoCache::class.java, "shared")?.let { return it }
            Thread.sleep(5)
        }
        error("Cache did not finish opening")
    }

    // Robolectric replaces cacheDir between tests while retaining Kotlin objects.
    @After fun endProcess() {
        val type = EditorialVideoCache::class.java
        val factory = ReflectionHelpers.getStaticField<DataSource.Factory?>(type, "shared")
        (factory as? CacheDataSource.Factory)?.cache?.release()
        ReflectionHelpers.setStaticField(type, "shared", null)
    }

    @Test fun recreatedActivitiesShareTheProcessCache() {
        val first = Robolectric.buildActivity(Activity::class.java).setup()
        EditorialVideoCache.factory(first.get())
        val factory = awaitFactory()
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
        EditorialVideoCache.factory(next)
        assertSame(factory, awaitFactory())
        assertTrue(File(next.cacheDir, "am_plus_editorial_video").isDirectory)
        assertArrayEquals(bytes, readSegment(next))
        endProcess()
        EditorialVideoCache.factory(next)
        awaitFactory()
        assertArrayEquals(bytes, readSegment(next))
    }

    @Test fun unusableCacheDirectoryFallsBackToUpstream() {
        val app = RuntimeEnvironment.getApplication()
        val file = File.createTempFile("blocked", ".tmp", app.cacheDir)
        val blocked = object : ContextWrapper(app) {
            override fun getApplicationContext() = this
            override fun getCacheDir() = file
        }
        EditorialVideoCache.factory(blocked)
        val fallback = awaitFactory()
        assertTrue(fallback is DefaultDataSource.Factory)
        EditorialVideoCache.factory(app)
        assertSame(fallback, awaitFactory())
    }

    @Test fun firstReadDoesNotWaitForIndexAndManifestNeverUsesCachedBytes() {
        val app = RuntimeEnvironment.getApplication()
        val gate = CountDownLatch(1)
        val blocked = object : ContextWrapper(app) {
            override fun getApplicationContext() = this
            override fun getCacheDir(): File {
                check(gate.await(5, TimeUnit.SECONDS))
                return app.cacheDir
            }
        }
        val file = File.createTempFile("manifest", ".m3u8", app.cacheDir)
        val source = EditorialVideoCache.factory(blocked).createDataSource()
        fun read(text: String) {
            file.writeText(text)
            try {
                source.open(DataSpec(Uri.fromFile(file)))
                assertEquals(text, String(DataSourceUtil.readToEnd(source)))
            } finally { source.close() }
        }
        try { read("initial") } finally { gate.countDown() }
        assertTrue(awaitFactory() is CacheDataSource.Factory)
        read("variant")
        read("refreshed")
        assertFalse(cacheEditorialSegment("playlist.M3U8"))
        assertFalse(cacheEditorialSegment("key.bin"))
        assertTrue(cacheEditorialSegment("init.mp4"))
        assertTrue(cacheEditorialSegment("part.m4s"))
    }

    @Test fun lateArtworkBindsAndStartsWhenTheNativeRegistryBecomesReady() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val art = PlaybackEditorialArtwork("data:video/mp4;base64,AAAA", null)
        var attempts = 0
        val player = EditorialArtworkPlayer(activity, { _, _ -> ++attempts > 1 }, { true })
        try {
            val main = shadowOf(Looper.getMainLooper())
            val view = EditorialTextureView(activity, player)
            activity.setContentView(view)
            main.idle()
            view.layout(0, 0, 300, 400)
            val info = ReflectionHelpers.getField<Any>(view, "mAttachInfo")
            ReflectionHelpers.setField(info, "mHasWindowFocus", true)
            ReflectionHelpers.setField(info, "mHardwareAccelerated", true)
            ReflectionHelpers.setField(info, "mWindowVisibility", 0)
            view.setSurfaceTexture(SurfaceTexture(0))
            view.showPlayback(true)
            assertTrue(view.canShow())
            player.warm(41, null, PlayerLayout.Portrait)
            assertEquals(0, attempts)
            player.warm(41, art, PlayerLayout.Portrait)
            assertEquals(1, attempts)
            main.idleFor(Duration.ofMillis(350))
            assertEquals(2, attempts)
            val decoder = ReflectionHelpers.getField<ExoPlayer>(player, "decoder")
            assertTrue(decoder.playWhenReady)
            assertEquals(300, decoder.trackSelectionParameters.maxVideoWidth)
            assertEquals(400, decoder.trackSelectionParameters.maxVideoHeight)
            val first = decoder.currentMediaItem!!.mediaId
            player.warm(42, art, PlayerLayout.Portrait)
            assertSame(decoder, ReflectionHelpers.getField<ExoPlayer>(player, "decoder"))
            assertNotEquals(first, decoder.currentMediaItem!!.mediaId)
            assertFalse(player.ready)
            player.warm(43, null, PlayerLayout.Portrait)
            assertNull(decoder.currentMediaItem)
            player.warm(44, art, PlayerLayout.Tablet)
            assertSame(decoder, ReflectionHelpers.getField<ExoPlayer>(player, "decoder"))
            val tablet = decoder.currentMediaItem!!.mediaId
            ReflectionHelpers.callInstanceMethod<Void?>(player, "setReady",
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true))
            player.warm(45, art, PlayerLayout.Tablet)
            assertEquals(45L, player.source?.queueId)
            assertEquals(tablet, decoder.currentMediaItem!!.mediaId)
            assertTrue(player.ready)
            player.warm(46, art.copy(tallUrl = "data:video/mp4;base64,BBBB"), PlayerLayout.Tablet)
            assertNotEquals(tablet, decoder.currentMediaItem!!.mediaId)
            assertFalse(player.ready)
            view.showPlayback(false)
            assertFalse(decoder.playWhenReady)
            player.unbind(view)
            view.showPlayback(true)
            assertFalse(player.ready)
            assertTrue(decoder.playWhenReady)
        } finally {
            player.release()
            controller.pause().stop().destroy()
            awaitFactory()
        }
    }

    @Test fun missingOutputNeverSpendsRetriesAndCloseCancelsPreparation() {
        val art = PlaybackEditorialArtwork("https://example.test/tall.m3u8", null)
        var attempts = 0
        val player = EditorialArtworkPlayer(RuntimeEnvironment.getApplication(), { _, _ -> attempts++; false }, { true })
        player.warm(41, art, PlayerLayout.Portrait)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20))
        assertEquals(0, attempts)
        assertEquals(art.source(41), player.source)
        player.release()
        assertNull(player.source)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, attempts)
    }
}
