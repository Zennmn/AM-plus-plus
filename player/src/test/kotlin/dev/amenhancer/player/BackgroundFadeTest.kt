package dev.amenhancer.player

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.compose.ui.unit.IntSize
import dev.amenhancer.player.background.AlbumTextureProcessor
import dev.amenhancer.player.background.BackgroundFrames
import dev.amenhancer.player.background.BackgroundTextures
import dev.amenhancer.player.background.BackgroundTier
import dev.amenhancer.player.background.BitmapBackground
import dev.amenhancer.player.background.MeshGradientRenderer
import dev.amenhancer.player.background.PlayerMeshGeometry
import dev.amenhancer.player.background.backgroundTier
import dev.amenhancer.player.background.drawBackgroundFrame
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, shadows = [SnapshotRuntimeShaderShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackgroundFadeTest {
    @Test fun meshSnapshotsBothTextureVariantsWithoutDrawingTheShader() {
        val frames = BackgroundFrames()
        val old = mesh(Color.RED, Color.TRANSPARENT)
        val current = mesh(Color.BLUE, Color.RED)
        val follow = mesh(Color.GREEN, Color.BLUE)
        frames.install(old, false)
        frames.install(current, true)
        frames.stage(follow)
        current.setAutoMix(follow, .25f)
        frames.recordFade(BackgroundTier.Mesh, .5f, .25f)

        frames.install(mesh(Color.WHITE, Color.WHITE), true)
        val first = (frames.outgoing as MeshGradientRenderer).textures
        assertColor(Color.rgb(128, 32, 96), first.regular.getPixel(0, 0))
        assertColor(Color.argb(128, 191, 0, 64), first.lyrics.getPixel(0, 0))
        assertEquals(AlbumTextureProcessor.Side, first.regular.width)
        assertEquals(AlbumTextureProcessor.Side, first.lyrics.height)
        assertFalse(first.regular.isMutable)
        assertFalse(first.lyrics.isMutable)

        frames.recordFade(BackgroundTier.Mesh, .75f, 0f)
        frames.install(mesh(Color.BLACK, Color.BLACK), true)
        val second = (frames.outgoing as MeshGradientRenderer).textures
        assertColor(Color.rgb(223, 199, 215), second.regular.getPixel(0, 0))
        frames.clear()
        assertNull(frames.current)
        assertNull(frames.outgoing)
        assertNull(frames.incoming)
        assertEquals(Color.RED, old.textures.regular.getPixel(0, 0))
        assertEquals(Color.GREEN, follow.textures.regular.getPixel(0, 0))
        assertColor(Color.rgb(128, 32, 96), first.regular.getPixel(0, 0))
    }

    @Test fun blurSnapshotIncludesTheFollowDeckOnceAndPreservesBothTextureVariants() {
        val frames = BackgroundFrames()
        val size = IntSize(128, 192)
        val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val tier = backgroundTier(31)
        fun draw(fade: Float): Int {
            bitmap.eraseColor(Color.BLACK)
            drawBackgroundFrame(frames, tier, canvas, size, 100L, 0f, fade, 1f, false, .25f) {}
            return bitmap.getPixel(size.width / 2, size.height / 2)
        }
        frames.install(BitmapBackground(textures(Color.RED, Color.BLUE)), false)
        frames.install(BitmapBackground(textures(Color.BLUE, Color.GREEN)), true)
        frames.stage(BitmapBackground(textures(Color.GREEN, Color.RED)))
        val first = draw(.5f)
        frames.install(BitmapBackground(textures(Color.WHITE, Color.WHITE)), true)
        val snapshot = (frames.outgoing as BitmapBackground).textures
        assertColor(Color.rgb(96, 64, 96), snapshot.regular.getPixel(0, 0))
        assertColor(Color.rgb(64, 96, 96), snapshot.lyrics.getPixel(0, 0))
        assertColor(first, draw(0f))

        val second = draw(.5f)
        frames.install(BitmapBackground(textures(Color.BLACK, Color.BLACK)), true)
        assertColor(second, draw(0f))
        frames.finishFade()
        assertNull(frames.outgoing)
        frames.clear()
    }

    private fun mesh(regular: Int, lyrics: Int) =
        MeshGradientRenderer(textures(regular, lyrics), PlayerMeshGeometry(subdivision = 50))

    private fun textures(regular: Int, lyrics: Int): BackgroundTextures {
        val side = AlbumTextureProcessor.Side
        fun bitmap(color: Int) =
            Bitmap.createBitmap(IntArray(side * side) { color }, side, side, Bitmap.Config.ARGB_8888)
        return BackgroundTextures(bitmap(regular), bitmap(lyrics))
    }

    private fun assertColor(expected: Int, actual: Int) {
        for (channel in listOf(Color::alpha, Color::red, Color::green, Color::blue)) {
            assertEquals(channel(expected).toFloat(), channel(actual).toFloat(), 2f)
        }
    }
}

// Robolectric's desktop shader compiler does not support Android's child-shader syntax.
@Implements(RuntimeShader::class)
@Suppress("UNUSED_PARAMETER")
class SnapshotRuntimeShaderShadow {
    @Implementation protected fun __constructor__(source: String) = Unit
    @Implementation protected fun setInputShader(name: String, input: Shader) = Unit
    @Implementation protected fun setFloatUniform(name: String, x: Float, y: Float) = Unit
    @Implementation protected fun setFloatUniform(name: String, value: Float) {
        check(name != "textureMix") { "A source snapshot must not draw the mesh" }
    }
}
