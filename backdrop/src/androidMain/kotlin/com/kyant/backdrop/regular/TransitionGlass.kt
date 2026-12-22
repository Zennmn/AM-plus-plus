package com.kyant.backdrop.regular

import android.graphics.Paint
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
import com.kyant.backdrop.backdrops.ViewBackdrop
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Record the window's shader variants against synthetic 2 px tiles for an offscreen HWUI draw. */
@RequiresApi(33)
fun recordTransitionGlassWarmup(
    viewport: Size,
    referenceSize: Size,
    diffusion: Float,
    clear: Boolean,
    density: Float,
    adaptiveAppearance: Boolean,
    drawEffect: (RenderEffect) -> Unit,
    drawShadow: (Paint) -> Unit,
) {
    val material = TransitionGlassMaterial(referenceSize, diffusion.coerceIn(0f, 1f), clear, density)
    val levels = material.levelCount(material.captureSize(viewport))
    val tile = IntSize(2, 2)
    if (levels > 1) transitionMipShader.use { drawEffect(transitionMipEffect(it, tile, IntSize(1, 1))) }
    drawEffect(NativeGlassMipAtlas(tile, levels, reserved = false).transitionBlurEffect(material, dark = 0f))
    val input = TransitionGlassInput(IntRect(0, 0, 1, 2), tile, levels)
    fun complete(index: Int, dark: Float) = transitionGlassShaders[index].use(levels) { shader ->
        material.configureEdges(shader)
        configureNavigationMaterial(shader, material.light, material.dark.takeIf { index == 1 })
        shader.configureGlassAppearance(dark, clear, material.optics.minMax, material.optics.normal)
        input.configure(shader, levels)
        shader.setFloatUniform("size", 2f, 2f)
        shader.setFloatUniform("cornerRadii", 1f, 1f, 1f, 1f)
        shader.setFloatUniform("bodyOrigin", 0f, 0f)
        shader.setFloatUniform("finish", 0f, 0f, 2f, 2f)
        shader.setFloatUniform("sampleOrigin", 0f, 0f)
        shader.setFloatUniform("sampleClamp", .5f, .5f, .5f, 1.5f)
        shader.setFloatUniform("blurClamp", 1.5f, .5f, 1.5f, .5f)
        drawEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"))
    }
    complete(0, 0f)
    if (!clear && adaptiveAppearance) complete(1, .5f)
    material.shadow?.let { recordTransitionShadowWarmup(it, density, drawShadow) }
}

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
    snapBoundsToPixels: Boolean = true,
): Modifier = this then TransitionGlassElement(
    backdrop, materialReferenceSize, diffusion.coerceIn(0f, 1f), clear, isDark,
    darkFraction, backgroundAlpha, bounds, cornerRadius, snapBoundsToPixels,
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
    val snapBoundsToPixels: Boolean,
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
    private var consumerInput: TransitionGlassInput? = null
    private var shadow: TransitionGlassShadow? = null
    private var material: TransitionGlassMaterial? = null
    private val programs = arrayOfNulls<RuntimeShader>(2)
    private var programLevels = 0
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
        val bounds = transitionGlassBounds(alpha, element.snapBoundsToPixels, element.bounds)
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
        // A cold ViewBackdrop must invalidate this draw when its first recording arrives.
        val baked = recording.recordIfNeeded(capture, ready = (source as? ViewBackdrop)?.ready != false) {
            val base = material.captureSize(viewportSize)
            val pyramid = NativeGlassTransitionPyramid(requireGraphicsContext(), base, material.levelCount(base))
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
        } ?: return

        val region = transitionGlassRegion(finish, viewportSize, baked.baseSize, material.padding, material.lensOutset,
            baked.levelCount)
        val output = consumer ?: requireGraphicsContext().createGraphicsLayer().apply { clip = true }
            .also { consumer = it }
        val next = CompletionFrame(bounds, radius, dark, material, baked, region)
        val previous = frame
        if (next != previous) {
            val samples = region.samples
            val capacity = transitionLayerCapacity(region.storage, output.size)
            val cached = consumerInput
            val input = transitionGlassInputSamples(samples, capacity, baked.baseSize, cached?.samples, baked.levelCount)
            val layout = if (previous?.baked !== baked || cached?.samples != input || output.size != capacity) {
                val layout = TransitionGlassInput(input, baked.baseSize, baked.levelCount)
                output.record(this, layoutDirection, capacity) { baked.drawInput(this, layout) }
                consumerInput = layout
                layout
            } else cached
            val mixing = dark.isMixedAppearance()
            val index = if (mixing) 1 else 0
            if (programLevels != baked.levelCount) {
                releasePrograms()
                programLevels = baked.levelCount
            }
            val shaderCreated = programs[index] == null
            val shader = programs[index] ?: transitionGlassShaders[index].obtain(programLevels)
                .also { programs[index] = it }
            if (layout !== cached || shaderCreated || mixing != previous?.dark?.isMixedAppearance()) {
                layout.configure(shader, programLevels)
            }
            if (shaderCreated || previous?.material !== material || mixing != previous.dark.isMixedAppearance() || !mixing && dark != previous.dark) {
                material.configureEdges(shader)
                configureNavigationMaterial(shader, if (dark == 1f) material.dark else material.light,
                    if (mixing) material.dark else null)
            }
            if (shaderCreated || previous?.material !== material || dark != previous.dark) {
                shader.configureGlassAppearance(dark, material.clear, material.optics.minMax, material.optics.normal)
            }
            val localBody = bounds.topLeft - region.origin
            val localFinish = finish.translate(-region.origin)
            val sampleX = (samples.left - input.left).toFloat()
            val sampleY = (samples.top - input.top).toFloat()
            shader.setFloatUniform("size", bounds.width, bounds.height)
            shader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
            shader.setFloatUniform("bodyOrigin", localBody.x, localBody.y)
            shader.setFloatUniform("finish", localFinish.left, localFinish.top, localFinish.right, localFinish.bottom)
            shader.setFloatUniform("sampleOrigin", region.sampleOrigin.x + sampleX, region.sampleOrigin.y + sampleY)
            shader.setFloatUniform("sampleClamp", sampleX + .5f, sampleY + .5f,
                sampleX + samples.width - .5f, sampleY + samples.height - .5f)
            val blurLeft = input.width.toFloat()
            val blurMinX = blurLeft + maxOf(.5f, sampleX * .5f + .5f)
            val blurMinY = maxOf(.5f, sampleY * .5f + .5f)
            val blurMaxX = maxOf(blurMinX, blurLeft + minOf((input.width / 2) - .5f, (sampleX + samples.width) * .5f - .5f))
            val blurMaxY = maxOf(blurMinY, minOf((input.height / 2) - .5f, (sampleY + samples.height) * .5f - .5f))
            shader.setFloatUniform("blurClamp", blurMinX, blurMinY, blurMaxX, blurMaxY)
            output.renderEffect = RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
            frame = next
        }
        clipRect(finish.left, finish.top, finish.right, finish.bottom) {
            translate(region.origin.x, region.origin.y) { drawLayer(output) }
        }
    }

    override fun onDetach() {
        consumer?.let {
            it.renderEffect = null
            requireGraphicsContext().releaseGraphicsLayer(it)
        }
        consumer = null
        consumerInput = null
        frame = null
        releasePrograms()
        recording.release()
        shadow?.release()
        shadow = null
        material = null
        coordinates = null
    }

    private fun releasePrograms() {
        programs.forEachIndexed { index, shader ->
            if (shader != null) transitionGlassShaders[index].recycle(shader, programLevels)
        }
        programs.fill(null)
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
    // The 43dp and 64dp Regular profiles have constant blur once the inner lens ends.
    val opticalDepth = if (profile.mainBlurAlpha0 == profile.mainBlurAlpha1) profile.innerHeight * density
        else -interiorDistance / TransitionCaptureScale

    fun captureSize(viewport: Size) = paddedCaptureSize(viewport * TransitionCaptureScale, padding)

    fun levelCount(base: IntSize) = nativeGlassMipRectCount(base, optics.maximumLod)

    @RequiresApi(33)
    fun configureEdges(shader: RuntimeShader) {
        shader.configureNativeGlassStyle(clear)
        shader.setFloatUniform("edgeDensity", density)
        shader.setFloatUniform("edgeDepth", maxOf(opticalDepth, (if (clear) 8f else 36f) * density + 1f))
        shader.setFloatUniform("opticalDepth", opticalDepth)
        optics.configure(shader)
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

    fun recordIfNeeded(capture: TransitionGlassCapture, ready: Boolean = true, record: () -> T): T? {
        val previous = last
        if (previous != null && previous.first.source === capture.source && previous.first == capture) {
            return previous.second
        }
        if (!ready) return null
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

internal inline fun transitionGlassBounds(backgroundAlpha: Float, snapToPixels: Boolean = true, bounds: () -> Rect): Rect? {
    if (backgroundAlpha >= 1f) return null
    val shell = bounds()
    if (!snapToPixels) return shell.takeUnless { it.isEmpty }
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

/** Keep a spare bucket on shrink so reversing across a boundary reuses the same HWUI layer. */
internal fun transitionLayerCapacity(required: IntSize, current: IntSize): IntSize {
    fun axis(pixels: Int, capacity: Int): Int {
        val rounded = (pixels + TransitionLayerBucket - 1) / TransitionLayerBucket * TransitionLayerBucket
        return if (capacity in rounded..(rounded + TransitionLayerBucket)) capacity else rounded
    }
    return IntSize(axis(required.width, current.width), axis(required.height, current.height))
}

private const val TransitionLayerBucket = 128

/** Reuse the recorded texels while the current refracted footprint fits inside them. */
internal fun transitionGlassInputSamples(
    samples: IntRect, capacity: IntSize, texture: IntSize, previous: IntRect?, levelCount: Int,
): IntRect {
    val width = minOf(capacity.width * 2 / 3, capacity.width - 2 * (levelCount - 1))
    val height = if (levelCount == 1) capacity.height else maxOf(1, (2 * capacity.height - 5) / 3)
    if (previous != null && previous.left <= samples.left && previous.top <= samples.top &&
        previous.right >= samples.right && previous.bottom >= samples.bottom &&
        previous.width <= width && previous.height <= height &&
        previous.right <= texture.width && previous.bottom <= texture.height) return previous

    val slack = 32 // Half-resolution pixels to absorb movement in either direction.
    val left = maxOf(0, samples.left - slack, samples.right - width)
    val top = maxOf(0, samples.top - slack, samples.bottom - height)
    return IntRect(left, top,
        minOf(texture.width, samples.right + slack, left + width),
        minOf(texture.height, samples.bottom + slack, top + height))
}

private fun Float.isMixedAppearance() = this > 0f && this < 1f

internal fun transitionGlassRegion(
    finish: Rect, viewport: Size, texture: IntSize, padding: Float, lensOutset: Float, levelCount: Int,
): TransitionGlassRegion {
    val pad = Offset(padding, padding)
    // Crop on the original half-resolution pixel grid. Include the refracted ray and bilinear footprint.
    val input = Rect(finish.topLeft * TransitionCaptureScale + pad, finish.size * TransitionCaptureScale)
        .inflate(lensOutset + 1f)
    val samples = IntRect(
        floor(input.left).toInt(), floor(input.top).toInt(), ceil(input.right).toInt(), ceil(input.bottom).toInt(),
    ).intersect(IntRect(0, 0, texture.width, texture.height))
    // L0, the half-resolution bake, and the cropped mip chain share one retained input.
    val mipHeight = if (levelCount == 1) 0 else (samples.height + 1) / 2 + 2
    val storage = IntSize(maxOf(ceil(finish.width).toInt(), ceil(samples.width * 1.5f).toInt() + 2 * levelCount),
        maxOf(ceil(finish.height).toInt(), samples.height + mipHeight))
    // Keep input support on the canvas even for a sliver of shell against the viewport edge.
    val origin = Offset(minOf(finish.left, viewport.width - storage.width).coerceAtLeast(0f),
        minOf(finish.top, viewport.height - storage.height).coerceAtLeast(0f))
    val sampleOrigin = origin * TransitionCaptureScale + pad -
        Offset(samples.left.toFloat(), samples.top.toFloat())
    return TransitionGlassRegion(samples, storage, origin, sampleOrigin)
}
