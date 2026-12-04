/*
 * Adapted from AndroidLiquidGlass / Backdrop 2.0.1, Copyright 2025 Kyant.
 * Commit 65ab177e90e5c1d8c62e70cf7755841982da65f6, Apache-2.0.
 * AM++ adds a recording-only mode for the hidden tab source.
 */

package com.kyant.backdrop.backdrops

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import com.kyant.backdrop.internal.recordLayer

fun Modifier.layerBackdrop(backdrop: LayerBackdrop): Modifier = layerBackdrop(backdrop, drawOnScreen = true)

fun Modifier.layerBackdrop(backdrop: LayerBackdrop, drawOnScreen: Boolean): Modifier =
    this then LayerBackdropElement(backdrop, drawOnScreen)

private class LayerBackdropElement(
    val backdrop: LayerBackdrop,
    val drawOnScreen: Boolean,
) : ModifierNodeElement<LayerBackdropNode>() {

    override fun create(): LayerBackdropNode {
        return LayerBackdropNode(backdrop, drawOnScreen)
    }

    override fun update(node: LayerBackdropNode) {
        if (node.backdrop != backdrop) {
            node.backdrop.layerCoordinates = null
            node.backdrop = backdrop
        }
        node.drawOnScreen = drawOnScreen
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "layerBackdrop"
        properties["backdrop"] = backdrop
        properties["drawOnScreen"] = drawOnScreen
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LayerBackdropElement) return false

        if (backdrop != other.backdrop) return false

        return drawOnScreen == other.drawOnScreen
    }

    override fun hashCode(): Int {
        return 31 * backdrop.hashCode() + drawOnScreen.hashCode()
    }
}

private class LayerBackdropNode(
    var backdrop: LayerBackdrop,
    var drawOnScreen: Boolean,
) : DrawModifierNode, GlobalPositionAwareModifierNode, Modifier.Node() {

    override fun ContentDrawScope.draw() {
        if (drawOnScreen) drawContent()
        recordLayer(backdrop.graphicsLayer) { backdrop.onDraw(this@draw) }
        backdrop.recordingChanged()
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (coordinates.isAttached) {
            backdrop.layerCoordinates = coordinates
        }
    }

    override fun onDetach() {
        backdrop.layerCoordinates = null
    }
}
