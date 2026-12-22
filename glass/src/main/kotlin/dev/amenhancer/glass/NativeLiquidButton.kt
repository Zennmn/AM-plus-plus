package dev.amenhancer.glass

import android.view.MotionEvent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.mutableFloatStateOf
import dev.amenhancer.glass.GlassPressGeometry.applyDragScale
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.catalog.utils.InteractiveHighlight
import com.kyant.shapes.Capsule
import com.kyant.backdrop.regular.regularGlass
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

class NativeButtonInput {
    internal var receiver: ((Int, Float, Float) -> Unit)? = null
    fun event(action: Int, x: Float, y: Float) { receiver?.invoke(action, x, y) }

    internal var contrast: GlassTextContrast? = null
    val darkFraction get() = contrast?.darkFraction?.invoke()
    internal var scaleX = 1f
    internal var scaleY = 1f
    internal var translation = Offset.Zero
    internal var onReset: (() -> Unit)? = null

    fun resetPress() {
        scaleX = 1f
        scaleY = 1f
        translation = Offset.Zero
        onReset?.invoke()
    }

    fun materialBounds(host: GlassHostView, hintScale: Float) = materialBounds(host.drawingBounds, host.bleed, hintScale)

    internal fun materialBounds(drawingBounds: Rect, bleedPx: Int, hintScale: Float): Rect {
        val body = drawingBounds.deflate(bleedPx.toFloat())
        // The press is centered inside the phone's bottom-anchored hint layer.
        val x = body.center.x + translation.x * hintScale
        val y = body.bottom + (translation.y - body.height / 2f) * hintScale
        val halfWidth = body.width * scaleX * hintScale / 2f
        val halfHeight = body.height * scaleY * hintScale / 2f
        return Rect(x - halfWidth, y - halfHeight, x + halfWidth, y + halfHeight)
    }
}

/** Bottom-tabs panel material with LiquidButton motion; native content and touch ownership. */
@Composable
fun NativeLiquidButton(
    backdrop: Backdrop,
    input: NativeButtonInput,
    expansion: Float = 0f,
    diffusion: Float = GlassPolicy.DIFFUSION,
    clear: Boolean = false,
    @Suppress("UNUSED_PARAMETER") autoClip: Boolean = false,
    miniHeightDp: Int = GlassPolicy.MINI_HEIGHT_DP,
    /** Expanded material bounds for a size-animating host; native content keeps its own size. */
    minLayerSize: IntSize = IntSize.Zero,
    capsuleShape: Shape = Capsule(),
    /** Opt-in: receives the material foreground, or null before a sample and while expanded. */
    onForegroundColor: ((Color?) -> Unit)? = null,
    readExpansion: () -> Float = { expansion },
    transformContent: (Float, Float, Float, Float) -> Unit,
) {
    val isDark = isSystemInDarkTheme()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current.density
    val longSizeDp = remember(density) { mutableFloatStateOf(miniHeightDp.toFloat()) }
    val highlight = remember(scope, longSizeDp) {
        InteractiveHighlight(scope, flexLongSizeDp = { longSizeDp.floatValue })
    }
    // Mini text reverts with the capsule; re-enabling the sampler re-applies the same choice.
    val latestExpansion = rememberUpdatedState(readExpansion)
    val expansionProgress = remember { derivedStateOf(structuralEqualityPolicy()) { latestExpansion.value() } }
    val collapsed by remember { derivedStateOf { expansionProgress.value == 0f } }
    LaunchedEffect(collapsed, highlight) {
        if (!collapsed) highlight.releasePress()
    }
    val sampling = onForegroundColor != null && collapsed
    val contrast = rememberGlassTextContrast(backdrop, isDark, enabled = sampling) { highlight.isInteracting }
    SideEffect { input.contrast = contrast }
    val latestForegroundSink = rememberUpdatedState(onForegroundColor)
    val latestTransform = rememberUpdatedState(transformContent)
    val sampledForeground = contrast?.nativeForeground
    LaunchedEffect(sampling, sampledForeground) { latestForegroundSink.value?.invoke(sampledForeground) }
    DisposableEffect(input, highlight) {
        input.receiver = { action, x, y ->
            when (action) {
                MotionEvent.ACTION_DOWN -> highlight.pressAt(Offset(x, y))
                MotionEvent.ACTION_MOVE -> highlight.moveTo(Offset(x, y))
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> highlight.releasePress()
            }
        }
        input.onReset = {
            highlight.resetPress()
            latestTransform.value(1f, 1f, 0f, 0f)
        }
        onDispose {
            input.receiver = null
            input.contrast = null
            input.onReset = null
            input.resetPress()
            latestTransform.value(1f, 1f, 0f, 0f)
        }
    }
    val shape: () -> Shape = remember(capsuleShape, miniHeightDp) {
        {
            val progress = expansionProgress.value
            if (progress == 0f) capsuleShape
            else RoundedCornerShape(lerp(miniHeightDp / 2f, 24f, progress).dp)
        }
    }
    val layerBlock: GraphicsLayerScope.() -> Unit = remember(highlight, input) {
        {
            applyDragScale(highlight.pressProgress, highlight.offset)
            input.scaleX = scaleX
            input.scaleY = scaleY
            input.translation = Offset(translationX, translationY)
            latestTransform.value(scaleX, scaleY, translationX, translationY)
        }
    }
    val sampleMaterial = contrast?.sampleMaterial
    val material = remember(backdrop, minLayerSize, shape, diffusion, clear, isDark, highlight, sampleMaterial, layerBlock) {
        Modifier.regularGlass(
            backdrop = backdrop,
            minLayerSize = minLayerSize,
            shape = shape,
            diffusion = diffusion,
            clear = clear,
            isDark = isDark,
            darkFraction = contrast?.darkFraction,
            clipContent = false,
            pressGlow = highlight.sampleGlow,
            onSampleMaterial = sampleMaterial,
            layerBlock = layerBlock,
        )
    }
    Box(Modifier.fillMaxSize().onSizeChanged {
        longSizeDp.floatValue = maxOf(it.width, it.height) / density
    }.then(material))
}
