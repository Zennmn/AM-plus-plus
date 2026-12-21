package dev.amenhancer.player

import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.regular.transitionGlass
import com.kyant.shapes.RoundedRectangle
import dev.amenhancer.module.i18n.ModuleText.OK
import dev.amenhancer.module.i18n.ModuleText.PLAYER_HI_RES_NOTE
import dev.amenhancer.player.contract.PlayerAudioQualityState
import dev.amenhancer.player.contract.PlayerAudioQualityState.Variant
import dev.amenhancer.player.contract.PlayerInsets
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import java.util.Locale
import kotlin.math.roundToInt

private val QualityCardRadius = 34.dp
private val QualityCardShape = RoundedRectangle(QualityCardRadius)
private val QualityCardFallback = Brush.verticalGradient(listOf(Color(0xD934353D), Color(0xE822232A)))

internal fun audioQualityCardViewport(size: IntSize, bars: PlayerInsets, cutout: PlayerInsets, density: Float): IntRect {
    val margin = (16f * density).roundToInt()
    val left = (maxOf(bars.left, cutout.left, 0) + margin).coerceAtMost(size.width)
    val top = maxOf(bars.top, cutout.top, 0).coerceAtMost(size.height)
    val right = (size.width - maxOf(bars.right, cutout.right, 0) - margin).coerceAtLeast(left)
    val bottom = (size.height - maxOf(bars.bottom, cutout.bottom, 0)).coerceAtLeast(top)
    return IntRect(left, top, right, bottom)
}

/** The card can wrap its content up to this height and sits against the bottom when anchored. */
internal fun audioQualityCardArea(viewport: IntRect, rail: Offset?, density: Float): IntRect? {
    val width = minOf((312f * density).roundToInt(), viewport.width)
    val bottom = if (rail == null) viewport.bottom else minOf(viewport.bottom, (rail.y - 10f * density).roundToInt())
    if (width <= 0 || bottom <= viewport.top) return null
    val center = rail?.x ?: (viewport.left + viewport.right) / 2f
    val left = (center - width / 2f).roundToInt().coerceIn(viewport.left, viewport.right - width)
    return IntRect(left, viewport.top, left + width, bottom)
}

private fun qualityScale(reveal: Float) = .86f + .14f * reveal

@Composable
internal fun AudioQualityDetailsDialog(
    quality: PlayerAudioQualityState,
    locale: Locale,
    chrome: StandalonePlayerChromeGeometry,
    backdrop: Backdrop?,
    rail: Offset?,
    reveal: () -> Float,
    closing: Boolean,
    onDismissRequest: () -> Unit,
) {
    val variant = quality.variant ?: return
    val heading = variant.label(locale)
    val density = LocalDensity.current
    val requestDismiss by rememberUpdatedState { if (!closing) onDismissRequest() }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { requestDismiss() } })

        val viewport = audioQualityCardViewport(IntSize(constraints.maxWidth, constraints.maxHeight),
            chrome.systemBars, chrome.cutout, density.density)
        val centered = audioQualityCardArea(viewport, null, density.density) ?: return@BoxWithConstraints
        val anchored = rail?.let { audioQualityCardArea(viewport, it, density.density) }
        val area = anchored ?: centered
        val reference by animateOffsetAsState(
            Offset(area.left.toFloat(), anchored?.bottom?.toFloat() ?: (centered.top + centered.bottom) / 2f),
            tween(160), label = "Audio quality anchor",
        )
        val verticalBias by animateFloatAsState(if (anchored == null) .5f else 1f, tween(160),
            label = "Audio quality alignment")
        fun cardOrigin(card: IntSize) = IntOffset(
            reference.x.roundToInt().coerceIn(viewport.left, viewport.right - card.width),
            (reference.y - verticalBias * card.height).roundToInt().coerceIn(viewport.top, area.bottom - card.height),
        )
        val alignment = Alignment { card, _, _ -> cardOrigin(card) }
        val heightLimit = with(density) { area.height.toDp() }
        val risePx = with(density) { 14.dp.toPx() }
        var cardSize by remember { mutableStateOf(IntSize.Zero) }
        val useGlass = backdrop != null && Build.VERSION.SDK_INT >= 33
        if (useGlass) {
            val referencePx = with(density) { 64.dp.toPx() }
            val radiusPx = with(density) { QualityCardRadius.toPx() }
            // Keep TransitionGlass on the full viewport so exterior shadow is unclipped and hits the warmed mip level.
            Box(Modifier.matchParentSize().graphicsLayer { alpha = reveal() }.transitionGlass(
                backdrop = backdrop,
                materialReferenceSize = Size(referencePx, referencePx),
                diffusion = chrome.diffusion,
                clear = false,
                isDark = true,
                darkFraction = null,
                backgroundAlpha = { 1f - reveal() },
                bounds = {
                    if (cardSize.width <= 0 || cardSize.height <= 0) Rect.Zero
                    else {
                        val progress = reveal()
                        val scale = qualityScale(progress)
                        val origin = cardOrigin(cardSize)
                        val width = cardSize.width * scale
                        val height = cardSize.height * scale
                        val left = origin.x + (cardSize.width - width) / 2f
                        val bottom = origin.y + cardSize.height + (1f - progress) * risePx
                        Rect(left, bottom - height, left + width, bottom)
                    }
                },
                cornerRadius = { radiusPx * qualityScale(reveal()) },
            ))
        }
        val surface = if (useGlass) Modifier
            else Modifier.background(QualityCardFallback).border(1.dp, Color.White.copy(alpha = .10f), QualityCardShape)
        val scroll = rememberScrollState()
        val pinAction = heightLimit >= 120.dp
        Column(Modifier.align(alignment).width(with(density) { area.width.toDp() }).heightIn(max = heightLimit)
            .onSizeChanged { cardSize = it }
            .graphicsLayer {
                val progress = reveal()
                val scale = qualityScale(progress)
                alpha = progress
                scaleX = scale
                scaleY = scale
                translationY = (1f - progress) * risePx
                transformOrigin = TransformOrigin(.5f, 1f)
                shape = QualityCardShape
                clip = true
            }.then(surface).semantics {
                dialog()
                paneTitle = heading
                dismiss {
                    requestDismiss()
                    true
                }
            }.pointerInput(Unit) { detectTapGestures {} }
            .then(if (pinAction) Modifier else Modifier.verticalScroll(scroll, enabled = !closing))
            .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            val details = if (pinAction) Modifier.weight(1f, fill = false).verticalScroll(scroll, enabled = !closing)
                else Modifier
            Column(details.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 22.dp, bottom = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (variant == Variant.Lossless || variant == Variant.HiResLossless) {
                    Icon(Glyph.Wave, Modifier.size(48.dp))
                }
                BasicText(heading, style = TextStyle(Color.White, 19.sp, FontWeight.SemiBold, textAlign = TextAlign.Center))
                val body = quality.description(locale)
                val style = TextStyle(Color.White.copy(alpha = .88f), 15.sp, textAlign = TextAlign.Center)
                if (body.isNotEmpty()) BasicText(body, style = style)
                if (quality.hiResAvailable && variant == Variant.Lossless) {
                    BasicText(PLAYER_HI_RES_NOTE.text(locale = locale), style = style)
                }
            }
            val interaction = remember { MutableInteractionSource() }
            val pressed by interaction.collectIsPressedAsState()
            var confirmed by remember { mutableStateOf(false) }
            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(CircleShape)
                .background(if (pressed || confirmed) Color(0xFFC8C8CE) else Color.White)
                .clickable(interactionSource = interaction, indication = null, enabled = !closing, role = Role.Button) {
                    confirmed = true
                    requestDismiss()
                }.padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                BasicText(OK.text(locale = locale), style = TextStyle(Color(0xFF222227), 16.sp, FontWeight.SemiBold,
                    textAlign = TextAlign.Center))
            }
        }
    }
}
