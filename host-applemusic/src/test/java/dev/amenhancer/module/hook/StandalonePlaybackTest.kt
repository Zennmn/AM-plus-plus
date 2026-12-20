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
            val behavior = "com.google.android.material.bottomsheet.BottomSheetBehavior"
            for ((role, name) in mapOf("motionStateToTop" to "G", "requestState" to "M",
                "motionSyncProgress" to "B", "motionSyncState" to "N", "settleSheet" to "P",
                "touchIntercept" to "l", "touchEvent" to "w", "nestedStart" to "u",
                "nestedPreScroll" to "p", "nestedStop" to "v")) {
                assertEquals(behavior, methods.getJSONObject(role).getString("owner"))
                assertEquals(name, methods.getJSONObject(role).getString("name"))
            }
            assertEquals("[I", methods.getJSONObject("nestedPreScroll").getJSONArray("parameters").getString(5))
            assertEquals(if (newer) "i0" else "o0", fields.getJSONObject("dragHelper").getString("name"))
            assertEquals(if (newer) "W" else "c0", fields.getJSONObject("settleHelper").getString("name"))
            val chrome = profile.document.getJSONObject("fragmentChrome").getJSONObject("members")
            val visual = chrome.getJSONObject("methods").getJSONObject("progress")
            assertEquals("d", visual.getString("name"))
            assertEquals(if (newer) "k" else "i", visual.getString("owner").substringAfterLast('$'))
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

    @Test fun motionMovesBeforeProgressAndStateAndDoesNotEchoTargets() {
        val events = mutableListOf<String>()
        val requests = mutableListOf<Boolean>()
        var top = 820
        var collapsed = 820
        lateinit var sync: PlayerMotionSync
        sync = PlayerMotionSync({ if (it == 4) collapsed else 20 }, { top },
            { top += it; events += "move $top" },
            { actual ->
                assertEquals(top, actual)
                events += "B $actual"
                sync.request(4, requests::add)
            }, { events += "N $it"; sync.request(3, requests::add) })
        sync.sync(0f, 1)
        sync.sync(.5f, 1)
        sync.sync(.5f, 2)
        sync.sync(1f, 3)
        sync.sync(1f, 3)
        assertEquals(listOf("B 820", "N 1", "move 420", "B 420", "N 2", "move 20", "B 20", "N 3"), events)
        assertTrue(requests.isEmpty())
        for (code in 1..5) sync.request(code, requests::add)
        assertEquals(listOf(true, false), requests)
        events.clear()
        collapsed = 760
        sync.sync(.5f, 2)
        sync.sync(0f, 4)
        top = 770 // Coordinator layout pass moved the managed sheet.
        sync.sync(0f, 4)
        assertEquals(listOf("move 390", "B 390", "N 2", "move 760", "B 760", "N 4", "move 760", "B 760"), events)
        assertFalse(sync.writeback)
    }

    @Test fun motionFailureRestoresWritebackAndAllowsNewOwnership() {
        val events = mutableListOf<Int>()
        val sync = PlayerMotionSync({ if (it == 4) 80 else 0 }, { 80 }, {},
            { if (events.isEmpty()) error("reader disconnected") }, events::add)
        assertThrows(IllegalStateException::class.java) { sync.sync(0f, 4) }
        assertFalse(sync.writeback)
        sync.reset()
        events += 1
        assertTrue(sync.sync(0f, 4))
        assertEquals(listOf(1, 4), events)
    }

    @Test fun predictiveCallbacksAreScopedAndCommitOnce() {
        val events = mutableListOf<String>()
        val controller = PlayerPredictiveBackControl({ object : FragmentPlayerPredictiveBack {
            override fun start(): Boolean { events += "start"; return true }
            override fun update(progress: Float) { events += "progress $progress" }
            override fun cancel() { events += "cancel" }
            override fun commit() { events += "commit" }
        } }, { throw it })
        assertFalse(controller.commit())
        controller.start()
        controller.update(.25f)
        controller.cancel()
        assertFalse(controller.commit())
        controller.start()
        controller.update(.5f)
        assertTrue(controller.commit())
        assertFalse(controller.commit())
        assertEquals(listOf("start", "progress 0.25", "cancel", "start", "progress 0.5", "commit"), events)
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
