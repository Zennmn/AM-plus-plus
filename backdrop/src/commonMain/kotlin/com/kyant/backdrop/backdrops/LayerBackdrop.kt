/*
 * Adapted from AndroidLiquidGlass / Backdrop 2.0.1, Copyright 2025 Kyant.
 * Commit 65ab177e90e5c1d8c62e70cf7755841982da65f6, Apache-2.0.
 * AM++ adds the full transform from a recorded layer to its consumer.
 */

package com.kyant.backdrop.backdrops

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Density
import com.kyant.backdrop.Backdrop

private val DefaultOnDraw: ContentDrawScope.() -> Unit = { drawContent() }

@Composable
fun rememberLayerBackdrop(
    graphicsLayer: GraphicsLayer = rememberGraphicsLayer(),
    onDraw: ContentDrawScope.() -> Unit = DefaultOnDraw
): LayerBackdrop {
    return remember(graphicsLayer, onDraw) {
        LayerBackdrop(graphicsLayer, onDraw)
    }
}

@Stable
class LayerBackdrop internal constructor(
    val graphicsLayer: GraphicsLayer,
    internal val onDraw: ContentDrawScope.() -> Unit
) : Backdrop {

    override val isCoordinatesDependent: Boolean = true

    internal var layerCoordinates: LayoutCoordinates? by mutableStateOf(null)

    private var nextGeneration = 0L
    internal var generation by mutableLongStateOf(0L)
        private set

    internal fun recordingChanged() {
        generation = ++nextGeneration
    }

    private val sourceToConsumer = Matrix()

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?
    ) {
        val consumer = coordinates?.takeIf { it.isAttached } ?: return
        val source = layerCoordinates?.takeIf { it.isAttached } ?: return
        val matrix = sourceToConsumer
        matrix.reset()
        try {
            // transformFrom maps consumer to source. Drawing requires the inverse.
            source.transformFrom(consumer, matrix)
            matrix.invert()
        } catch (_: Exception) {
            val offset = source.positionInWindow() - consumer.positionInWindow()
            matrix.reset()
            matrix.translate(offset.x, offset.y)
        }
        withTransform({ transform(matrix) }) {
            drawLayer(graphicsLayer)
        }
    }
}
