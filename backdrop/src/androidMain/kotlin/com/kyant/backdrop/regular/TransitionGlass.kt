package com.kyant.backdrop.regular

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.toSize
import com.kyant.backdrop.Backdrop
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Render a moving sheet on a fixed viewport. Mount this only for the duration of the morph. */
@RequiresApi(33)
fun Modifier.transitionGlass(
    backdrop: Backdrop,
    materialReferenceSize: Size,
    diffusion: Float,
    clear: Boolean,
    isDark: Boolean,
    darkFraction: (() -> Float)?,
    backgroundAlpha: () -> Float,
    bounds: () -> Rect,
    cornerRadius: () -> Float,
): Modifier = this then TransitionGlassElement(
    backdrop, materialReferenceSize, diffusion.coerceIn(0f, 1f), clear, isDark,
    darkFraction, backgroundAlpha, bounds, cornerRadius,
)

@RequiresApi(33)
private data class TransitionGlassElement(
    val backdrop: Backdrop,
    val referenceSize: Size,
    val diffusion: Float,
    val clear: Boolean,
    val isDark: Boolean,
    val darkFraction: (() -> Float)?,
    val backgroundAlpha: () -> Float,
    val bounds: () -> Rect,
    val cornerRadius: () -> Float,
) : ModifierNodeElement<TransitionGlassNode>() {
    override fun create() = TransitionGlassNode(this)
    override fun update(node: TransitionGlassNode) = node.update(this)
}

@RequiresApi(33)
private class TransitionGlassNode(private var element: TransitionGlassElement) :
    Modifier.Node(), DrawModifierNode, GlobalPositionAwareModifierNode {

    private var coordinates: LayoutCoordinates? = null
    private val recording = TransitionGlassRecording(NativeGlassTransitionPyramid::release)
    private var consumer: GraphicsLayer? = null
    private var shadow: TransitionGlassShadow? = null
    private var material: TransitionGlassMaterial? = null
    private val programs = arrayOfNulls<RuntimeShader>(2)
    private var frame: CompletionFrame? = null

    fun update(next: TransitionGlassElement) {
        if (element.referenceSize != next.referenceSize || element.clear != next.clear ||
            element.diffusion != next.diffusion) material = null
        if (next.clear) {
            shadow?.release()
            shadow = null
        }
        element = next
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        this.coordinates = coordinates
        invalidateDraw()
    }

    override fun ContentDrawScope.draw() {
        val alpha = element.backgroundAlpha()
        val bounds = transitionGlassBounds(alpha, element.bounds)
        val viewport = coordinates
        if (bounds != null && !size.isEmpty() && viewport?.isAttached == true) {
            val radius = element.cornerRadius().coerceIn(0f, bounds.size.minDimension * .5f)
            drawGlass(viewport, bounds, radius, alpha)
        }
        drawContent()
    }

    private fun DrawScope.drawGlass(viewport: LayoutCoordinates, bounds: Rect, radius: Float, alpha: Float) {
        val viewportSize = size
        val material = material?.takeIf { it.density == density }
            ?: TransitionGlassMaterial(element.referenceSize, element.diffusion, element.clear, density).also { material = it }
        material.shadow?.let { profile ->
            val mask = shadow ?: TransitionGlassShadow().also { shadow = it }
            mask.draw(this, bounds, radius, profile, opacity = 1f - alpha)
        }
        val finish = bounds.inflate(material.edgeGuard).intersect(Rect(Offset.Zero, viewportSize))
        if (finish.isEmpty) return

        val hostDark = if (element.isDark) 1f else 0f
        val dark = if (material.clear) hostDark else element.darkFraction?.invoke()?.coerceIn(0f, 1f) ?: hostDark
        val source = element.backdrop
        val capture = TransitionGlassCapture(
            source, viewportSize, density, layoutDirection, material.padding,
            viewport.localToWindow(Offset.Zero), viewport.localToWindow(Offset(1f, 0f)),
            viewport.localToWindow(Offset(0f, 1f)),
        )
        val baked = recording.recordIfNeeded(capture) {
            val base = paddedCaptureSize(viewportSize * TransitionCaptureScale, material.padding)
            val pyramid = NativeGlassTransitionPyramid(requireGraphicsContext(), base, material.optics.maximumLod)
            try {
                pyramid.record(this, material, dark) {
                    translate(material.padding, material.padding) {
                        scale(TransitionCaptureScale, TransitionCaptureScale, Offset.Zero) {
                            val backingSize = drawContext.size
                            drawContext.size = viewportSize
                            try {
                                with(source) { drawBackdrop(this@drawGlass, viewport, null) }
                            } finally {
                                drawContext.size = backingSize
                            }
                        }
                    }
                }
                pyramid
            } catch (error: Throwable) {
                pyramid.release()
                throw error
            }
        }

        val region = transitionGlassRegion(finish, viewportSize, baked.blurred.size, material.padding, material.lensOutset)
        val output = consumer ?: requireGraphicsContext().createGraphicsLayer().apply { clip = true }
            .also { consumer = it }
        val next = CompletionFrame(bounds, radius, dark, material, baked, region)
        val previous = frame
        if (next != previous) {
            val samples = region.samples
            if (previous?.baked !== baked || previous.region.samples != samples || output.size != region.storage) {
                output.record(this, layoutDirection, region.storage) {
                    clipRect(0f, 0f, samples.width.toFloat(), samples.height.toFloat()) {
                        translate(-samples.left.toFloat(), -samples.top.toFloat()) { drawLayer(baked.blurred) }
                    }
                }
            }
            val mixing = dark > 0f && dark < 1f
            val index = if (mixing) 1 else 0
            val shader = programs[index] ?: RuntimeShader(transitionGlassProgram(mixing)).also { programs[index] = it }
            if (previous?.material !== material || dark != previous.dark) {
                material.configureEdges(shader)
                shader.setFloatUniform("nativeKeyThreshold", nativeGlassKeyThreshold(dark, material.clear))
                if (mixing) shader.setFloatUniform("materialAppearanceMix", dark)
                configureNavigationMaterial(shader, if (dark == 1f) material.dark else material.light,
                    if (mixing) material.dark else null)
            }
            val localBody = bounds.topLeft - region.origin
            val localFinish = finish.translate(-region.origin)
            shader.setFloatUniform("size", bounds.width, bounds.height)
            shader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
            shader.setFloatUniform("bodyOrigin", localBody.x, localBody.y)
            shader.setFloatUniform("finish", localFinish.left, localFinish.top, localFinish.right, localFinish.bottom)
            shader.setFloatUniform("sampleOrigin", region.sampleOrigin.x, region.sampleOrigin.y)
            shader.setFloatUniform("sampleSize", samples.width.toFloat(), samples.height.toFloat())
            output.renderEffect = RenderEffect.createRuntimeShaderEffect(shader, "blurred").asComposeRenderEffect()
            frame = next
        }
        translate(region.origin.x, region.origin.y) { drawLayer(output) }
    }

    override fun onDetach() {
        consumer?.let {
            it.renderEffect = null
            requireGraphicsContext().releaseGraphicsLayer(it)
        }
        consumer = null
        frame = null
        programs.fill(null)
        recording.release()
        shadow?.release()
        shadow = null
        material = null
        coordinates = null
    }

    private data class CompletionFrame(
        val bounds: Rect,
        val radius: Float,
        val dark: Float,
        val material: TransitionGlassMaterial,
        val baked: NativeGlassTransitionPyramid,
        val region: TransitionGlassRegion,
    )
}

internal class TransitionGlassMaterial(referenceSize: Size, diffusion: Float, val clear: Boolean, val density: Float) {
    private val extent = referenceSize.minDimension / density
    private val profile = navigationGlassGeometry(extent, clear)
    private val textureDensity = density * TransitionCaptureScale
    val optics = NavigationGlassOptics(profile, textureDensity, diffusion, clear)
    val shadow = if (clear) null else navigationNativeShadowProfile(extent)
    val edgeGuard = regularOutputGuard(density, shadow = null)
    val padding = regularCapturePadding(profile, textureDensity, TransitionCaptureScale, optics.maximumLod, edgeGuard)
    val light = NavigationGlassMaterial.resolve(extent, false, Color.Transparent, diffusion, clear)
    val dark = NavigationGlassMaterial.resolve(extent, true, Color.Transparent, diffusion, clear)
    val lensOutset = maxOf(profile.innerAmount, if (clear) 0f else profile.outerAmount) * textureDensity
    val interiorDistance = minOf(profile.mainBlurDistance0, -profile.innerHeight, -1f) * textureDensity

    @RequiresApi(33)
    fun configureEdges(shader: RuntimeShader) {
        shader.configureNativeGlassStyle(clear)
        shader.setFloatUniform("edgeDensity", density)
        shader.setFloatUniform("edgeDepth", maxOf(profile.innerHeight * density, (if (clear) 8f else 36f) * density + 1f))
        shader.setFloatUniform("lens", 1f / (profile.innerHeight * density), -profile.innerAmount * textureDensity,
            1f / (profile.outerHeight * density), profile.outerAmount * textureDensity)
        shader.setFloatUniform("outerOpacity", optics.outerOpacity)
    }
}

internal data class TransitionGlassCapture(
    val source: Backdrop,
    val viewport: Size,
    val density: Float,
    val direction: LayoutDirection,
    val padding: Float,
    val origin: Offset,
    val x: Offset,
    val y: Offset,
)

internal class TransitionGlassRecording<T : Any>(private val release: (T) -> Unit) {
    private var last: Pair<TransitionGlassCapture, T>? = null

    fun recordIfNeeded(capture: TransitionGlassCapture, record: () -> T): T {
        val previous = last
        if (previous != null && previous.first.source === capture.source && previous.first == capture) {
            return previous.second
        }
        // ViewBackdrop reads its revision while drawing. The sheet owns this capture until its viewport changes.
        val baked = Snapshot.withoutReadObservation(record)
        previous?.second?.let(release)
        last = capture to baked
        return baked
    }

    fun release() {
        last?.second?.let(release)
        last = null
    }
}

internal inline fun transitionGlassBounds(backgroundAlpha: Float, bounds: () -> Rect): Rect? {
    if (backgroundAlpha >= 1f) return null
    val shell = bounds()
    // Match the sheet's pixel placement, including the Mini at the handoff.
    val origin = Offset(shell.left.roundToInt().toFloat(), shell.top.roundToInt().toFloat())
    val size = IntSize(shell.width.roundToInt(), shell.height.roundToInt())
    return if (size.width > 0 && size.height > 0) Rect(origin, size.toSize()) else null
}

internal data class TransitionGlassRegion(
    val samples: IntRect,
    val storage: IntSize,
    val origin: Offset,
    val sampleOrigin: Offset,
)

internal fun transitionGlassRegion(
    finish: Rect, viewport: Size, texture: IntSize, padding: Float, lensOutset: Float,
): TransitionGlassRegion {
    val pad = Offset(padding, padding)
    // Crop on the original half-resolution pixel grid. Include the refracted ray and bilinear footprint.
    val input = Rect(finish.topLeft * TransitionCaptureScale + pad, finish.size * TransitionCaptureScale)
        .inflate(lensOutset + 1f)
    val samples = IntRect(
        floor(input.left).toInt(), floor(input.top).toInt(), ceil(input.right).toInt(), ceil(input.bottom).toInt(),
    ).intersect(IntRect(0, 0, texture.width, texture.height))
    val storage = IntSize(maxOf(ceil(finish.width).toInt(), samples.width),
        maxOf(ceil(finish.height).toInt(), samples.height))
    // Keep input support on the canvas even for a sliver of shell against the viewport edge.
    val origin = Offset(minOf(finish.left, viewport.width - storage.width).coerceAtLeast(0f),
        minOf(finish.top, viewport.height - storage.height).coerceAtLeast(0f))
    val sampleOrigin = origin * TransitionCaptureScale + pad -
        Offset(samples.left.toFloat(), samples.top.toFloat())
    return TransitionGlassRegion(samples, storage, origin, sampleOrigin)
}
