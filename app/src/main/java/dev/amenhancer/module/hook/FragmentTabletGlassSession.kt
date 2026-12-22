package dev.amenhancer.module.hook

import androidx.core.view.isGone
import androidx.core.view.isInvisible
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.model.ModuleSettings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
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
import java.util.IdentityHashMap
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
): PlayerMiniSlotFrame? {
    if (rootWidth <= 0 || rootHeight <= 0 || anchorWidth <= 0 || anchorHeight <= 0) return null
    val bottom = rootHeight - bottomInset - bottomGapPx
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
) : FragmentGlassSessionLifecycle,
    ViewTreeObserver.OnPreDrawListener {
    override val activity = surface.activity
    private var surfaceSnapshot = surface.snapshot()
    val root = surfaceSnapshot.contentRoot
    private val native = checkNotNull(surface.tabletChrome)
    private var observer: ViewTreeObserver? = null
    private var chromeDirty = true
    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener { chromeDirty = true }
    private var overlay: FrameLayout? = null
    val playerBackdrop get() = backdrop?.takeIf {
        !closed && (replacing || (standalone && standaloneSampling && it.ready))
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
    private var standaloneFade = 1f
    private var nativeNavigationOpacity = 0f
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
    var replacing = false
        private set

    private inner class Surface(val anchor: View, val content: View, val glass: GlassHostView) {
        val input = NativeButtonInput()
        val press = FragmentTabletGlassPress(ViewConfiguration.get(activity).scaledTouchSlop.toFloat())
        var pressed = false
    }

    private val captureWait = dev.amenhancer.module.host.GlassCaptureWait()
    private val subscription = surface.observe { state ->
        if (surfaceSnapshot != state) chromeDirty = true
        surfaceSnapshot = state
        if (state.expansion != slide) onSlide(state.expansion)
    }
    private val navigationSubscription = surface.navigation.observe {
        if (navigationSnapshot != it) chromeDirty = true
        navigationSnapshot = it
    }

    init { start() }

    fun safely(action: FragmentTabletGlassSession.() -> Unit) {
        if (closed || failurePending) return
        try { action() } catch (error: Throwable) { fail(error) }
    }

    fun start() {
        if (closed || observer != null) return
        if (!root.isAttachedToWindow) {
            root.post { safely { start() } }
            return
        }
        observer = root.viewTreeObserver.also {
            it.addOnGlobalLayoutListener(layoutListener)
            it.addOnPreDrawListener(this)
        }
        root.invalidate()
    }

    override fun onPreDraw(): Boolean {
        if (closed || failurePending) return true
        var draw = true
        var skipped = false
        safely {
            val now = android.os.SystemClock.uptimeMillis()
            if (now >= nextSettingsCheck) {
                nextSettingsCheck = now + 500L
                val latest = config.settings()
                if (latest != settings) chromeDirty = true
                settings = latest
                bottomGapDp = ModuleSettings.normalizePhoneLiquidGlassBottomGapDp(
                    settings.phoneLiquidGlassBottomGapDp)
                updateGlassMaterial(settings)
            }
            if (configuration != root.resources.configuration) {
                chromeDirty = true
                configuration = Configuration(root.resources.configuration)
            }
            if (!settings.phoneLiquidGlassEnabled || !eligible()) {
                if (overlay != null) scheduleRemove()
                return@safely
            }
            if (failed) return@safely
            if (overlay == null) {
                // Never add/remove Views during traversal.
                if (!activationPending) {
                    activationPending = true
                    root.post {
                        activationPending = false
                        safely { if (settings.phoneLiquidGlassEnabled) buildMaterials() }
                    }
                }
                return@safely
            }
            val nav = navigation ?: return@safely
            val min = mini ?: return@safely
            if (min.content !== find(TabletChromeRegion.MINI) || playerRoot !== find(TabletChromeRegion.PLAYER) ||
                nav.content !== find(TabletChromeRegion.NAVIGATION) || nav.anchor !== find(TabletChromeRegion.NAVIGATION_MATERIAL) ||
                min.anchor !== find(TabletChromeRegion.MINI_MATERIAL)) {
                scheduleRemove()
                return@safely
            }
            if (replacing && !activationPending && tabletGlassAtRest(standaloneProgress, standaloneTransitioning,
                    standaloneSampling, chromeDirty, nav.glass.isInvisible, min.glass.isGone)) {
                skipped = true
                return@safely
            }
            chromeDirty = false
            if (!standalone && native.setMiniBottomGap((bottomGapDp * root.resources.displayMetrics.density).roundToInt())) {
                // Let the native sheet and the sibling material lay out together before sampling bounds.
                root.postInvalidateOnAnimation()
                draw = false
                return@safely
            }
            val progress = standaloneProgress ?: slide
            if (progress <= .001f) refreshNavigation()
            if (!standalone) refreshCollapsedMini(min)
            val transition = FragmentPlayerSurfaceMotion.tabletFrame(progress)
            val miniOpacity = if (!standalone && miniWasVisible) transition.alpha else 0f
            val miniVisible = miniOpacity > .001f
            if (!standalone) {
                updateMiniForeground(adaptiveForeground && active && replacing && slide <= .001f && miniVisible && backdrop?.ready == true)
            }
            applyMiniOpacity(min, miniOpacity)
            // A resized anchor makes navigation temporarily unready/transparent. Still follow
            // its bounds, otherwise readiness can never recover without rebuilding the session.
            val layoutChanged = position(nav) or
                (if (!standalone && (miniVisible || !replacing)) positionMini(transition.expansion) else false)
            // Positioning can request layout; native ownership, glass and capture must agree
            // on readiness after those writes, including frames that only move the anchor.
            val navigationStable = navigationReady() && navigationLaidOut()
            if (layoutChanged || !navigationStable) chromeDirty = true
            nativeNavigationOpacity = if (navigationStable) native.navigationOpacity() else 0f
            val navOpacity = nativeNavigationOpacity * transition.alpha
            val visible = tabletNeedsCapture(active, navOpacity, miniOpacity, standalone && standaloneSampling)
            val captureChanged = backdrop?.setCaptureEnabled(visible) == true
            if (!standalone && slide == 0f && visible) {
                val background = backdrop
                val source = backdropSource
                if (background != null && !background.isBorrowingHostRenderNode && source != null) {
                    backdropStrip.update(background, source, nav.glass.takeIf { navOpacity > .001f },
                        min.glass.takeIf { miniVisible }, null)
                }
            }
            if (!replacing && navigationStable && backdrop?.ready == true && !layoutChanged) {
                if (!activationPending) {
                    activationPending = true
                    root.post {
                        activationPending = false
                        safely { activate() }
                    }
                }
            }
            if (replacing) {
                syncNativeNavigation(navigationStable)
                overlay?.z = maxOf(nav.anchor.z, nav.content.z)
                if (!standalone) {
                    updatePlayerLayers(transition)
                }
                navigationSamplingBlocked = transition.expansion >= 1f
                applyNavigationOpacity(nav, navOpacity)
                // Moving the glass does not change its sampling source or require canceling native frames.
                val waitingForCapture = visible && backdrop?.ready != true
                check(!captureWait.timedOut(now, waitingForCapture)) {
                    "Tablet glass backdrop resume timed out; restoring native drawing"
                }
                if (visible && (captureChanged || waitingForCapture)) {
                    root.postInvalidateOnAnimation()
                    draw = false
                }
            }
        }
        if (!skipped && draw && !failurePending) backdrop?.syncLiveConsumerPositions()
        return draw && !failurePending
    }

    private fun buildMaterials() {
        if (overlay != null || failed || !root.isAttachedToWindow || !eligible()) return
        val nativeTabs = find(TabletChromeRegion.NAVIGATION) ?: error("Native tablet top navigation missing")
        val topBlur = find(TabletChromeRegion.NAVIGATION_MATERIAL) ?: error("Native tablet navigation material missing")
        val miniBlur = find(TabletChromeRegion.MINI_MATERIAL) ?: error("Native mini material missing")
        val content = find(TabletChromeRegion.MINI) ?: error("Native mini content missing")
        val backdropView = find(TabletChromeRegion.BACKDROP) ?: error("Native content sampling target missing")
        check(topBlur.parent === root && miniBlur.parent === root)
        check(!contains(backdropView, nativeTabs) && !contains(backdropView, content)) { "Glass sampling target contains native chrome" }
        bottomGapDp = ModuleSettings.normalizePhoneLiquidGlassBottomGapDp(
            settings.phoneLiquidGlassBottomGapDp)
        miniForeground = GlassMiniForeground(content)
        // Native transform ownership is maintained by the host port.
        slide = surfaceSnapshot.expansion
        sheetMoving = slide > 0f && slide < 1f
        refreshNavigation()
        val target = backdropView as? ViewGroup
        val contentHost = target?.takeIf { it.childCount == 1 && it.background == null && it.foreground == null }
            ?.getChildAt(0)?.takeIf { it.context === backdropView.context && !contains(it, nativeTabs) && !contains(it, content) }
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
        bg.start()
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
        val context = moduleContext()
        fun surface(anchor: View, native: View, navigation: Boolean): Surface {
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
                                transformMini(sx, sy, x, y)
                            }
                        }
                    }
                }
            }
            if (navigation) frame.addView(glass, FrameLayout.LayoutParams(1, 1))
            else checkNotNull(miniFrame).attach(glass)
            return surface
        }
        val nativePlayer = find(TabletChromeRegion.PLAYER) as? ViewGroup ?: error("Native player content missing")
        playerRoot = nativePlayer
        val miniLayer = FragmentTabletGlassLayer(activity)
        miniFrame = miniLayer
        // Ordinary player content, not FragmentContainerView: follows native sheet translation.
        nativePlayer.addView(miniLayer, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        navigation = surface(topBlur, nativeTabs, true)
        val miniSurface = surface(miniBlur, content, false)
        mini = miniSurface
        position(checkNotNull(navigation))
        refreshCollapsedMini(miniSurface)
        positionMini(FragmentPlayerSurfaceMotion.tabletFrame(slide).expansion)
        root.invalidate()
    }

    private fun activate() {
        if (closed || overlay == null || failed || !settings.phoneLiquidGlassEnabled ||
            !eligible() || backdrop?.ready != true ||
            !navigationReady() || !navigationLaidOut()) return
        replacing = true
        stripMiniBackground()
        syncNativeNavigation()
        native.allowOverflow()
        ready()
        root.invalidate()
        ModernXposedRuntime.log("7.0 tablet glass: navigation attached; tabs=${tabs.size}, selected=$selectedId, content=${navContentWidth}x$navContentHeight")
    }

    private fun stripMiniBackground() { native.replaceMini(true) }

    private fun position(surface: Surface): Boolean {
        val anchor = surface.anchor
        val bounds = if (standalone && anchor.parent === root && anchor.matrix.isIdentity) {
            FragmentTabletGlassPolicy.bounds(0, 0, anchor.left, anchor.top, anchor.width, anchor.height)
        } else {
            root.getLocationOnScreen(layoutOrigin)
            anchor.getLocationOnScreen(layoutPoint)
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
        val player = playerRoot ?: return
        if (slide <= 0.001f) {
            player.getLocationOnScreen(layoutOrigin)
            surface.anchor.getLocationOnScreen(layoutPoint)
            val bounds = FragmentTabletGlassPolicy.bounds(layoutOrigin[0], layoutOrigin[1], layoutPoint[0], layoutPoint[1],
                surface.anchor.width, surface.anchor.height)
            collapsedMini = bounds
            bounds?.height?.takeIf { it > 0 }?.let {
                miniHeightDp = (it / root.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
            }
            miniWasVisible = surface.anchor.isShown && surface.content.isShown && opacity(surface.anchor) > 0.001f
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

    private fun syncNativeNavigation(ready: Boolean = navigationReady() && navigationLaidOut()) {
        native.replaceNavigation(ready)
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

    fun ownsSheet(sheet: View): Boolean = find(TabletChromeRegion.SHEET) === sheet

    fun setStandaloneMotion(progress: Float?, sampling: Boolean, transitioning: Boolean) {
        val owned = progress != null
        val ownershipChanged = standalone != owned
        val samplingChanged = standaloneSampling != sampling
        val fade = if (progress == standaloneProgress) standaloneFade else tabletNavigationFade(1f, progress)
        val fadeChanged = standaloneFade != fade
        val moving = owned && transitioning
        val motionChanged = moving != standaloneTransitioning
        if (progress != standaloneProgress || samplingChanged || motionChanged) chromeDirty = true
        standaloneProgress = progress
        standaloneFade = fade
        if (motionChanged) {
            standaloneTransitioning = moving
            backdrop?.deferWindowBackgroundInvalidation = moving
        }
        if (!ownershipChanged && !samplingChanged && !motionChanged) {
            if (owned && fadeChanged && replacing) navigation?.let { nav ->
                applyNavigationOpacity(nav, nativeNavigationOpacity * fade)
            }
            return
        }
        if (owned && ownershipChanged) {
            mini?.let(::resetMiniPress)
            backdrop?.setCaptureStrip(null)
        }
        standalone = owned
        standaloneSampling = sampling
        if (standaloneSampling && samplingChanged && active) {
            backdrop?.setCaptureEnabled(true)
        }
        if (ownershipChanged && !owned && replacing) safely {
            onSlide(surface.snapshot().expansion)
            val transition = FragmentPlayerSurfaceMotion.tabletFrame(slide)
            val min = mini ?: return@safely
            refreshCollapsedMini(min)
            val miniOpacity = if (miniWasVisible) transition.alpha else 0f
            applyMiniOpacity(min, miniOpacity)
            if (miniOpacity > .001f) positionMini(transition.expansion)
            updatePlayerLayers(transition)
            val navOpacity = nativeNavigationOpacity * transition.alpha
            navigation?.let { applyNavigationOpacity(it, navOpacity) }
            backdrop?.setCaptureEnabled(tabletNeedsCapture(active, navOpacity, miniOpacity, false))
        }
        root.invalidate()
    }

    private fun applyMiniOpacity(min: Surface, opacity: Float) {
        val visible = opacity > .001f
        val visibility = if (visible) View.VISIBLE else View.GONE
        if (min.glass.visibility != visibility) {
            if (!visible && !standalone) resetMiniPress(min)
            min.glass.visibility = visibility
        }
        if (replacing) {
            min.glass.contentAlpha = opacity
            if (!visible) release(min)
        }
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
        val gap = (bottomGapDp * root.resources.displayMetrics.density).roundToInt()
        val frame = tabletPlayerMiniSlotBounds(root.width, root.height, anchor.left, anchor.width, anchor.height,
            inset, gap) ?: return null
        return PlayerMiniSlot(frame, inset, 0f, 0f, 0f, mini?.glass, mini?.input)
    }

    fun onSlide(progress: Float) {
        val next = progress.coerceIn(0f, 1f)
        if (!standalone && next > 0f && slide == 0f) backdrop?.setCaptureStrip(null)
        if (slide != next) chromeDirty = true
        slide = next
        sheetMoving = next > 0f && next < 1f
        if (!standalone) {
            if (slide > 0.001f) mini?.let(::release)
            root.invalidate()
        }
    }

    private fun updatePlayerLayers(frame: FragmentTabletGlassFrame) {
        stripMiniBackground()
        native.playerLayers(frame, slide)
        glassExpansion = frame.expansion
    }

    private fun transformMini(sx: Float, sy: Float, x: Float, y: Float) {
        if (replacing && !standalone && slide <= .001f) native.transformMini(sx, sy, x, y)
        else native.transformMini(1f, 1f, 0f, 0f)
    }
    private fun opacity(view: View): Float = native.opacity(view)

    override fun observeMiniTouch(event: MotionEvent): Boolean? {
        val surface = mini ?: return null
        if (!replacing || standalone) return null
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

    override fun foreground(value: Boolean) {
        if (active != value) chromeDirty = true
        active = value
        navigation?.glass?.foreground(value)
        mini?.glass?.foreground(value)
        if (!value) {
            updateMiniForeground(false)
            captureWait.timedOut(0L, false)
            navigation?.let(::release)
            mini?.let(::resetMiniPress)
            backdrop?.setCaptureEnabled(false)
        } else root.invalidate()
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
        captureWait.timedOut(0L, false)
        replacing = false; navGesture = null; navContentWidth = 0; navContentHeight = 0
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
            runCatching { removeMaterials() }
            failure(error)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        observer?.takeIf { it.isAlive }?.let {
            it.removeOnGlobalLayoutListener(layoutListener)
            it.removeOnPreDrawListener(this)
        }
        observer = null
        navigationSubscription.close()
        subscription.close()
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

    private fun moduleContext(): Context {
        val info = checkNotNull(ModernXposedRuntime.activeModule()).moduleApplicationInfo
        val resources = activity.packageManager.getResourcesForApplication(info)
        @Suppress("DEPRECATION")
        val isolated = Resources(resources.assets, root.resources.displayMetrics, Configuration(root.resources.configuration))
        val theme = isolated.newTheme().apply {
            applyStyle(info.theme.takeIf { it != 0 } ?: android.R.style.Theme_Material_Light_NoActionBar, true)
        }
        return object : ContextWrapper(activity) {
            override fun getResources(): Resources = isolated
            override fun getAssets() = isolated.assets
            override fun getClassLoader(): ClassLoader = GlassHostView::class.java.classLoader!!
            override fun getTheme(): Resources.Theme = theme
        }
    }
}
