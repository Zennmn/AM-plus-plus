package dev.amenhancer.player

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.PorterDuff
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode as ComposeBlendMode
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.toIntSize
import dev.amenhancer.module.hook.TabletArtworkLayoutPolicy
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/** One coordinate system for the poster, texture and light, including the area under the bars. */
internal data class TabletArtFrame(
    val viewport: IntSize, val centered: Int, val split: Int, val top: Int, val width: Int,
    val height: Int, val visibleHeight: Int,
) {
    val anchor = maxOf(centered, split)
    val extent = IntSize(viewport.width + abs(centered - split), viewport.height)
    fun left(pane: Float) = (centered + (split - centered) * pane).roundToInt()
}

internal fun tabletArtFrame(
    chrome: StandalonePlayerChromeGeometry, portrait: Boolean, rtl: Boolean,
): TabletArtFrame? {
    val size = chrome.hostBounds.size.toIntSize()
    val bars = chrome.systemBars
    val cutout = chrome.cutout
    val left = maxOf(bars.left, cutout.left, 0)
    val top = maxOf(bars.top, cutout.top, 0)
    val w = size.width - left - maxOf(bars.right, cutout.right, 0)
    val h = size.height - top - maxOf(bars.bottom, cutout.bottom, 0)
    val column = TabletArtworkLayoutPolicy.songColumn(w, h) ?: return null
    // The tall movie is sized to the entire display, including the area behind
    // system bars. The inset progress track only anchors its leading edge.
    val width = if (portrait) minOf(w * .403f, size.height * .58f).roundToInt() else column.contentWidth
    val height = if (portrait) (width / PortraitArtworkRatio).roundToInt() else width
    val title = top + column.metadataTop
    // Keep the top lettering clear of the fixed handle, and leave real pixels
    // under the fade even on a near-square window.
    val handle = top + column.thumbCenterY
    val y = maxOf(size.height * .033f, handle - width * .066f, title - height * .94f).roundToInt()
    val fade = if (portrait) minOf(title, (size.height * .68f).roundToInt()) else title
    val split = if (rtl) w - column.contentLeft - width else column.contentLeft
    return TabletArtFrame(size, left + ((w - width) * .5f).roundToInt(), left + split, y,
        width, height, fade - y)
}

internal class TabletArtwork(
    val frame: TabletArtFrame, val pane: State<Float>, val light: TabletLight,
) {
    // Reuse the immutable chain across player updates. Each mounted image keeps
    // its own draw cache and layers, while pane motion only invalidates drawing.
    val imageModifier = Modifier.tabletImage(this)
}

@Composable
internal fun rememberTabletArtwork(
    chrome: StandalonePlayerChromeGeometry, pane: State<Float>, source: EditorialArtworkSource,
    image: Bitmap?, content: Rect, color: Int?,
): TabletArtwork? {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val frame = remember(chrome.hostBounds.size, chrome.cutout, chrome.systemBars, source.portrait, rtl) {
        tabletArtFrame(chrome, source.portrait, rtl)
    } ?: return null
    val live = Build.VERSION.SDK_INT >= 31 && LocalView.current.isHardwareAccelerated
    val base = color ?: Color.rgb(52, 52, 55)
    // Pane progress never enters the cache key. Keep the last field until a better poster arrives.
    val ready by key(frame, source.url, live) {
        produceState<TabletLight?>(null, image, content, base) {
            if (image != null) value = withContext(Dispatchers.Default) {
                tabletLight(frame, image.takeUnless { it.isRecycled }, content, base, live)
            }
        }
    }
    // First draw only: a 16-sample-wide software thumbnail avoids a bare grey rectangle
    // while the full field is prepared. Never synchronously read a hardware bitmap.
    val light = ready ?: remember(frame, image, content, base, live) {
        val still = image?.takeUnless { it.isRecycled || it.config == Bitmap.Config.HARDWARE }
        tabletLight(frame, still, content, base, live, preview = true)
    }
    return remember(frame, pane, light) { TabletArtwork(frame, pane, light) }
}

private const val EdgeWidth = 112
private const val Spill = 16

@RequiresApi(31)
private fun tabletEdgeEffect(size: IntSize): RenderEffect {
    // Union of two continuous ramps. The bottom loses detail earlier, at the song title.
    fun edges(horizontal: Boolean): Shader {
        val length = if (horizontal) size.width else size.height
        val start = (if (horizontal) .088f else .069f) * EdgeWidth
        val end = if (horizontal) start else .2f * EdgeWidth
        val mask = IntArray(length + 1) { i ->
            val inside = minOf((i - Spill - 1f) / (start - 1f),
                (length - i - Spill - 1f) / (end - 1f)).coerceIn(0f, 1f)
            Color.argb(1f - inside * inside * (3f - 2f * inside), 1f, 1f, 1f)
        }
        return LinearGradient(0f, 0f, if (horizontal) length.toFloat() else 0f,
            if (horizontal) 0f else length.toFloat(), mask, null, Shader.TileMode.CLAMP)
    }
    val mask = ComposeShader(edges(true), edges(false), PorterDuff.Mode.SRC_OVER)
    val blur = RenderEffect.createBlurEffect(2.35f, 2.35f, Shader.TileMode.CLAMP)
    val opaque = ColorMatrixColorFilter(ColorMatrix().apply { setScale(1f, 1f, 1f, 2f) })
    // Ignore the mask's RGB just as on phones, including when lyrics request an HDR window.
    return RenderEffect.createBlendModeEffect(RenderEffect.createColorFilterEffect(opaque, blur),
        RenderEffect.createShaderEffect(mask), BlendMode.DST_IN)
}

// Only extend the outermost 1% at the sides and top. Below the title use real
// pixels from the remaining video, so hair and lettering never stretch into lines.
private fun DrawScope.tabletEdges(source: GraphicsLayer, glow: GraphicsLayer, sample: IntSize, frame: TabletArtFrame) {
    val sx = EdgeWidth.toFloat() / frame.width
    val innerHeight = sample.height - 2 * Spill
    val sy = innerHeight.toFloat() / frame.visibleHeight
    // Tall artwork has enough real video below the title to draw the main
    // region and its lower spill in one pass. Only a short tail needs stretching.
    val tail = frame.height - frame.visibleHeight
    val stretchBottom = tail * sy < Spill
    val mainHeight = if (stretchBottom) innerHeight else innerHeight + Spill
    glow.record(size = sample) {
        for (j in -1..(if (stretchBottom) 1 else 0)) for (i in -1..1) {
            val x = if (i < 0) 0f else if (i == 0) Spill.toFloat() else (sample.width - Spill).toFloat()
            val y = if (j < 0) 0f else if (j == 0) Spill.toFloat() else (sample.height - Spill).toFloat()
            val dx = if (i == 0) sx else -Spill / (frame.width * .01f)
            val dy = when (j) {
                -1 -> -Spill / (frame.visibleHeight * .01f)
                1 -> Spill.toFloat() / tail
                else -> sy
            }
            val tx = if (i > 0) x - frame.width * dx else Spill.toFloat()
            val ty = if (j > 0) y - frame.visibleHeight * dy else Spill.toFloat()
            clipRect(x, y, x + (if (i == 0) EdgeWidth else Spill), y + (if (j == 0) mainHeight else Spill)) {
                translate(tx, ty) { scale(dx, dy, Offset.Zero) { drawLayer(source) } }
            }
        }
    }
    scale(1f / sx, 1f / sy, Offset.Zero) {
        translate(-Spill.toFloat(), -Spill.toFloat()) { drawLayer(glow) }
    }
}

private fun Modifier.tabletImage(art: TabletArtwork) = drawWithCache {
    val frame = art.frame
    val light = art.light
    val sample = IntSize(EdgeWidth + 2 * Spill, (frame.visibleHeight * EdgeWidth.toFloat() / frame.width).roundToInt() + 2 * Spill)
    val glow = if (light.live && Build.VERSION.SDK_INT >= 31) {
        obtainGraphicsLayer().apply {
            clip = true
            renderEffect = tabletEdgeEffect(sample).asComposeRenderEffect()
        }
    } else null
    val source = glow?.let { obtainGraphicsLayer().apply { clip = true } }
    val blend = obtainGraphicsLayer().apply { compositingStrategy = CompositingStrategy.Offscreen }
    val picture = IntSize(frame.width, frame.height)
    onDrawWithContent {
        val progress = art.pane.value
        val left = frame.left(progress)
        translate(left.toFloat(), frame.top.toFloat()) {
            if (glow != null && source != null && drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                source.record(size = picture) { this@onDrawWithContent.drawContent() }
                clipRect(0f, 0f, frame.width.toFloat(), frame.visibleHeight.toFloat()) { drawLayer(source) }
                tabletEdges(source, glow, sample, frame)
            } else {
                clipRect(0f, 0f, frame.width.toFloat(), frame.visibleHeight.toFloat()) {
                    this@onDrawWithContent.drawContent()
                }
            }
        }
        val offset = IntOffset(left - frame.anchor, 0)
        if (progress == 0f || progress == 1f) {
            drawImage(if (progress == 0f) light.centered else light.split, dstOffset = offset, dstSize = frame.extent)
        } else {
            // Add premultiplied endpoints at cache resolution. Source-over would darken
            // the partially transparent edges twice while the column is moving.
            val small = IntSize(light.centered.width, light.centered.height)
            blend.record(size = small) {
                drawImage(light.centered, alpha = 1f - progress)
                drawImage(light.split, alpha = progress, blendMode = ComposeBlendMode.Plus)
            }
            translate(offset.x.toFloat()) {
                scale(frame.extent.width.toFloat() / small.width, size.height / small.height, Offset.Zero) { drawLayer(blend) }
            }
        }
    }
}.layout { measurable, constraints ->
    val child = measurable.measure(Constraints.fixed(art.frame.width, art.frame.height))
    layout(constraints.maxWidth, constraints.maxHeight) { child.place(0, 0) }
}.graphicsLayer()
