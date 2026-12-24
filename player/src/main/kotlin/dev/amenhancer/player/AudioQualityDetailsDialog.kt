package dev.amenhancer.player

import android.os.Build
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
import androidx.compose.ui.draw.drawBehind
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
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.regular.transitionGlass
import com.kyant.shapes.RoundedRectangle
import dev.amenhancer.module.i18n.ModuleText.OK
import dev.amenhancer.module.i18n.ModuleText.PLAYER_AUDIO_QUALITY_SETTINGS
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

/** Center a width-limited column that can wrap up to the full safe height. */
internal fun audioQualityCardArea(viewport: IntRect, density: Float): IntRect? {
    val width = minOf((312f * density).roundToInt(), viewport.width)
    if (width <= 0 || viewport.height <= 0) return null
    val left = viewport.left + ((viewport.width - width) / 2f).roundToInt()
    return IntRect(left, viewport.top, left + width, viewport.bottom)
}

internal fun audioQualityCardOrigin(area: IntRect, card: IntSize) = IntOffset(
    area.left,
    area.top + ((area.height - card.height) / 2f).roundToInt(),
)

internal fun audioQualityGlassBounds(area: IntRect, card: IntSize, scale: Float): Rect {
    if (card == IntSize.Zero) return Rect.Zero
    val origin = audioQualityCardOrigin(area, card)
    val width = card.width * scale
    val height = card.height * scale
    return Rect(
        Offset(origin.x + (card.width - width) / 2f, origin.y + (card.height - height) / 2f),
        Size(width, height),
    )
}

@Composable
internal fun AudioQualityDetailsDialog(
    quality: PlayerAudioQualityState,
    locale: Locale,
    chrome: StandalonePlayerChromeGeometry,
    backdrop: Backdrop?,
    scale: () -> Float,
    opacity: () -> Float,
    dimming: () -> Float,
    closing: Boolean,
    canOpenAudioQualitySettings: Boolean,
    onDismissRequest: () -> Unit,
    onSettingsRequest: () -> Unit,
) {
    val variant = quality.variant ?: return
    val heading = variant.label(locale)
    val density = LocalDensity.current
    val requestDismiss by rememberUpdatedState { if (!closing) onDismissRequest() }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Box(Modifier.matchParentSize()
            .drawBehind { drawRect(Color.Black.copy(alpha = 0.20f * dimming())) }
            .pointerInput(Unit) { detectTapGestures { requestDismiss() } })

        val viewport = audioQualityCardViewport(IntSize(constraints.maxWidth, constraints.maxHeight),
            chrome.systemBars, chrome.cutout, density.density)
        val area = audioQualityCardArea(viewport, density.density) ?: return@BoxWithConstraints
        val alignment = Alignment { card, _, _ -> audioQualityCardOrigin(area, card) }
        val heightLimit = with(density) { area.height.toDp() }
        var cardSize by remember { mutableStateOf(IntSize.Zero) }
        val useGlass = backdrop != null && Build.VERSION.SDK_INT >= 33
        if (useGlass) {
            val referencePx = with(density) { 64.dp.toPx() }
            val radiusPx = with(density) { QualityCardRadius.toPx() }
            // Fade the face and its exterior shadow together on the fixed viewport.
            Box(Modifier.matchParentSize().graphicsLayer { alpha = opacity() }.transitionGlass(
                backdrop = backdrop,
                materialReferenceSize = Size(referencePx, referencePx),
                diffusion = chrome.diffusion,
                clear = false,
                isDark = true,
                darkFraction = null,
                backgroundAlpha = { if (opacity() > 0f) 0f else 1f },
                bounds = { audioQualityGlassBounds(area, cardSize, scale()) },
                cornerRadius = { radiusPx * scale() },
                snapBoundsToPixels = false,
            ))
        }
        val surface = if (useGlass) Modifier
            else Modifier.background(QualityCardFallback).border(1.dp, Color.White.copy(alpha = .10f), QualityCardShape)
        Column(Modifier.align(alignment).width(with(density) { area.width.toDp() }).heightIn(max = heightLimit)
            .onSizeChanged { cardSize = it }
            .graphicsLayer {
                val currentScale = scale()
                alpha = opacity()
                scaleX = currentScale
                scaleY = currentScale
                transformOrigin = TransformOrigin.Center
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
            .verticalScroll(rememberScrollState(), enabled = !closing)
            .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            Column(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 36.dp, bottom = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val glyph = variant.disclosureAudioQualityVector()
                AudioQualityVectorIcon(
                    glyph, Modifier.padding(bottom = 18.dp).size(glyph.width, glyph.height), Color.White,
                )
                BasicText(heading, style = TextStyle(Color.White, 19.sp, FontWeight.SemiBold, textAlign = TextAlign.Center))
                val body = quality.description(locale)
                val style = TextStyle(Color.White.copy(alpha = .88f), 15.sp, textAlign = TextAlign.Center)
                if (body.isNotEmpty()) BasicText(body, style = style)
                if (quality.hiResAvailable && variant == Variant.Lossless) {
                    BasicText(PLAYER_HI_RES_NOTE.text(locale = locale), style = style)
                }
            }
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (canOpenAudioQualitySettings) {
                    AudioQualityAction(PLAYER_AUDIO_QUALITY_SETTINGS.text(locale = locale), primary = false,
                        enabled = !closing, onClick = onSettingsRequest, modifier = Modifier.weight(1f))
                }
                AudioQualityAction(OK.text(locale = locale), primary = true,
                    enabled = !closing, onClick = requestDismiss, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun AudioQualityAction(
    label: String,
    primary: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val fill = if (primary) {
        if (pressed) Color(0xFFC8C8CE) else Color.White
    } else Color.White.copy(alpha = if (pressed) .26f else .16f)
    Box(modifier.fillMaxHeight().heightIn(min = 48.dp)
        .background(fill, CircleShape)
        .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = 8.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
        BasicText(label, style = TextStyle(if (primary) Color(0xFF222227) else Color.White,
            16.sp, FontWeight.SemiBold, textAlign = TextAlign.Center, lineBreak = LineBreak.Heading))
    }
}
