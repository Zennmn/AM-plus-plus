package dev.amenhancer.player

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.RuntimeXfermode
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toAndroidRectF
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.toIntSize
import androidx.core.graphics.ColorUtils.blendARGB
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// A 932 × 430 window shows a 360 × 480 poster at (58, 0). Only the bottom is cropped.
internal fun landscapeArtworkBounds(size: IntSize): IntRect {
    val width = minOf(size.height * .84f, size.width * .42f,
        maxOf(size.width * .38625f, size.height * PortraitArtworkRatio)).roundToInt().coerceAtLeast(1)
    val left = (size.width * .255f - width * .5f).roundToInt()
    return IntRect(left, 0, left + width, maxOf(size.height, (width / PortraitArtworkRatio).roundToInt()))
}

private const val SampleWidth = 48
private const val SampleHeight = 64
private const val SurroundWidth = 384
private const val SurroundHeight = 112
private const val Feather = .065f
private const val ShadeReach = .112f

internal class LandscapeSurround(val still: ImageBitmap, val moving: ImageBitmap)

// Read the poster once, off the UI thread. No video pixels are ever copied back to the CPU.
internal fun landscapeSurround(image: Bitmap, content: Rect, viewport: IntSize, rtl: Boolean): LandscapeSurround {
    val frame = landscapeArtworkBounds(viewport)
    // Resolve fine patterns before averaging them across the large background.
    val crop = Bitmap.createBitmap(SampleWidth * 4, SampleHeight * 4, Bitmap.Config.ARGB_8888)
    val source = if (image.config == Bitmap.Config.HARDWARE) {
        Bitmap.createScaledBitmap(image, crop.width, crop.height, true).copy(Bitmap.Config.ARGB_8888, false)
    } else image
    val destination = artworkDestination(Size(image.width.toFloat(), image.height.toFloat()), content,
        Size(frame.width.toFloat(), frame.height.toFloat()))
    Canvas(crop).apply {
        scale(crop.width.toFloat() / frame.width, crop.height.toFloat() / frame.height)
        drawBitmap(source, null, destination.toAndroidRectF(), Paint(Paint.FILTER_BITMAP_FLAG))
    }
    val half = Bitmap.createScaledBitmap(crop, SampleWidth * 2, SampleHeight * 2, true)
    val thumbnail = Bitmap.createScaledBitmap(half, SampleWidth, SampleHeight, true)
    val pixels = IntArray(SampleWidth * SampleHeight)
    thumbnail.getPixels(pixels, 0, SampleWidth, 0, 0, SampleWidth, SampleHeight)

    // Generate one continuous light field. As the distance from the picture grows,
    // widen the sampling kernel instead of switching between preset blur levels.
    val luminance = pixels.sumOf { brightness(it).toDouble() }.toFloat() / pixels.size
    val exposure = smooth((luminance - 78f) / 52f)
    val level = luminance.coerceAtLeast(1f)
    val gain = (50f / level).coerceIn(.26f, .7f)
    // Keep the lighter tones of pastel posters, tapering back to the original
    // exposure for near-white artwork so the controls still stand out.
    val bright = smooth((luminance - 140f) / 52f)
    val white = smooth((luminance - 217f) / 38f)
    val lift = (80f / level - gain) * bright * (1f - white)
    // One exposure curve across the picture, live edge and cached background.
    val shadeStart = -ShadeReach * exposure
    val shadeSpan = .135f + .047f * exposure - shadeStart
    val still = IntArray(SurroundWidth * SurroundHeight)
    val moving = IntArray(still.size)
    val rows = FloatArray(SampleHeight * 3)
    val weights = FloatArray(SampleWidth)
    val border = frame.width * Feather
    for (column in 0 until SurroundWidth) {
        val x = (column + .5f) / SurroundWidth * viewport.width
        val leading = x < frame.left + border
        val distance = if (leading) frame.left - x else x - frame.right
        val t = distance / viewport.width
        if (distance <= -border && (leading || t <= shadeStart)) continue

        val d = t.coerceAtLeast(0f)
        val falloff = if (leading) .037f else .096f
        val spread = d * d / (d * d + falloff * falloff)
        val sweep = if (leading) 0f else smooth((d - .095f) / .47f)
        val radius = .035f + .34f * spread
        val center = maxOf(-distance / frame.width, .012f)
        val fade = if (leading) 0f else smooth((t - shadeStart) / shadeSpan)
        // Pull white edges away from the first letters, leaving both ends of the fade intact.
        val highlight = .5f * bright * fade * (1f - fade)
        val feather = smooth((distance + border) / (.84f * border))
        val outside = smooth(distance / (frame.width * .133f))

        // Separable filtering: each column shares its horizontal weights across all rows.
        var sum = 0f
        for (i in weights.indices) {
            val xSample = (i + .5f) / SampleWidth
            val u = (xSample - center) / radius
            val v = (xSample - .48f) / .43f
            val local = (1f - u * u).coerceAtLeast(0f)
            val ambient = (1f - v * v).coerceAtLeast(0f)
            val weight = local * local * (1f - sweep) + ambient * ambient * (.33f * sweep)
            weights[if (leading != rtl) i else SampleWidth - 1 - i] = weight
            sum += weight
        }
        for (row in 0 until SampleHeight) {
            var r = 0f
            var g = 0f
            var b = 0f
            for (i in weights.indices) {
                val pixel = pixels[row * SampleWidth + i]
                r += Color.red(pixel) * weights[i]
                g += Color.green(pixel) * weights[i]
                b += Color.blue(pixel) * weights[i]
            }
            rows[3 * row] = r / sum
            rows[3 * row + 1] = g / sum
            rows[3 * row + 2] = b / sum
        }
        val height = .038f + .63f * spread
        val out = if (rtl) SurroundWidth - 1 - column else column
        for (row in 0 until SurroundHeight) {
            val y = (row + .5f) / SurroundHeight * viewport.height / frame.height
            var r = 0f
            var g = 0f
            var b = 0f
            var total = 0f
            for (i in 0 until SampleHeight) {
                val v = ((i + .5f) / SampleHeight - y) / height
                val k = 1f - v * v
                if (k <= 0f) continue
                val w = k * k
                r += rows[3 * i] * w
                g += rows[3 * i + 1] * w
                b += rows[3 * i + 2] * w
                total += w
            }
            val intensity = (.2126f * r + .7152f * g + .0722f * b) / total
            val shade = fade + highlight * smooth((intensity - 190f) / 65f)
            val panelGain = gain + lift * shade * shade * shade
            val panel = panelGain * (.99f + .1f * exposure + (1f - exposure) * (y - .33f) * .38f * sweep)
            val transmission = 1f - shade * (1f - minOf(panel, 106f / intensity.coerceAtLeast(1f)))
            // Source-over must produce transmission * mix(picture, field, amount).
            // Bake it once so there is no separate darkening pass ending at the seam.
            // Stagger rounding across rows to avoid visible 8-bit steps on flat skies.
            val bias = ((column * 37 + row * 73) and 127) / 128f
            fun pixel(amount: Float): Int {
                val alpha = (1f - transmission) + transmission * amount
                val a = (alpha * 255f + bias).toInt()
                if (a == 0) return 0
                // Round in premultiplied space, then supply straight ARGB to createBitmap.
                val scale = transmission * amount / total
                val unpremultiply = 255f / a
                fun channel(value: Float): Int {
                    val premultiplied = minOf(a, (value * scale + bias).toInt())
                    return (premultiplied * unpremultiply).roundToInt()
                }
                return Color.argb(a, channel(r), channel(g), channel(b))
            }
            val index = row * SurroundWidth + out
            still[index] = pixel(feather)
            moving[index] = if (outside == feather) still[index] else pixel(outside)
        }
    }
    fun texture(data: IntArray) = Bitmap.createBitmap(data, SurroundWidth, SurroundHeight, Bitmap.Config.ARGB_8888)
        .apply { prepareToDraw() }.asImageBitmap()
    return LandscapeSurround(texture(still), texture(moving))
}

private fun brightness(color: Int) = .2126f * Color.red(color) + .7152f * Color.green(color) + .0722f * Color.blue(color)

private fun smooth(value: Float): Float {
    val t = value.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

@Composable
internal fun rememberLandscapeSurround(
    track: EditorialArtworkSource, image: Bitmap?, content: Rect, size: Size,
): LandscapeSurround? {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val viewport = size.toIntSize()
    val surround by key(track, viewport, rtl) {
        produceState<LandscapeSurround?>(null, image, content) {
            if (image == null) return@produceState
            value = withContext(Dispatchers.Default) {
                if (image.isRecycled) return@withContext null
                landscapeSurround(image, content, viewport, rtl)
            }
        }
    }
    return surround
}

// Both edges fit in one small texture. Blur only this texture, never the full-size video.
private val LightSize = IntSize(48, 184)
private const val OuterSamples = 15f
private const val EdgeSpan = .24f

// The cached surround and the original blur were authored in sRGB. In a linear
// window, filtering the same samples directly gives bright pixels more weight.
private const val LandscapeSrgb = """
    half3 encoded(half3 color) {
        half3 l = max(toLinearSrgb(color), half3(0.0));
        return mix(l * 12.92, 1.055 * pow(l, half3(1.0 / 2.4)) - 0.055,
                   step(half3(0.0031308), l));
    }
    half4 artwork(half4 c) {
        return c.a == 0.0 ? half4(0.0) : half4(encoded(c.rgb / c.a) * c.a, c.a);
    }
"""

internal const val LandscapeEdgeBlend = LandscapeSrgb + """
    half4 blendEdge(half4 edge, half4 dst) {
        if (edge.a == 0.0) return dst;
        if (edge.a < 1.0) edge += artwork(dst) * (1.0 - edge.a);
        half3 c = edge.rgb / edge.a;
        half3 l = mix(c / 12.92, pow((c + 0.055) / 1.055, half3(2.4)),
                      step(half3(0.04045), c));
        return half4(fromLinearSrgb(l) * edge.a, edge.a);
    }
"""

@RequiresApi(36)
private object HdrArtworkEdge {
    val input = RenderEffect.createRuntimeShaderEffect(RuntimeShader(LandscapeSrgb + """
        uniform shader content;
        half4 main(float2 p) { return artwork(content.eval(p)); }
    """), "content")

    val restore = Paint().apply {
        xfermode = RuntimeXfermode(LandscapeEdgeBlend + "half4 main(half4 s, half4 d) { return blendEdge(s, d); }")
    }

    // The small cached panel already contains premultiplied sRGB. Sample its
    // bytes directly instead of converting every pixel to the window and back.
    fun field(image: ImageBitmap, viewport: IntSize): Paint {
        val pixels = BitmapShader(image.asAndroidBitmap(), Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        pixels.filterMode = BitmapShader.FILTER_MODE_LINEAR
        val panel = RuntimeShader("""
            uniform shader pixels;
            uniform float2 scale;
            half4 main(float2 p) { return pixels.eval(p * scale); }
        """)
        panel.setInputBuffer("pixels", pixels)
        panel.setFloatUniform("scale", image.width.toFloat() / viewport.width, image.height.toFloat() / viewport.height)
        return Paint(0).apply { shader = panel }
    }
}

@RequiresApi(31)
private fun edgeLightEffect(input: RenderEffect?): RenderEffect {
    // Blur stays fully opaque through the physical edge. The single field above
    // controls the entire falloff outside it, including the backing behind the text.
    val mask = LinearGradient(0f, 0f, LightSize.width.toFloat(), 0f, IntArray(LightSize.width + 1) { i ->
        val inset = (minOf(i, LightSize.width - i) - OuterSamples) * EdgeSpan / (LightSize.width / 2)
        val fade = 1f - smooth((inset - .004f) / .072f)
        Color.argb(fade, 1f, 1f, 1f)
    }, null, Shader.TileMode.CLAMP)
    val blur = if (input != null) {
        RenderEffect.createBlurEffect(1.95f, 4.1f, input, Shader.TileMode.CLAMP)
    } else RenderEffect.createBlurEffect(1.95f, 4.1f, Shader.TileMode.CLAMP)
    // An opaque source can still lose alpha at the edge of a filtered RenderNode.
    val opaque = ColorMatrixColorFilter(ColorMatrix().apply { setScale(1f, 1f, 1f, 2f) })
    // In an HDR window SDR white can be below 1. Only the mask's alpha should affect the video.
    return RenderEffect.createBlendModeEffect(RenderEffect.createColorFilterEffect(opaque, blur),
        RenderEffect.createShaderEffect(mask), BlendMode.DST_IN)
}

private fun DrawScope.recordEdgeLight(source: GraphicsLayer, light: GraphicsLayer, left: Float, width: Int) {
    val right = left + width
    val half = LightSize.width * .5f
    val span = width * EdgeSpan
    val sx = half / span
    val sy = LightSize.height / size.height
    light.record(size = LightSize) {
        // Keep the inner samples registered with the original picture. Only the
        // extension outside the video borrows the last few pixels at each side.
        fun strip(from: Float, to: Float, origin: Float, edge: Float, factor: Float) {
            clipRect(left = from, right = to) {
                translate(left = origin) {
                    scale(factor, sy, Offset.Zero) { translate(left = -edge) { drawLayer(source) } }
                }
            }
        }
        val tail = LightSize.width - OuterSamples
        val extend = -OuterSamples / (width * .008f)
        strip(0f, OuterSamples, OuterSamples, left, extend)
        strip(OuterSamples, half, OuterSamples, left, sx)
        strip(half, tail, tail, right, sx)
        strip(tail, half * 2, tail, right, extend)
    }
}

// The poster and live TextureView use the same crop throughout the handoff.
internal fun Modifier.landscapeImage(
    surround: LandscapeSurround?, color: Int?, video: Boolean = false, hdr: Boolean = false,
) = drawWithCache {
    if (size.isEmpty()) return@drawWithCache onDrawWithContent { }
    val viewport = size.toIntSize()
    val bounds = landscapeArtworkBounds(viewport)
    val rtl = layoutDirection == LayoutDirection.Rtl
    val left = if (rtl) viewport.width - bounds.right else bounds.left
    if (surround == null) {
        val base = ComposeColor(color ?: Color.BLACK).copy(alpha = 1f)
        val side = blendARGB(Color.BLACK, color ?: Color.BLACK, .38f)
        val fade = Feather * bounds.width / viewport.width
        val start = bounds.left.toFloat() / viewport.width
        val end = bounds.right.toFloat() / viewport.width
        val fallback = Brush.horizontalGradient(0f to base, start to base, start + fade to base.copy(alpha = 0f),
            end - fade to base.copy(alpha = 0f), end to base, .62f to ComposeColor(side),
            startX = if (rtl) size.width else 0f, endX = if (rtl) 0f else size.width)
        return@drawWithCache onDrawWithContent {
            drawContent()
            drawRect(fallback)
        }
    }

    val field = if (hdr && Build.VERSION.SDK_INT >= 36) {
        HdrArtworkEdge.field(if (video) surround.moving else surround.still, viewport)
    } else null
    val light = if (video && Build.VERSION.SDK_INT >= 31) {
        obtainGraphicsLayer().apply {
            clip = true
            val input = if (field != null && Build.VERSION.SDK_INT >= 36) HdrArtworkEdge.input else null
            renderEffect = edgeLightEffect(input).asComposeRenderEffect()
        }
    } else null
    val source = if (light != null) obtainGraphicsLayer() else null
    val span = bounds.width * EdgeSpan
    val projectedX = span / (LightSize.width * .5f)
    val projectedY = size.height / (LightSize.height - 2f)
    val outer = OuterSamples * projectedX
    val inner = span - outer
    val right = left + bounds.width
    val guard = size.width / SurroundWidth
    val leadingInset = maxOf(inner, Feather * bounds.width + guard)
    val trailingInset = maxOf(inner, ShadeReach * size.width + guard)
    // Keep the opaque panel out of the HDR layers. Split on whole pixels past
    // the outer fade so adjacent clips never leave a gap or double a column.
    val panelLeft = if (field == null) 0f else floor(left - outer).coerceAtLeast(0f)
    val panelRight = if (field == null) size.width else ceil(right + outer).coerceAtMost(size.width)
    val leftEnd = left + if (rtl) trailingInset else leadingInset
    val rightStart = right - if (rtl) leadingInset else trailingInset
    onDrawWithContent {
        val canvas = drawContext.canvas.nativeCanvas
        val live = source != null && light != null && canvas.isHardwareAccelerated
        if (live) {
            source.record { this@onDrawWithContent.drawContent() }
            drawLayer(source)
            recordEdgeLight(source, light, left.toFloat(), bounds.width)
        } else drawContent()
        val overlay = if (live) surround.moving else surround.still
        val corrected = field != null && Build.VERSION.SDK_INT >= 36 && canvas.isHardwareAccelerated
        fun side(start: Float, end: Float, stripLeft: Float, sampleOffset: Float) {
            clipRect(left = start, right = end) {
                if (corrected) canvas.saveLayer(start, 0f, end, size.height, HdrArtworkEdge.restore)
                try {
                    if (live) clipRect(left = stripLeft, right = stripLeft + span) {
                        translate(left = stripLeft - sampleOffset, top = -projectedY) {
                            scale(projectedX, projectedY, Offset.Zero) { drawLayer(light) }
                        }
                    }
                    if (corrected) canvas.drawRect(start, 0f, end, size.height, field)
                    else drawImage(overlay, dstSize = viewport)
                } finally {
                    if (corrected) canvas.restore()
                }
            }
        }
        if (panelLeft > 0f) clipRect(right = panelLeft) { drawImage(overlay, dstSize = viewport) }
        if (panelRight < size.width) clipRect(left = panelRight) { drawImage(overlay, dstSize = viewport) }
        side(panelLeft, leftEnd, left - outer, 0f)
        side(rightStart, panelRight, right - inner, span)
    }
}.layout { measurable, constraints ->
    val viewport = IntSize(constraints.maxWidth, constraints.maxHeight)
    val frame = landscapeArtworkBounds(viewport)
    val child = measurable.measure(Constraints.fixed(frame.width, frame.height))
    layout(viewport.width, viewport.height) { child.placeRelative(frame.left, 0) }
}.graphicsLayer()
