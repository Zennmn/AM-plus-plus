package dev.amenhancer.module.hook

import android.app.Activity
import android.os.Handler
import android.os.Looper
import dev.amenhancer.module.automix.AutoMixProgressMorph.Phase
import dev.amenhancer.module.automix.AutoMixProgressMorph.Stamp
import org.robolectric.Shadows.shadowOf
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AutoMixMetadataOverlayTest {
    private fun visualSamples() = Handler(Looper.getMainLooper()).let { main -> AutoMixVisualSamples { main.post(it) } }

    @Test fun standaloneReceivesOrderedSamplesWithoutNativeViewsAndStopsOnRelease() {
        val samples = visualSamples()
        val coordinator = View(Robolectric.buildActivity(Activity::class.java).setup().get()).apply { alpha = 0f }
        val received = mutableListOf<AutoMixVisualSample>()
        val active = AutoMixVisualSample(Stamp(1, Phase.Active, 100), leadId = 2, followId = 9)
        samples.publish(active)
        samples.observe(coordinator) { received += it }
        assertEquals(active, received.single())
        fun publish(sample: AutoMixVisualSample) {
            samples.publish(sample)
            shadowOf(Looper.getMainLooper()).idle()
        }
        val next = active.copy(stamp = Stamp(1, Phase.Active, 140), progress = .48f)
        publish(next)
        publish(active)
        assertEquals(next, received.last())
        val handoff = next.copy(stamp = Stamp(1, Phase.HandedOff, 180), handoffMs = 180)
        publish(handoff)
        publish(next.copy(stamp = Stamp(1, Phase.Active, 190)))
        assertEquals(handoff, received.last())
        for ((index, phase) in listOf(Phase.Abort, Phase.Complete).withIndex()) {
            val id = 2L + index
            publish(active.copy(stamp = Stamp(id, Phase.Active, 200)))
            publish(AutoMixVisualSample(Stamp(id, phase, 250)))
            publish(active.copy(stamp = Stamp(id, Phase.HandedOff, 300)))
            assertEquals(phase, received.last().stamp.phase)
        }
        samples.observe(coordinator, null)
        val count = received.size
        publish(active.copy(stamp = Stamp(10, Phase.Active, 400)))
        assertEquals(count, received.size)
    }

    @Test fun sharedCoverWaitsForDeliveryAndOnlyReleasesPrivatePixels() {
        val layer = AutoMixCoverLayer()
        val old = Bitmap.createBitmap(1024, 1024, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val next = bitmap(Color.BLUE)
        val output = bitmap(Color.BLUE)
        assertTrue(layer.update(old, null, 50))
        old.eraseColor(Color.GREEN)
        assertTrue(layer.update(null, 100, 650))
        assertTrue(layer.showing)
        assertFalse(layer.ready)
        assertTrue(layer.update(next, 100, 700))
        layer.draw(Canvas(output), 0f, 0f, 64f, 64f, 0f)
        assertEquals(Color.RED, output.getPixel(32, 32))
        assertTrue(layer.update(next, 100, 1999))
        assertFalse(layer.update(next, 100, 2000))
        layer.close()
        layer.close()
        assertFalse(layer.showing)
        assertFalse(old.isRecycled)
        assertFalse(next.isRecycled)
        assertFalse(layer.update(next, 100, 701))
    }

    @Test fun dissolveUsesTheOutgoingContentRectAtEveryCardSize() {
        val source = bitmap(Color.BLACK)
        Canvas(source).drawRect(8f, 0f, 56f, 64f, android.graphics.Paint().apply { color = Color.RED })
        val layer = AutoMixCoverLayer()
        layer.update(source, null, 0, android.graphics.RectF(.125f, 0f, .875f, 1f))
        assertTrue(layer.update(bitmap(Color.BLUE), 10, 20))
        for (width in listOf(48, 56, 64)) {
            val target = bitmap(Color.BLUE)
            layer.draw(Canvas(target), 0f, 0f, width.toFloat(), 64f, 0f)
            assertEquals(Color.RED, target.getPixel(1, 32))
            assertEquals(Color.RED, target.getPixel(width - 2, 32))
        }
        // Toggle the crop while the outgoing picture is held at a constant card size.
        val target = bitmap(Color.BLUE)
        val incoming = bitmap(Color.BLUE)
        for (trim in listOf(false, true)) {
            val inset = if (trim) .125f else 0f
            assertTrue(layer.update(incoming, 10, 30, android.graphics.RectF(inset, 0f, 1f - inset, 1f)))
            layer.draw(Canvas(target), 0f, 0f, 64f, 64f, 0f)
            assertEquals(if (trim) Color.RED else Color.BLACK, target.getPixel(1, 32))
        }
        layer.close()
    }

    @Test fun scaledSameArtAndTimedOutIncomingRetireWithoutRecycling() {
        val old = bitmap(Color.RED)
        val similar = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(254, 1, 0)) }
        for (incoming in listOf(similar, null)) {
            val layer = AutoMixCoverLayer()
            layer.update(old, null, 0)
            assertFalse(layer.update(incoming, 100, if (incoming == null) 1800 else 150))
            layer.close()
        }
        assertFalse(old.isRecycled)
        assertFalse(similar.isRecycled)
    }

    private fun bitmap(color: Int) = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
}
