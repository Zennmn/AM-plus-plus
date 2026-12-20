/*
 * Adapted from AndroidLiquidGlass / Backdrop 2.0.1, Copyright 2025 Kyant.
 * Commit 65ab177e90e5c1d8c62e70cf7755841982da65f6, Apache-2.0.
 * AM++ adds separate capture and output geometry and node-owned GPU resources.
 */

package com.kyant.backdrop

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection

sealed interface BackdropEffectScope : Density, RuntimeShaderCache {

    /** Effect texture pixels. */
    val size: Size

    val fullSize: Size
    val sourceDensity: Density

    val layoutDirection: LayoutDirection

    val shape: Shape

    var padding: Float

    var renderEffect: RenderEffect?
}

internal abstract class BackdropEffectScopeImpl : BackdropEffectScope, RuntimeShaderCache {

    override var density: Float = 1f
    override var fontScale: Float = 1f
    override var size: Size = Size.Unspecified
    override var layoutDirection: LayoutDirection = LayoutDirection.Ltr
    override var padding: Float = 0f
    override var renderEffect: RenderEffect? = null

    final override var fullSize: Size = Size.Unspecified
        private set
    final override var sourceDensity: Density = Density(1f)
        private set
    var samplingScale: Float = 1f
        private set

    val supportsNativeGlassHardwareLinearSampling: Boolean = true
    var effectTextureSize: IntSize? = null
    var auxiliaryBackdrop: Backdrop? = null
    var materializedMipAtlas: ((DrawScope.() -> Unit, DrawScope.() -> Unit) -> DrawScope.() -> Unit)? = null
    var updateCompletion: (() -> RenderEffect?)? = null
    var materialOutputSize: IntSize? = null
    var materialOutputOrigin: Offset = Offset.Zero
    var materialOutputScale: Float = 1f
    var nativeMaterialCompleted: Boolean = false

    open val graphicsContext: GraphicsContext get() = error("This effect scope does not own graphics layers")

    private val resources = mutableMapOf<String, Pair<Any, () -> Unit>>()

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> cachedResource(key: String, dispose: (T) -> Unit = {}, create: () -> T): T =
        resources.getOrPut(key) {
            val value = create()
            value to { dispose(value) }
        }.first as T

    private val runtimeShaderCache = RuntimeShaderCacheImpl()

    override fun obtainRuntimeShader(key: String, string: String): RuntimeShader {
        return runtimeShaderCache.obtainRuntimeShader(key, string)
    }

    fun update(scope: DrawScope, scale: Float): Boolean {
        val densityChanged = scope.density != sourceDensity.density || scope.fontScale != sourceDensity.fontScale
        val changed = densityChanged || scope.size != fullSize || scale != samplingScale ||
            scope.layoutDirection != layoutDirection
        if (changed) {
            if (densityChanged) sourceDensity = Density(scope.density, scope.fontScale)
            samplingScale = scale
            fullSize = scope.size
            size = fullSize * scale
            density = sourceDensity.density * scale
            fontScale = sourceDensity.fontScale
            layoutDirection = scope.layoutDirection
        }
        return changed
    }

    fun apply(effects: BackdropEffectScope.() -> Unit) {
        clearMaterial()
        effects()
    }

    private fun clearMaterial() {
        padding = 0f
        renderEffect = null
        effectTextureSize = null
        auxiliaryBackdrop = null
        materializedMipAtlas = null
        updateCompletion = null
        materialOutputSize = null
        materialOutputOrigin = Offset.Zero
        materialOutputScale = 1f
        nativeMaterialCompleted = false
    }

    fun reset() {
        fullSize = Size.Unspecified
        clearMaterial()
        resources.values.forEach { it.second() }
        resources.clear()
        runtimeShaderCache.clear()
    }
}
