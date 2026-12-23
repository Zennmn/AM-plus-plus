package dev.amenhancer.module.hook

import androidx.core.view.isGone
import androidx.core.view.isInvisible
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.model.ModuleSettings

import android.content.Context
import android.content.res.Configuration
import android.graphics.RenderNode
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import com.kyant.backdrop.backdrops.ViewBackdrop
import dev.amenhancer.glass.GlassHostView
import dev.amenhancer.glass.GlassPolicy
import dev.amenhancer.glass.NativeButtonInput
import dev.amenhancer.glass.NativeLiquidButton
import dev.amenhancer.glass.GlassNavigation
import dev.amenhancer.glass.GlassNavigationStyle
import dev.amenhancer.glass.GlassTab
import kotlin.math.roundToInt

internal fun tabletNeedsCapture(active: Boolean, navOpacity: Float, miniOpacity: Float, standaloneMini: Boolean) =
    active && (navOpacity > .001f || miniOpacity > .001f || standaloneMini)

internal fun tabletGlassAtRest(
    progress: Float?, moving: Boolean, sampling: Boolean, dirty: Boolean, navigationHidden: Boolean, miniHidden: Boolean,
) = progress == 1f && !moving && !sampling && !dirty && navigationHidden && miniHidden

internal fun tabletNavigationFade(nativeFade: Float, standaloneProgress: Float?) =
    standaloneProgress?.let { FragmentPlayerSurfaceMotion.tabletFrame(it).alpha } ?: nativeFade

internal fun tabletPlayerMiniSlotBounds(
    rootWidth: Int,
    rootHeight: Int,
    anchorLeft: Int,
    anchorWidth: Int,
    anchorHeight: Int,
    bottomInset: Int,
    bottomGapPx: Int,
    measuredTop: Int? = null,
): PlayerMiniSlotFrame? {
    if (rootWidth <= 0 || rootHeight <= 0 || anchorWidth <= 0 || anchorHeight <= 0) return null
    val bottom = measuredTop?.plus(anchorHeight) ?: (rootHeight - bottomInset - bottomGapPx)
    val top = bottom - anchorHeight
    val right = anchorLeft + anchorWidth
    if (anchorLeft < 0 || right <= anchorLeft || right > rootWidth || top < 0 || bottom <= top || bottom > rootHeight) return null
    return PlayerMiniSlotFrame(anchorLeft, top, right, bottom)
}

/** One native MusicContentFragment view lifetime, with separate top and bottom materials. */
@RequiresApi(33)
internal class FragmentTabletGlassSession(
    private val surface: FragmentPlayerSurfacePort,
    private val config: dev.amenhancer.module.config.TargetConfigClient,
    private val ready: () -> Unit,
    private val failure: (Throwable) -> Unit,
    private val context: Context = moduleContext(surface.activity),
) : FragmentGlassSessionLifecycle {
    override val activity = surface.activity
    private var surfaceSnapshot = surface.snapshot()
    val root = surfaceSnapshot.contentRoot
    private val native = checkNotNull(surface.tabletChrome)
    private var observer: ViewTreeObserver? = null
    private var chromeDirty = true
    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener { chromeDirty = true }
    private var overlay: FrameLayout? = null
    val playerBackdrop get() = backdrop?.takeIf {
        !closed && it.ready && (miniReady || replacing || standalone && standaloneSampling)
    }
    private var backdrop: ViewBackdrop? = null
    private var backdropSource: View? = null
    private val backdropStrip = GlassBackdropStrip()
    private val layoutOrigin = IntArray(2)
    private val layoutPoint = IntArray(2)
    private val touchLocation = IntArray(2)
    private var navigation: Surface? = null
    private var mini: Surface? = null
    private var miniFrame: FragmentTabletGlassLayer? = null
    private var playerRoot: ViewGroup? = null
    private var collapsedMini: FragmentTabletGlassPolicy.Bounds? = null
    private var miniWasVisible = false
    private var standalone by mutableStateOf(false)
    private var standaloneSampling = false
    private var standaloneProgress: Float? = null
    private var standaloneTransitioning by mutableStateOf(false)
    private var tabs by mutableStateOf(emptyList<GlassTab>())
    private var selectedId by mutableIntStateOf(View.NO_ID)
    private var panelHeight by mutableStateOf(56.dp)
    private var miniHeightDp by mutableIntStateOf(GlassPolicy.MINI_HEIGHT_DP)
    private var foreground by mutableStateOf(Color.Black)
    private var accent by mutableStateOf(Color.Red)
    private var drawerIcon by mutableStateOf<Drawable?>(null)
    private var navigationSnapshot: NavigationSnapshot? = null
    private var navigationItems = emptyList<NavigationItem>()
    private var navGesture: Long? = null
    private var navContentWidth = 0
    private var navContentHeight = 0
    private var slide = 0f
    private var sheetMoving by mutableStateOf(false)
    private var glassExpansion by mutableFloatStateOf(0f)
    private var navigationSamplingBlocked by mutableStateOf(false)
    private var miniForeground: GlassMiniForeground? = null
    private var miniForegroundEnabled by mutableStateOf(false)
    private var settings = config.settings()
    private var adaptiveForeground by mutableStateOf(settings.glassAdaptiveForegroundEnabled)
    private var configuration by mutableStateOf(Configuration(root.resources.configuration))
    private var glassDiffusion by mutableFloatStateOf(settings.glassDiffusion)
    private var clearGlass by mutableStateOf(settings.clearGlass)
    private var bottomGapDp = ModuleSettings.normalizePhoneLiquidGlassBottomGapDp(
        settings.phoneLiquidGlassBottomGapDp)
    private var closed = false
    private var failed = false
    private var failurePending = false
    private var activationPending = false
    private var active by mutableStateOf(true)
    private val adaptiveNavigation by derivedStateOf { adaptiveForeground && active && !navigationSamplingBlocked }
    private var nextSettingsCheck = android.os.SystemClock.uptimeMillis() + 500L
    private var replacing = false

    private inner class Surface(val anchor: View, val content: View, val glass: GlassHostView) {
        val input = NativeButtonInput()
        val press = FragmentTabletGlassPress(ViewConfiguration.get(activity).scaledTouchSlop.toFloat())
        var pressed = false
    }

    private val navigationSubscription = surface.navigation.observe {
        if (navigationSnapshot != it) chromeDirty = true
        navigationSnapshot = it
    }

    init { start() }

    private fun safely(action: FragmentTabletGlassSession.() -> Unit) {
        if (closed || failurePending || failed) return
        try { action() } catch (error: Throwable) { fail(error) }
    }

    private fun start() {
        if (closed || observer != null) return
        if (!root.isAttachedToWindow) {
            root.post { safely { start() } }
            return
        }
        observer = root.viewTreeObserver.also {
            it.addOnGlobalLayoutListener(layoutListener)
        }
        root.invalidate()
    }

    private var lastInsets: android.view.WindowInsets? = null
    private var sheetTop = 0
    private var captureNeeded = false
    private var navOpacity = 0f
    private var miniOpacity = 0f
    private var miniReady = false
    private var reported = false
    private var skipped = false
    private var layoutPending = false

    private fun sourceFor(target: View): View {
        if (target is ViewGroup && target.childCount == 1 && target.background == null && target.foreground == null) {
            val child = target.getChildAt(0)
            if (child.context === target.context) return child
        }
        return target
    }

    override fun syncAnchors(snapshot: FragmentPlayerSurfaceSnapshot) {
        if (closed) return
        val insets = root.rootWindowInsets
        if (snapshot != surfaceSnapshot || insets != lastInsets || sheetTop != snapshot.playerSheet.top) chromeDirty = true
        sheetTop = snapshot.playerSheet.top
        surfaceSnapshot = snapshot
        lastInsets = insets
        val now = android.os.SystemClock.uptimeMillis()
        if (now >= nextSettingsCheck) {
            nextSettingsCheck = now + 500L
            val latest = config.settings()
            if (latest != settings) chromeDirty = true
            settings = latest
            bottomGapDp = ModuleSettings.normalizePhoneLiquidGlassBottomGapDp(settings.phoneLiquidGlassBottomGapDp)
            updateGlassMaterial(settings)
        }
        if (configuration != root.resources.configuration) {
            chromeDirty = true
            configuration = Configuration(root.resources.configuration)
        }
        if (!settings.phoneLiquidGlassEnabled || !eligible()) {
            if (overlay != null) scheduleRemove()
            return
        }
        if (activationPending || failurePending) return
        val changed = overlay != null && (navigation?.anchor !== snapshot.navigationBlur ||
            navigation?.content !== snapshot.navigation || backdropSource !== sourceFor(snapshot.backdropSource) ||
            overlay?.parent !== root)
        val parent = snapshot.materialParent
        val canMountMini = parent != null && snapshot.miniBlur?.parent === root &&
            contains(snapshot.playerSheet, parent) && snapshot.miniContent?.let { contains(parent, it) } == true
        val needsMini = !matchesMini() && (mini != null || canMountMini)
        val needsNav = overlay == null && snapshot.navigationBlur?.parent === root
        if (changed || needsNav || overlay != null && needsMini) {
            chromeDirty = true
            activationPending = true
            root.post {
                activationPending = false
                safely {
                    if (changed) removeMaterials()
                    if (overlay == null) buildMaterials()
                    if (overlay != null && !matchesMini()) mountMini(canMountMini)
                    root.invalidate()
                }
            }
        }
    }

    private fun matchesMini(): Boolean {
        val current = mini ?: return false
        return current.anchor === surfaceSnapshot.miniBlur && current.content === surfaceSnapshot.miniContent &&
            playerRoot === surfaceSnapshot.materialParent && current.anchor.parent === root &&
            miniFrame?.parent === playerRoot && current.glass.parent === miniFrame &&
            current.content.isAttachedToWindow && current.anchor.isAttachedToWindow &&
            playerRoot?.let { contains(it, current.content) && contains(surfaceSnapshot.playerSheet, it) } == true
    }

    override fun prepareChrome(): FragmentChromeState {
        skipped = false
        captureNeeded = false
        miniOpacity = 0f
        layoutPending = false
        val nav = navigation ?: return FragmentChromeState()
        if (closed || failurePending || !eligible() || !settings.phoneLiquidGlassEnabled ||
            nav.anchor.parent !== root || nav.anchor !== surfaceSnapshot.navigationBlur ||
            backdropSource !== sourceFor(surfaceSnapshot.backdropSource) || backdropSource?.isAttachedToWindow != true
        ) return FragmentChromeState()
        val min = mini?.takeIf { matchesMini() }
        val progress = standaloneProgress ?: surfaceSnapshot.expansion
        if (!standalone && progress != slide) onSlide(progress)
        val dirty = chromeDirty || activationPending || miniFrame?.pending == true || nav.glass.isLayoutRequested ||
            nav.anchor.isLayoutRequested || root.isLayoutRequested || backdropSource?.isLayoutRequested == true ||
            surfaceSnapshot.playerSheet.isLayoutRequested || playerRoot?.isLayoutRequested == true ||
            min?.anchor?.isLayoutRequested == true || min?.content?.isLayoutRequested == true
        if (min != null && tabletGlassAtRest(standaloneProgress, standaloneTransitioning,
                standaloneSampling, dirty, nav.glass.isInvisible, min.glass.isGone)) {
            skipped = true
            return FragmentChromeState(navReady = replacing)
        }
        chromeDirty = false
        if (!standalone && native.setMiniBottomGap((bottomGapDp * root.resources.displayMetrics.density).roundToInt())) {
            layoutPending = true
        }
        if (progress <= .001f) refreshNavigation()
        val transition = FragmentPlayerSurfaceMotion.tabletFrame(progress)
        val navStable = !position(nav) && navigationReady() && navigationLaidOut()
        navOpacity = if (navStable) surface.nativeOpacity(nav.content) * tabletNavigationFade(transition.alpha, standaloneProgress) else 0f
        if (!standalone && min != null) refreshCollapsedMini(min)
        miniOpacity = if (!standalone && min != null && miniWasVisible) transition.alpha else 0f
        if (miniOpacity > .001f && min != null) {
            if (min.glass.isGone) min.glass.visibility = View.VISIBLE
            positionMini(transition.expansion)
        }
        navigationSamplingBlocked = transition.expansion >= 1f
        glassExpansion = transition.expansion
        captureNeeded = tabletNeedsCapture(active, navOpacity, miniOpacity, standalone && standaloneSampling)
        val sampled = active && backdrop?.ready == true && backdropSource?.let { it.width > 0 && it.height > 0 } == true
        val returning = slide <= .001f
        val current = min != null && miniFrame?.isCurrent == true && !failurePending && !layoutPending &&
            (!returning || miniWasVisible && collapsedMini != null && !root.isLayoutRequested &&
                !surfaceSnapshot.playerSheet.isLayoutRequested && !min.anchor.isLayoutRequested &&
                !min.content.isLayoutRequested && playerRoot?.isLayoutRequested == false)
        // Once the capsule fades out, native motion still fades in over the 60–85% interval.
        val replace = sampled && !standalone && current && miniOpacity > .001f
        val animateNative = !standalone && sampled && (replace || !returning && min != null && miniWasVisible)
        return FragmentChromeState(navReady = sampled && navStable, miniReady = replace,
            nativeSlide = slide.takeIf { animateNative })
    }

    override fun prepareCapture(): ViewBackdrop? {
        if (skipped) return null
        val bg = backdrop ?: return null
        bg.setCaptureEnabled(captureNeeded)
        if (!captureNeeded) return null
        if (!standalone && slide == 0f && !bg.isBorrowingHostRenderNode) {
            backdropStrip.update(bg, checkNotNull(backdropSource), navigation?.glass?.takeIf { navOpacity > .001f },
                mini?.glass?.takeIf { miniOpacity > .001f })
        } else bg.setCaptureStrip(null)
        return bg
    }

    override fun publish(state: FragmentChromeState): FragmentChromeState {
        if (skipped && state.navReady == replacing) return state
        miniFrame?.flush()
        // A source draw may synchronously detach a consumer. Never publish an obsolete layer.
        miniReady = state.miniReady && matchesMini() && miniFrame?.isCurrent == true && backdrop?.ready == true && !failurePending
        if (state.miniReady && !miniReady) root.postInvalidateOnAnimation()
        replacing = state.navReady
        navigation?.let { nav ->
            overlay?.z = maxOf(nav.anchor.z, nav.content.z)
            applyNavigationOpacity(nav, if (replacing) navOpacity else 0f)
        }
        mini?.let { applyMiniOpacity(it, if (miniReady) miniOpacity else 0f) }
        updateMiniForeground(adaptiveForeground && active && miniReady && slide <= .001f && miniOpacity > .001f)
        backdrop?.syncLiveConsumerPositions()
        if (replacing && !reported) { reported = true; ready() }
        if (layoutPending) root.postInvalidateOnAnimation()
        return if (state.miniReady == miniReady) state else state.copy(miniReady = false, nativeSlide = null)
    }

    private fun buildMaterials() {
        if (overlay != null || failed || !root.isAttachedToWindow || !eligible()) return
        val nativeTabs = find(TabletChromeRegion.NAVIGATION) ?: return
        val topBlur = find(TabletChromeRegion.NAVIGATION_MATERIAL) ?: return
        val backdropView = find(TabletChromeRegion.BACKDROP) ?: return
        if (topBlur.parent !== root || !nativeTabs.isAttachedToWindow || !backdropView.isAttachedToWindow) return
        check(!contains(backdropView, nativeTabs)) { "Glass sampling target contains native chrome" }
        bottomGapDp = ModuleSettings.normalizePhoneLiquidGlassBottomGapDp(
            settings.phoneLiquidGlassBottomGapDp)
        // Native transform ownership is maintained by the host port.
        slide = surfaceSnapshot.expansion
        sheetMoving = slide > 0f && slide < 1f
        refreshNavigation()
        val target = backdropView as? ViewGroup
        val contentHost = sourceFor(backdropView).takeUnless { it === backdropView }
        backdropSource = contentHost ?: backdropView
        val bg = if (target != null && contentHost != null) {
            // Borrow from the child's parent. The outer root also contains our material layers.
            ViewBackdrop.withHostRenderNode(contentHost, ::fail, fallbackSource = {
                if (target.hasEquivalentBackdropContent(contentHost)) contentHost else target
            }) { native.contentBackdropNode(contentHost) as? RenderNode }
        } else ViewBackdrop(backdropView, ::fail)
        backdrop = bg
        bg.chromeMotion = { sheetMoving || standaloneTransitioning || !adaptiveNavigation }
        bg.deferWindowBackgroundInvalidation = standaloneTransitioning
        val frame = object : FrameLayout(activity) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean = dispatchNavigation(event)
        }.apply {
            clipChildren = false
            clipToPadding = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        overlay = frame
        // Above both native navigation layers, while remaining below the native player.
        // Native blur can draw from a cached RenderNode without entering BlurView.draw.
        frame.z = maxOf(topBlur.z, nativeTabs.z)
        root.addView(frame, root.indexOfChild(nativeTabs) + 1, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        navigation = createSurface(topBlur, nativeTabs, true)
        position(checkNotNull(navigation))
    }

    private fun createSurface(anchor: View, native: View, navigation: Boolean): Surface {
        val frame = checkNotNull(overlay)
        val bg = checkNotNull(backdrop)
        // The default 24dp shadow extends 48dp plus its 4dp offset. Fade the
        // padded Compose layer, not the smaller capsule/hit rectangle: fractional
        // View alpha on that rectangle clips the shadow before the tabs fade.
        val glass = GlassHostView(context, bleedDp = if (navigation) 64 else GlassPolicy.MINI_GLASS_BLEED_DP).apply {
            onRenderFailure = { error -> this@FragmentTabletGlassSession.fail(error) }
            contentAlpha = 0f
            importantForAccessibility = if (navigation) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val surface = Surface(anchor, native, glass)
        glass.content {
            HostConfiguration {
                if (navigation) {
                    Box(Modifier.onGloballyPositioned { coordinates ->
                        val size = coordinates.size
                        if (navContentWidth != size.width || navContentHeight != size.height) {
                            chromeDirty = true
                            navContentWidth = size.width
                            navContentHeight = size.height
                            root.postInvalidateOnAnimation()
                        }
                    }) {
                        GlassNavigation(tabs, selectedId, accent, foreground, bg, ::selectTab,
                            panelHeight = panelHeight, diffusion = glassDiffusion, clear = clearGlass,
                            style = GlassNavigationStyle.TabletLabels, drawerIcon = drawerIcon,
                            drawerDescription = ModuleText.OPEN_SIDEBAR.text(), onDrawer = { safely { this@FragmentTabletGlassSession.surface.navigation.openDrawer() } },
                            adaptiveForeground = adaptiveNavigation)
                    }
                } else {
                    val miniView = LocalView.current
                    val miniForegroundSink: ((Color?) -> Unit)? = if (miniForegroundEnabled) {
                        { color -> if (miniForegroundEnabled && mini?.glass === glass) miniForeground?.apply(color) }
                    } else null
                    Box(Modifier.fillMaxSize().onGloballyPositioned {
                        bg.trackMovingConsumer(miniView, it, alwaysLive = true)
                    }) {
                        NativeLiquidButton(bg, surface.input, diffusion = glassDiffusion, clear = clearGlass,
                            readExpansion = { if (standalone) 0f else glassExpansion },
                            miniHeightDp = miniHeightDp,
                            onForegroundColor = miniForegroundSink) { sx, sy, x, y ->
                            if (mini?.glass === glass) this@FragmentTabletGlassSession.surface.transformMini(native, sx, sy, x, y)
                        }
                    }
                }
            }
        }
        if (navigation) frame.addView(glass, FrameLayout.LayoutParams(1, 1))
        else checkNotNull(miniFrame).attach(glass)
        return surface
    }

    private fun mountMini(canMount: Boolean) {
        mini?.let(::release)
        updateMiniForeground(false)
        miniFrame?.let { (it.parent as? ViewGroup)?.removeView(it) }
        miniFrame = null
        mini = null
        playerRoot = null
        miniForeground = null
        miniWasVisible = false
        collapsedMini = null
        if (!canMount) return
        val nativePlayer = find(TabletChromeRegion.PLAYER) as? ViewGroup ?: return
        val miniBlur = find(TabletChromeRegion.MINI_MATERIAL) ?: return
        val content = find(TabletChromeRegion.MINI) ?: return
        if (miniBlur.parent !== root || !contains(nativePlayer, content) || !nativePlayer.isAttachedToWindow) return
        miniForeground = GlassMiniForeground(content)
        playerRoot = nativePlayer
        val miniLayer = FragmentTabletGlassLayer(activity)
        miniFrame = miniLayer
        // Ordinary player content, not FragmentContainerView: follows native sheet translation.
        nativePlayer.addView(miniLayer, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        mini = createSurface(miniBlur, content, false)
    }

    private fun position(surface: Surface): Boolean {
        val anchor = surface.anchor
        val bounds = if (standalone && anchor.parent === root && anchor.matrix.isIdentity) {
            FragmentTabletGlassPolicy.bounds(0, 0, anchor.left, anchor.top, anchor.width, anchor.height)
        } else {
            root.getLocationInWindow(layoutOrigin)
            anchor.getLocationInWindow(layoutPoint)
            FragmentTabletGlassPolicy.bounds(layoutOrigin[0], layoutOrigin[1], layoutPoint[0], layoutPoint[1],
                anchor.width, anchor.height)
        } ?: return false
        val params = surface.glass.layoutParams as FrameLayout.LayoutParams
        if (params.width == bounds.width && params.height == bounds.height &&
            params.leftMargin == bounds.left && params.topMargin == bounds.top) return false
        params.width = bounds.width
        params.height = bounds.height
        params.leftMargin = bounds.left
        params.topMargin = bounds.top
        surface.glass.layoutParams = params
        return true
    }

    private fun positionMini(material: Float): Boolean {
        val player = playerRoot ?: return false
        val collapsed = collapsedMini ?: return false
        val inset = player.width * 0.10f * material
        val left = (collapsed.left * (1f - material) + inset).roundToInt()
        val right = ((player.width - collapsed.left - collapsed.width) * (1f - material) + inset).roundToInt()
        val top = (collapsed.top * (1f - material)).roundToInt()
        val height = (collapsed.height + (player.height - collapsed.height) * slide).roundToInt().coerceAtLeast(collapsed.height)
        val width = (player.width - left - right).coerceAtLeast(1)
        return miniFrame?.place(FragmentTabletGlassPolicy.Bounds(left, top, width, height)) == true
    }

    private fun refreshCollapsedMini(surface: Surface) {
        val layer = miniFrame ?: return
        if (slide <= 0.001f) {
            val slot = measuredSlot(surface.anchor, 0)
            root.getLocationInWindow(layoutOrigin)
            layer.getLocationInWindow(layoutPoint)
            val bounds = slot?.let {
                FragmentTabletGlassPolicy.bounds(layoutPoint[0], layoutPoint[1],
                    layoutOrigin[0] + it.left, layoutOrigin[1] + it.top, it.right - it.left, it.bottom - it.top)
            }
            collapsedMini = bounds
            bounds?.height?.takeIf { it > 0 }?.let {
                miniHeightDp = (it / root.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
            }
            miniWasVisible = bounds != null && surface.anchor.isShown && surface.content.isShown &&
                surface.content.width > 0 && surface.content.height > 0 &&
                this.surface.nativeOpacity(surface.anchor) > .001f && this.surface.nativeOpacity(surface.content) > .001f
        }
    }

    private fun refreshNavigation() {
        val snapshot = navigationSnapshot ?: return
        val state = surfaceSnapshot
        val nextForeground = Color(state.foregroundColor)
        val nextAccent = Color(state.accentColor)
        if (navigationItems != snapshot.items || foreground != nextForeground || accent != nextAccent) {
            navigationItems = snapshot.items
            foreground = nextForeground
            accent = nextAccent
            tabs = snapshot.tabs.map { tab -> GlassTab(tab.id, tab.label,
                tab.icon?.constantState?.newDrawable()?.mutate()?.apply { setTint(state.foregroundColor) }, tab.enabled) }
            drawerIcon = dev.amenhancer.glass.GlassSidebarIcon(state.foregroundColor)
        }
        selectedId = snapshot.selectedId ?: View.NO_ID
        navigation?.anchor?.height?.takeIf { it > 0 }?.let { panelHeight = (it / root.resources.displayMetrics.density).dp }
    }

    private fun navigationReady(): Boolean = tabs.size > 1 && tabs.any { it.id == selectedId }

    private fun navigationLaidOut(): Boolean = navigation?.glass?.let {
        val anchor = checkNotNull(navigation).anchor
        !it.isLayoutRequested && !anchor.isLayoutRequested &&
            it.width == anchor.width && it.height == anchor.height &&
            FragmentTabletGlassPolicy.navigationLayoutReady(it.width, it.height, navContentWidth, navContentHeight)
    } == true

    private fun selectTab(id: Int): Int {
        safely {
            navigationSnapshot = surface.navigation.select(id)
            refreshNavigation()
        }
        return selectedId
    }

    private fun dispatchNavigation(event: MotionEvent): Boolean {
        val nav = navigation ?: return false
        if (!replacing || !navigationReady() || !navigationLaidOut()) return false
        nav.glass.getLocationOnScreen(touchLocation)
        val x = event.rawX - touchLocation[0]
        val y = event.rawY - touchLocation[1]
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            navGesture = event.downTime.takeIf { nav.glass.contentAlpha > 0.001f &&
                FragmentTabletGlassPolicy.Bounds(0, 0, nav.glass.width, nav.glass.height).contains(x, y) }
        }
        if (navGesture != event.downTime) return false
        val forwarded = MotionEvent.obtain(event)
        forwarded.offsetLocation(x - event.x, y - event.y)
        try { nav.glass.dispatchTouchEvent(forwarded) } finally { forwarded.recycle() }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) navGesture = null
        return true
    }

    fun setStandaloneMotion(progress: Float?, sampling: Boolean, transitioning: Boolean) {
        val owned = progress != null
        val ownershipChanged = standalone != owned
        val samplingChanged = standaloneSampling != sampling
        val moving = owned && transitioning
        if (!ownershipChanged && !samplingChanged && moving == standaloneTransitioning && progress == standaloneProgress) return
        chromeDirty = true
        standaloneProgress = progress
        standaloneTransitioning = moving
        backdrop?.deferWindowBackgroundInvalidation = moving
        if (owned && ownershipChanged) mini?.let(::resetMiniPress)
        standalone = owned
        standaloneSampling = sampling
        root.invalidate()
    }

    private fun applyMiniOpacity(min: Surface, opacity: Float) {
        // Keep the child measurable while the native material covers a pending layout/capture.
        val visible = opacity > .001f
        val visibility = if (miniOpacity > .001f) View.VISIBLE else View.GONE
        if (min.glass.visibility != visibility) {
            if (!visible && !standalone) resetMiniPress(min)
            min.glass.visibility = visibility
        }
        if (min.glass.contentAlpha != opacity) min.glass.contentAlpha = opacity
        if (!visible) release(min)
    }

    private fun applyNavigationOpacity(nav: Surface, opacity: Float) {
        if (nav.glass.contentAlpha != opacity) nav.glass.contentAlpha = opacity
        val visible = if (standalone && opacity <= .001f) View.INVISIBLE else View.VISIBLE
        if (nav.glass.visibility != visible) nav.glass.visibility = visible
        if (opacity <= .001f) release(nav)
    }

    fun playerMiniSlot(inset: Int): PlayerMiniSlot? {
        if (closed || !root.isLaidOut || root.width <= 0 || root.height <= 0) return null
        val anchor = find(TabletChromeRegion.MINI_MATERIAL) ?: return null
        if (anchor.parent !== root || !anchor.isAttachedToWindow) return null
        val frame = measuredSlot(anchor, inset) ?: return null
        val current = mini?.takeIf { matchesMini() }
        return PlayerMiniSlot(frame, inset, 0f, 0f, 0f, current?.glass, current?.input)
    }

    private fun measuredSlot(anchor: View, inset: Int): PlayerMiniSlotFrame? {
        val gap = (bottomGapDp * root.resources.displayMetrics.density).roundToInt()
        root.getLocationInWindow(layoutOrigin)
        anchor.getLocationInWindow(layoutPoint)
        return tabletPlayerMiniSlotBounds(root.width, root.height, layoutPoint[0] - layoutOrigin[0],
            anchor.width, anchor.height, inset, gap, (layoutPoint[1] - layoutOrigin[1]).takeIf {
                anchor.isLaidOut && !anchor.isLayoutRequested && anchor.visibility == View.VISIBLE
            })
    }

    private fun onSlide(progress: Float) {
        val next = progress.coerceIn(0f, 1f)
        if (slide != next) chromeDirty = true
        slide = next
        sheetMoving = next > 0f && next < 1f
        if (!standalone) {
            if (slide > 0.001f) mini?.let(::release)
            root.invalidate()
        }
    }

    override fun observeMiniTouch(event: MotionEvent): Boolean? {
        val surface = mini ?: return null
        if (!miniReady || standalone) return null
        surface.glass.getLocationOnScreen(touchLocation)
        val x = event.rawX - touchLocation[0]
        val y = event.rawY - touchLocation[1]
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                release(surface)
                val hit = surface.glass.contentAlpha > 0.001f && x >= 0f && y >= 0f &&
                    x < surface.glass.width && y < surface.glass.height
                if (hit && slide <= 0.001f) {
                    surface.pressed = true
                    surface.press.start(event.downTime, event.rawX, event.rawY)
                    surface.input.event(MotionEvent.ACTION_DOWN, x, y)
                }
            }
            MotionEvent.ACTION_MOVE -> if (surface.pressed) {
                if (surface.press.move(event.downTime, event.rawX, event.rawY)) {
                    surface.input.event(MotionEvent.ACTION_MOVE, x, y)
                } else release(surface)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> release(surface)
        }
        // Observation only: the tablet row never consumes the mini's touches.
        return null
    }

    private fun resetMiniPress(surface: Surface) {
        surface.pressed = false
        surface.press.finish()
        surface.input.resetPress()
    }

    private fun release(surface: Surface) {
        if (surface.pressed) surface.input.event(MotionEvent.ACTION_CANCEL, 0f, 0f)
        surface.pressed = false
        surface.press.finish()
    }

    override fun foreground(active: Boolean) {
        if (this.active != active) chromeDirty = true
        this.active = active
        navigation?.glass?.foreground(active)
        mini?.glass?.foreground(active)
        if (!active) {
            updateMiniForeground(false)
            navigation?.let(::release)
            mini?.let(::resetMiniPress)
        }
        root.invalidate()
    }

    private fun updateMiniForeground(enabled: Boolean) {
        if (miniForegroundEnabled != enabled) {
            miniForegroundEnabled = enabled
            if (!enabled) miniForeground?.reset()
        }
        if (enabled) miniForeground?.refresh()
    }

    override fun updateGlassMaterial(settings: ModuleSettings) {
        if (glassDiffusion != settings.glassDiffusion || clearGlass != settings.clearGlass ||
            adaptiveForeground != settings.glassAdaptiveForegroundEnabled) chromeDirty = true
        glassDiffusion = settings.glassDiffusion
        clearGlass = settings.clearGlass
        adaptiveForeground = settings.glassAdaptiveForegroundEnabled
        if (!adaptiveForeground) updateMiniForeground(false)
    }

    private fun scheduleRemove() {
        if (activationPending) return
        activationPending = true
        root.post {
            activationPending = false
            if (!closed) safely { removeMaterials() }
        }
    }

    private fun removeMaterials() {
        chromeDirty = true
        updateMiniForeground(false)
        replacing = false; miniReady = false; navGesture = null; navContentWidth = 0; navContentHeight = 0
        listOfNotNull(navigation, mini).forEach(::release)
        native.restore()
        miniFrame?.let { (it.parent as? ViewGroup)?.removeView(it) }; miniFrame = null
        playerRoot = null; collapsedMini = null; miniWasVisible = false; glassExpansion = 0f; miniHeightDp = GlassPolicy.MINI_HEIGHT_DP
        navigationSamplingBlocked = false
        miniForeground = null
        overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }; overlay = null
        navigation = null; mini = null; backdrop?.close(); backdrop = null; backdropSource = null
    }

    private fun fail(error: Throwable) {
        if (failurePending || closed) return
        failurePending = true
        root.post {
            failurePending = false
            failed = true
            runCatching { removeMaterials() }.onFailure(error::addSuppressed)
            failure(error)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        observer?.takeIf { it.isAlive }?.let {
            it.removeOnGlobalLayoutListener(layoutListener)
        }
        observer = null
        navigationSubscription.close()
        removeMaterials()
    }

    private fun eligible(): Boolean = surface.tabletChrome != null && root.resources.configuration.screenWidthDp >= 600
    private fun find(region: TabletChromeRegion): View? = native.view(region)

    private fun contains(parent: View, child: View): Boolean =
        generateSequence(child) { it.parent as? View }.any { it === parent }

    @Composable private fun HostConfiguration(content: @Composable () -> Unit) {
        CompositionLocalProvider(
            LocalConfiguration provides configuration,
            LocalDensity provides Density(configuration.densityDpi / 160f, configuration.fontScale),
            LocalLayoutDirection provides if (configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL)
                LayoutDirection.Rtl else LayoutDirection.Ltr,
            content = content,
        )
    }
}
