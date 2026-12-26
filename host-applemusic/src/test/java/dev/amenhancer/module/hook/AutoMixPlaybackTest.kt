package dev.amenhancer.module.hook

import dev.amautomix.automix.bridge.CupertinoAutoMixBridge
import dev.amautomix.automix.bridge.CupertinoTrack
import dev.amautomix.automix.catalog.StyleCatalog
import dev.amenhancer.module.hook.AutoMixPlayback.*
import java.lang.reflect.Modifier
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class AutoMixPlaybackTest {
    private class Host(@JvmField val periodUid: Long = 0) {
        companion object {
            @JvmField val phaseIdle = Any()
            @JvmField val phaseOut = Any()
            @JvmField val phaseIn = Any()
            @JvmField val phaseComplete = Any()
        }

        @JvmField val periodInfo = this
        @JvmField val periodId = this
        @JvmField val engineInfo = this
        @JvmField val timeline = this
        var removed: Long? = null
        fun periodIndex(uid: Long) = if (uid == removed) -1 else 0
        @JvmField var phase = phaseIdle
        @JvmField var enginePlaying = true
        @JvmField var engineStarted = true
        @JvmField var engineMetadata = true
        @JvmField var renderers = emptyArray<Host>()
        var current: Host? = null
        var next: Host? = null
        var reader: Host? = null
        var gain = 1f
        var state = 2
        var invalidations = 0
        var resets = 0
        var release: () -> Unit = { error("Unexpected release") }

        fun playing() = current
        fun reading() = reader
        fun holderNext() = next
        fun holderIndex() = 0
        fun periodTime(time: Long) = time
        fun currentItem() = current
        fun queueId() = periodUid
        fun nextItemIndex() = 1
        fun itemAtIndex(index: Int) = next.takeIf { index == 1 }
        fun resetCaching() { resets++ }
        fun invalidateNext() { invalidations++ }
        fun rendererState() = state
        fun rendererMessage(code: Int, value: Float) { check(code == 2); gain = value }
        fun forceReleaseTail(force: Boolean) { check(force); release() }
        fun resetFade() { resets++ }
    }

    private val a = Host(1)
    private val b = Host(2)
    private val c = Host(3)
    private val id = PairId(1, 2)
    private val host = Host().apply { current = a; reader = a; next = b }
    private val player = Player(host, host).apply { engine = host; queue = host }
    private val playback by lazy {
        val type = Host::class.java
        val methods = type.declaredMethods.filterNot { it.isSynthetic || Modifier.isStatic(it.modifiers) }.associate {
            it.name to mapOf("owner" to type.name, "name" to it.name, "static" to false,
                "returns" to it.returnType.name, "parameters" to it.parameterTypes.map { p -> p.name })
        }
        val fields = type.declaredFields.filterNot { it.isSynthetic }.associate {
            it.name to mapOf("owner" to type.name, "name" to it.name, "type" to it.type.name,
                "static" to Modifier.isStatic(it.modifiers))
        }
        val members = FragmentProfileMembers(type.classLoader!!, JSONObject(mapOf("fields" to fields,
            "methods" to methods)), "testAutoMix", FragmentMemberRequirements())
        AutoMixPlayback(members, HookRegistrationScope(), AutoMixVisualSamples {}, false, null, StyleCatalog.EMPTY,
            AppleMusicAutoMixAnalysisClient(AppleMusicDeveloperTokenProvider(), AppleMusicStorefrontProvider()))
    }

    private fun mix(): Mix {
        fun deck(renderer: Host) = Deck(renderer, renderer, AutoMixDeckAudioProcessorTest().createProcessor().first)
        val track = CupertinoTrack(null, emptySet(), 60_000)
        val decision = checkNotNull(CupertinoAutoMixBridge.fallbackPlan(track, track, StyleCatalog.EMPTY))
        return Mix(id, decision, false, a, b, deck(a), deck(b), 58.0, 0.0, 0, 1, 60.0, 60.0, 0, 0, false)
    }

    @Test fun closingWithNativeFadeOffKeepsMixUntilHostDisablesTheLead() {
        val mix = mix().apply { handedOff = true }
        player.mix = mix
        host.current = b
        host.phase = Host.phaseIn
        var attempts = 0
        host.release = {
            assertSame(mix, player.mix)
            assertEquals(0f, a.gain)
            assertEquals(1f, b.gain)
            assertTrue(host.engineMetadata)
            if (++attempts == 2) {
                a.state = 0
                host.resetFade()
                playback.resetDsp(player)
            }
        }
        playback.abort(player, "disabled")
        assertEquals(0, host.resets)
        assertSame(mix, player.mix)
        assertSame(Host.phaseComplete, host.phase)
        assertEquals(0f, a.gain)
        playback.abort(player, "disabled")
        assertNull(player.mix)
        assertEquals(1, host.resets)
    }

    @Test fun reorderInvalidatesOnlyTheOldUnreadFollow() {
        fun cancel(follow: Host, reading: Host) {
            a.next = follow
            host.reader = reading
            val candidate = Candidate(id, Track(1, a, null, 60_000), Track(2, b, null, 60_000))
            candidate.positioned = true
            player.candidate = candidate
            playback.cancelCandidate(player, candidate)
            assertNull(player.candidate)
        }
        host.next = null
        assertFalse(playback.nextChanged(player, id))
        host.removed = 2
        assertTrue(playback.nextChanged(player, id))
        host.removed = null
        host.next = c
        assertTrue(playback.nextChanged(player, id))
        cancel(c, a)
        cancel(b, b)
        assertEquals(0, host.resets)
        assertEquals(0, host.invalidations)
        cancel(b, a)
        assertEquals(1, host.resets)
        assertEquals(1, host.invalidations)
        host.current = b
        assertFalse(playback.nextChanged(player, id))
    }

    @Test fun refreshedTimelineWithDisabledIncomingDoesNotSeekAgain() {
        player.mix = mix()
        a.next = c
        b.state = 0
        playback.abort(player, "queueChanged", blockPair = false)
        assertNull(player.mix)
        assertEquals(0, host.invalidations)
        assertEquals(1, host.resets)
        assertFalse(host.engineStarted)
        assertFalse(host.engineMetadata)
    }

    @Test fun newlyPlayingHolderCanReuseTheOldRendererWithoutBeingMutedOrRewound() {
        player.mix = mix().apply { handedOff = true }
        host.current = c
        host.renderers = arrayOf(a, b)
        b.state = 0
        playback.abort(player, "queueChanged", blockPair = false)
        assertNull(player.mix)
        assertEquals(1f, a.gain)
        assertEquals(1, host.resets)
    }

    @Test fun slowingDeckCanOutlastTheSongSpanButFrozenProgressStillAborts() {
        val mix = mix()
        for (step in 1..8) assertNull(mix.advance(step / 10.0, false, step * 500L))
        assertTrue(4000 > mix.plan.durationMs + 1500)
        assertEquals("clockStalled", mix.advance(.8, false, 4901))
    }
}
