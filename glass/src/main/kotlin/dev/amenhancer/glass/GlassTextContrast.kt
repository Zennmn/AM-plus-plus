package dev.amenhancer.glass

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.luminanceSampler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun rememberGlassTextContrast(
    backdrop: Backdrop,
    isDark: Boolean,
    enabled: Boolean = true,
    sampleBounds: (() -> Rect)? = null,
    paused: () -> Boolean = { false },
): GlassTextContrast? {
    if (!enabled) return null
    return key(backdrop, isDark) {
        val scope = rememberCoroutineScope()
        val latestPause = rememberUpdatedState(paused)
        val latestBounds = rememberUpdatedState(sampleBounds)
        remember(scope) {
            GlassTextContrast(scope, backdrop, isDark,
                { latestBounds.value?.invoke() }, { latestPause.value() })
        }
    }
}

internal class GlassTextContrast(
    private val scope: CoroutineScope,
    backdrop: Backdrop,
    private val isDark: Boolean,
    sampleBounds: () -> Rect?,
    paused: () -> Boolean,
) {
    private var targetDark by mutableStateOf<Boolean?>(null)
    private val appearance = Animatable(if (isDark) 1f else 0f)
    val darkFraction: () -> Float = { appearance.value.coerceIn(0f, 1f) }
    val foreground: Color? get() = targetDark?.let { lerp(Color.Black, Color.White, darkFraction()) }
    val nativeForeground: Color? get() = targetDark?.let { if (it) Color.White else Color.Black }

    val sampleMaterial = backdrop.luminanceSampler(sampleBounds, paused) { luminance ->
        val previous = targetDark ?: isDark
        val dark = when {
            luminance < (if (isDark) .6f else .2f) -> true
            luminance > (if (isDark) .9f else .5f) -> false
            else -> previous
        }
        targetDark = dark
        // Keep the spring independent of the readback job and its throttle.
        if (dark != previous) scope.launch {
            appearance.animateTo(if (dark) 1f else 0f,
                spring(dampingRatio = 1f, stiffness = 157.91367f, visibilityThreshold = .001f))
        }
    }
}
