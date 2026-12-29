package dev.amenhancer.player

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.IntSize
import dev.amenhancer.player.background.BackgroundFrames
import dev.amenhancer.player.background.BackgroundRenderer
import dev.amenhancer.player.background.DefaultMeshFlowSpeed
import dev.amenhancer.player.background.PlayerBackgroundMotion
import dev.amenhancer.player.background.PlayerMeshGeometry
import dev.amenhancer.player.background.PlayerMeshViewport
import dev.amenhancer.player.background.backgroundDetail
import dev.amenhancer.player.background.backgroundZoom
import dev.amenhancer.player.background.emitLyricsPinch
import dev.amenhancer.player.background.lyricsPinchDuration
import dev.amenhancer.player.background.meshCreasePhase
import dev.amenhancer.player.background.meshMidpointWeight
import dev.amenhancer.player.background.meshOverscan
import dev.amenhancer.player.background.meshTextureScale
import dev.amenhancer.player.background.meshUnderlayOpacity
import dev.amenhancer.player.background.meshVertices
import dev.amenhancer.player.background.meshWorkingSize
import dev.amenhancer.player.contract.PlayerAudioQualityState.Variant
import dev.amenhancer.player.sheet.PlayerSheetCaptures
import dev.amenhancer.player.sheet.PlayerSheetMotionFrame
import dev.amenhancer.player.sheet.playerArtworkRect
import dev.amenhancer.player.sheet.playerContainerRect
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PlayerVisualTest {
    @Test fun successiveFoldsShareTheirHandoffVerticesEvenAcrossPauses() = runBlocking {
        for (size in listOf(IntSize(648, 1440), IntSize(1440, 648))) {
            val field = PlayerMeshGeometry(50)
            field.prepareViewport(size)
            var variant = checkNotNull(field.viewport).variant
            for (step in 0..7) {
                field.prepareNext()
                val turn = 5_500_000_000L + step * 11_000_000_000L
                val original = checkNotNull(field.viewport)
                field.advance(turn - 1, unfolded = false)
                assertSame(original, field.viewport)
                field.advance(turn, unfolded = false)
                val next = checkNotNull(field.viewport)
                val phase = meshCreasePhase(turn, DefaultMeshFlowSpeed)
                for (pinch in listOf(0f, .35f, 1f)) {
                    assertArrayEquals(original.positions(phase, pinch), next.positions(phase, pinch), .001f)
                }
                if (step % 2 == 1) {
                    assertNotEquals(variant, next.variant)
                    variant = next.variant
                    assertFalse(next.bridge)
                } else if (next.wide) assertSame(original, next) else assertTrue(next.bridge)
                field.prepareNext()
                field.advance(turn + 40_000_000L, unfolded = false)
                assertSame(next, field.viewport)
            }
            val last = checkNotNull(field.viewport)
            field.advance(83_000_000_000L, unfolded = true)
            val resumed = checkNotNull(field.viewport)
            assertNotSame(last, resumed)
            assertArrayEquals(last.positions(.3f, 0f), resumed.positions(.3f, 0f), 0f)
            field.prepareNext()
            val rotated = IntSize(size.height, size.width)
            field.prepareViewport(rotated)
            val resized = field.viewport
            field.advance(83_000_000_000L, unfolded = true)
            assertSame(resized, field.viewport)
            assertEquals(rotated, resized?.size)
        }
    }

    @Test fun compactTransitionsKeepTheLightProbeOnTheSameTextureAsTheMesh() {
        val field = PlayerMeshGeometry(50)
        val size = IntSize(648, 1440)
        for (start in 0..3) for (end in 0..3) {
            if (start == end) continue
            val mesh = PlayerMeshViewport(field, size, false, end, start)
            var worst = 0f
            for (step in 0..12) {
                val phase = step / 12f
                val xy = mesh.positions(phase, 1f)
                for (i in xy.indices step 10) {
                    val uv = mesh.textureAt(xy[i] / size.width, xy[i + 1] / size.height, phase, 1f)
                    val expected = Offset(mesh.textureCoordinates[i], mesh.textureCoordinates[i + 1])
                    worst = maxOf(worst, (uv - expected).getDistance())
                }
            }
            assertTrue("$start -> $end peak UV error $worst", worst < 1f / 32)
        }
    }

    @Test fun glowLookupTracksTheMeshThroughBothOrientations() = runBlocking {
        for (size in listOf(IntSize(250, 108), IntSize(115, 253))) {
            val wide = size.width > size.height
            for (variant in 0 until if (wide) 5 else 4) {
                val geometry = PlayerMeshGeometry(50, if (wide) 0 else variant, if (wide) variant else 0)
                geometry.prepareViewport(size)
                val mesh = checkNotNull(geometry.viewport)
                var error = 0f
                var worst = 0f
                var count = 0
                for (phase in listOf(0f, .25f, .5f, .75f, 1f)) for (pinch in listOf(.5f, 1f)) {
                    val xy = mesh.positions(phase, pinch)
                    for (i in xy.indices step 6) {
                        val uv = mesh.textureAt(xy[i] / size.width, xy[i + 1] / size.height, phase, pinch)
                        val distance = (uv - Offset(mesh.textureCoordinates[i], mesh.textureCoordinates[i + 1])).getDistance()
                        error += distance
                        worst = maxOf(worst, distance)
                        count++
                    }
                }
                assertTrue("mean UV error ${error / count} at $size variant $variant", error / count < .001f)
                assertTrue("peak UV error $worst at $size variant $variant", worst < 1f / 32)
            }
        }
    }

    @Test fun lyricsPinchReusesPreparedGeometryAndAlwaysPublishesTheEndpoint() = runBlocking {
        val field = PlayerBackgroundMotion().geometry
        val size = meshWorkingSize(IntSize(1080, 2400))
        field.prepareViewport(size)
        val prepared = checkNotNull(field.viewport)
        assertEquals(size, prepared.size)
        field.prepareViewport(size)
        assertSame(prepared, field.viewport)
        field.prepareViewport(IntSize(size.height, size.width))
        assertNotSame(prepared, field.viewport)

        var last = Long.MIN_VALUE
        val emitted = (0..5).filter { frame ->
            val now = frame * 8_333_333L
            emitLyricsPinch(now, last, finished = frame == 5).also { if (it) last = now }
        }
        assertEquals(listOf(0, 2, 4, 5), emitted)
    }

    @Test fun retainedVertexAttributesReproduceTheFallbackGridThroughBothFolds() = runBlocking {
        val geometry = PlayerMeshGeometry(8)
        for (size in listOf(IntSize(160, 90), IntSize(90, 160))) {
            geometry.prepareViewport(size)
            val viewport = checkNotNull(geometry.viewport)
            assertNull(viewport.retained)
            val vertices = viewport.meshVertices()
            assertTrue(vertices.isDirect)
            for (phase in listOf(0f, .5f, 1f)) for (pinch in listOf(0f, .4f, 1f)) {
                val positions = viewport.positions(phase, pinch)
                vertices.rewind()
                for (i in positions.indices step 2) {
                    val base = vertices.position()
                    for (axis in 0..1) {
                        val center = (if (axis == 0) size.width else size.height) * .5f
                        val pos = vertices[base + axis]
                        assertEquals(viewport.textureCoordinates[i + axis], vertices[base + 2 + axis], 0f)
                        val offset = vertices[base + 4 + axis] * (1f - phase) + vertices[base + 6 + axis] * phase +
                            vertices[base + 8 + axis] * meshMidpointWeight(phase)
                        val gpu = pos + (pos - center) * meshOverscan(pinch) + offset * pinch
                        assertEquals(positions[i + axis], gpu, .0001f)
                    }
                    vertices.position(base + 10)
                }
                assertFalse(vertices.hasRemaining())
            }
        }
    }

    @Test fun reopeningTheMeshKeepsItsFieldAndPlayingPhase() {
        val motion = PlayerBackgroundMotion()
        val field = motion.geometry
        motion.frame(5_000_000_000L)
        motion.frame(5_030_000_000L)
        assertEquals(30_000_000L, motion.elapsedNanos)
        motion.resetFrameClock()
        motion.frame(30_000_000_000L)
        assertEquals(30_000_000L, motion.elapsedNanos)
        motion.frame(30_035_000_000L)
        assertEquals(65_000_000L, motion.elapsedNanos)
        assertSame(field, motion.geometry)
        assertEquals(400, lyricsPinchDuration(1f))
        assertEquals(140, lyricsPinchDuration(.35f))
    }

    @Test fun pauseUnfoldsAndSoftensTheMeshContinuouslyThroughAReversal() {
        val motion = PlayerBackgroundMotion()
        motion.frame(0)
        assertEquals(0f, motion.relaxation, 0f)
        var previous = 0f
        for (i in 1L..30L) {
            motion.frame(i * 20_000_000L, playing = false)
            assertTrue(motion.relaxation in previous..1f)
            assertTrue(motion.relaxation - previous < .05f)
            previous = motion.relaxation
        }
        assertTrue(previous in 0.7f..0.95f)
        val phase = motion.elapsedNanos
        motion.freezeFrameClock()
        motion.frame(30_600_000_000L, playing = false)
        assertEquals(previous, motion.relaxation, 0f)
        assertEquals(phase, motion.elapsedNanos)
        motion.frame(30_620_000_000L, playing = true)
        assertTrue(motion.relaxation < previous && previous - motion.relaxation < .1f)
        for (i in 32L..140L) motion.frame(30_000_000_000L + i * 20_000_000L, playing = false)
        assertEquals(1f, motion.relaxation, 0f)
        assertFalse(motion.moving)
        for (pinch in listOf(0f, .4f, 1f)) {
            for (rest in listOf(0f, .3f, .7f, 1f)) {
                val detail = backgroundDetail(pinch, rest)
                val actual = (1f + meshOverscan(detail)) / meshTextureScale(pinch, rest)
                assertEquals((1f + meshOverscan(pinch)) * backgroundZoom(rest), actual, .0001f)
            }
            assertEquals(0f, backgroundDetail(pinch, 1f), 0f)
            assertEquals(1f, meshTextureScale(pinch, 0f), 0f)
        }
    }

    @Test fun artworkRelaxationIsContinuousAtTheActualThirtyFpsCadence() {
        val motion = PlayerBackgroundMotion()
        motion.frame(0)
        var last = motion.relaxation
        for (tick in 1L..140L) {
            val playing = tick > 70
            if (playing || motion.moving) motion.frame(tick * 1_000 / 30 * 1_000_000, playing)
            val change = motion.relaxation - last
            assertTrue("tick $tick changed by $change", kotlin.math.abs(change) < .1f)
            assertTrue(if (playing) change <= 0f else change >= 0f)
            last = motion.relaxation
            if (tick == 70L) assertEquals(1f, last, 0f)
        }
        assertEquals(0f, last, 0f)
    }

    @Test fun meshCoastsToRestAndResumesWithoutReplayingThePause() {
        val motion = PlayerBackgroundMotion()
        motion.frame(0)
        val steps = (1L..60L).map { tick ->
            val before = motion.elapsedNanos
            if (motion.moving) motion.frame(tick * 40_000_000, playing = false)
            motion.elapsedNanos - before
        }
        assertTrue(steps.first() in 35_000_000L until 40_000_000L)
        assertTrue(steps.zipWithNext().all { (a, b) -> a >= b })
        assertFalse(motion.moving)
        val stopped = motion.elapsedNanos
        assertTrue(stopped in 445_000_000L..450_000_000L)
        motion.frame(30_000_000_000)
        assertEquals(stopped, motion.elapsedNanos)
        motion.frame(30_040_000_000)
        val first = motion.elapsedNanos - stopped
        assertTrue(first in 1L until 4_000_000L)
        motion.frame(30_080_000_000)
        assertTrue(motion.elapsedNanos - stopped > first * 2)
    }

    @Test fun frameCadenceDoesNotChangeMotionThroughAPauseReversal() {
        fun phase(step: Long): Long {
            val motion = PlayerBackgroundMotion()
            motion.frame(0)
            for (ms in step..900L step step) {
                motion.frame(ms * 1_000_000L, playing = ms > 600)
            }
            assertTrue(motion.moving)
            val phase = motion.elapsedNanos
            motion.resetFrameClock(playing = false)
            assertFalse(motion.moving)
            motion.frame(10_000_000_000L)
            assertEquals(phase, motion.elapsedNanos)
            return phase
        }
        val fine = phase(10)
        assertTrue(fine in 440_000_000L..510_000_000L)
        assertEquals(fine.toDouble(), phase(50).toDouble(), 50.0)
    }

    @Test fun drawerEdgeRampsOnlyAfterTheListMoves() {
        assertEquals(0f, moreSheetEdgeProgress(0, 48f))
        assertEquals(.5f, moreSheetEdgeProgress(24, 48f))
        assertEquals(1f, moreSheetEdgeProgress(100, 48f))
    }
    @Test fun sheetAndAlbumFadesComposeWithTheSameWeightsAsAnOpaqueBackgroundLayer() {
        for (sheet in listOf(0f, .36f, 1f)) {
            for (album in listOf(0f, .4f, 1f)) {
                val incoming = sheet * album
                val outgoing = meshUnderlayOpacity(sheet, incoming)
                assertEquals(sheet * (1f - album), outgoing * (1f - incoming), .000001f)
                assertEquals(1f - sheet, (1f - outgoing) * (1f - incoming), .000001f)
            }
        }
    }

    @Test fun preparedBackgroundReusesTheCurrentFrameAndReleasesBothLayers() {
        class Renderer : BackgroundRenderer {
            var releases = 0
            override fun discardLayer() { releases++ }
            override fun draw(canvas: android.graphics.Canvas, size: IntSize, nanos: Long, pinch: Float,
                opacity: Float, retainFrame: Boolean, relax: Float) = Unit
            override fun snapshotFade(
                current: BackgroundRenderer, currentWeight: Float, incoming: BackgroundRenderer?, incomingWeight: Float,
            ) = error("Unexpected interrupted fade")
        }
        val frames = BackgroundFrames()
        val first = Renderer()
        val second = Renderer()
        val third = Renderer()
        frames.install(first, false)
        frames.install(first, true)
        assertSame(first, frames.current)
        assertNull(frames.outgoing)
        assertEquals(0, first.releases)
        frames.install(second, false)
        assertNull(frames.outgoing)
        assertEquals(1, first.releases)
        frames.install(third, true)
        assertSame(second, frames.outgoing)
        frames.clear()
        frames.clear()
        assertNull(frames.current)
        assertNull(frames.outgoing)
        assertEquals(1, second.releases)
        assertEquals(1, third.releases)
    }

    @Test fun allWeightsParseWithNonEmptyInk() {
        for (glyph in Glyph.entries) {
            val nodes = PathParser().parsePathString(glyph.data).toNodes()
            assertTrue(glyph.name, nodes.first() is PathNode.MoveTo && nodes.last() == PathNode.Close)
            assertTrue(glyph.name, glyph.ink.isFinite && !glyph.ink.isEmpty)
            val points = nodes.mapNotNull {
                when (it) {
                    is PathNode.MoveTo -> Offset(it.x, it.y)
                    is PathNode.LineTo -> Offset(it.x, it.y)
                    is PathNode.CurveTo -> Offset(it.x3, it.y3)
                    else -> null
                }
            }
            assertTrue(glyph.name, points.maxOf { it.x } > points.minOf { it.x })
            assertTrue(glyph.name, points.maxOf { it.y } > points.minOf { it.y })
            assertTrue(glyph.name, points.all { glyph.ink.inflate(.01f).contains(it) })
        }
        assertEquals(3, Glyph.LyricsFill.data.count { it == 'M' })
        assertNotEquals(Glyph.Star.data, Glyph.StarFill.data)
    }

    @Test fun audioQualityVectorsKeepNativeGeometryAndPresentationMapping() {
        val expected = mapOf(
            AudioQualityVector.NowPlayingLossless to Triple(14f, 9f, 9),
            AudioQualityVector.NowPlayingDolbyAtmos to Triple(83f, 15f, 17),
            AudioQualityVector.NowPlayingDolbyAudio to Triple(78f, 15f, 19),
            AudioQualityVector.DisclosureLossless to Triple(85f, 52f, 9),
            AudioQualityVector.DisclosureDolby to Triple(85f, 52f, 2),
        )
        assertEquals(AudioQualityVector.entries.toSet(), expected.keys)
        for ((vector, size) in expected) {
            val (width, height, subpaths) = size
            assertEquals(width, vector.width.value, .001f)
            assertEquals(height, vector.height.value, .001f)
            assertEquals(width, vector.viewportWidth, .001f)
            assertEquals(height, vector.viewportHeight, .001f)
            assertEquals(PathFillType.EvenOdd, vector.fillType)
            val nodes = PathParser().parsePathString(vector.data).toNodes()
            assertTrue(vector.name, nodes.first() is PathNode.MoveTo && nodes.last() == PathNode.Close)
            assertEquals(vector.name, subpaths, nodes.count { it is PathNode.MoveTo })
        }

        assertEquals(AudioQualityVector.NowPlayingLossless, Variant.Lossless.progressAudioQualityVector())
        assertEquals(AudioQualityVector.NowPlayingLossless, Variant.HiResLossless.progressAudioQualityVector())
        assertEquals(AudioQualityVector.NowPlayingDolbyAtmos, Variant.DolbyAtmos.progressAudioQualityVector())
        assertEquals(AudioQualityVector.NowPlayingDolbyAudio, Variant.DolbyAudio.progressAudioQualityVector())
        assertEquals(AudioQualityVector.DisclosureLossless, Variant.Lossless.disclosureAudioQualityVector())
        assertEquals(AudioQualityVector.DisclosureLossless, Variant.HiResLossless.disclosureAudioQualityVector())
        assertEquals(AudioQualityVector.DisclosureDolby, Variant.DolbyAtmos.disclosureAudioQualityVector())
        assertEquals(AudioQualityVector.DisclosureDolby, Variant.DolbyAudio.disclosureAudioQualityVector())
    }

    @Test fun captureIsInvalidatedWhenArtworkOwnershipChanges() {
        val capture = PlayerSheetCaptures()
        val size = IntSize(350, 60)
        capture.markCaptured(size, false)
        assertTrue(capture.shouldCapture(size, true))
        capture.markCaptured(size, true)
        assertFalse(capture.shouldCapture(size, true))
        assertTrue(capture.shouldCapture(size, false))
    }

    @Test fun skipExchangesTwoVisibleTrianglesThroughThreeLayers() {
        val start = playerSkipFrame(0f)
        val overlap = playerSkipFrame(40f / 520f)
        val end = playerSkipFrame(1f)
        assertEquals(0f, start.entering.alpha, .001f)
        assertTrue(overlap.entering.alpha > 0f && overlap.moving.alpha > 0f && overlap.exiting.alpha > 0f)
        assertEquals(start.moving, end.entering)
        assertEquals(start.exiting, end.moving)
        assertEquals(0f, end.exiting.alpha, .001f)
    }

    @Test fun artworkTracksBothSlotsAndRigidDrag() {
        val host = Rect(10f, 20f, 410f, 820f)
        val mini = Rect(30f, 700f, 390f, 760f)
        val from = Rect(44f, 716f, 72f, 744f)
        val to = Rect(60f, 110f, 360f, 410f)
        fun frame(p: Float, y: Float = 0f) = playerArtworkRect(from, to, mini, host,
            PlayerSheetMotionFrame(playerContainerRect(mini, host, p).translate(0f, y), p))
        assertEquals(from, frame(0f))
        assertEquals(Rect(52f, 413f, 216f, 577f), frame(.5f))
        assertEquals(to, frame(1f))
        assertEquals(to.translate(0f, 140f), frame(1f, 140f))
        assertEquals(frame(.5f).translate(0f, -23f), frame(.5f, -23f))
    }

    @Test fun unconfirmedSeekWithAnAvailableClockTimesOutAfterOneSecond() {
        val seek = PendingSeek(60_000L to 240_000L, origin = 59_000L, started = 0L)
        fun remaining(position: Long, now: Long) = seek.remainingWaitMillis(position, 240_000L, false, true, now)
        assertEquals(900L, remaining(59_000L, 100L))
        assertEquals(1L, remaining(20_000L, 999L))
        assertEquals(0L, remaining(20_000L, 1000L))
        val landed = PendingSeek(60_000L to 240_000L, origin = 20_000L, started = 0L)
        assertEquals(0L, landed.remainingWaitMillis(60_200L, 240_000L, false, true, 200L))
    }

    @Test fun aNonzeroSeekWaitsForAUsableClockUpToTheBufferingDeadline() {
        val seek = PendingSeek(800L to 240_000L, origin = 60_000L, started = 0L)
        assertEquals(8_500L, seek.remainingWaitMillis(0L, 240_000L, false, true, 1_500L))
        assertEquals(1L, seek.remainingWaitMillis(800L, null, false, true, 9_999L))
        assertEquals(0L, seek.remainingWaitMillis(0L, null, true, false, 10_000L))

        val seekToStart = PendingSeek(0L to 240_000L, origin = 60_000L, started = 0L)
        assertEquals(0L, seekToStart.remainingWaitMillis(0L, 240_000L, false, true, 100L))
    }

    @Test fun replacementSeekDoesNotAcceptThePreviousTargetAsItsLanding() {
        val seek = PendingSeek(60_500L to 240_000L, origin = 20_000L, started = 0L, previousTarget = 60_000L)
        assertEquals(900L, seek.remainingWaitMillis(60_000L, 240_000L, false, true, 100L))
        assertEquals(0L, seek.remainingWaitMillis(60_500L, 240_000L, false, true, 200L))
    }

    @Test fun horizontalLockLeavesVerticalDragsAndTapsToTheSheet() {
        assertEquals(SliderAxis.Waiting, sliderAxis(Offset(5f, 6f), 8f))
        assertEquals(SliderAxis.Vertical, sliderAxis(Offset(9f, 15f), 8f))
        assertEquals(SliderAxis.Vertical, sliderAxis(Offset(8f, -8f), 8f))
        assertEquals(SliderAxis.Horizontal, sliderAxis(Offset(-10f, 6f), 8f))
        assertEquals(SliderAxis.Horizontal, sliderAxis(Offset(20f, -9f), 8f))
    }

    @Test fun rtlMirrorsBothRailsIncludingUnequalSpeakerInsets() {
        assertEquals(.25f, sliderFraction(75f, 100, 0f, 0f, true), .001f)
        assertEquals(.25f, sliderFraction(35f, 110, 15f, 15f, false), .001f)
        assertEquals(0f, sliderFraction(85f, 110, 25f, 35f, true), .001f)
        assertEquals(1f, sliderFraction(35f, 110, 25f, 35f, true), .001f)
        assertTrue(sliderFraction(12f, 110, 25f, 35f, true) > 1f)
    }

    @Test fun meshCapsBothAxesWithoutUpscaling() {
        assertEquals(IntSize(480, 800), meshWorkingSize(IntSize(480, 800)))
        assertEquals(IntSize(648, 1440), meshWorkingSize(IntSize(1080, 2400)))
        assertEquals(IntSize(960, 720), meshWorkingSize(IntSize(2048, 1536)))
        assertEquals(IntSize(720, 720), meshWorkingSize(IntSize(1600, 1600)))
        assertEquals(IntSize(1440, 360), meshWorkingSize(IntSize(2880, 720)))
    }
}
