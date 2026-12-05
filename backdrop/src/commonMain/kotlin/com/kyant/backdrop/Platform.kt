/*
 * Adapted from AndroidLiquidGlass / Backdrop 2.0.1, Copyright 2025 Kyant.
 * Commit 65ab177e90e5c1d8c62e70cf7755841982da65f6, Apache-2.0.
 * AM++ adds a query for the View source recording generation.
 */

package com.kyant.backdrop

expect fun isRenderEffectSupported(): Boolean

expect fun isRuntimeShaderSupported(): Boolean

// Negative indicates that a backdrop does not publish a recording generation.
internal expect fun Backdrop.recordingGeneration(): Long

internal expect fun Backdrop.supportsIndependentTransforms(): Boolean
