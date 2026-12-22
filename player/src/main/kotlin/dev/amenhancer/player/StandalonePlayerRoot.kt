package dev.amenhancer.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.media.ImageReader
import android.os.Build
import android.os.Looper
import android.os.MessageQueue
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.regular.recordTransitionGlassWarmup
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.player.background.PlayerBackgroundMotion
import dev.amenhancer.player.background.PlayerFluidBackground
import dev.amenhancer.player.background.readBitmap
import dev.amenhancer.player.contract.*
import dev.amenhancer.player.sheet.PlayerSheetContainer
import dev.amenhancer.player.sheet.PlayerSheetState
import dev.amenhancer.player.sheet.SheetArtwork
import dev.amenhancer.player.sheet.playerContentAlpha
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val PlayerIdleTimeoutMs = 100L

private suspend fun awaitPlayerIdle() = suspendCancellableCoroutine { continuation ->
    val queue = Looper.myQueue()
    val idle = MessageQueue.IdleHandler {
        continuation.resume(Unit)
        false
    }
    queue.addIdleHandler(idle)
    continuation.invokeOnCancellation { queue.removeIdleHandler(idle) }
}

private val portraitBlurWarmed = AtomicBoolean()
private val transitionGlassWarmed = AtomicBoolean()

@RequiresApi(33)
private fun warmUpPlayerShaders(chrome: StandalonePlayerChromeGeometry, density: Float) {
    val warmGlass = chrome.glassEnabled && chrome.backdrop != null && !chrome.miniMaterialBounds.isEmpty &&
        transitionGlassWarmed.compareAndSet(false, true)
    val warmPortrait = portraitBlurWarmed.compareAndSet(false, true)
    if (!warmGlass && !warmPortrait) return
    try {
        ImageReader.newInstance(8, 8, PixelFormat.RGBA_8888, 1).use { target ->
            val root = RenderNode("AM++ player shader warmup").apply { setPosition(0, 0, 8, 8) }
            val tiles = mutableListOf<RenderNode>()
            try {
                val canvas = root.beginRecording()
                try {
                    fun recordTile(effect: RenderEffect? = null, shadow: Paint? = null) {
                        val x = tiles.size % 4 * 2
                        val y = tiles.size / 4 * 2
                        val tile = RenderNode("AM++ player shader warmup tile")
                        tiles += tile
                        tile.setPosition(x, y, x + 2, y + 2)
                        tile.setClipToBounds(true)
                        if (effect != null) tile.setRenderEffect(effect)
                        if (shadow != null) tile.setUseCompositingLayer(true, null)
                        val sample = tile.beginRecording()
                        try {
                            if (shadow == null) sample.drawColor(Color.GRAY)
                            else sample.drawRect(0f, 0f, 2f, 2f, shadow)
                        } finally {
                            tile.endRecording()
                        }
                        canvas.drawRenderNode(tile)
                    }
                    if (warmGlass) {
                        recordTransitionGlassWarmup(chrome.hostBounds.size, chrome.miniMaterialBounds.size,
                            chrome.diffusion, !chrome.regular, density, chrome.adaptiveForeground,
                            drawEffect = { recordTile(effect = it) }, drawShadow = { recordTile(shadow = it) })
                    }
                    if (warmPortrait) {
                        recordTile(effect = progressivePortraitBlur(IntSize(2, 2), radius = 2f, end = 2f))
                    }
                } finally {
                    root.endRecording()
                }
                val renderer = HardwareRenderer()
                try {
                    renderer.setSurface(target.surface)
                    renderer.setContentRoot(root)
                    renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
                } finally {
                    renderer.destroy()
                }
            } finally {
                root.discardDisplayList()
                tiles.forEach {
                    it.setRenderEffect(null)
                    it.discardDisplayList()
                }
            }
        }
    } catch (error: RuntimeException) {
        Log.w("AM++", "Offscreen player shader warmup unavailable", error)
    }
}

internal class PlayerUi(
    val state: StandalonePlayerState,
    val actions: StandalonePlayerActions,
    val clock: StandalonePlayerClock,
    val locale: Locale,
    val lyrics: PlayerLyricsState,
    val lyricsEnabled: Boolean,
    val queueEnabled: Boolean,
    val detail: PlayerDetail?,
    val artwork: SheetArtwork,
    val foreground: Boolean,
    val onChildTouch: (Boolean) -> Unit,
    val onProgressPress: (Boolean) -> Unit,
    val editorialPlayer: EditorialArtworkPlayer?,
    val editorialSource: EditorialArtworkSource?,
    val playEditorialArtwork: Boolean,
    val mixArtwork: AutoMixArtworkPresentation?,
    val portraitRecovery: State<Float>?,
    val lyricsMenu: PlayerLyricsMenuState?,
) {
    val caps get() = state.capabilities
    val controlsActive get() = foreground && artwork.fullActive
    val portraitArtworkVisible get() = editorialSource?.portrait == true &&
        mixArtwork?.portrait?.target != AutoMixPortraitTarget.Square && (portraitRecovery?.value ?: 1f) > 0f
    fun text(key: ModuleText) = key.text(locale = locale)
}

internal fun playerBackgroundVisible(hostVisible: Boolean, status: PlayerSheetStatus): Boolean =
    hostVisible && status != PlayerSheetStatus.COLLAPSED && status != PlayerSheetStatus.HIDDEN

internal fun playerBackgroundPauseMotion(transitioning: Boolean, focused: Boolean): Boolean =
    transitioning || !focused

/**
 * Mount in the same fixed coordinate space as sheet.geometry. The owner publishes page
 * changes through state and routes expand/collapse requests to the supplied sheet.
 * An injected host can register the back handler without an Activity or a Dialog window.
 */
@Composable
fun StandalonePlayerRoot(
    state: StandalonePlayerState,
    clock: StandalonePlayerClock,
    actions: StandalonePlayerActions,
    sheet: PlayerSheetState,
    locale: Locale,
    modifier: Modifier = Modifier,
    lyrics: PlayerLyricsState = PlayerLyricsState(),
    dualPane: Boolean = true,
    lyricsEnabled: Boolean = true,
    queueEnabled: Boolean = true,
    foreground: Boolean = true,
    visible: Boolean = foreground,
    onBackHandlerChanged: ((PlayerBackHandler?) -> Unit)? = null,
    editorialPlayer: EditorialArtworkPlayer? = null,
    lyricsGlassEnabled: Boolean = false,
    hostResourceContext: Context = LocalContext.current,
    loadEditorialPreview: suspend (String) -> Bitmap? = { null },
) {
    val chrome = sheet.geometry
    val host = chrome.hostBounds
    val density = LocalDensity.current
    val layout = chrome.playerLayout(dualPane)
    val expanded = sheet.status == PlayerSheetStatus.EXPANDED
    val track = state.currentQueueId to state.mediaId
    val qualityOpen = state.page.overlay == PlayerOverlay.QualityDetails
    val qualityTrack = remember(sheet, qualityOpen) { track }
    val qualityScale = remember(sheet, qualityOpen) { Animatable(IosAlertMotion.InitialScale) }
    val qualityOpacity = remember(sheet, qualityOpen) { Animatable(0f) }
    val qualityDimming = remember(sheet, qualityOpen) { Animatable(0f) }
    // A non-null dismissal also records whether to open settings after the fade.
    var qualityDismissal by remember(sheet, qualityOpen) { mutableStateOf<Boolean?>(null) }
    val qualityAvailable = qualityTrack == track && state.audioQuality.variant != null && expanded && visible && layout != null
    val qualityClosing = qualityDismissal != null || !qualityAvailable
    var lastQuality by remember(sheet, qualityOpen) { mutableStateOf(state.audioQuality) }
    if (qualityOpen) SideEffect {
        if (!qualityAvailable) qualityDismissal = false
        else if (!qualityClosing) lastQuality = state.audioQuality
    }
    val finishQualityDismissal by rememberUpdatedState {
        val openSettings = qualityDismissal == true && qualityAvailable && state.capabilities.canOpenAudioQualitySettings
        actions.closeOverlay()
        if (openSettings) actions.openAudioQualitySettings()
    }
    LaunchedEffect(sheet, qualityOpen, qualityClosing) {
        if (!qualityOpen) return@LaunchedEffect
        IosAlertMotion.animate(!qualityClosing, qualityScale, qualityOpacity, qualityDimming)
        if (qualityClosing) finishQualityDismissal()
    }
    layout ?: return
    val tablet = layout == PlayerLayout.Tablet
    var previouslyCentered by remember(sheet) { mutableStateOf(true) }
    val centered = !lyricsEnabled || tabletLyricsCentered(state.page.lyrics, previouslyCentered)
    SideEffect { previouslyCentered = centered }
    val detail = state.page.visibleDetail(tablet, lyricsEnabled, queueEnabled, centered)
    val bars = chrome.systemBars
    val cutout = chrome.cutout
    val sheetShown = sheet.status != PlayerSheetStatus.COLLAPSED && sheet.status != PlayerSheetStatus.HIDDEN
    val translationMenu = state.lyricsMenu?.takeIf {
        it.buttonIconRes != 0 && track.first != null && visible && detail == PlayerDetail.Lyrics && sheetShown
    }
    val menuState = remember(sheet) { PlayerLyricsMenuState() }
    val menuActive = translationMenu != null
    LaunchedEffect(menuState, menuActive, expanded, layout, track, translationMenu?.songId, state.page.overlay, host, bars, cutout, density.density) {
        menuState.expanded = false
        if (!menuActive) menuState.usesEnvelope = false
    }
    val menuVisible by remember(menuState, menuActive) { derivedStateOf { menuActive && menuState.visible } }
    var childTouchActive by remember(sheet) { mutableStateOf(false) }
    var progressPressed by remember(sheet) { mutableStateOf(false) }
    val artwork = remember(sheet) { SheetArtwork(sheet) }
    var prepared by remember(sheet) { mutableStateOf(false) }
    LaunchedEffect(sheet, foreground) {
        if (!foreground || prepared) return@LaunchedEffect
        withFrameNanos { }
        withTimeoutOrNull(PlayerIdleTimeoutMs) { awaitPlayerIdle() }
        if (Build.VERSION.SDK_INT >= 33) {
            val current = sheet.geometry
            launch(Dispatchers.Default) { warmUpPlayerShaders(current, current.density) }
        }
        withContext(Dispatchers.Default) {
            Glyph.entries.forEach { it.path }
            prepareSpeakerPaths()
        }
        prepared = true
    }
    val glassReady = chrome.glassEnabled && chrome.backdrop != null && !chrome.miniMaterialBounds.isEmpty
    LaunchedEffect(sheet, foreground, prepared, glassReady) {
        if (Build.VERSION.SDK_INT >= 33 && foreground && prepared && glassReady && !transitionGlassWarmed.get()) {
            val current = sheet.geometry
            withContext(Dispatchers.Default) { warmUpPlayerShaders(current, current.density) }
        }
    }
    val focused = foreground && LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(focused, menuState) { if (!focused) menuState.expanded = false }
    val queueId = track.first
    val vocal = state.vocalAttenuation?.takeIf {
        queueId != null && expanded && visible && focused && detail == PlayerDetail.Lyrics && state.page.overlay == null
    }
    val sing = if (vocal != null && queueId != null) remember(sheet, track, layout, actions) {
        PlayerSingGesture { actions.setVocalAttenuationLevel(queueId, it) }
    } else null
    if (sing != null) DisposableEffect(sing) { onDispose(sing::cancel) }
    val singVisible by remember(sing, menuState) { derivedStateOf { sing != null && menuState.controlsVisible } }
    val backgroundActive = playerBackgroundVisible(visible, sheet.status)
    val backgroundMotion = remember(sheet) { PlayerBackgroundMotion() }
    val mix = state.autoMix.takeIf { backgroundActive }
    val art = state.artwork
    val pixels = minOf(host.width, host.height).toInt()
    val awaitingHandoff by remember(state) { derivedStateOf { state.awaitingArtworkHandoff } }
    LaunchedEffect(art, pixels, artwork, track, awaitingHandoff) {
        if (awaitingHandoff || art.queueId != track.first) return@LaunchedEffect
        val image = art.readBitmap(pixels)
        // Keep the previous image while the host resolves the next track. Animate only on delivery.
        if (image != null || !art.pending) {
            artwork.bitmap = image
            artwork.track = track
        }
    }
    val uiState = if (mix === state.autoMix) state else state.copy(autoMix = null)
    val moreOpen = state.page.overlay == PlayerOverlay.More
    val editorialTarget = editorialArtworkTarget(sheet.status, sheet.transitioning, visible, focused, state.isVideo,
        layout, detail)
    val editorialArt by remember(state) { derivedStateOf { state.editorialPlaybackArtwork } }
    val editorialSource = editorialArt?.queueId
        ?.takeIf { editorialPlayer != null && editorialTarget != EditorialArtworkTarget.Released }
        ?.let { editorialArt?.editorialArtwork?.source(it, layout == PlayerLayout.Portrait) }
    val portraitSource = editorialSource?.takeIf { it.portrait }
    val portraitProgress = if (layout == PlayerLayout.Portrait) detailProgress(detail) else null
    val previewUrl = editorialArt?.editorialArtwork?.tallPreviewUrl.takeIf { portraitSource != null }
    val preview by key(portraitSource) {
        produceState<Bitmap?>(null, previewUrl) {
            if (previewUrl != null) loadEditorialPreview(previewUrl)?.let { value = it }
        }
    }
    val portraitColor = editorialArt?.editorialArtwork?.bgColor ?: editorialArt?.backgroundColor
    val detailSettled by remember(portraitProgress, detail) { derivedStateOf {
        portraitProgress == null || if (detail == null) portraitProgress.value <= 0f else portraitProgress.value >= 1f
    } }
    val scene = artworkMixScene(layout, detail, sheet.status, sheet.transitioning || !detailSettled, visible, focused, state.isVideo)
    var squareFallback by remember(sheet, queueId) { mutableStateOf(false) }
    val mixArtwork = artwork.rememberArtworkMix(state.autoMix, state.currentQueueId, scene) { artworkMix ->
        artwork.AutoMixArtwork(artworkMix, state.currentQueueId, layout == PlayerLayout.Portrait && detail == null,
            squareFallback, editorialSource, editorialPlayer, preview, portraitColor)
    }
    val mixingToSquare = mixArtwork?.portrait?.target == AutoMixPortraitTarget.Square
    if (mixingToSquare && !squareFallback) SideEffect { squareFallback = true }
    val portraitRecovery = if (mixingToSquare || squareFallback) key(queueId) {
        val ready = portraitSource != null &&
            (preview != null || editorialPlayer?.visitFor(portraitSource)?.outputReady == true)
        animateFloatAsState(if (mixArtwork == null && ready) 1f else 0f, tween(ArtworkFadeMs),
            finishedListener = { if (it == 1f) squareFallback = false })
    } else null
    val lyricsAvailable = state.page.lyrics == LyricsAvailability.Available
    var lastLyrics by remember(sheet, state.lyricsPlaybackId) { mutableStateOf(lyrics) }
    if (lyricsAvailable) SideEffect { lastLyrics = lyrics }
    val ui = PlayerUi(uiState, actions, clock, locale, if (lyricsAvailable) lyrics else lastLyrics,
        lyricsEnabled && state.page.lyrics != LyricsAvailability.Missing, queueEnabled, detail, artwork, focused,
        { childTouchActive = it }, { progressPressed = it },
        editorialPlayer, editorialSource, editorialTarget == EditorialArtworkTarget.Playing,
        mixArtwork, portraitRecovery, menuState)
    val page by rememberUpdatedState(state.page)
    var dismissMore by remember(moreOpen, state.moreActions) { mutableStateOf(false) }
    val dismissOverlay by rememberUpdatedState {
        when {
            qualityOpen -> if (qualityDismissal == null) qualityDismissal = false
            moreOpen && state.moreActions != null -> dismissMore = true
            else -> actions.closeOverlay()
        }
    }
    val back = remember(sheet, actions, menuState) {
        PlayerBackHandler({ page }, sheet,
            lyricsMenuOpen = { menuState.expanded && page.overlay != PlayerOverlay.QualityDetails },
            closeLyricsMenu = { menuState.expanded = false }, closeOverlay = { dismissOverlay() })
    }
    DisposableEffect(back, onBackHandlerChanged) {
        onBackHandlerChanged?.invoke(back)
        onDispose { onBackHandlerChanged?.invoke(null) }
    }
    val blocked = page.overlay != null || !focused || progressPressed || (menuActive && menuState.blocking) || sing?.pressed == true
    val autoHide = canHideLyricsControls(layout, detail, expanded, state.isPlaying, blocked)
    LaunchedEffect(layout, detail, expanded, state.isPlaying, blocked, page.controlsVisible) {
        if (!expanded || detail != PlayerDetail.Lyrics || layout == PlayerLayout.Tablet) {
            if (!page.controlsVisible) actions.setControlsVisible(true)
        } else if (autoHide && page.controlsVisible) {
            delay(LyricsHideDelayMs)
            if (!progressPressed && !(menuActive && menuState.blocking) && sing?.pressed != true) actions.setControlsVisible(false)
        }
    }
    val bottom = with(density) { maxOf(bars.bottom, cutout.bottom, 0).toDp() }
    val top = with(density) { maxOf(bars.top, cutout.top, 0).toDp() }
    val left = with(density) { maxOf(bars.left, cutout.left, 0).toDp() }
    val right = with(density) { maxOf(bars.right, cutout.right, 0).toDp() }
    val portraitMeasurements = if (portraitProgress != null) remember(host.size, top, bottom, left, right, density) {
        PortraitMeasurements()
    } else null
    val portraitGeometry = portraitMeasurements?.let { measured ->
        with(density) {
            PortraitGeometry((host.width.toDp() - left - right).coerceAtLeast(0.dp),
                (host.height.toDp() - top).coerceAtLeast(0.dp), bottom, measured.titlePx.toDp(), measured.headerPx.toDp(),
                measured.footerWithoutGapsPx.toDp())
        }
    }
    val toolsVisible = menuVisible || singVisible
    val toolsGlass = toolsVisible && lyricsGlassEnabled
    PlayerSheetContainer(
        state = sheet,
        artwork = artwork,
        musicVideo = state.isVideo,
        portraitHandoff = ui.portraitArtworkVisible && detail == null,
        keepPrepared = prepared && foreground,
        // The phone's detail pages and controls overlap. Fade their composite as a group.
        fullContentCompositing = if (tablet) CompositingStrategy.ModulateAlpha else CompositingStrategy.Auto,
        modifier = modifier,
        onExpandRequest = actions::requestExpand,
        verticalDragEnabled = {
            !childTouchActive && sing?.pressed != true && !qualityOpen && !moreOpen && !(menuActive && menuState.blocking)
        },
        mini = {
            if (layout != PlayerLayout.Portrait || host.width / density.density >= 600f) ui.LandscapeMiniPlayer()
            else ui.PortraitMiniPlayer(chrome.collapseHorizontal, chrome.collapseContent)
        },
        background = { opacity ->
            PlayerFluidBackground(state.artwork, state.isPlaying, detail == PlayerDetail.Lyrics,
                active = backgroundActive, autoMix = mix,
                pauseMotion = playerBackgroundPauseMotion(sheet.transitioning, focused), opacity = opacity, motion = backgroundMotion)
            if (portraitProgress != null && portraitGeometry != null) {
                val blend = mixArtwork?.portrait
                val titleTop = with(density) { (portraitGeometry.titleTop + top).toPx() }
                if (blend?.outgoing != null) {
                    PortraitArtwork(blend.outgoing, artwork, portraitProgress,
                        opacity = { opacity() * (1f - blend.squareReveal.value) },
                        titleTop = titleTop, backgroundColor = blend.outgoingColor)
                }
                if (portraitSource != null && editorialPlayer != null) {
                    // Keep the tall output attached at its minimum alpha while the real frame loads.
                    val poster = preview ?: artwork.bitmap.takeIf {
                        blend == null && portraitRecovery == null && artwork.track?.first == portraitSource.queueId
                    }
                    PortraitArtwork(poster, artwork, portraitProgress, opacity, titleTop, portraitColor,
                        playback = editorialPlayer, video = portraitSource, play = ui.playEditorialArtwork,
                        reveal = portraitRecovery ?: blend?.incomingAlpha)
                }
            }
        },
        full = {
            val safe = with(density) {
                val horizontal = if (layout == PlayerLayout.Narrow) 64.dp else 0.dp
                val vertical = if (layout == PlayerLayout.Narrow) 40.dp else 0.dp
                Modifier.fillMaxSize().absolutePadding(
                    left = maxOf(left, horizontal),
                    top = maxOf(top, vertical),
                    right = maxOf(right, horizontal),
                    bottom = if (layout == PlayerLayout.Tablet) bottom else 0.dp,
                )
            }
            when (layout) {
                PlayerLayout.Portrait -> ui.PortraitPlayer(checkNotNull(portraitGeometry), checkNotNull(portraitMeasurements),
                    checkNotNull(portraitProgress), top, left, right)
                PlayerLayout.Narrow -> Box(safe) { ui.NarrowLandscapePlayer(maxOf(40.dp, bottom)) }
                PlayerLayout.Tablet -> Box(safe) { ui.TabletPlayerLayout() }
            }
        },
        overlayGlassEnabled = when {
            qualityOpen -> chrome.glassEnabled || toolsGlass
            moreOpen -> (chrome.glassEnabled && state.moreActions != null) || toolsGlass
            else -> toolsGlass
        },
        overlay = if (!moreOpen && !toolsVisible) null else { backdrop ->
            if (toolsVisible) {
                DisposableEffect(menuState) {
                    onDispose {
                        menuState.placeContainer(null)
                        menuState.expanded = false
                        menuState.usesEnvelope = false
                    }
                }
                Box(Modifier.fillMaxSize().onGloballyPositioned { menuState.placeContainer(it) },
                    contentAlignment = AbsoluteAlignment.TopLeft) {
                    val size = menuState.containerSize ?: return@Box
                    val viewport = IntRect(maxOf(bars.left, cutout.left), maxOf(bars.top, cutout.top),
                        size.width - maxOf(bars.right, cutout.right), size.height - maxOf(bars.bottom, cutout.bottom))
                    val corner = if (tablet) menuState.position else menuState.endPosition
                    val singBounds = if (singVisible && sing != null && vocal != null && corner != null)
                        playerSingPresentation(corner, viewport, tablet, menuVisible, vocal, sing) else null
                    val toolsBackdrop = if (toolsGlass) backdrop else null
                    val controlsActive = expanded && focused && page.overlay == null && (tablet || page.controlsVisible)
                    val opacity = { playerContentAlpha(sheet.morphProgress) }
                    if (menuVisible && translationMenu != null) {
                        PlayerLyricsMenu(menuState, translationMenu, layout, chrome, toolsBackdrop, hostResourceContext,
                            controlsActive, viewport, if (tablet) singBounds?.visual?.bottom else null, opacity,
                            onOpen = { sing?.cancel() }, onSelect = {
                                actions.performLyricsMenuAction(checkNotNull(queueId), translationMenu.songId, it)
                            })
                    }
                    if (singBounds != null && sing != null && vocal != null && queueId != null) {
                        val visibility = menuState.visibility
                        PlayerSingControl(vocal, sing, singBounds, toolsBackdrop, chrome,
                            interactive = controlsActive && (visibility?.value ?: 1f) >= 1f,
                            label = ui.text(ModuleText.PLAYER_SING),
                            toggleLabel = ui.text(if (vocal.enabled) ModuleText.PLAYER_SING_DISABLE else ModuleText.PLAYER_SING_ENABLE),
                            opacity = { opacity() * (visibility?.value ?: 1f) },
                            onStart = { menuState.expanded = false },
                            onToggle = { actions.setVocalAttenuationEnabled(queueId, !vocal.enabled) },
                            onSetLevel = { actions.setVocalAttenuationLevel(queueId, it) })
                    }
                }
            }
            if (moreOpen) {
                val rows = state.moreActions
                if (rows == null) {
                    Box(Modifier.fillMaxSize().playerClick(onClick = actions::closeOverlay).clearAndSetSemantics {})
                } else {
                    PlayerMoreActionsSheet(rows, locale, hostResourceContext, chrome,
                        if (chrome.glassEnabled) backdrop else null,
                        dismissRequested = dismissMore, onDismissRequest = { dismissMore = true }, onClosed = { position ->
                            if (position == null) actions.closeOverlay() else actions.selectMoreAction(position)
                        })
                }
            }
        },
        viewportOverlay = if (!qualityOpen) null else { backdrop ->
            AudioQualityDetailsDialog(
                if (qualityClosing) lastQuality else state.audioQuality,
                locale, chrome, if (chrome.glassEnabled) backdrop else null,
                scale = { qualityScale.value }, opacity = { qualityOpacity.value }, dimming = { qualityDimming.value },
                closing = qualityClosing, canOpenAudioQualitySettings = state.capabilities.canOpenAudioQualitySettings,
                onDismissRequest = dismissOverlay,
                onSettingsRequest = { if (!qualityClosing && qualityDismissal == null) qualityDismissal = true },
            )
        },
    )
}
