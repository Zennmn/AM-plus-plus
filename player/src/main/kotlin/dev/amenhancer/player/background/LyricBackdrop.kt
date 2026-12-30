package dev.amenhancer.player.background

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asAndroidBitmap
import dev.amenhancer.player.LandscapeSurround
import dev.amenhancer.player.TabletArtwork
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Samples only the small software textures already prepared for the player.
 * Draw-time values are not Compose state: the background cannot wake a lyric row.
 */
internal class LyricBackdrop(size: Size, surround: LandscapeSurround?, tablet: TabletArtwork?) {
    private val width = size.width
    private val height = size.height
    private val panel = (tablet?.light?.split ?: surround?.still)?.asAndroidBitmap()
    private val panelWidth = tablet?.frame?.extent?.width?.toFloat() ?: width
    private val panelOffset = tablet?.frame?.let { it.anchor - it.split } ?: 0
    private var current: BackgroundTextures? = null
    private var outgoing: BackgroundTextures? = null
    private var incoming: BackgroundTextures? = null
    private var currentWeight = 1f
    private var incomingWeight = 0f
    private var mesh: PlayerMeshViewport? = null
    private var meshMode = false
    private var nanos = 0L
    private var detail = 0f
    private var textureScale = 1f
    private var contrast = 1f

    fun record(frames: BackgroundFrames, tier: BackgroundTier, viewport: PlayerMeshViewport?,
        time: Long, pinchMix: Float, fadeMix: Float, mixWeight: Float, relax: Float = 0f) {
        if (panel != null) return
        current = frames.current?.textures
        outgoing = frames.outgoing?.textures
        incoming = frames.incoming?.textures
        val fade = if (outgoing == null) 1f else fadeMix
        val mix = if (incoming == null) 0f else mixWeight
        currentWeight = fade * (1f - mix)
        incomingWeight = frames.incomingWeight(tier, fade, mix)
        mesh = viewport
        meshMode = tier == BackgroundTier.Mesh
        nanos = time
        detail = backgroundDetail(pinchMix, relax)
        textureScale = if (meshMode) meshTextureScale(pinchMix, relax) else (1f + .16f * pinchMix) * backgroundZoom(relax)
        contrast = if (meshMode) backgroundContrast(relax) else 1f
    }

    fun luminance(x: Float, y: Float): Float {
        if (width <= 0f || height <= 0f) return 0f
        if (panel != null) return panel.sample((x + panelOffset) / panelWidth, y / height)
        val image = current ?: return 0f
        val time = meshMotionSeconds(nanos, DefaultMeshFlowSpeed)
        val angle = meshArtworkOrbitAngle(time, PrimaryArtworkOrbitBaseSeconds)
        val c = cos(angle)
        val s = sin(angle)
        val u: Float
        val v: Float
        var edge = 1f
        if (meshMode) {
            // The primary orbit contributes about 82% of the mesh. Track its
            // actual distortion and mirrored texture rather than reading the GPU.
            val uv = mesh?.textureAt(x / width, y / height, meshCreasePhase(nanos, DefaultMeshFlowSpeed), detail) ?: run {
                val side = maxOf(width, height) * (1f + MeshRestOverscan)
                Offset(.5f + (x - width * .5f) / side, .5f + (y - height * .5f) / side)
            }
            val distance = hypot(uv.x - .5f, uv.y - .5f)
            val t = ((distance - .3f) / .5f).coerceIn(0f, 1f)
            edge = 1f - .4f * t * t * (3f - 2f * t)
            val dx = uv.x - .2f + (uv.x - .5f) * (textureScale - 1f)
            val dy = uv.y - .2f + (uv.y - .5f) * (textureScale - 1f)
            u = mirror(.5f + dx * c - dy * s)
            v = mirror(.5f + dx * s + dy * c)
        } else {
            // The older bitmap renderer rotates the canvas around the center.
            val side = hypot(width, height) * textureScale
            val dx = (x - width * .5f) / side
            val dy = (y - height * .5f) / side
            u = .5f + dx * c + dy * s
            v = .5f + dy * c - dx * s
        }
        var value = if (currentWeight > 0f) image.sample(u, v) * currentWeight else 0f
        if (incomingWeight > 0f) incoming?.let { value += it.sample(u, v) * incomingWeight }
        val oldWeight = 1f - currentWeight - incomingWeight
        if (oldWeight > 0f) outgoing?.let { value += it.sample(u, v) * oldWeight }
        if (!meshMode) return value
        val toned = value * contrast + .5f * (1f - contrast)
        // Estimate the mesh shader's bright-color rolloff from luminance for the local light probe.
        val highlight = ((toned - .53f) / .47f).coerceIn(0f, 1f)
        return toned * (1f - .13f * highlight * highlight * (3f - 2f * highlight)) * edge
    }

    private fun mirror(value: Float) = 1f - abs(1f - abs(value))

    private fun BackgroundTextures.sample(u: Float, v: Float): Float {
        if (detail >= 1f) return lyrics.sample(u, v)
        val base = regular.sample(u, v)
        return if (detail <= 0f) base else base + (lyrics.sample(u, v) - base) * detail
    }

    private fun Bitmap.sample(u: Float, v: Float): Float {
        val px = (u * width - .5f).coerceIn(0f, width - 1f)
        val py = (v * height - .5f).coerceIn(0f, height - 1f)
        val x = px.toInt()
        val y = py.toInt()
        fun luma(x: Int, y: Int): Float {
            val p = getPixel(x, y)
            return (.2126f * Color.red(p) + .7152f * Color.green(p) + .0722f * Color.blue(p)) *
                Color.alpha(p) / (255f * 255f)
        }
        fun row(y: Int): Float {
            val a = luma(x, y)
            return a + (luma(minOf(x + 1, width - 1), y) - a) * (px - x)
        }
        val a = row(y)
        return a + (row(minOf(y + 1, height - 1)) - a) * (py - y)
    }
}
