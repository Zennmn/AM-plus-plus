package dev.amenhancer.module.hook

import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture

class StandalonePlaybackTest {
    @Test fun onlyExactReleaseEndpointsHaveTheCompletePlayerContract() {
        val expected = mapOf(1614L to "7.0.0", 1635L to "7.1.0")
        for (profile in AppleMusicHostProfiles.all) {
            val build = TargetBuild(profile.packageName, profile.versionName, profile.versionCode)
            val enabled = expected[build.versionCode] == build.versionName
            assertEquals(build.displayName, enabled, FragmentChromeFactory.supportsPlayer(build))
            assertEquals(enabled, profile.capability("standalonePlayer"))
            if (!enabled) continue
            assertFalse(FragmentChromeFactory.supportsPlayer(build.copy(versionName = "7.0.0-beta")))
            val player = profile.document.getJSONObject("standalonePlayer")
            val methods = player.getJSONObject("methods")
            val fields = player.getJSONObject("fields")
            assertEquals(StandalonePlayback.inventory.methods, methods.keys().asSequence().toSet())
            assertEquals(StandalonePlayback.inventory.fields, fields.keys().asSequence().toSet())
            val newer = build.versionCode == 1635L
            val lyrics = player.getJSONObject("lyrics")
            val model = lyrics.getJSONObject("methods").getJSONObject("model")
            assertEquals(if (newer) "mom" else "u3.d", model.getString("owner"))
            val arguments = model.getJSONArray("parameters")
            assertEquals(if (newer) "zfa" else "java.lang.String", arguments.getString(0))
            assertEquals(if (newer) "java.lang.String" else "wi.d", arguments.getString(1))
            assertEquals("androidx.lifecycle.ViewModelProvider.DefaultKey:com.apple.android.music.player.viewmodel.PlayerLyricsViewModel",
                lyrics.getString("defaultKey"))
            assertEquals(newer, player.getBoolean("dolbyAudio"))
            assertEquals(if (newer) "z0" else "A0", methods.getJSONObject("favorite").getString("name"))
            assertEquals(if (newer) "A0" else "B0", methods.getJSONObject("more").getString("name"))
            assertEquals(fields.getJSONObject("actions").getString("type"), methods.getJSONObject("more").getString("owner"))
            assertEquals(fields.getJSONObject("backOwner").getString("owner"), methods.getJSONObject("back").getString("owner"))
            assertEquals("long", methods.getJSONObject("skipToQueueItemWithId").getJSONArray("parameters").getString(0))
        }
    }

    @Test fun onlyLargerCoversWinAndLeavingDoesNotCancelTheSharedFuture() {
        val request = ArtworkRequest<Int> { it }
        val shared = CompletableFuture<Int>()
        var completed = 0
        val callbacks = mutableListOf<Runnable>()
        fun start() = request.load(0, { shared }, { _, callback -> callbacks += callback },
            { it as Int }, { 0 }, { completed++ }, { throw it })
        start()
        assertTrue(request.pending)
        request.offer(64)
        assertFalse(request.pending)
        start()
        assertEquals(1, callbacks.size)
        request.detach()
        assertFalse(shared.isCancelled)
        start()
        shared.complete(1024)
        callbacks.first().run()
        assertEquals(64, request.cover)
        callbacks.last().run()
        request.offer(128)
        assertEquals(1024, request.cover)
        assertEquals(1, completed)
    }

    @Test fun loaderMissPlaceholderCancellationAndFailureBackOffThenRecover() {
        for (future in listOf(CompletableFuture.completedFuture(null), CompletableFuture.completedFuture(2),
            CompletableFuture<Int>().apply { cancel(false) },
            CompletableFuture<Int>().apply { completeExceptionally(IllegalStateException()) })) {
            val request = ArtworkRequest<Int> { it }
            var count = 0
            fun load(now: Long) = request.load(now, {
                if (++count == 1) future else CompletableFuture.completedFuture(1024)
            }, { _, callback -> callback.run() }, { it as? Int }, { now }, {}, { assertTrue(it is Exception) })
            load(0)
            load(500)
            assertFalse(request.pending)
            assertNull(request.cover)
            assertEquals(1, count)
            load(5000)
            assertEquals(1024, request.cover)
            load(10000)
            assertEquals(2, count)
        }
    }

    @Test fun standaloneExcludesNativeLayoutAndUnsafeColors() {
        assertTrue(nativeDualPaneEnabled(true, false))
        assertFalse(nativeDualPaneEnabled(true, true))
        assertFalse(nativeDualPaneEnabled(false, false))
        assertNull(safeArtworkColor(-1))
        assertNull(safeArtworkColor(0))
        assertNull(safeArtworkColor(0xffffdd00.toInt()))
        assertEquals(0xff606060.toInt(), safeArtworkColor(0xff606060.toInt()))
    }

    @Test fun directLyricsMissWaitsForBothChannels() {
        val empty = LyricsDocumentSelection(null, waitingForSource = false)
        assertSame(PlaybackLyrics.Pending, empty.emptyState(false))
        assertSame(PlaybackLyrics.Pending, empty.copy(waitingForSource = true).emptyState(true))
        assertSame(PlaybackLyrics.Missing, empty.emptyState(true))
    }

    @Test fun variantsAndUpcomingWindowUseTheirOwnNumbering() {
        assertEquals(PlaybackVariant.LOSSLESS, playbackVariant(2, false))
        assertEquals(PlaybackVariant.HI_RES, playbackVariant(3, false))
        assertEquals(PlaybackVariant.ATMOS, playbackVariant(4, true))
        assertNull(playbackVariant(5, false))
        assertEquals(PlaybackVariant.DOLBY_AUDIO, playbackVariant(5, true))
        assertNull(playbackVariant(1, true))
        assertFalse(truncatedQueue(42, 143, 100))
        assertTrue(truncatedQueue(42, 144, 100))
        assertTrue(truncatedQueue(-1, -1, 100))
    }
}
