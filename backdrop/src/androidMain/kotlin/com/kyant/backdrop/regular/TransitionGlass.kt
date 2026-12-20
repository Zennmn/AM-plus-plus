package com.kyant.backdrop.regular

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi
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
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.toSize
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.recordingGeneration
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
    Modifier.Node(), DrawModifierNode, GlobalPositionAwareModifierNode, ObserverModifierNode {

    private var coordinates: LayoutCoordinates? = null
    private val recording = TransitionGlassRecording()
    private var pyramid: NativeGlassTransitionPyramid? = null
    private var consumer: GraphicsLayer? = null
    private var shadow: TransitionGlassShadow? = null
    private var material: TransitionGlassMaterial? = null
    private val programs = arrayOfNulls<RuntimeShader>(2)
    private var frame: CompletionFrame? = null

    fun update(next: TransitionGlassElement) {
        if (element.referenceSize != next.referenceSize || element.clear != next.clear ||
            element.diffusion != next.diffusion) material = null
        if (next.clear) releaseShadow()
        element = next
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        this.coordinates = coordinates
        invalidateDraw()
    }

    override fun onObservedReadsChanged() {
        recording.invalidate()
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
        val base = paddedCaptureSize(viewportSize * TransitionCaptureScale, material.padding)
        val count = nativeGlassMipRectCount(base, material.optics.maximumLod)
        val producer = pyramid?.takeIf { it.atlas.matches(base, count, reserved = false) } ?: run {
            releasePyramid()
            val atlas = NativeGlassMipAtlas(base, count, reserved = false)
            NativeGlassTransitionPyramid(requireGraphicsContext(), atlas).also { pyramid = it }
        }

        val source = element.backdrop
        val capture = TransitionGlassCapture(
            source, source.recordingGeneration(), viewportSize, density, layoutDirection, material.padding,
            viewport.localToWindow(Offset.Zero), viewport.localToWindow(Offset(1f, 0f)),
            viewport.localToWindow(Offset(0f, 1f)),
        )
        recording.recordIfNeeded(capture) {
            val captureSource: DrawScope.() -> Unit = {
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
            if (capture.revision < 0) observeReads { producer.record(this, captureSource) }
            else producer.record(this, captureSource)
        }

        material.shadow?.let { profile ->
            val mask = shadow ?: TransitionGlassShadow().also { shadow = it }
            mask.draw(this, bounds, radius, profile, opacity = 1f - alpha)
        }
        val atlas = producer.atlas
        val output = consumer ?: requireGraphicsContext().createGraphicsLayer().apply {
            clip = true
            compositingStrategy = CompositingStrategy.Offscreen
        }.also { consumer = it }
        val guard = material.edgeGuard
        val backing = paddedCaptureSize(viewportSize, guard)
        val storage = IntSize(maxOf(atlas.size.width, backing.width), maxOf(atlas.size.height, backing.height))
        // Keep all input tiles in the layer. The draw below clips only the finished face.
        if (output.size != storage) output.record(this, layoutDirection, storage) { drawLayer(producer.packed) }

        val hostFraction = if (element.isDark) 1f else 0f
        val dark = if (element.clear) hostFraction else element.darkFraction?.invoke()?.coerceIn(0f, 1f) ?: hostFraction
        val next = CompletionFrame(bounds, radius, dark, material)
        val previous = frame
        if (next != previous) {
            val mixing = dark > 0f && dark < 1f
            val index = if (mixing) 1 else 0
            val shader = programs[index] ?: RuntimeShader(
                nativeGlassCompletionProgram(atlas.samplingShader(), shadow = false, pressed = false, mixing = mixing),
            ).also { programs[index] = it }
            if (previous == null || material !== previous.material || dark != previous.dark) {
                atlas.configure(shader, atlas.base)
                material.optics.configure(shader)
                shader.configureNativeGlassStyle(element.clear)
                shader.configureGlassAppearance(dark, element.clear, material.optics.minMax, material.optics.normal)
                configureNavigationMaterial(shader, if (dark == 1f) material.dark else material.light,
                    if (mixing) material.dark else null)
            }
            val scale = TransitionCaptureScale
            val corner = radius * scale
            shader.setFloatUniform("size", bounds.width * scale, bounds.height * scale)
            shader.setFloatUniform("cornerRadii", corner, corner, corner, corner)
            val address = bounds.topLeft * scale + Offset(material.padding, material.padding)
            shader.configureNativeGlassOutput(bounds.size, guard, scale, density, address)
            output.renderEffect = RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
            frame = next
        }
        val finish = bounds.inflate(guard)
        clipRect(finish.left, finish.top, finish.right, finish.bottom) {
            translate(finish.left, finish.top) { drawLayer(output) }
        }
    }

    private fun releasePyramid() {
        consumer?.let { requireGraphicsContext().releaseGraphicsLayer(it) }
        consumer = null
        pyramid?.release()
        pyramid = null
        programs.fill(null)
        frame = null
        recording.invalidate()
    }

    private fun releaseShadow() {
        shadow?.release()
        shadow = null
    }

    override fun onDetach() {
        releasePyramid()
        releaseShadow()
        coordinates = null
    }

    private data class CompletionFrame(
        val bounds: Rect, val radius: Float, val dark: Float, val material: TransitionGlassMaterial,
    )
}

internal class TransitionGlassMaterial(referenceSize: Size, diffusion: Float, clear: Boolean, val density: Float) {
    private val extent = referenceSize.minDimension / density
    private val profile = navigationGlassGeometry(extent, clear)
    private val textureDensity = density * TransitionCaptureScale
    val optics = NavigationGlassOptics(profile, textureDensity, diffusion, clear)
    val shadow = if (clear) null else navigationNativeShadowProfile(extent)
    val edgeGuard = regularOutputGuard(density, shadow = null)
    val padding = regularCapturePadding(profile, textureDensity, TransitionCaptureScale, optics.maximumLod, edgeGuard)
    val light = NavigationGlassMaterial.resolve(extent, false, Color.Transparent, diffusion, clear)
    val dark = NavigationGlassMaterial.resolve(extent, true, Color.Transparent, diffusion, clear)
}

internal data class TransitionGlassCapture(
    val source: Backdrop,
    val revision: Long,
    val viewport: Size,
    val density: Float,
    val direction: LayoutDirection,
    val padding: Float,
    val origin: Offset,
    val x: Offset,
    val y: Offset,
)

internal class TransitionGlassRecording {
    private var last: TransitionGlassCapture? = null

    fun recordIfNeeded(capture: TransitionGlassCapture, record: () -> Unit) {
        if (last == capture) return
        record()
        last = capture
    }

    fun invalidate() {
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
