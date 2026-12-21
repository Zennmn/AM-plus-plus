package dev.amenhancer.player

import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import android.os.MessageQueue
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.player.background.PlayerFluidBackground
import dev.amenhancer.player.background.readBitmap
import dev.amenhancer.player.contract.*
import dev.amenhancer.player.sheet.PlayerSheetContainer
import dev.amenhancer.player.sheet.PlayerSheetState
import dev.amenhancer.player.sheet.SheetArtwork
import dev.amenhancer.player.sheet.playerContentAlpha
import dev.amenhancer.player.sheet.MixCover
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private suspend fun awaitPlayerIdle() = suspendCancellableCoroutine { continuation ->
    val queue = Looper.myQueue()
    val idle = MessageQueue.IdleHandler {
        continuation.resume(Unit)
        false
    }
    queue.addIdleHandler(idle)
    continuation.invokeOnCancellation { queue.removeIdleHandler(idle) }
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
    val editorialPlayer: EditorialArtworkPlayer?,
    val editorialSource: EditorialArtworkSource?,
    val playEditorialArtwork: Boolean,
    val lyricsMenu: PlayerLyricsMenuState?,
) {
    val caps get() = state.capabilities
    val controlsActive get() = foreground && artwork.fullActive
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
    lyricsMenuResourceContext: Context = LocalContext.current,
    loadEditorialPreview: suspend (String) -> Bitmap? = { null },
) {
    val chrome = sheet.geometry
    val host = chrome.hostBounds
    val density = LocalDensity.current
    val layout = chrome.playerLayout(dualPane) ?: return
    val tablet = layout == PlayerLayout.Tablet
    val detail = state.page.visibleDetail(tablet, lyricsEnabled, queueEnabled)
    val expanded = sheet.status == PlayerSheetStatus.EXPANDED
    val bars = chrome.systemBars
    val cutout = chrome.cutout
    val track = state.currentQueueId to state.mediaId
    val sheetShown = sheet.status != PlayerSheetStatus.COLLAPSED && sheet.status != PlayerSheetStatus.HIDDEN
    val translationMenu = state.lyricsMenu?.takeIf {
        it.buttonIconRes != 0 && track.first != null && visible && detail == PlayerDetail.Lyrics &&
            state.page.overlay == null && sheetShown
    }
    val menuState = remember(sheet) { PlayerLyricsMenuState() }
    val menuActive = translationMenu != null
    LaunchedEffect(menuState, menuActive, expanded, layout, track, translationMenu?.songId, host, bars, cutout, density.density) {
        menuState.expanded = false
        if (!menuActive) menuState.usesEnvelope = false
    }
    val menuVisible by remember(menuState, menuActive) { derivedStateOf { menuActive && menuState.visible } }
    var childTouchActive by remember(sheet) { mutableStateOf(false) }
    val artwork = remember(sheet) { SheetArtwork(sheet) }
    var prepared by remember(sheet) { mutableStateOf(false) }
    LaunchedEffect(sheet, foreground) {
        if (!foreground || prepared) return@LaunchedEffect
        withFrameNanos { }
        awaitPlayerIdle()
        withContext(Dispatchers.Default) {
            Glyph.entries.forEach { it.path }
            prepareSpeakerPaths()
        }
        awaitPlayerIdle()
        prepared = true
    }
    val focused = foreground && LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(focused, menuState) { if (!focused) menuState.expanded = false }
    val backgroundActive = playerBackgroundVisible(visible, sheet.status)
    val mix = state.autoMix.takeIf { backgroundActive }
    artwork.MixCover(mix)
    val art = state.artwork
    val pixels = minOf(host.width, host.height).toInt()
    val awaitingHandoff by remember(mix, track) { derivedStateOf {
        mix != null && mix.followId == track.first && mix.sample.handoffMs == null
    } }
    LaunchedEffect(art, pixels, artwork, track, awaitingHandoff) {
        if (awaitingHandoff) return@LaunchedEffect
        val image = art.readBitmap(pixels)
        // Keep the previous image while the host resolves the next track. Animate only on delivery.
        if (image != null || !art.pending) {
            artwork.bitmap = image
            artwork.track = track
        }
    }
    val uiState = if (mix === state.autoMix) state else state.copy(autoMix = null)
    val editorialTarget = editorialArtworkTarget(sheet.status, sheet.transitioning, visible, focused, state.isVideo,
        state.autoMix != null || artwork.cover?.showing == true, layout, detail)
    val editorialSource = state.currentQueueId
        ?.takeIf { editorialPlayer != null && editorialTarget != EditorialArtworkTarget.Released }
        ?.let { state.artwork.editorialArtwork?.source(it, layout == PlayerLayout.Portrait) }
    val portraitSource = editorialSource?.takeIf { it.portrait }
    val portraitProgress = if (layout == PlayerLayout.Portrait) detailProgress(detail) else null
    val previewUrl = state.artwork.editorialArtwork?.tallPreviewUrl.takeIf { portraitSource != null }
    val preview by key(portraitSource, previewUrl) {
        produceState<Bitmap?>(null) { if (previewUrl != null) value = loadEditorialPreview(previewUrl) }
    }
    val ui = PlayerUi(uiState, actions, clock, locale, lyrics,
        lyricsEnabled && state.page.lyrics != LyricsAvailability.Missing, queueEnabled, detail, artwork, focused,
        { childTouchActive = it }, editorialPlayer, editorialSource, editorialTarget == EditorialArtworkTarget.Playing, menuState)
    val page by rememberUpdatedState(state.page)
    val back = remember(sheet, actions, menuState) {
        PlayerBackHandler({ page }, sheet, lyricsMenuOpen = { menuState.expanded },
            closeLyricsMenu = { menuState.expanded = false }, closeOverlay = actions::closeOverlay)
    }
    DisposableEffect(back, onBackHandlerChanged) {
        onBackHandlerChanged?.invoke(back)
        onDispose { onBackHandlerChanged?.invoke(null) }
    }
    val blocked = page.overlay != null || !focused || (menuActive && menuState.blocking)
    val autoHide = canHideLyricsControls(layout, detail, expanded, state.isPlaying, blocked)
    LaunchedEffect(layout, detail, expanded, state.isPlaying, blocked, page.controlsVisible) {
        if (!expanded || detail != PlayerDetail.Lyrics || layout == PlayerLayout.Tablet) {
            if (!page.controlsVisible) actions.setControlsVisible(true)
        } else if (autoHide && page.controlsVisible) {
            delay(LyricsHideDelayMs)
            if (!(menuActive && menuState.blocking)) actions.setControlsVisible(false)
        }
    }
    val qualityOpen = page.overlay == PlayerOverlay.QualityDetails
    LaunchedEffect(qualityOpen, state.audioQuality.variant) {
        if (qualityOpen && state.audioQuality.variant == null) actions.closeOverlay()
    }
    val bottom = with(density) { maxOf(bars.bottom, cutout.bottom, 0).toDp() }
    val top = with(density) { maxOf(bars.top, cutout.top, 0).toDp() }
    val left = with(density) { maxOf(bars.left, cutout.left, 0).toDp() }
    val right = with(density) { maxOf(bars.right, cutout.right, 0).toDp() }
    val portraitGeometry = if (portraitProgress != null) with(density) {
        PortraitGeometry((host.width.toDp() - left - right).coerceAtLeast(0.dp),
            (host.height.toDp() - top).coerceAtLeast(0.dp), bottom)
    } else null
    PlayerSheetContainer(
        state = sheet,
        artwork = artwork,
        musicVideo = state.isVideo,
        portraitHandoff = portraitSource != null && detail == null,
        keepPrepared = prepared && foreground,
        // The phone's detail pages and controls overlap. Fade their composite as a group.
        fullContentCompositing = if (tablet) CompositingStrategy.ModulateAlpha else CompositingStrategy.Auto,
        modifier = modifier,
        onExpandRequest = actions::requestExpand,
        verticalDragEnabled = { !childTouchActive && !qualityOpen && !(menuActive && menuState.blocking) },
        mini = {
            if (layout != PlayerLayout.Portrait || host.width / density.density >= 600f) ui.LandscapeMiniPlayer()
            else ui.PortraitMiniPlayer(chrome.collapseHorizontal, chrome.collapseContent)
        },
        background = { opacity ->
            PlayerFluidBackground(state.artwork, state.isPlaying, detail == PlayerDetail.Lyrics,
                active = backgroundActive, autoMix = mix,
                pauseMotion = playerBackgroundPauseMotion(sheet.transitioning, focused), opacity = opacity)
            if (portraitSource != null && editorialPlayer != null && portraitProgress != null && portraitGeometry != null) {
                val poster = preview ?: artwork.bitmap.takeIf { artwork.track?.first == portraitSource.queueId }
                PortraitArtwork(editorialPlayer, portraitSource, poster, artwork, portraitProgress,
                    play = ui.playEditorialArtwork, opacity = opacity,
                    titleTop = with(density) { (portraitGeometry.titleTop + top).toPx() },
                    backgroundColor = state.artwork.editorialArtwork?.bgColor ?: state.artwork.backgroundColor)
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
                PlayerLayout.Portrait -> ui.PortraitPlayer(checkNotNull(portraitGeometry), checkNotNull(portraitProgress), top, left, right)
                PlayerLayout.Narrow -> Box(safe) { ui.NarrowLandscapePlayer(maxOf(40.dp, bottom)) }
                PlayerLayout.Tablet -> Box(safe) { ui.TabletPlayerLayout() }
            }
        },
        overlayGlassEnabled = if (qualityOpen) chrome.glassEnabled else lyricsGlassEnabled,
        overlay = when {
            qualityOpen -> { modalBackdrop ->
                AudioQualityDetailsDialog(state.audioQuality, locale, chrome.glassEnabled,
                    modalBackdrop ?: chrome.backdrop, onClose = actions::closeOverlay)
            }
            menuVisible && translationMenu != null -> { backdrop ->
                PlayerLyricsMenu(menuState, translationMenu, layout, chrome, backdrop, lyricsMenuResourceContext,
                    controlsActive = expanded && focused && (tablet || page.controlsVisible),
                    contentOpacity = { playerContentAlpha(sheet.morphProgress) }, onSelect = {
                        actions.performLyricsMenuAction(checkNotNull(track.first), translationMenu.songId, it)
                    })
            }
            else -> null
        },
    )
}
