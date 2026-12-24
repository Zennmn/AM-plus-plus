/*
 * Menu layout and placement adapted from Glasmio IosCascadingMenu.kt and IosMenus.kt.
 * Copyright 2026 NEORUAA and Glasmio contributors. Apache License 2.0.
 */
package dev.amenhancer.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextMotion
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.catalog.utils.InteractiveHighlight
import com.kyant.backdrop.isRuntimeShaderSupported
import com.kyant.backdrop.regular.GlassLobe
import com.kyant.backdrop.regular.GlassLobeUnion
import com.kyant.backdrop.regular.regularGlass
import com.kyant.shapes.Capsule
import dev.amenhancer.glass.LiquidMenuMorphFrame
import dev.amenhancer.glass.LiquidMenuMorphMotion
import dev.amenhancer.glass.clipMorphContent
import dev.amenhancer.glass.morphMenuContent
import dev.amenhancer.glass.rememberGlassTextContrast
import dev.amenhancer.module.hook.PlaybackTitleAction
import dev.amenhancer.module.hook.PlaybackTitleDestination.*
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal data class PlayerTitleMenuAnchor(val title: Rect, val pane: Rect?)

internal data class PlayerTitleMenuPlacement(
    val bounds: IntRect,
    val source: IntRect,
    val opensAbove: Boolean,
    val envelope: IntRect,
    val maxLensDisplacementPx: Float,
)

/** Center in the usable pane, and keep the complete visible panel on one side of the title. */
internal fun playerTitleMenuPlacement(
    title: IntRect, viewport: IntRect, preferred: IntSize, density: Float,
): PlayerTitleMenuPlacement? {
    val visibleTitle = IntRect(maxOf(title.left, viewport.left), maxOf(title.top, viewport.top),
        minOf(title.right, viewport.right), minOf(title.bottom, viewport.bottom))
    if (visibleTitle.width <= 0 || visibleTitle.height <= 0) return null
    val horizontalInset = (12f * density).roundToInt()
    val width = minOf(preferred.width, (viewport.width - 2 * horizontalInset).coerceAtLeast(1))
    val left = viewport.left + (viewport.width - width) / 2
    val roomBelow = (viewport.bottom - title.bottom).coerceAtLeast(0)
    val roomAbove = (title.top - viewport.top).coerceAtLeast(0)
    val opensAbove = roomBelow < preferred.height && roomAbove > roomBelow
    val height = minOf(preferred.height, if (opensAbove) roomAbove else roomBelow)
    if (height <= 0) return null
    val top = if (opensAbove) title.top - height else title.bottom
    val shell = IntRect(left, top, left + width, top + height)

    val diameter = minOf((28f * density).roundToInt(), width, visibleTitle.height)
    val sourceLeft = (shell.center.x - diameter / 2).coerceIn(shell.left, shell.right - diameter)
    val sourceTop = if (opensAbove) visibleTitle.top else visibleTitle.bottom - diameter
    val source = IntRect(sourceLeft, sourceTop, sourceLeft + diameter, sourceTop + diameter)

    // The lobe starts from square base geometry. Short, wide shells need room along the
    // opening axis while height and scale catch up, as well as for recoil and the axial kick.
    val extraX = ceil(width * .10f + 8f * density).toInt()
    val heightAllowance = height * .10f + (width - height).coerceAtLeast(0) * .25f
    val recoilY = ceil(heightAllowance + 24f * density).toInt()
    val ejectY = ceil(heightAllowance + 80f * density).toInt()
    val envelope = IntRect(
        minOf(shell.left, source.left) - extraX,
        minOf(shell.top, source.top) - if (opensAbove) ejectY else recoilY,
        maxOf(shell.right, source.right) + extraX,
        maxOf(shell.bottom, source.bottom) + if (opensAbove) recoilY else ejectY,
    )
    // Regular glass adds this optical padding to the fixed material capture.
    val maxLensDisplacement = minOf(maxOf(diameter, minOf(width, height)).toFloat(), 250f * density) * (75f / 250f)
    return PlayerTitleMenuPlacement(shell, source, opensAbove, envelope, maxLensDisplacement)
}

private val titleMenuCornerRadius = 34.dp
private val titleMenuItemShape = Capsule()
private val titleMenuPadding = 10.dp
private val titleMenuTextStyle = TextStyle(
    fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal,
    platformStyle = PlatformTextStyle(includeFontPadding = false), textMotion = TextMotion.Animated,
)
private val titleMenuSubtitleStyle = titleMenuTextStyle.copy(fontSize = 13.sp, lineHeight = 18.sp)

@Composable
internal fun PlayerTitleNavigationMenu(
    rows: List<PlaybackTitleAction>,
    artist: String,
    album: String,
    anchor: PlayerTitleMenuAnchor,
    insets: IntRect,
    chrome: StandalonePlayerChromeGeometry,
    backdrop: Backdrop?,
    locale: Locale,
    dismissRequested: Boolean,
    onDismissRequest: () -> Unit,
    onClosed: (Int?) -> Unit,
) {
    val labels = remember(rows, locale) {
        rows.map { row ->
            when (row.destination) {
                Artist -> ModuleText.PLAYER_GO_TO_ARTIST
                Album -> ModuleText.PLAYER_GO_TO_ALBUM
                Playlist -> ModuleText.PLAYER_GO_TO_PLAYLIST
            }.text(locale = locale)
        }
    }
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val labelWidth = labels.maxOf { measurer.measure(it, style = titleMenuTextStyle, maxLines = 1).size.width }
    val rowHeight = with(density) {
        val textHeight = titleMenuTextStyle.lineHeight.toPx() + titleMenuSubtitleStyle.lineHeight.toPx()
        maxOf(56.dp, textHeight.toDp() + 8.dp)
    }
    val preferred = with(density) {
        IntSize(maxOf(238.dp.roundToPx(), labelWidth + 104.dp.roundToPx()),
            rows.size * rowHeight.roundToPx() + 2 * titleMenuPadding.roundToPx())
    }
    var geometry by remember(anchor, insets) { mutableStateOf<Pair<IntRect, IntRect>?>(null) }
    val measured = geometry
    val placement = measured?.let { (title, viewport) ->
        playerTitleMenuPlacement(title, viewport, preferred, density.density)
    }
    var selection by remember { mutableStateOf<Int?>(null) }
    val finish by rememberUpdatedState(onClosed)
    val dismissMenu by rememberUpdatedState(onDismissRequest)
    Box(Modifier.fillMaxSize().onGloballyPositioned { coordinates ->
        val bounds = IntRect(insets.left, insets.top,
            coordinates.size.width - insets.right, coordinates.size.height - insets.bottom)
        val viewport = anchor.pane?.let { pane ->
            val local = coordinates.localTitleMenuRect(pane)
            IntRect(maxOf(bounds.left, local.left), maxOf(bounds.top, local.top),
                minOf(bounds.right, local.right), minOf(bounds.bottom, local.bottom))
        } ?: bounds
        geometry = coordinates.localTitleMenuRect(anchor.title) to viewport
    }, contentAlignment = AbsoluteAlignment.TopLeft) {
        if (placement == null) {
            LaunchedEffect(measured != null, dismissRequested) {
                if (measured != null || dismissRequested) finish(null)
            }
            Box(Modifier.matchParentSize().playerClick(onClick = onDismissRequest).clearAndSetSemantics {})
            return@Box
        }

        val shell = placement.bounds.toRect()
        val source = placement.source.toRect()
        val radius = with(density) { titleMenuCornerRadius.toPx() }
        val motion = remember(source, density.density, placement.opensAbove) {
            LiquidMenuMorphMotion().apply {
                initialize(source, shell, radius, density.density, opensAbove = placement.opensAbove)
            }
        }
        val surfaceAlpha = remember(motion) { Animatable(0f) }
        LaunchedEffect(motion, shell, radius, dismissRequested) {
            motion.updateTarget(shell, radius)
            if (dismissRequested) {
                coroutineScope {
                    val morph = launch { motion.animateTo(expanded = false) }
                    surfaceAlpha.animateTo(0f, tween(240))
                    morph.cancel()
                }
                finish(selection)
            } else {
                coroutineScope {
                    launch { surfaceAlpha.animateTo(1f, tween(120)) }
                    launch { motion.animateTo(expanded = true) }
                }
            }
        }
        val interactive by remember(motion, dismissRequested) {
            derivedStateOf { !dismissRequested && selection == null && motion.frame.contentProgress >= .95f }
        }
        val envelope = placement.envelope
        val materialOrigin = envelope.toRect().topLeft
        val envelopeSize = IntSize(envelope.width, envelope.height)
        val glassBackdrop = backdrop?.takeIf { isRuntimeShaderSupported() }
        val contrast = rememberGlassTextContrast(glassBackdrop, chrome.isDark, chrome.adaptiveForeground,
            sampleBounds = { shell.translate(-materialOrigin) }, paused = { motion.isRunning })
        val foreground = contrast?.foreground ?: playerFallbackForeground(chrome.isDark)
        val secondary = lerp(Color.Black.copy(alpha = .58f), Color(0xB2EBEBF5),
            contrast?.darkFraction?.invoke() ?: if (chrome.isDark) 1f else 0f)
        val material = remember(glassBackdrop, chrome.isDark, chrome.diffusion, contrast, envelope, motion,
            placement.maxLensDisplacementPx) {
            if (glassBackdrop == null) {
                val color = playerFallbackMaterialColor(chrome.isDark)
                Modifier.drawBehind {
                    val frame = motion.frame
                    val lobe = frame.bounds.translate(-materialOrigin)
                    drawRoundRect(color, lobe.topLeft, lobe.size, CornerRadius(frame.radiusX, frame.radiusY),
                        alpha = frame.contentProgress)
                }
            } else {
                Modifier.regularGlass(glassBackdrop, shape = { RectangleShape }, isDark = chrome.isDark,
                    diffusion = chrome.diffusion, minLayerSize = envelopeSize, lockCaptureScaleToMinLayerSize = true,
                    onSampleMaterial = contrast?.sampleMaterial, darkFraction = contrast?.darkFraction,
                    lobeUnion = {
                        val frame = motion.frame
                        GlassLobeUnion(
                            GlassLobe(frame.bounds.translate(-materialOrigin), Offset(frame.radiusX, frame.radiusY)),
                            secondary = null, smoothing = 0f, contentProgress = frame.contentProgress,
                            lensProgress = frame.lensProgress, lensHeight = frame.lensHeight, lensAmount = frame.lensAmount,
                        )
                    },
                    maxLensDisplacementPx = placement.maxLensDisplacementPx,
                )
            }
        }
        Box(Modifier.matchParentSize().pointerInput(motion) {
            awaitEachGesture {
                val down = awaitFirstDown(pass = PointerEventPass.Initial)
                if (!motion.frame.roundRect().contains(down.position)) {
                    down.consume()
                    waitForUpOrCancellation(PointerEventPass.Initial)?.let {
                        it.consume()
                        dismissMenu()
                    }
                }
            }
        }, contentAlignment = AbsoluteAlignment.TopLeft) {
            Box(Modifier.absoluteOffset { envelope.topLeft }
                .wrapContentSize(AbsoluteAlignment.TopLeft, unbounded = true)
                .size(with(density) { DpSize(envelopeSize.width.toDp(), envelopeSize.height.toDp()) })
                .graphicsLayer { alpha = surfaceAlpha.value.coerceIn(0f, 1f) }
                .then(material)
                .clipMorphContent { motion.frame.roundRect(materialOrigin) },
                contentAlignment = AbsoluteAlignment.TopLeft) {
                Column(Modifier.size(with(density) { DpSize(shell.width.toDp(), shell.height.toDp()) })
                    .morphMenuContent(materialOrigin) { motion.frame }
                    .semantics {
                        paneTitle = ModuleText.PLAYER_TITLE_NAVIGATION.text(locale = locale)
                        dismiss { onDismissRequest(); true }
                    }
                    .padding(titleMenuPadding)
                    .verticalScroll(rememberScrollState(), enabled = interactive)) {
                    rows.forEachIndexed { position, row ->
                        val subtitle = when (row.destination) {
                            Artist -> artist.ifBlank { row.subtitle.orEmpty() }
                            Album -> album.ifBlank { row.subtitle.orEmpty() }
                            Playlist -> row.subtitle.orEmpty()
                        }
                        val icon = when (row.destination) {
                            Artist -> Glyph.TitleArtist
                            Album -> Glyph.TitleAlbum
                            Playlist -> Glyph.TitlePlaylist
                        }
                        TitleNavigationRow(labels[position], subtitle.ifBlank { "—" }, icon, rowHeight,
                            foreground, secondary, interactive) {
                            if (selection == null && !dismissRequested) {
                                selection = position
                                onDismissRequest()
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun IntRect.toRect() = Rect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())

private fun LiquidMenuMorphFrame.roundRect(origin: Offset = Offset.Zero) =
    RoundRect(bounds.translate(-origin), CornerRadius(radiusX, radiusY))

private fun LayoutCoordinates.localTitleMenuRect(windowRect: Rect): IntRect {
    val start = windowToLocal(windowRect.topLeft)
    val end = windowToLocal(windowRect.bottomRight)
    return IntRect(start.x.roundToInt(), start.y.roundToInt(), end.x.roundToInt(), end.y.roundToInt())
}

@Composable
private fun TitleNavigationRow(
    title: String, subtitle: String, icon: Glyph, height: Dp, foreground: Color, secondary: Color,
    interactive: Boolean, onClick: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val highlight = remember(scope) { InteractiveHighlight(scope, shape = titleMenuItemShape) }
    Row(Modifier.fillMaxWidth().height(height)
        .clickable(interactionSource = null, indication = null, enabled = interactive, role = Role.Button, onClick = onClick)
        .then(highlight.modifier)
        .then(if (interactive) highlight.gestureModifier else Modifier)
        .padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, Modifier.size(20.dp), foreground)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            BasicText(title, style = titleMenuTextStyle.copy(color = foreground), maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText(subtitle, style = titleMenuSubtitleStyle.copy(color = secondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
