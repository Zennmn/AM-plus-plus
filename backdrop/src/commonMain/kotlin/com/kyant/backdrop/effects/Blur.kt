/*
 * Adapted from AndroidLiquidGlass / Backdrop 2.0.1, Copyright 2025 Kyant.
 * Commit 65ab177e90e5c1d8c62e70cf7755841982da65f6, Apache-2.0.
 * AM++ adds a node-local single-entry blur effect cache.
 */

package com.kyant.backdrop.effects

import androidx.annotation.FloatRange
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TileMode
import com.kyant.backdrop.BackdropEffectScope
import com.kyant.backdrop.BackdropEffectScopeImpl
import com.kyant.backdrop.isRenderEffectSupported

fun BackdropEffectScope.blur(
    @FloatRange(from = 0.0) radius: Float,
    edgeTreatment: TileMode = TileMode.Clamp
) {
    if (!isRenderEffectSupported()) return
    if (radius <= 0f) return

    if (edgeTreatment != TileMode.Clamp || renderEffect != null) {
        if (radius > padding) {
            padding = radius
        }
    }

    val input = renderEffect
    val cache = (this as BackdropEffectScopeImpl).cachedResource("LastBlur") { LastBlur() }
    renderEffect = cache.obtain(input, radius, edgeTreatment)
}

private class LastBlur {
    private var input: RenderEffect? = null
    private var radius = 0f
    private var edgeTreatment = TileMode.Clamp
    private var effect: RenderEffect? = null

    fun obtain(input: RenderEffect?, radius: Float, edgeTreatment: TileMode): RenderEffect {
        val previous = effect
        if (previous != null && this.input === input && this.radius == radius &&
            this.edgeTreatment == edgeTreatment
        ) return previous

        this.input = input
        this.radius = radius
        this.edgeTreatment = edgeTreatment
        return BlurEffect(input, radius, radius, edgeTreatment).also { effect = it }
    }
}
