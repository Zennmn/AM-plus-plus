/*
 * Adapted from AndroidLiquidGlass / Backdrop 2.0.1, Copyright 2025 Kyant.
 * Commit 65ab177e90e5c1d8c62e70cf7755841982da65f6, Apache-2.0.
 * AM++ adds a query for the View source recording generation.
 */

package com.kyant.backdrop

import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import com.kyant.backdrop.backdrops.CombinedBackdrop
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.ViewBackdrop

@ChecksSdkIntAtLeast(Build.VERSION_CODES.S)
actual fun isRenderEffectSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

@ChecksSdkIntAtLeast(Build.VERSION_CODES.TIRAMISU)
actual fun isRuntimeShaderSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

internal actual fun Backdrop.recordingGeneration(): Long =
    when {
        isRuntimeShaderSupported() && this is ViewBackdrop -> generation
        this is LayerBackdrop -> generation
        this is CombinedBackdrop -> sourceGeneration()
        else -> -1L
    }

internal actual fun Backdrop.supportsIndependentTransforms(): Boolean = when {
    isRuntimeShaderSupported() && this is ViewBackdrop -> true
    this is LayerBackdrop -> true
    this is CombinedBackdrop -> supportsIndependentTransforms
    else -> !isCoordinatesDependent
}
