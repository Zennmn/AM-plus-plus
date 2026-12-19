package dev.amenhancer.glass

import android.graphics.drawable.Drawable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.catalog.utils.InteractiveHighlight
import com.kyant.backdrop.regular.GlassLobe
import com.kyant.backdrop.regular.GlassLobeUnion
import com.kyant.backdrop.regular.regularGlass
import dev.amenhancer.module.hook.TabletLyricVisualPolicy
import kotlin.math.ceil
import kotlin.math.roundToInt

data class LiquidTranslationRow(val label: String, val icon: Drawable? = null)

data class LiquidTranslationBounds(val touch: IntRect, val circle: IntRect, val menu: IntRect, val envelope: IntRect) {
    val maxLensDisplacementPx: Float get() = minOf(menu.width, menu.height) * (75f / 250f)

    companion object {
        fun place(touch: IntRect, viewport: IntRect, density: Float, menuSize: IntSize): LiquidTranslationBounds? {
            val circleSize = (TabletLyricVisualPolicy.TRANSLATION_CIRCLE_DP * density).roundToInt()
            val left = touch.left + (touch.width - circleSize) / 2
            val top = touch.top + (touch.height - circleSize) / 2
            val circle = IntRect(left, top, left + circleSize, top + circleSize)
            val width = minOf(menuSize.width, circle.right - viewport.left)
            val height = minOf(menuSize.height, viewport.bottom - top)
            if (circle.right > viewport.right || top < viewport.top || width < circleSize || height < circleSize) return null
            val menu = IntRect(circle.right - width, top, circle.right, top + height)
            // Reserve eject and absorb travel, the axial kicks and the CASDF neck.
            val extraX = ceil(width * .10f + 8f * density).toInt()
            val absorbRight = ceil(width * .25f + 8f * density).toInt()
            val extraTop = ceil(height * .10f + 24f * density).toInt()
            val extraBottom = ceil(height * .10f + 50f * density).toInt()
            val envelope = IntRect(menu.left - extraX, top - extraTop, menu.right + absorbRight, menu.bottom + extraBottom)
            return LiquidTranslationBounds(touch, circle, menu, envelope)
        }

        fun menuSize(density: Float, rowCount: Int): IntSize =
            IntSize((238 * density).roundToInt(), 2 * (10 * density).roundToInt() + rowCount * (44 * density).roundToInt())
    }
}

@Composable
fun LiquidTranslationMenu(
    backdrop: Backdrop,
    bounds: LiquidTranslationBounds,
    icon: Drawable,
    buttonLabel: String,
    rows: List<LiquidTranslationRow>,
    translationActive: Boolean,
    expanded: Boolean,
    diffusion: Float,
    clear: Boolean,
    adaptiveForeground: Boolean,
    onToggle: () -> Unit,
    onSelect: (Int) -> Unit,
) {
    val density = LocalDensity.current
    val anchor = bounds.circle.toRect()
    val menu = bounds.menu.toRect()
    val radius = with(density) { 34.dp.toPx() }
    val motion = remember(anchor, density.density) {
        LiquidMenuMorphMotion().apply { initialize(anchor, menu, radius, density.density) }
    }
    LaunchedEffect(motion, menu, radius, expanded) {
        motion.updateTarget(menu, radius)
        motion.retarget(expanded)
        if (motion.isRunning) {
            var previous = withFrameNanos { it }
            while (motion.isRunning) {
                val now = withFrameNanos { it }
                motion.advanceBy((now - previous) / 1_000_000_000f)
                previous = now
            }
        }
    }
    val isDark = isSystemInDarkTheme()
    val interaction = remember { MutableInteractionSource() }
    val scope = rememberCoroutineScope()
    val press = remember(scope) {
        InteractiveHighlight(scope, flexLongSizeDp = { TabletLyricVisualPolicy.TRANSLATION_CIRCLE_DP.toFloat() })
    }
    val materialOrigin = Offset(bounds.envelope.left.toFloat(), bounds.envelope.top.toFloat())
    LaunchedEffect(interaction, bounds) {
        val inset = Offset(bounds.touch.left.toFloat(), bounds.touch.top.toFloat()) - materialOrigin
        interaction.interactions.collect {
            when (it) {
                is PressInteraction.Press -> press.pressAt(it.pressPosition + inset)
                is PressInteraction.Release, is PressInteraction.Cancel -> press.releasePress()
            }
        }
    }
    val sampleRegion = remember(bounds, expanded) { (if (expanded) menu else anchor).translate(-materialOrigin) }
    val contrast = rememberGlassTextContrast(backdrop, isDark, adaptiveForeground, sampleBounds = { sampleRegion }) {
        motion.isRunning || press.isInteracting
    }
    val foreground = contrast?.foreground ?: if (isDark) Color.White else Color.Black
    val active = rememberUpdatedState(translationActive)
    val circleSize = with(density) { bounds.circle.width.toDp() }
    val menuSize = IntSize(bounds.menu.width, bounds.menu.height)
    val reservedSize = IntSize(bounds.envelope.width, bounds.envelope.height)
    val material = remember(backdrop, bounds, motion, diffusion, clear, isDark, contrast, press) {
        Modifier.regularGlass(
            backdrop = backdrop,
            shape = { RectangleShape },
            minLayerSize = reservedSize,
            diffusion = diffusion,
            clear = clear,
            isDark = isDark,
            darkFraction = contrast?.darkFraction,
            pressGlow = press.sampleGlow,
            onSampleMaterial = contrast?.sampleMaterial,
            lockCaptureScaleToMinLayerSize = true,
            lobeUnion = {
                val frame = motion.frame
                val lobe = GlassLobe(frame.bounds.translate(-materialOrigin), Offset(frame.radiusX, frame.radiusY))
                val source = GlassLobe(frame.sourceLobe.translate(-materialOrigin),
                    Offset(frame.sourceRadiusX, frame.sourceRadiusY))
                val tint = translationButtonTint(active.value, frame.contentProgress)
                if (motion.isRunning) GlassLobeUnion(lobe, source, frame.smoothing,
                    contentProgress = frame.contentProgress, lensProgress = frame.lensProgress,
                    lensHeight = frame.lensHeight, lensAmount = frame.lensAmount, tint = tint)
                else GlassLobeUnion(if (frame.contentProgress > .5f) lobe else source, null, 0f, tint = tint)
            },
            maxLensDisplacementPx = bounds.maxLensDisplacementPx,
        )
    }
    val actionable = expanded && !motion.isRunning && motion.frame.contentProgress == 1f
    Box(Modifier.fillMaxSize(), contentAlignment = AbsoluteAlignment.TopLeft) {
        Box(Modifier
            .absoluteOffset { IntOffset(bounds.envelope.left, bounds.envelope.top) }
            .wrapContentSize(AbsoluteAlignment.TopLeft, unbounded = true)
            .size(with(density) { reservedSize.width.toDp() }, with(density) { reservedSize.height.toDp() })
            .then(material), contentAlignment = AbsoluteAlignment.TopLeft) {
            if (!actionable) {
                Box(Modifier.fillMaxSize().clipMorphContent {
                    val frame = motion.frame
                    RoundRect(frame.sourceLobe.translate(-materialOrigin), CornerRadius(frame.sourceRadiusX, frame.sourceRadiusY))
                }, contentAlignment = AbsoluteAlignment.TopLeft) {
                    Box(Modifier.size(circleSize).graphicsLayer {
                        val frame = motion.frame
                        val lobe = frame.sourceLobe
                        transformOrigin = TransformOrigin.Center
                        translationX = lobe.center.x - materialOrigin.x - size.width / 2f
                        translationY = lobe.center.y - materialOrigin.y - size.height / 2f
                        scaleX = lobe.width / size.width * frame.sourceZoom
                        scaleY = lobe.height / size.height * frame.sourceZoom
                        alpha = frame.sourceOpacity * (1f - frame.contentProgress)
                        renderEffect = layerBlur(frame.sourceBlur)
                    }
                        .drawWithCache {
                            val glyph = TabletLyricVisualPolicy.TRANSLATION_ICON_DP.dp.roundToPx()
                            val left = (size.width.roundToInt() - glyph) / 2
                            val top = (size.height.roundToInt() - glyph) / 2
                            icon.setBounds(left, top, left + glyph, top + glyph)
                            onDrawBehind {
                                val iconColor = if (active.value)
                                    lerp(Color(0xFF202020), foreground, motion.frame.contentProgress) else foreground
                                icon.setTint(iconColor.toArgb())
                                drawIntoCanvas { icon.draw(it.nativeCanvas) }
                            }
                        })
                }
            }
            if (expanded || motion.isRunning) {
                Box(Modifier.fillMaxSize().clipMorphContent {
                    val frame = motion.frame
                    RoundRect(frame.bounds.translate(-materialOrigin), CornerRadius(frame.radiusX, frame.radiusY))
                }, contentAlignment = AbsoluteAlignment.TopLeft) {
                    Column(
                        Modifier.size(with(density) { menuSize.width.toDp() }, with(density) { menuSize.height.toDp() })
                            .graphicsLayer {
                                val frame = motion.frame
                                val lobe = frame.bounds
                                transformOrigin = TransformOrigin.Center
                                translationX = lobe.center.x - materialOrigin.x - size.width / 2f
                                translationY = lobe.center.y - materialOrigin.y - size.height / 2f
                                scaleX = lobe.width / size.width * frame.contentZoom
                                scaleY = lobe.height / size.height * frame.contentZoom
                                alpha = frame.contentProgress
                                renderEffect = layerBlur(frame.contentBlur)
                                clip = frame.contentBlur > .01f
                            }
                            .verticalScroll(rememberScrollState(), enabled = actionable)
                            .padding(vertical = 10.dp),
                    ) {
                        rows.forEachIndexed { index, row ->
                            if (index > 0) Box(
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(.5.dp)
                                    .background(foreground.copy(alpha = .14f)),
                            )
                            Row(
                                Modifier.fillMaxWidth().height(44.dp)
                                    .clickable(enabled = actionable, onClick = { onSelect(index) })
                                    .padding(horizontal = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                BasicText(row.label, Modifier.weight(1f),
                                    style = TextStyle(color = foreground, fontSize = 16.sp), maxLines = 2)
                                row.icon?.let { endIcon ->
                                    Spacer(Modifier.width(12.dp))
                                    Box(Modifier.size(22.dp).drawWithCache {
                                        val glyph = size.width.roundToInt()
                                        endIcon.setBounds(0, 0, glyph, size.height.roundToInt())
                                        endIcon.setTint(foreground.toArgb())
                                        onDrawBehind { drawIntoCanvas { endIcon.draw(it.nativeCanvas) } }
                                    })
                                }
                            }
                        }
                    }
                }
            }
        }
        if (!actionable) {
            Box(Modifier.absoluteOffset { IntOffset(bounds.touch.left, bounds.touch.top) }
                .size(with(density) { bounds.touch.width.toDp() }, with(density) { bounds.touch.height.toDp() })
                .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onToggle)
                .semantics {
                    contentDescription = buttonLabel
                    this.selected = translationActive
                })
        }
    }
}

private fun IntRect.toRect() = Rect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())

internal fun translationButtonTint(active: Boolean, contentProgress: Float): Color =
    if (active) Color.White.copy(alpha = .84f * (1f - contentProgress)) else Color.Transparent

private fun layerBlur(radius: Float): BlurEffect? =
    if (radius > .01f) BlurEffect(radiusX = radius, radiusY = radius, edgeTreatment = TileMode.Clamp) else null

/** Keep magnified foreground inside its moving lobe; the backdrop uses the shared field. */
private fun Modifier.clipMorphContent(lobe: () -> RoundRect): Modifier = drawWithCache {
    val path = Path()
    onDrawWithContent {
        path.rewind()
        path.addRoundRect(lobe())
        clipPath(path) { this@onDrawWithContent.drawContent() }
    }
}
