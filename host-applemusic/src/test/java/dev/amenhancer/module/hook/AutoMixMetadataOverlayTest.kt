package dev.amenhancer.module.hook

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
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
    @Test fun `quality binding preserves a native text update and click across restoration`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val row = FrameLayout(activity)
        val pill = FrameLayout(activity)
        val icon = ImageView(activity)
        val label = TextView(activity).apply { text = "Lossless" }
        row.addView(pill)
        row.addView(icon)
        pill.addView(label)
        activity.setContentView(row)
        var clicked = false
        pill.setOnClickListener { clicked = true }
        pill.alpha = .8f
        icon.alpha = .6f
        val overlay = AutoMixQualityOverlay(row, pill, label, icon)
        overlay.update(0)
        assertEquals(0f, pill.alpha, 0f)
        label.text = "Hi-Res Lossless"
        pill.alpha = .9f
        overlay.update(800)
        assertTrue(pill.performClick())
        assertTrue(clicked)
        overlay.close()
        assertEquals("Hi-Res Lossless", label.text.toString())
        assertEquals(.9f, pill.alpha, 0f)
        assertEquals(.6f, icon.alpha, 0f)
    }

    @Test fun `quality sweep moves highlight from left to right`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val row = FrameLayout(activity)
        val pill = FrameLayout(activity)
        val icon = ImageView(activity)
        val label = TextView(activity).apply {
            text = "Lossless"
            textSize = 18f
            setTextColor(Color.argb(140, 255, 255, 255))
        }
        row.addView(pill)
        row.addView(icon)
        pill.addView(label)
        activity.setContentView(row)
        row.layout(0, 0, 240, 64)
        val overlay = AutoMixQualityOverlay(row, pill, label, icon)
        fun halfAlpha(elapsedMs: Long, xRange: IntRange): Int {
            overlay.update(elapsedMs)
            val canvasBitmap = Bitmap.createBitmap(240, 64, Bitmap.Config.ARGB_8888)
            overlay.draw(Canvas(canvasBitmap))
            var maxAlpha = 0
            for (y in 0 until 64) for (x in xRange) {
                val a = Color.alpha(canvasBitmap.getPixel(x, y))
                if (a > maxAlpha) maxAlpha = a
            }
            return maxAlpha
        }
        val earlyLeft = halfAlpha(600, 60 until 120)
        val earlyRight = halfAlpha(600, 120 until 180)
        val lateLeft = halfAlpha(1_150, 60 until 120)
        val lateRight = halfAlpha(1_150, 120 until 180)
        assertTrue(earlyLeft > earlyRight + 20)
        assertTrue(lateRight > lateLeft + 20)
        overlay.close()
    }

    @Test fun `software cover holds at handoff then blends inside the round native outline`() {
        val (card, image, video) = card()
        val overlay = AutoMixCoverOverlay(card, image, video)
        assertTrue(overlay.update(null, 500))
        image.setImageBitmap(bitmap(Color.BLUE))
        assertTrue(overlay.update(1_000, 1_000))
        val rendered = bitmap(Color.BLUE)
        overlay.draw(Canvas(rendered))
        assertEquals(Color.RED, rendered.getPixel(32, 32))
        assertEquals(Color.BLUE, rendered.getPixel(0, 0))
        assertTrue(overlay.update(1_000, 2_050))
        overlay.draw(Canvas(rendered.apply { eraseColor(Color.BLUE) }))
        val center = rendered.getPixel(32, 32)
        assertTrue(Color.red(center) in 126..129 && Color.blue(center) in 126..129)
        assertFalse(overlay.update(1_000, 2_700))
        overlay.close()
    }

    @Test fun `equal artwork and active video yield the native card`() {
        val (card, image, video) = card()
        val equal = AutoMixCoverOverlay(card, image, video)
        assertTrue(equal.update(null, 0))
        image.setImageBitmap(bitmap(Color.RED))
        assertFalse(equal.update(1_000, 1_000))
        equal.close()
        val motion = AutoMixCoverOverlay(card, image, video)
        assertTrue(motion.update(null, 0))
        video.alpha = 1f
        assertFalse(motion.update(1_000, 1_000))
        motion.close()
    }

    @Test fun `AGSL dissolve curve compiles and records`() {
        // Robolectric's Skia rejects child shader .eval(), so feed the same curve synthetic pixels.
        val cover = RuntimeShader("""
            $AUTO_MIX_COVER_CURVE
            half4 main(float2 xy) {
                return dissolve(xy.x < 32.0 ? half4(0.02, 0.02, 0.02, 1.0) : half4(0.9, 0.9, 0.9, 1.0));
            }
        """.trimIndent())
        cover.setFloatUniform("curve", .35f, .25f, .9f, .04f)
        val node = RenderNode("cover curve").apply { setPosition(0, 0, 64, 64) }
        node.beginRecording().drawRect(0f, 0f, 64f, 64f, Paint().apply { shader = cover })
        node.endRecording()
        assertTrue(node.hasDisplayList())
    }

    private fun card(): Triple<FrameLayout, ImageView, TextureView> {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val card = FrameLayout(activity).apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, 64, 64, 12f)
            }
        }
        val video = TextureView(activity).apply { alpha = 0f }
        val image = ImageView(activity).apply { setImageBitmap(bitmap(Color.RED)) }
        card.addView(video, FrameLayout.LayoutParams(64, 64))
        card.addView(image, FrameLayout.LayoutParams(64, 64))
        activity.setContentView(card)
        card.layout(0, 0, 64, 64)
        return Triple(card, image, video)
    }

    private fun bitmap(color: Int) = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
}
