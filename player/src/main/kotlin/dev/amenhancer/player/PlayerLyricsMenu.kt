package dev.amenhancer.player

import android.content.Context
import android.content.res.Resources
import android.graphics.drawable.Drawable
import android.util.Log
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.kyant.backdrop.Backdrop
import dev.amenhancer.glass.LiquidTranslationBounds
import dev.amenhancer.glass.LiquidTranslationBounds.Anchor
import dev.amenhancer.glass.LiquidTranslationMenu
import dev.amenhancer.glass.LiquidTranslationRow
import dev.amenhancer.module.hook.TabletLyricVisualPolicy
import dev.amenhancer.module.hook.TabletTranslationAction
import dev.amenhancer.module.hook.TabletTranslationMenu
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import kotlin.math.roundToInt

// Match TabletPlayerComponents.updateRightTools(): right edge 24dp + vocal paddingEnd 32dp + 36dp/2 center,
// top 12dp + vocal paddingTop 10dp + 36dp body + 13dp gap.
internal val TabletLyricsMenuEndInset = (24 + 32 + 18 - TabletLyricVisualPolicy.TRANSLATION_CIRCLE_DP / 2).dp
internal val TabletLyricsMenuTopInset = (12 + 10 + 36 + 13).dp
internal val TabletLyricsMenuClearance = (
    24 + 32 + 18 + TabletLyricVisualPolicy.TRANSLATION_TOUCH_DP / 2 + 8
).dp
internal val PortraitLyricsMenuRailGap = 30.dp

internal class PlayerLyricsMenuState {
    var position by mutableStateOf<Offset?>(null)
        private set
    var visibility by mutableStateOf<State<Float>?>(null)
        private set
    var expanded by mutableStateOf(false)
    var usesEnvelope by mutableStateOf(false)
    val blocking get() = expanded || usesEnvelope
    val visible get() = position != null && (blocking || visibility?.value != 0f)

    fun place(position: Offset?, visibility: State<Float>? = null) {
        this.position = position
        this.visibility = visibility
    }
}

internal fun playerLyricsMenuBounds(
    corner: Offset, viewport: IntRect, density: Float, layout: PlayerLayout, rowCount: Int,
): LiquidTranslationBounds? {
    val tablet = layout == PlayerLayout.Tablet
    val anchor = if (tablet) Anchor.TopEnd else Anchor.BottomStart
    val circleDp = if (tablet) TabletLyricVisualPolicy.TRANSLATION_CIRCLE_DP else 37
    val circle = (circleDp * density).roundToInt()
    val touch = (TabletLyricVisualPolicy.TRANSLATION_TOUCH_DP * density).roundToInt()
    val inset = (touch - circle) / 2
    val left = corner.x.roundToInt() - inset - if (tablet) circle else 0
    val top = corner.y.roundToInt() - inset - if (tablet) 0 else circle
    return LiquidTranslationBounds.place(IntRect(left, top, left + touch, top + touch), viewport, density,
        LiquidTranslationBounds.menuSize(density, rowCount, anchor), anchor, circleDp)
}

@Composable
internal fun PlayerLyricsMenu(
    state: PlayerLyricsMenuState, menu: TabletTranslationMenu, layout: PlayerLayout,
    chrome: StandalonePlayerChromeGeometry, backdrop: Backdrop?, resourceContext: Context, controlsActive: Boolean,
    onSelect: (TabletTranslationAction) -> Unit,
) {
    DisposableEffect(state) {
        onDispose {
            state.expanded = false
            state.usesEnvelope = false
        }
    }
    val icon = remember(resourceContext, menu.buttonIconRes) { resourceContext.lyricMenuIcon(menu.buttonIconRes) } ?: return
    val rows = remember(resourceContext, menu.rows) {
        menu.rows.map { LiquidTranslationRow(it.label, resourceContext.lyricMenuIcon(it.iconRes)) }
    }
    val density = LocalDensity.current.density
    var frame by remember { mutableStateOf<Rect?>(null) }
    Box(Modifier.fillMaxSize().onGloballyPositioned { frame = Rect(it.positionInRoot(), it.size.toSize()) }) {
        val container = frame ?: return@Box
        val corner = state.position ?: return@Box
        val bars = chrome.systemBars
        val cutout = chrome.cutout
        val viewport = IntRect(maxOf(bars.left, cutout.left), maxOf(bars.top, cutout.top),
            container.width.roundToInt() - maxOf(bars.right, cutout.right),
            container.height.roundToInt() - maxOf(bars.bottom, cutout.bottom))
        val bounds = playerLyricsMenuBounds(corner - container.topLeft, viewport, density, layout, rows.size)
        if (bounds == null) {
            SideEffect {
                state.expanded = false
                state.usesEnvelope = false
            }
            return@Box
        }
        if (state.blocking) {
            Box(Modifier.matchParentSize().pointerInput(state, bounds.menu) {
                detectTapGestures { point ->
                    if (!bounds.menu.contains(IntOffset(point.x.toInt(), point.y.toInt()))) state.expanded = false
                }
            })
        }
        val controlsSettled by remember(state) { derivedStateOf { (state.visibility?.value ?: 1f) >= 1f } }
        LiquidTranslationMenu(backdrop, bounds, icon, menu.buttonLabel, rows, menu.translationActive,
            state.expanded, chrome.diffusion, !chrome.regular, chrome.adaptiveForeground,
            onToggle = { state.expanded = !state.expanded },
            onSelect = {
                if (state.expanded) {
                    state.expanded = false
                    onSelect(menu.rows[it].action)
                }
            },
            modifier = Modifier.graphicsLayer {
                alpha = if (state.blocking) 1f else state.visibility?.value ?: 1f
                compositingStrategy = CompositingStrategy.ModulateAlpha
            },
            enabled = controlsActive && (controlsSettled || state.blocking),
            onEnvelopeChanged = { state.usesEnvelope = it })
    }
}

private fun Context.lyricMenuIcon(id: Int): Drawable? {
    if (id == 0) return null
    return try {
        resources.getDrawable(id, theme).mutate()
    } catch (error: Resources.NotFoundException) {
        Log.w("AM++", "Lyrics menu drawable could not be loaded: $id", error)
        null
    }
}
