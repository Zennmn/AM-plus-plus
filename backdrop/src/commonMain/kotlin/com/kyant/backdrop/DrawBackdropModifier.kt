/*
 * Derived from AndroidLiquidGlass / Backdrop 2.0.1
 * (https://github.com/Kyant0/AndroidLiquidGlass), commit
 * 65ab177e90e5c1d8c62e70cf7755841982da65f6, Apache License 2.0.
 * Changed by AM++: optional clip compositing, minimum layer size and CPU trace markers.
 * Existing callers keep offscreen clipping and layers sized to their current bounds.
 * An opt-in material sample replays the prepared backdrop and surface before content.
 * AM++ adds versioned capture reuse and opt-in Glasmio material recording in the same node.
 * See backdrop/UPSTREAM.md and THIRD_PARTY_NOTICES.md.
 */

package com.kyant.backdrop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toSize
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.highlight.HighlightElement
import com.kyant.backdrop.internal.ShapeProvider
import com.kyant.backdrop.internal.clipOutline
import com.kyant.backdrop.internal.recordLayer
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.InnerShadowElement
import com.kyant.backdrop.shadow.Shadow
import com.kyant.backdrop.shadow.ShadowElement
import dev.amenhancer.backdrop.traceBackdrop

private val DefaultHighlight = { Highlight.Default }
private val DefaultShadow = { Shadow.Default }
private val DefaultOnDrawBackdrop: DrawScope.(DrawScope.() -> Unit) -> Unit = { it() }

/** One raw material consumer, bound to the draw node for its visible lifetime. */
interface MaterialSampler {
    fun sample(
        scope: DrawScope,
        context: GraphicsContext,
        coordinates: LayoutCoordinates?,
        revision: Long,
        drawSource: DrawScope.() -> Unit,
    )
    fun detach()
}

fun Modifier.drawPlainBackdrop(
    backdrop: Backdrop,
    shape: () -> Shape,
    effects: BackdropEffectScope.() -> Unit,
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
    exportedBackdrop: LayerBackdrop? = null,
    // Backing size only, including effect padding. Logical geometry and shader size stay live.
    minLayerSize: IntSize = IntSize.Zero,
    onDrawBehind: (DrawScope.() -> Unit)? = null,
    onDrawBackdrop: DrawScope.(drawBackdrop: DrawScope.() -> Unit) -> Unit = DefaultOnDrawBackdrop,
    onDrawSurface: (DrawScope.() -> Unit)? = null,
    onDrawFront: (DrawScope.() -> Unit)? = null
): Modifier {
    val shapeProvider = ShapeProvider(shape)
    return this
        .then(
            if (layerBlock != null) {
                Modifier.graphicsLayer(layerBlock)
            } else {
                Modifier
            }
        )
        .then(
            DrawBackdropElement(
                backdrop = backdrop,
                shapeProvider = shapeProvider,
                effects = effects,
                layerBlock = layerBlock,
                minLayerSize = minLayerSize,
                exportedBackdrop = exportedBackdrop,
                onDrawBehind = onDrawBehind,
                onDrawBackdrop = onDrawBackdrop,
                onDrawSurface = onDrawSurface,
                onSampleMaterial = null,
                onDrawFront = onDrawFront
            )
        )
}

fun Modifier.drawBackdrop(
    backdrop: Backdrop,
    shape: () -> Shape,
    effects: BackdropEffectScope.() -> Unit,
    highlight: (() -> Highlight?)? = DefaultHighlight,
    shadow: (() -> Shadow?)? = DefaultShadow,
    innerShadow: (() -> InnerShadow?)? = null,
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
    // Existing callers retain the offscreen clip; selected surfaces can opt into Auto.
    clipCompositingStrategy: androidx.compose.ui.graphics.CompositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen,
    exportedBackdrop: LayerBackdrop? = null,
    // A bounded expanded size avoids resizing the effect layer throughout a collapse animation.
    minLayerSize: IntSize = IntSize.Zero,
    onDrawBehind: (DrawScope.() -> Unit)? = null,
    onDrawBackdrop: DrawScope.(drawBackdrop: DrawScope.() -> Unit) -> Unit = DefaultOnDrawBackdrop,
    onDrawSurface: (DrawScope.() -> Unit)? = null,
    onSampleMaterial: MaterialSampler? = null,
    onDrawFront: (DrawScope.() -> Unit)? = null
): Modifier {
    val shapeProvider = ShapeProvider(shape)
    return this
        .then(
            if (layerBlock != null) {
                Modifier.graphicsLayer(layerBlock)
            } else {
                Modifier
            }
        )
        .then(
            if (innerShadow != null) {
                InnerShadowElement(
                    shapeProvider = shapeProvider,
                    shadow = innerShadow
                )
            } else {
                Modifier
            }
        )
        .then(
            if (shadow != null) {
                ShadowElement(
                    shapeProvider = shapeProvider,
                    shadow = shadow
                )
            } else {
                Modifier
            }
        )
        .then(
            if (highlight != null) {
                HighlightElement(
                    shapeProvider = shapeProvider,
                    highlight = highlight
                )
            } else {
                Modifier
            }
        )
        .then(
            DrawBackdropElement(
                backdrop = backdrop,
                shapeProvider = shapeProvider,
                effects = effects,
                layerBlock = layerBlock,
                clipCompositingStrategy = clipCompositingStrategy,
                minLayerSize = minLayerSize,
                exportedBackdrop = exportedBackdrop,
                onDrawBehind = onDrawBehind,
                onDrawBackdrop = onDrawBackdrop,
                onDrawSurface = onDrawSurface,
                onSampleMaterial = onSampleMaterial,
                onDrawFront = onDrawFront
            )
        )
}

internal fun Modifier.drawMaterialBackdrop(
    backdrop: Backdrop,
    shape: () -> Shape,
    effects: BackdropEffectScope.() -> Unit,
    samplingScale: (Size, Density, Shape) -> Float,
    minLayerSize: IntSize,
    layerBlock: (GraphicsLayerScope.() -> Unit)?,
    exportedBackdrop: LayerBackdrop?,
    onDrawSurface: (DrawScope.() -> Unit)?,
    clipContent: Boolean,
    onSampleMaterial: MaterialSampler?,
    auxiliaryBackdrop: Backdrop? = null,
    captureBeforeTransform: Boolean = false,
    materialEnabled: (() -> Boolean)? = null,
): Modifier {
    val anchor = if (captureBeforeTransform && layerBlock != null) CaptureAnchor() else null
    val anchored = if (anchor == null) this else layout { measurable, constraints ->
        val child = measurable.measure(constraints)
        layout(child.width, child.height) {
            anchor.coordinates = coordinates
            child.place(IntOffset.Zero)
        }
    }
    val provider = ShapeProvider(shape)
    return (if (layerBlock == null) anchored else anchored.graphicsLayer(layerBlock))
        .then(
            DrawBackdropElement(
                backdrop = backdrop,
                shapeProvider = provider,
                effects = effects,
                layerBlock = layerBlock,
                minLayerSize = minLayerSize,
                exportedBackdrop = exportedBackdrop,
                onDrawBehind = null,
                onDrawBackdrop = DefaultOnDrawBackdrop,
                onDrawSurface = onDrawSurface,
                onSampleMaterial = onSampleMaterial,
                onDrawFront = null,
                samplingScale = samplingScale,
                auxiliaryBackdrop = auxiliaryBackdrop,
                captureAnchor = anchor,
                materialEnabled = materialEnabled,
            )
        )
        .then(if (clipContent) Modifier.graphicsLayer { clip = true; this.shape = shape() } else Modifier)
}

private class CaptureAnchor {
    var coordinates: LayoutCoordinates? by mutableStateOf(null)
}

private class DrawBackdropElement(
    val backdrop: Backdrop,
    val shapeProvider: ShapeProvider,
    val effects: BackdropEffectScope.() -> Unit,
    val layerBlock: (GraphicsLayerScope.() -> Unit)?,
    val clipCompositingStrategy: androidx.compose.ui.graphics.CompositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen,
    val minLayerSize: IntSize,
    val exportedBackdrop: LayerBackdrop?,
    val onDrawBehind: (DrawScope.() -> Unit)?,
    val onDrawBackdrop: DrawScope.(drawBackdrop: DrawScope.() -> Unit) -> Unit,
    val onDrawSurface: (DrawScope.() -> Unit)?,
    val onSampleMaterial: MaterialSampler?,
    val onDrawFront: (DrawScope.() -> Unit)?,
    val samplingScale: ((Size, Density, Shape) -> Float)? = null,
    val auxiliaryBackdrop: Backdrop? = null,
    val captureAnchor: CaptureAnchor? = null,
    val materialEnabled: (() -> Boolean)? = null,
) : ModifierNodeElement<DrawBackdropNode>() {

    override fun create(): DrawBackdropNode {
        return DrawBackdropNode(
            backdrop = backdrop,
            shapeProvider = shapeProvider,
            effects = effects,
            layerBlock = layerBlock,
            clipCompositingStrategy = clipCompositingStrategy,
            minLayerSize = minLayerSize,
            exportedBackdrop = exportedBackdrop,
            onDrawBehind = onDrawBehind,
            onDrawBackdrop = onDrawBackdrop,
            onDrawSurface = onDrawSurface,
            onSampleMaterial = onSampleMaterial,
            onDrawFront = onDrawFront,
            samplingScale = samplingScale,
            auxiliaryBackdrop = auxiliaryBackdrop,
            captureAnchor = captureAnchor,
            materialEnabled = materialEnabled,
        )
    }

    override fun update(node: DrawBackdropNode) {
        val shapeChanged = node.shapeProvider != shapeProvider
        val effectsChanged = shapeChanged || node.effects != effects || node.samplingScale != samplingScale
        val recordingChanged = node.backdrop !== backdrop || node.layerBlock != layerBlock ||
            node.onDrawBackdrop != onDrawBackdrop || node.minLayerSize != minLayerSize || node.auxiliaryBackdrop !== auxiliaryBackdrop ||
            node.captureAnchor !== captureAnchor
        node.auxiliaryBackdrop = auxiliaryBackdrop
        node.captureAnchor = captureAnchor
        node.materialEnabled = materialEnabled
        node.samplingScale = samplingScale
        node.backdrop = backdrop
        if (shapeChanged) node.shapeProvider = shapeProvider
        node.effects = effects
        node.layerBlock = layerBlock
        node.clipCompositingStrategy = clipCompositingStrategy
        node.minLayerSize = minLayerSize
        val exportChanged = node.exportedBackdrop !== exportedBackdrop
        if (exportChanged) {
            node.exportedBackdrop?.layerCoordinates = null
            node.exportedBackdrop = exportedBackdrop
        }
        node.onDrawBehind = onDrawBehind
        node.onDrawBackdrop = onDrawBackdrop
        node.onDrawSurface = onDrawSurface
        if (node.onSampleMaterial !== onSampleMaterial) {
            node.onSampleMaterial?.detach()
            node.onSampleMaterial = onSampleMaterial
        }
        node.onDrawFront = onDrawFront
        if (effectsChanged) node.invalidateDrawCache()
        else if (recordingChanged) node.invalidateBackdropRecording()
        else if (exportChanged && exportedBackdrop != null) node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "drawBackdrop"
        properties["backdrop"] = backdrop
        properties["shapeProvider"] = shapeProvider
        properties["effects"] = effects
        properties["layerBlock"] = layerBlock
        properties["clipCompositingStrategy"] = clipCompositingStrategy
        properties["minLayerSize"] = minLayerSize
        properties["exportedBackdrop"] = exportedBackdrop
        properties["onDrawBehind"] = onDrawBehind
        properties["onDrawBackdrop"] = onDrawBackdrop
        properties["onDrawSurface"] = onDrawSurface
        properties["onSampleMaterial"] = onSampleMaterial
        properties["onDrawFront"] = onDrawFront
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DrawBackdropElement) return false

        if (backdrop != other.backdrop) return false
        if (shapeProvider != other.shapeProvider) return false
        if (effects != other.effects) return false
        if (layerBlock != other.layerBlock) return false
        if (clipCompositingStrategy != other.clipCompositingStrategy) return false
        if (minLayerSize != other.minLayerSize) return false
        if (exportedBackdrop != other.exportedBackdrop) return false
        if (onDrawBehind != other.onDrawBehind) return false
        if (onDrawBackdrop != other.onDrawBackdrop) return false
        if (onDrawSurface != other.onDrawSurface) return false
        if (onSampleMaterial != other.onSampleMaterial) return false
        if (onDrawFront != other.onDrawFront) return false

        return samplingScale == other.samplingScale && auxiliaryBackdrop == other.auxiliaryBackdrop &&
            captureAnchor == other.captureAnchor && materialEnabled == other.materialEnabled
    }

    override fun hashCode(): Int {
        var result = backdrop.hashCode()
        result = 31 * result + shapeProvider.hashCode()
        result = 31 * result + effects.hashCode()
        result = 31 * result + (layerBlock?.hashCode() ?: 0)
        result = 31 * result + clipCompositingStrategy.hashCode()
        result = 31 * result + minLayerSize.hashCode()
        result = 31 * result + (exportedBackdrop?.hashCode() ?: 0)
        result = 31 * result + (onDrawBehind?.hashCode() ?: 0)
        result = 31 * result + onDrawBackdrop.hashCode()
        result = 31 * result + (onDrawSurface?.hashCode() ?: 0)
        result = 31 * result + (onSampleMaterial?.hashCode() ?: 0)
        result = 31 * result + (onDrawFront?.hashCode() ?: 0)
        result = 31 * result + (auxiliaryBackdrop?.hashCode() ?: 0)
        result = 31 * result + (captureAnchor?.hashCode() ?: 0)
        result = 31 * result + (materialEnabled?.hashCode() ?: 0)
        return 31 * result + (samplingScale?.hashCode() ?: 0)
    }
}

private class DrawBackdropNode(
    var backdrop: Backdrop,
    var shapeProvider: ShapeProvider,
    var effects: BackdropEffectScope.() -> Unit,
    var layerBlock: (GraphicsLayerScope.() -> Unit)?,
    var clipCompositingStrategy: androidx.compose.ui.graphics.CompositingStrategy,
    var minLayerSize: IntSize,
    var exportedBackdrop: LayerBackdrop?,
    var onDrawBehind: (DrawScope.() -> Unit)?,
    var onDrawBackdrop: DrawScope.(drawBackdrop: DrawScope.() -> Unit) -> Unit,
    var onDrawSurface: (DrawScope.() -> Unit)?,
    var onSampleMaterial: MaterialSampler?,
    var onDrawFront: (DrawScope.() -> Unit)?,
    var samplingScale: ((Size, Density, Shape) -> Float)?,
    var auxiliaryBackdrop: Backdrop?,
    var captureAnchor: CaptureAnchor?,
    var materialEnabled: (() -> Boolean)?,
) : LayoutModifierNode, DrawModifierNode, GlobalPositionAwareModifierNode, ObserverModifierNode, DelegatingNode() {

    private val effectScope =
        object : BackdropEffectScopeImpl() {

            override val shape: Shape get() = shapeProvider.innerShape
            override val graphicsContext: GraphicsContext get() = requireGraphicsContext()
        }

    private var graphicsLayer: GraphicsLayer? = null

    private val layoutLayerBlock: GraphicsLayerScope.() -> Unit = {
        clip = true
        shape = shapeProvider.shape
        compositingStrategy = clipCompositingStrategy
    }

    private var layoutCoordinates: LayoutCoordinates? by mutableStateOf(null, neverEqualPolicy())

    private val padding get() = effectScope.padding
    private var effectsDirty = true
    private var layerDirty = true
    private var captureRevision = 0L
    private var recordedGeneration = -1L
    private var recordedAuxiliaryGeneration = -1L
    private var recordedOrigin = Offset.Unspecified
    private var recordedX = Offset.Unspecified
    private var recordedY = Offset.Unspecified

    private var preparedExport: LayerBackdrop? = null

    // Capture and effect callbacks need independent snapshot observations.
    private val captureObserver = delegate(object : Modifier.Node(), ObserverModifierNode {
        override fun onObservedReadsChanged() {
            layerDirty = true
            this@DrawBackdropNode.invalidateDraw()
        }
    })

    private val captureCoordinates get() = captureAnchor?.coordinates ?: layoutCoordinates

    private inline fun DrawScope.withCaptureTransform(draw: () -> Unit) {
        val canvas = drawContext.canvas
        val padding = padding
        val backingSize = drawContext.size
        // record() receives the backing size. Callbacks must still see the same logical size
        // (including padding) they would have seen without the minimum allocation.
        if (effectScope.nativeMaterialCompleted) {
            drawContext.size = effectScope.fullSize
        } else if (minLayerSize != IntSize.Zero) {
            drawContext.size = IntSize(
                effectScope.size.width.toInt() + padding.toInt() * 2,
                effectScope.size.height.toInt() + padding.toInt() * 2
            ).toSize()
        }
        val scale = effectScope.samplingScale
        canvas.save()
        if (padding != 0f) canvas.translate(padding, padding)
        if (scale != 1f) canvas.scale(scale, scale)
        try {
            draw()
        } finally {
            canvas.restore()
            drawContext.size = backingSize
        }
    }

    // Both targets use logical panel coordinates. Only the atlas needs padding and capture scale.
    private val drawSource: DrawScope.() -> Unit = {
        with(backdrop) { drawBackdrop(effectScope.sourceDensity, captureCoordinates, layerBlock) }
    }

    private val recordBackdropBlock: DrawScope.() -> Unit = {
        withCaptureTransform { onDrawBackdrop(drawSource) }
    }

    private val recordAuxiliaryBlock: DrawScope.() -> Unit = {
        val auxiliary = effectScope.auxiliaryBackdrop ?: auxiliaryBackdrop
        if (auxiliary != null) withCaptureTransform {
            with(auxiliary) { drawBackdrop(effectScope.sourceDensity, captureCoordinates, layerBlock) }
        }
    }

    private fun DrawScope.prepareBackdropLayer(): Boolean {
        val layer = graphicsLayer ?: return false
        // Unversioned sources keep ordinary Compose draw observation.
        val generation = backdrop.recordingGeneration()
        val auxiliaryGeneration = auxiliaryBackdrop?.recordingGeneration() ?: 0L
        // Observe placement even with a fixed capture anchor. The anchor still gates re-recording.
        @Suppress("UNUSED_VARIABLE") val placement = layoutCoordinates
        val coordinates = captureCoordinates?.takeIf { it.isAttached }
        val origin = coordinates?.localToWindow(Offset.Zero) ?: Offset.Unspecified
        val x = coordinates?.localToWindow(Offset(1f, 0f)) ?: Offset.Unspecified
        val y = coordinates?.localToWindow(Offset(0f, 1f)) ?: Offset.Unspecified
        if (!layerDirty && generation >= 0 && generation == recordedGeneration &&
            auxiliaryGeneration >= 0 && auxiliaryGeneration == recordedAuxiliaryGeneration &&
            origin == recordedOrigin && x == recordedX && y == recordedY
        ) return false

        val padding = padding
        val texture = effectScope.effectTextureSize ?: IntSize(
            effectScope.size.width.toInt() + padding.toInt() * 2,
            effectScope.size.height.toInt() + padding.toInt() * 2
        )
        val output = effectScope.materialOutputSize ?: IntSize.Zero
        val backing = IntSize(
            maxOf(texture.width, output.width, minLayerSize.width),
            maxOf(texture.height, output.height, minLayerSize.height)
        )
        if (generation >= 0) {
            captureObserver.observeReads { recordBackdrop(layer, backing) }
        } else {
            recordBackdrop(layer, backing)
        }
        layer.topLeft = if (effectScope.nativeMaterialCompleted) IntOffset.Zero
            else IntOffset(-padding.toInt(), -padding.toInt())
        layerDirty = false
        recordedGeneration = generation
        recordedAuxiliaryGeneration = auxiliaryGeneration
        recordedOrigin = origin
        recordedX = x
        recordedY = y
        return true
    }

    private fun DrawScope.recordBackdrop(layer: GraphicsLayer, backing: IntSize) {
        traceBackdrop("AM++/backdrop/record") {
            val produceAtlas = effectScope.materializedMipAtlas
            if (produceAtlas == null) {
                recordLayer(layer, size = backing) {
                    recordBackdropBlock()
                    if (auxiliaryBackdrop != null) recordAuxiliaryBlock()
                }
            } else {
                val replay = produceAtlas(recordBackdropBlock, recordAuxiliaryBlock)
                recordLayer(layer, size = backing, block = replay)
            }
        }
    }

    private fun DrawScope.paintBackdropLayer(layer: GraphicsLayer) {
        val output = effectScope.materialOutputSize
        if (effectScope.nativeMaterialCompleted && output != null) {
            val origin = effectScope.materialOutputOrigin
            val texture = effectScope.effectTextureSize ?: output
            val scale = effectScope.materialOutputScale
            val canvas = drawContext.canvas
            canvas.save()
            try {
                canvas.translate(-origin.x, -origin.y)
                if (scale != 1f) canvas.scale(1f / scale, 1f / scale)
                // Keep the whole atlas available as shader input. Completion masks the
                // logical output in the shader; the allocation floor never sets either bound.
                canvas.clipRect(0f, 0f, maxOf(output.width, texture.width).toFloat(),
                    maxOf(output.height, texture.height).toFloat())
                drawLayer(layer)
            } finally {
                canvas.restore()
            }
        } else if (minLayerSize != IntSize.Zero) {
            // A larger backing must not expose pixels beyond the original padded bounds.
            val inset = padding.toInt().toFloat()
            clipRect(-inset, -inset, size.width.toInt() + inset, size.height.toInt() + inset) {
                drawLayer(layer)
            }
        } else drawLayer(layer)
    }

    private var materialClipPath: Path? = null

    private inline fun DrawScope.withMaterialClip(draw: () -> Unit) {
        val outline = shapeProvider.shape.createOutline(size, layoutDirection, this)
        val path = materialClipPath ?: Path().also { materialClipPath = it }
        val canvas = drawContext.canvas
        canvas.save()
        try {
            canvas.clipOutline(outline, path)
            draw()
        } finally {
            canvas.restore()
        }
    }

    private val replayMaterial: DrawScope.() -> Unit = {
        val layer = graphicsLayer
        val surface = onDrawSurface
        if (samplingScale == null) {
            if (layer != null) paintBackdropLayer(layer)
            surface?.invoke(this)
        } else if (effectScope.nativeMaterialCompleted) {
            if (layer != null) paintBackdropLayer(layer)
            if (surface != null) withMaterialClip { surface() }
        } else {
            withMaterialClip {
                if (layer != null) paintBackdropLayer(layer)
                surface?.invoke(this)
            }
        }
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            if (samplingScale == null) placeable.placeWithLayer(IntOffset.Zero, layerBlock = layoutLayerBlock)
            else placeable.place(IntOffset.Zero)
        }
    }

    override fun ContentDrawScope.draw() {
        if (materialEnabled?.invoke() == false) {
            onSampleMaterial?.detach()
            drawContent()
            return
        }
        val geometryChanged = effectScope.update(this, samplingScale?.invoke(size, this, effectScope.shape) ?: 1f)
        val effectsChanged = geometryChanged || effectsDirty
        if (effectsChanged) {
            observeReads { updateEffects() }
            effectsDirty = false
            layerDirty = true
        }

        val completion = effectScope.updateCompletion?.invoke()
        if (effectsChanged) {
            // Rasterize in the reduced backing before scaling back to panel coordinates.
            graphicsLayer?.compositingStrategy = if (effectScope.materialOutputScale < 1f) {
                CompositingStrategy.Offscreen
            } else CompositingStrategy.Auto
        }
        onDrawBehind?.invoke(this)
        val captureChanged = prepareBackdropLayer()
        if (captureChanged) captureRevision++
        onSampleMaterial?.sample(this, requireGraphicsContext(), captureCoordinates, captureRevision, drawSource)
        if (completion != null) graphicsLayer?.renderEffect = completion
        replayMaterial()
        drawContent()
        onDrawFront?.invoke(this)

        exportedBackdrop?.let { export ->
            // A consumer can enable the export without relocating the panel.
            if (export.layerCoordinates == null) export.layerCoordinates = requireLayoutCoordinates()
            val rerecord = !effectScope.nativeMaterialCompleted || effectsChanged || preparedExport !== export
            if (rerecord) {
                recordLayer(export.graphicsLayer) {
                    onDrawBehind?.invoke(this)
                    if (effectScope.nativeMaterialCompleted) graphicsLayer?.let { paintBackdropLayer(it) }
                    else replayMaterial()
                    onDrawFront?.invoke(this)
                }
            }
            // The export display list references the live final layer.
            if (rerecord || captureChanged || completion != null) export.recordingChanged()
        }
        preparedExport = exportedBackdrop
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (coordinates.isAttached) {
            if (backdrop.isCoordinatesDependent || auxiliaryBackdrop?.isCoordinatesDependent == true) {
                layoutCoordinates = coordinates
            } else {
                if (layoutCoordinates != null) {
                    layoutCoordinates = null
                }
            }
            exportedBackdrop?.layerCoordinates = coordinates
        }
    }

    override fun onObservedReadsChanged() {
        invalidateDrawCache()
    }

    fun invalidateDrawCache() {
        effectsDirty = true
        invalidateDraw()
    }

    fun invalidateBackdropRecording() {
        layerDirty = true
        invalidateDraw()
    }

    private fun updateEffects() {
        if (!isRenderEffectSupported()) return

        traceBackdrop("AM++/effects/update") {
            effectScope.apply(effects)
            effectScope.auxiliaryBackdrop = auxiliaryBackdrop
            graphicsLayer?.renderEffect = effectScope.renderEffect
        }
    }

    override fun onAttach() {
        val graphicsContext = requireGraphicsContext()
        graphicsLayer = traceBackdrop("AM++/backdrop/createLayer") { graphicsContext.createGraphicsLayer() }
        effectsDirty = true
        layerDirty = true
    }

    override fun onDetach() {
        onSampleMaterial?.detach()
        val graphicsContext = requireGraphicsContext()
        graphicsLayer?.let { layer ->
            graphicsContext.releaseGraphicsLayer(layer)
            graphicsLayer = null
        }

        effectScope.reset()
        preparedExport = null
        layoutCoordinates = null
        exportedBackdrop?.layerCoordinates = null
    }
}
