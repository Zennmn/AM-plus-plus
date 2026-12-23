package dev.amenhancer.glass

import android.graphics.drawable.Drawable
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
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
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.DpSize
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
import com.kyant.backdrop.regular.regularGlassCaptureOutsetPx
import dev.amenhancer.module.hook.TabletLyricVisualPolicy
import kotlinx.coroutines.flow.first
import kotlin.math.ceil
import kotlin.math.roundToInt

data class LiquidTranslationRow(val label: String, val icon: Drawable? = null)

val LiquidTranslationFallbackColor = Color(0xA6242428)

data class LiquidTranslationBounds(
    val touch: IntRect, val circle: IntRect, val menu: IntRect, val envelope: IntRect,
    val anchor: Anchor = Anchor.TopEnd,
) {
    /** Physical screen corners. Their edges are shared by the circle and the panel. */
    enum class Anchor(val menuPaddingDp: Int) { TopEnd(10), BottomStart(2) }

    val maxLensDisplacementPx: Float get() = minOf(menu.width, menu.height) * (75f / 250f)

    fun materialBounds(useEnvelope: Boolean): IntRect = if (useEnvelope) envelope else circle

    internal fun movingTouch(sourceCenter: Offset): IntRect {
        val offset = sourceCenter - circle.toRect().center
        return touch.translate(IntOffset(offset.x.roundToInt(), offset.y.roundToInt()))
    }

    fun captureBounds(density: Float, useEnvelope: Boolean): IntRect {
        val material = materialBounds(useEnvelope)
        val lens = if (useEnvelope) maxLensDisplacementPx else 0f
        val outset = ceil(regularGlassCaptureOutsetPx(minOf(material.width, material.height).toFloat(), density, lens)).toInt()
        return IntRect(material.left - outset, material.top - outset, material.right + outset, material.bottom + outset)
    }

    companion object {
        fun place(
            touch: IntRect, viewport: IntRect, density: Float, menuSize: IntSize,
            anchor: Anchor = Anchor.TopEnd, circleDp: Int = TabletLyricVisualPolicy.TRANSLATION_CIRCLE_DP,
        ): LiquidTranslationBounds? {
            val bottomStart = anchor == Anchor.BottomStart
            val circleSize = (circleDp * density).roundToInt()
            val left = touch.left + (touch.width - circleSize) / 2
            val top = touch.top + (touch.height - circleSize) / 2
            val circle = IntRect(left, top, left + circleSize, top + circleSize)
            val width = minOf(menuSize.width, if (bottomStart) viewport.right - left else circle.right - viewport.left)
            val height = minOf(menuSize.height, if (bottomStart) circle.bottom - viewport.top else viewport.bottom - top)
            if (left < viewport.left || circle.right > viewport.right || top < viewport.top || circle.bottom > viewport.bottom ||
                width < circleSize || height < circleSize) return null
            val menu = if (bottomStart) IntRect(left, circle.bottom - height, left + width, circle.bottom)
            else IntRect(circle.right - width, top, circle.right, top + height)
            // Reserve eject and absorb travel, the axial kicks and the CASDF neck.
            val extraX = ceil(width * .10f + 8f * density).toInt()
            val absorbX = ceil(width * .25f + 8f * density).toInt()
            val recoilY = ceil(height * .10f + 24f * density).toInt()
            val ejectY = ceil(height * .10f + 50f * density).toInt()
            val envelope = if (bottomStart) IntRect(menu.left - absorbX, menu.top - ejectY, menu.right + extraX, menu.bottom + recoilY)
            else IntRect(menu.left - extraX, menu.top - recoilY, menu.right + absorbX, menu.bottom + ejectY)
            return LiquidTranslationBounds(touch, circle, menu, envelope, anchor)
        }

        fun menuSize(density: Float, rowCount: Int, anchor: Anchor = Anchor.TopEnd): IntSize =
            IntSize((238 * density).roundToInt(), 2 * (anchor.menuPaddingDp * density).roundToInt() + rowCount * (44 * density).roundToInt())
    }
}

@Composable
fun LiquidTranslationMenu(
    backdrop: Backdrop?,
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
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onEnvelopeChanged: (Boolean) -> Unit = {},
    onMovingTouchChanged: ((() -> IntRect)?) -> Unit = {},
) {
    val density = LocalDensity.current
    val anchor = bounds.circle.toRect()
    val menu = bounds.menu.toRect()
    val bottomStart = bounds.anchor == LiquidTranslationBounds.Anchor.BottomStart
    val radius = with(density) { (if (bottomStart) 28.dp else 34.dp).toPx() }
    val motion = remember(anchor, density.density, bottomStart) {
        LiquidMenuMorphMotion().apply { initialize(anchor, menu, radius, density.density, opensAbove = bottomStart) }
    }
    LaunchedEffect(motion, menu, radius, expanded, bottomStart) {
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
    // Keep the open pose in the envelope until retargeting has begun on the first closing frame.
    val useEnvelope by remember(motion, expanded) {
        derivedStateOf { expanded || motion.isRunning || motion.frame.contentProgress > 0f }
    }
    val materialBounds = bounds.materialBounds(useEnvelope)
    val materialOrigin = Offset(materialBounds.left.toFloat(), materialBounds.top.toFloat())
    val glassBackdrop = backdrop.takeIf { Build.VERSION.SDK_INT >= 33 }
    val isDark = isSystemInDarkTheme()
    val interaction = remember { MutableInteractionSource() }
    val scope = rememberCoroutineScope()
    val circleSize = with(density) { bounds.circle.width.toDp() }
    val press = remember(scope, circleSize) {
        InteractiveHighlight(scope, flexLongSizeDp = { circleSize.value })
    }
    val touchOrigin = rememberUpdatedState(Offset(bounds.touch.left.toFloat(), bounds.touch.top.toFloat()))
    LaunchedEffect(interaction, press) {
        interaction.interactions.collect {
            when (it) {
                is PressInteraction.Press -> press.pressAt(it.pressPosition + touchOrigin.value)
                is PressInteraction.Release, is PressInteraction.Cancel -> press.releasePress()
            }
        }
    }
    val sampleRegion = (if (expanded) menu else anchor).translate(-materialOrigin)
    val contrast = rememberGlassTextContrast(glassBackdrop, isDark, adaptiveForeground, sampleBounds = { sampleRegion }) {
        motion.isRunning || press.isInteracting
    }
    val foreground = contrast?.foreground ?: if (glassBackdrop == null || isDark) Color.White else Color.Black
    val active = rememberUpdatedState(translationActive)
    val menuSize = IntSize(bounds.menu.width, bounds.menu.height)
    val materialSize = IntSize(materialBounds.width, materialBounds.height)
    val material = remember(glassBackdrop, bounds, materialBounds, useEnvelope, motion, diffusion, clear, isDark, contrast, press) {
        val lobes = {
            val frame = motion.frame
            val lobe = GlassLobe(frame.bounds.translate(-materialOrigin), Offset(frame.radiusX, frame.radiusY))
            val source = GlassLobe(frame.sourceLobe.translate(-materialOrigin), Offset(frame.sourceRadiusX, frame.sourceRadiusY))
            val tint = translationButtonTint(active.value, frame.contentProgress)
            if (motion.isRunning) GlassLobeUnion(lobe, source, frame.smoothing,
                contentProgress = frame.contentProgress, lensProgress = frame.lensProgress,
                lensHeight = frame.lensHeight, lensAmount = frame.lensAmount, tint = tint)
            else GlassLobeUnion(if (frame.contentProgress > .5f) lobe else source, null, 0f, tint = tint)
        }
        if (glassBackdrop == null) Modifier.plainMaterial(lobes) else Modifier.regularGlass(
            backdrop = glassBackdrop, shape = { RectangleShape },
            minLayerSize = if (useEnvelope) materialSize else IntSize.Zero,
            diffusion = diffusion, clear = clear, isDark = isDark,
            darkFraction = contrast?.darkFraction, onSampleMaterial = contrast?.sampleMaterial,
            pressGlow = { size -> press.sampleGlow(size)?.let { it.copy(position = it.position - materialOrigin) } },
            lockCaptureScaleToMinLayerSize = true, lobeUnion = lobes,
            maxLensDisplacementPx = if (useEnvelope) bounds.maxLensDisplacementPx else 0f,
        )
    }
    val settledOpen = expanded && !motion.isRunning && motion.frame.contentProgress == 1f
    var menuReadable by remember(motion, expanded) { mutableStateOf(false) }
    LaunchedEffect(motion, expanded) {
        if (expanded) {
            // At 95% opacity the menu text blur is at most 0.2dp. Keep row input through spring recoil.
            snapshotFlow { motion.frame.contentProgress }.first { it >= .95f }
            menuReadable = true
        }
    }
    val actionable = enabled && menuReadable
    val closeMenu by rememberUpdatedState(onToggle)
    val panelInput = if (actionable) Modifier.pointerInput(menu, materialOrigin) {
        // Match the host's menu bounds before the scaled rows can claim an outside tap.
        awaitEachGesture {
            val down = awaitFirstDown(pass = PointerEventPass.Initial)
            if (!menu.contains(down.position + materialOrigin)) {
                down.consume()
                waitForUpOrCancellation(PointerEventPass.Initial)?.let {
                    it.consume()
                    closeMenu()
                }
            }
        }
    } else Modifier
    val movingTouch = useEnvelope && !menuReadable
    val movingTouchBounds = { bounds.movingTouch(motion.frame.sourceLobe.center) }
    SideEffect {
        onEnvelopeChanged(useEnvelope)
        // The native host reads the same live bounds during dispatch.
        onMovingTouchChanged(movingTouchBounds.takeIf { movingTouch })
    }
    Box(modifier.fillMaxSize(), contentAlignment = AbsoluteAlignment.TopLeft) {
        // Discard the reserved material node and its atlas when the source circle lands.
        key(useEnvelope) {
            Box(Modifier
                .absoluteOffset { IntOffset(materialBounds.left, materialBounds.top) }
                .wrapContentSize(AbsoluteAlignment.TopLeft, unbounded = true)
                .size(with(density) { materialSize.width.toDp() }, with(density) { materialSize.height.toDp() })
                .then(material), contentAlignment = AbsoluteAlignment.TopLeft) {
                if (!settledOpen) {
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
                                val glyph = (if (bottomStart) 24 else TabletLyricVisualPolicy.TRANSLATION_ICON_DP).dp.roundToPx()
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
                if (useEnvelope) {
                    Box(Modifier.fillMaxSize().then(panelInput).clipMorphContent {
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
                                .padding(vertical = bounds.anchor.menuPaddingDp.dp),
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
        }
        val touchSize = with(density) { DpSize(bounds.touch.width.toDp(), bounds.touch.height.toDp()) }
        TranslationToggleTarget(touchSize, { movingTouchBounds().topLeft },
            visible = movingTouch, enabled, onToggle, Modifier.clearAndSetSemantics {})
        TranslationToggleTarget(touchSize, { bounds.touch.topLeft }, visible = !menuReadable, enabled, onToggle,
            Modifier.semantics {
                contentDescription = buttonLabel
                this.selected = translationActive
            }, interaction)
    }
}

@Composable
private fun TranslationToggleTarget(
    size: DpSize, offset: () -> IntOffset, visible: Boolean, enabled: Boolean, onToggle: () -> Unit,
    modifier: Modifier, interaction: MutableInteractionSource? = null,
) {
    val currentOffset by rememberUpdatedState(offset)
    var pressedOffset by remember { mutableStateOf<IntOffset?>(null) }
    if (!visible && pressedOffset == null) return
    // Keep the hit target where the tap began, including when the menu settles before release.
    Box(Modifier.absoluteOffset { pressedOffset ?: currentOffset() }.size(size)
        .pointerInput(enabled) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                pressedOffset = currentOffset()
                try {
                    waitForUpOrCancellation(PointerEventPass.Initial)
                } finally {
                    pressedOffset = null
                }
            }
        }
        .then(modifier)
        .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onToggle))
}

private fun Modifier.plainMaterial(lobes: () -> GlassLobeUnion): Modifier = drawWithCache {
    val path = Path()
    onDrawBehind {
        val union = lobes()
        path.rewind()
        path.addRoundRect(RoundRect(union.primary.bounds, CornerRadius(union.primary.radii.x, union.primary.radii.y)))
        union.secondary?.let { path.addRoundRect(RoundRect(it.bounds, CornerRadius(it.radii.x, it.radii.y))) }
        drawPath(path, union.tint.compositeOver(LiquidTranslationFallbackColor))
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
