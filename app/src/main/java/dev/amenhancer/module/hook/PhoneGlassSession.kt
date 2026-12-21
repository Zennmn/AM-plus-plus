package dev.amenhancer.module.hook

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.graphics.drawable.Drawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import com.kyant.backdrop.backdrops.ViewBackdrop
import dev.amenhancer.glass.BottomScrim
import dev.amenhancer.glass.GlassGeometry
import dev.amenhancer.glass.GlassHostView
import dev.amenhancer.glass.GlassNavigation
import dev.amenhancer.glass.GlassPolicy
import dev.amenhancer.glass.GlassTab
import dev.amenhancer.glass.NativeButtonInput
import dev.amenhancer.glass.NativeLiquidButton
import dev.amenhancer.glass.GlassCollapseShapes
import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.model.FeatureHealth
import dev.amenhancer.module.model.FeatureState
import dev.amenhancer.module.model.ModuleSettings
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Complete resting mini capsule snapshot in contentRoot-local pixels. [bounds] is the capsule
 * slot shared with the standalone player, [bottomInset] is the navigation-bar safe area, and the
 * progress channels are the raw horizontal/vertical collapse springs plus the clamped
 * content-adaptation progress.
 */
internal data class PlayerMiniSlot(
    val bounds: PlayerMiniSlotFrame,
    val bottomInset: Int,
    val horizontal: Float,
    val vertical: Float,
    val content: Float,
    val material: GlassHostView?,
    val input: NativeButtonInput?,
    val hintScale: Float = 1f,
)

internal data class PlayerMiniSlotFrame(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

internal fun phonePlayerMiniSlotBounds(
    rootWidth: Int,
    rootHeight: Int,
    density: Float,
    bottomInset: Int,
    bottomGapDp: Int,
    geometry: GlassGeometry,
    collapse: Float,
    dropPx: Float,
    startMargin: Int,
    endMargin: Int,
): PlayerMiniSlotFrame? {
    if (rootWidth <= 0 || rootHeight <= 0 || !density.isFinite() || density <= 0f) return null
    val height = (geometry.miniHeightDp * density).roundToInt()
    val occupied = GlassPolicy.occupiedHeight(density, bottomInset, miniVisible = true,
        bottomGapDp = bottomGapDp, geometry = geometry, collapse = collapse)
    val top = rootHeight - occupied + if (dropPx.isFinite()) dropPx.roundToInt() else 0
    val bottom = top + height
    val left = startMargin
    val right = rootWidth - endMargin
    if (left < 0 || top < 0 || right <= left || bottom <= top || right > rootWidth || bottom > rootHeight) return null
    return PlayerMiniSlotFrame(left, top, right, bottom)
}

@RequiresApi(33)
internal open class PhoneGlassSession(
    val activity: Activity,
    protected val config: TargetConfigClient,
    protected val hostBinding: ChromeHostBinding = AppleMusicHostFactory.bindChrome(activity),
    private val failure: (Throwable) -> Unit,
) : GlassSession, ViewTreeObserver.OnPreDrawListener {
    private val transformOwners = IdentityHashMap<View, MutableMap<String, dev.amenhancer.module.host.OwnedHostProperty<Float>>>()
    private val states = IdentityHashMap<View, NativeViewState>()
    private val layerAlphas = IdentityHashMap<View, NativeLayerAlpha>()
    private val visibleGlassRect = android.graphics.Rect()
    private val visibleGlassLocation = IntArray(2)
    private val windowLocation = IntArray(2)
    private var glassConsumersVisible = false
    private var writingLayerAlpha = false
    protected var navFrame: FrameLayout? = null
    private var navigation: View? = null
    private var source: ViewGroup? = null
    // Temporary ownership only. Keep the original mini mounted through the handoff.
    protected var standalone by mutableStateOf(false)
        private set
    internal val playerBackdrop get() = backdrop?.takeIf { !closed && (activated || (standalone && it.ready)) }

    private var backdrop: ViewBackdrop? = null
    private val backdropStrip = GlassBackdropStrip()
    protected var navGlass: GlassHostView? = null
    protected var navScrim: GlassHostView? = null
    protected var miniGlass: GlassHostView? = null
    final override var miniRoot: FrameLayout? = null
        private set
    protected var miniContent: View? = null
        private set
    private var miniForeground: GlassMiniForeground? = null
    final override var playerBehavior: Any? = null
        private set
    private var observer: ViewTreeObserver? = null
    private var closed = false
    private var failureScheduled = false
    protected var hostRoot: View? = null
    protected var playerSheet: View? = null
    final override var activated = false
        private set
    private var tabs by mutableStateOf(emptyList<GlassTab>())
    private var selectedId by mutableIntStateOf(View.NO_ID)
    private var accent by mutableStateOf(Color.Red)
    private var foreground by mutableStateOf(Color.Black)
    private var hostConfiguration by mutableStateOf(Configuration(activity.resources.configuration))
    private var menuSize = -1
    private var menuIcons = emptyList<Drawable?>()
    private var menuTheme: Resources.Theme? = null
    private val input = NativeButtonInput()
    protected var slide = 0f
        private set
    private var navBackdropWasSliding = false
    private var sheetMoving by mutableStateOf(false)
    private var returningToMini = false
    private var miniReturnStartSlide = 0f
    private var foregroundActive by mutableStateOf(true)
    private var miniForegroundEnabled by mutableStateOf(false)
    protected val isCollapsed: Boolean get() = slide <= 0.001f
    protected val glassMenuReady: Boolean get() = tabs.size > 1 && tabs.any { it.id == selectedId }
    private var glassExpansion by androidx.compose.runtime.mutableFloatStateOf(0f)
    private var miniHintProgress by androidx.compose.runtime.mutableFloatStateOf(0f)
    private val miniHintScale get() = 1f - 0.05f * miniHintProgress
    private var miniOffsetInSheet = 0f
    private var sampledMiniDropPx = 0f
    private var openingMiniOffsetInSheet = 0f
    private var openingMiniMarginPx: IntArray? = null
    private var restoreMiniHint: (() -> Unit)? = null
    private var navMarginPx = intArrayOf(0, 0)
    private var miniMarginPx = intArrayOf(0, 0)
    private var slottedMiniContent: View? = null
    private var lastPeek = -1
    private val nativePeek = NativePeekHeight()
    private val overflowClips = dev.amenhancer.module.host.HostClippingLeases<ViewGroup> { view ->
        dev.amenhancer.module.host.OwnedHostClipping(
            { view.clipChildren }, { view.clipChildren = it },
            { view.clipToPadding }, { view.clipToPadding = it },
        )
    }
    private val captureWait = dev.amenhancer.module.host.GlassCaptureWait()
    private var firstFrame = true
    private val attachHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var behaviorRetries = 0
    private var retryPending = false
    private val retryAttach = Runnable {
        retryPending = false
        if (!closed && !failureScheduled && !activity.isDestroyed && !activity.isFinishing) {
            try { attachAvailableViews() } catch (error: Throwable) { scheduleFailure(error) }
        }
    }
    private var contentDownX = 0f
    private var contentDownY = 0f
    private var observingPress = false
    private var underlap = false
    private var scanNeeded = true
    private var scrollTargets: List<View> = emptyList()
    private var composeScenes: List<View> = emptyList()
    private val underlapPageChildren = IdentityHashMap<ViewGroup, List<View>>()
    private val underlapViewports = IdentityHashMap<View, Triple<Int, Int, Boolean>>()
    private var hierarchyDirty = false
    protected var glassSettings = config.settings()
        private set
    private var adaptiveForeground by mutableStateOf(glassSettings.glassAdaptiveForegroundEnabled)
    private val adaptiveNavigation by derivedStateOf { adaptiveForeground && foregroundActive && glassExpansion < 1f }
    private val reconcilePeek = (hostBinding as? FragmentPhoneChromePort)?.supportsPeekReconciliation == true
    private val barCollapse = GlassBarCollapseController(activity, hostBinding,
        inputActive = { activated && !closed && slide == 0f },
        onSettled = {
            if (reconcilePeek) {
                lastPeek = -1
                standaloneGeometryDirty = true
            }
        }, failure = ::scheduleFailure)
    private val collapseSupported: Boolean get() = !geometry.sideBySide && hostBinding.supportsScrollCollapse
    private var standaloneGeometryDirty = true
    internal var miniSlotRevision = 0
        private set
    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        standaloneGeometryDirty = true
        hostBinding.invalidateViews(keepAttached = true)
        if (!glassViewsAttached()) hierarchyDirty = true
        if (!scanNeeded) source?.let { scanNeeded = underlapInputsChanged(it) }
    }
    private var nextSettingsCheck = 0L
    protected val density get() = activity.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    protected val bottomInset get() = activity.window.decorView.rootWindowInsets?.getInsets(WindowInsets.Type.navigationBars())?.bottom ?: 0
    protected open val miniVisible get() = miniRoot?.isShown == true
    private var standaloneMotionSampling = false
    private var standaloneMiniReturn: PlayerOwnership.MiniReturn? = null
    private val standaloneSampling get() = standaloneMotionSampling || standaloneMiniReturn?.pending == true

    fun setStandaloneMotion(
        owned: Boolean,
        sampling: Boolean,
        progress: Float,
        miniReturn: PlayerOwnership.MiniReturn? = null,
    ) {
        val ownershipChanged = standalone != owned
        val progressChanged = (owned || standalone) && slide != progress
        val samplingChanged = standaloneMotionSampling != sampling
        standaloneMiniReturn = miniReturn?.takeIf { activated && !closed && !failureScheduled && foregroundActive }
        if (owned && ownershipChanged) {
            resetMiniPress()
            updateMiniHint(0f)
            openingMiniMarginPx = null
            returningToMini = false
            backdrop?.setCaptureStrip(null)
        }
        standalone = owned
        standaloneMotionSampling = sampling
        if (standaloneSampling && (samplingChanged || miniReturn != null) && foregroundActive) {
            backdrop?.setCaptureEnabled(true)
        }
        if (ownershipChanged) standaloneGeometryDirty = true
        if (progressChanged) onSlide(progress)
        if (ownershipChanged && !owned) {
            lastPeek = -1
            if (activated && !closed) runCatching {
                states.forEach { (view, state) -> state.observeNative(view) }
                try {
                    syncPeek()
                    reconcileCollapsedPlayer()
                    syncMiniPresentation()
                    updateTransition()
                } finally { states.forEach { (view, state) -> state.captureOwned(view) } }
            }.onFailure(::scheduleFailure)
        }
        if (standaloneMiniReturn == null) miniReturn?.finish()
        if (owned && (progressChanged || ownershipChanged)) driveNavFrameExit(slide)
        if (ownershipChanged || samplingChanged || miniReturn != null) activity.window.decorView.invalidate()
    }

    protected fun finishStandaloneMiniDraw(draw: Boolean): Boolean {
        val miniReturn = standaloneMiniReturn?.takeIf { it.pending } ?: return draw
        val ready = draw && isCollapsed && backdrop?.ready == true && miniGlass?.let {
            it.isShown && it.isLaidOut && !it.isLayoutRequested && it.width > 0 && it.height > 0 && it.contentAlpha > 0f
        } == true
        return try {
            val allowDraw = miniReturn.allowDraw(ready, android.os.SystemClock.uptimeMillis())
            if (!allowDraw) activity.window.decorView.postInvalidateOnAnimation()
            draw && allowDraw
        } catch (error: Throwable) {
            scheduleFailure(error)
            false
        }
    }

    private fun resetMiniPress() {
        observingPress = false
        input.resetPress()
    }
    // AM++: user-adjustable glass lift/material, captured with the session so every
    // height consumer (frame, content padding, peek) agrees within a frame.
    protected var bottomGapDp = GlassPolicy.BOTTOM_DP
    private var glassDiffusion by mutableFloatStateOf(glassSettings.glassDiffusion)
    private var clearGlass by mutableStateOf(glassSettings.clearGlass)
    private var miniBackdropSize by mutableStateOf(IntSize.Zero)
    /** Capsule geometry shared by every occupied-height consumer; a diverging form overrides this. */
    protected open val geometry: GlassGeometry get() = GlassGeometry.Phone

    protected open fun playerFragmentsAlphaFactor(progress: Float, materialProgress: Float): Float = materialProgress

    /**
     * Horizontal slot of a floating capsule as [left, right] margins. The phone
     * keeps the tuned symmetric margins; the tablet row carves asymmetric slots
     * (nav pill left, mini pill right) inside one centered row.
     */
    protected open fun capsuleMarginsPx(frameWidth: Int, mini: Boolean): IntArray {
        val side = dp(geometry.horizontalDp)
        return intArrayOf(side, side)
    }

    // Resource IDs are stable for this Activity's host APK. Keep values and Views live so
    // configuration changes and replaced page/player hierarchies still take effect.
    protected fun resourceId(role: ChromeResource): Int = hostBinding.resourceId(role)
    protected open fun find(role: ChromeResource): View? = hostBinding.find(role)
    protected fun dimen(role: ChromeResource): Int = hostBinding.dimension(role)

    protected fun writeOwnedTransform(view: View, property: String, value: Float) {
        val owner = transformOwners.getOrPut(view) { HashMap() }.getOrPut(property) {
            when (property) {
                "scaleX" -> dev.amenhancer.module.host.OwnedHostProperty({ view.scaleX }, { view.scaleX = it })
                "scaleY" -> dev.amenhancer.module.host.OwnedHostProperty({ view.scaleY }, { view.scaleY = it })
                "translationX" -> dev.amenhancer.module.host.OwnedHostProperty({ view.translationX }, { view.translationX = it })
                "translationY" -> dev.amenhancer.module.host.OwnedHostProperty({ view.translationY }, { view.translationY = it })
                else -> error("Unknown transform property")
            }
        }
        owner.set(value)
    }

    private fun save(view: View): NativeViewState = states.getOrPut(view) { NativeViewState(view) }

    /**
     * Native chrome seams must stay gone under the floating capsule. The phone
     * host carries only the tabs divider; the flat host adds more (see the
     * tablet session). Idempotent compare-then-write, run at activation and on
     * every transition frame, so a late (re)creation by host or installer code
     * cannot resurrect a seam; close() restores the saved states.
     */
    protected open fun suppressNativeChromeSeams() {
        hideSeam(find(ChromeResource.NAVIGATION_TABS_DIVIDER))
        navigation?.let { nav ->
            if (glassMenuReady) {
                // An alpha-hidden native strip still accepts taps across its full width.
                hideSeam(nav)
                nav.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            } else {
                // A transient unmappable menu needs the native strip and its controls.
                states[nav]?.restoreInteraction(nav)
            }
        }
    }

    protected fun hideSeam(view: View?) {
        view ?: return
        save(view)
        if (view.visibility != View.GONE) view.visibility = View.GONE
    }

    protected fun clearNativeBackground(view: View?) {
        view ?: return
        save(view)
        if (view.background != null) view.background = null
    }

    private fun overflowAncestors(view: View?): Sequence<ViewGroup> =
        generateSequence(view) { it.parent as? View }
            .takeWhile { it.layoutParams != null }.filterIsInstance<ViewGroup>()

    private fun allowGlassOverflow(view: View) {
        // Ancestors include DecorView: own clipping, never its visibility/alpha/layout.
        overflowAncestors(view).forEach(overflowClips::allowOverflow)
    }

    // Form seams overridden by the dual-pane session; the phone behavior below stays
    // exactly what shipped on the stacked host.
    protected open fun sessionEligible(): Boolean =
        glassSettings.phoneLiquidGlassEnabled && !TabletModeQualifier.isOfficialTablet(activity)

    protected open fun resolveBottomNavigationRoot(): View? = find(ChromeResource.BOTTOM_NAVIGATION_ROOT_STACKED)

    // The stacked native holder (also installed by the tablet dual-pane adaptation)
    // reserves miniplayer_height even when mini is hidden, plus tabs and bottom inset.
    protected open fun nativePeekBaseline(): Int =
        bottomInset + dimen(ChromeResource.NAVIGATION_TABS_HEIGHT) + dimen(ChromeResource.MINIPLAYER_HEIGHT)

    /** Capsule exit driver; the phone host translates the frame from its own holder. */
    protected open fun driveNavFrameExit(progress: Float) = Unit

    protected open val navigationScrimEnabled: Boolean = true

    protected open fun miniMaterialParent(root: FrameLayout): FrameLayout =
        find(ChromeResource.PLAYER_SHEET_CONTAINER) as? FrameLayout ?: root

    protected open fun initialSlide(sheet: View, behavior: Any): Float = hostBinding.sheetSnapshot(behavior).let {
        InitialGlassSlide.resolve(it.state, sheet.top, it.collapsedTop, it.expandedTop)
    }

    /** Host-specific collapse target/layout coordination, before sampling the mini's anchor. */
    protected open fun reconcileCollapsedPlayer(): Boolean = false
    protected open fun syncMiniPresentation() = Unit

    /** Phone keeps its bottom fade inside the native tabs frame. */
    protected open fun attachNavigationScrim(frame: FrameLayout, scrim: GlassHostView) {
        frame.addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /** Chrome ownership hand-off; only the dual-pane session arbitrates ownership. */
    protected open fun onGlassOwnership(root: View?) = Unit

    protected open fun releaseGlassOwnership(root: View?) = Unit

    private fun glassViewsAttached(): Boolean {
        val frame = navFrame ?: return false
        val mini = miniRoot ?: return false
        val content = miniContent ?: return false
        if (!activated || !frame.isAttachedToWindow || !mini.isAttachedToWindow ||
            !content.isAttachedToWindow || !isDescendant(content, mini)) return false
        val fragmentRoot = (hostBinding as? FragmentPhoneChromePort)?.contentRoot ?: return true
        return isDescendant(frame, fragmentRoot) && isDescendant(mini, fragmentRoot)
    }

    override fun attachAvailableViews() {
        if (closed || failureScheduled) return
        hierarchyDirty = false
        if (!sessionEligible()) {
            close()
            return
        }
        if (navGlass == null) {
            bottomGapDp = ModuleSettings.normalizePhoneLiquidGlassBottomGapDp(glassSettings.phoneLiquidGlassBottomGapDp)
            updateGlassMaterial(glassSettings)
            hostRoot = resolveBottomNavigationRoot() ?: return
            val frame = find(ChromeResource.BOTTOM_NAVIGATION_TABS_FRAME) as? FrameLayout ?: return
            val nav = find(ChromeResource.BOTTOM_NAVIGATION) ?: return
            val content = find(ChromeResource.NAVIGATION_HOST_GROUP) as? ViewGroup ?: return
            check(!isDescendant(frame, content)) { "Backdrop source contains the glass consumer" }
            navFrame = frame
            navigation = nav
            source = content
            playerBehavior = findPlayerBehavior()
            if (playerBehavior == null) {
                if (!retryPending) {
                    if (behaviorRetries >= 20) throw PhoneGlassStartupTimeout("Native player behavior not ready after retries")
                    behaviorRetries++
                    retryPending = true
                    attachHandler.postDelayed(retryAttach, 50L)
                }
                return
            }
            attachHandler.removeCallbacks(retryAttach)
            retryPending = false
            barCollapse.configure(glassSettings, collapseSupported)
            val fragmentChrome = hostBinding as? FragmentPhoneChromePort
            val bg = if (fragmentChrome != null) {
                ViewBackdrop.withHostRenderNode(content, ::scheduleFailure, compositeCaptureStrip = true) {
                    fragmentChrome.contentBackdropNode(content) as? android.graphics.RenderNode
                }
            } else {
                ViewBackdrop(content, ::scheduleFailure, sourceRenderer = { hostBinding.drawContentBackdrop(content, it) })
            }
            backdrop = bg
            bg.chromeMotion = { sheetMoving || !adaptiveNavigation }
            bg.start()
            refreshMenu()
            // Bottom fade: blurred, washed-out strip under the tabs, matching the
            // reference apps' gradient bar. Added first so the tabs stay on top.
            if (navigationScrimEnabled) {
                val scrim = GlassHostView(moduleContext(), bleedDp = 0).also {
                    navScrim = it
                    it.onRenderFailure = ::scheduleFailure
                }
                scrim.alpha = 0f
                scrim.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                scrim.content { HostConfiguration { BottomScrim(bg) } }
                attachNavigationScrim(frame, scrim)
            }
            val glass = GlassHostView(moduleContext(), traceName = "AM++/nav").also {
                navGlass = it
                it.onRenderFailure = ::scheduleFailure
            }
            glass.alpha = 0f
            glass.content {
                HostConfiguration {
                    val navigationPlacement = if (geometry.sideBySide) Modifier else {
                        val view = LocalView.current
                        Modifier.onGloballyPositioned { bg.trackMovingConsumer(view, it) }
                    }
                    GlassNavigation(tabs, selectedId, accent, foreground, bg, ::selectTab,
                        diffusion = glassDiffusion, clear = clearGlass,
                        // A null progress keeps legacy and tablet navigation in its expanded layout.
                        collapseProgress = if (barCollapse.hasPresentation) ::collapseProgress else null,
                        onExpandRequest = barCollapse::expand,
                        collapseReboundScale = barCollapse.appearance.collapseReboundScale,
                        expandReboundScale = barCollapse.appearance.expandReboundScale,
                        adaptiveForeground = adaptiveNavigation,
                        modifier = navigationPlacement,
                        collapseHint = { if (glassExpansion == 0f) barCollapse.hintProgress else 0f })
                }
            }
            val navSlot = capsuleMarginsPx(frame.width, mini = false)
            frame.addView(glass, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(GlassPolicy.NAV_HEIGHT_DP), Gravity.TOP).apply {
                leftMargin = navSlot[0]; rightMargin = navSlot[1]
            })
            observer = activity.window.decorView.viewTreeObserver.also {
                it.addOnPreDrawListener(this)
                it.addOnGlobalLayoutListener(layoutListener)
            }
        }
        barCollapse.attach(activity.window.decorView.viewTreeObserver)
        val root = (find(ChromeResource.MINI_PLAYER) ?: find(ChromeResource.MINI_PLAYER_TOUCH_PANEL)) as? FrameLayout
        val content = root?.findViewById<View>(resourceId(ChromeResource.MINI_PLAYER_CONTENT))
        if (root != null && (root !== miniRoot || content !== miniContent)) {
            updateMiniHint(0f)
            miniGlass?.let { (it.parent as? ViewGroup)?.removeView(it) }
            miniForeground?.reset()
            miniRoot?.let { states.remove(it)?.restore(it) }
            miniContent?.let {
                transformOwners.remove(it)?.values?.forEach(AutoCloseable::close)
                states.remove(it)?.restore(it)
            }
            // Restore old NativeViewState first; its clipping baseline may already be false.
            // Drop detached roots/private ancestors, keeping those used by either live surface.
            overflowClips.retainOnly((overflowAncestors(navFrame) + overflowAncestors(root)).asIterable())
            miniRoot = root
            miniContent = content
            if (reconcilePeek) {
                lastPeek = -1
                if (activated) findPlayerBehavior()?.let { playerBehavior = it }
            }
            miniForeground = GlassMiniForeground(content)
            val bg = backdrop ?: return
            val glass = GlassHostView(moduleContext(), bleedDp = GlassPolicy.MINI_GLASS_BLEED_DP, traceName = "AM++/mini").also {
                miniGlass = it
                it.onRenderFailure = ::scheduleFailure
            }
            glass.contentAlpha = 0f
            glass.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            glass.content {
                HostConfiguration {
                    val miniForegroundSink: ((Color?) -> Unit)? = if (miniForegroundEnabled) {
                        { color -> if (miniForegroundEnabled && miniGlass === glass) miniForeground?.apply(color) }
                    } else null
                    val miniView = LocalView.current
                    val reserveBackdrop by remember { derivedStateOf { barCollapse.hasPresentation && glassExpansion == 0f } }
                    Box(Modifier.fillMaxSize().onGloballyPositioned {
                        bg.trackMovingConsumer(miniView, it, alwaysLive = true)
                    }.graphicsLayer {
                        val scale = miniHintScale
                        scaleX = scale
                        scaleY = scale
                        transformOrigin = TransformOrigin(0.5f, 1f)
                    }) {
                        NativeLiquidButton(bg, input, diffusion = glassDiffusion, clear = clearGlass,
                            readExpansion = { if (standalone) 0f else glassExpansion },
                            miniHeightDp = geometry.miniHeightDp,
                            minLayerSize = if (reserveBackdrop) miniBackdropSize else IntSize.Zero,
                            capsuleShape = GlassCollapseShapes.capsule(barCollapse.hasPresentation),
                            onForegroundColor = miniForegroundSink) { sx, sy, x, y ->
                            miniContent?.let { v -> writeOwnedTransform(v, "scaleX", sx); writeOwnedTransform(v, "scaleY", sy); writeOwnedTransform(v, "translationX", x); writeOwnedTransform(v, "translationY", y) }
                        }
                    }
                }
            }
            // The native mini container disappears early in the opening animation.
            // Keep the material behind the whole sheet, independent of that container.
            val surfaceParent = miniMaterialParent(root)
            playerSheet = surfaceParent
            surfaceParent.addView(glass, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(geometry.miniHeightDp), Gravity.TOP).apply {
                val slot = capsuleMarginsPx(navFrame?.width ?: 0, mini = true)
                leftMargin = slot[0]; rightMargin = slot[1]
            })
            if (activated) prepareMini()
        }
        states.forEach { (view,state) -> state.captureOwned(view) }
    }

    override fun ownsCurrentHierarchy(): Boolean {
        hostBinding.invalidateViews()
        return !closed && (navFrame == null || find(ChromeResource.BOTTOM_NAVIGATION_TABS_FRAME) === navFrame)
    }

    @androidx.compose.runtime.Composable
    private fun HostConfiguration(content: @androidx.compose.runtime.Composable () -> Unit) {
        CompositionLocalProvider(
            LocalConfiguration provides hostConfiguration,
            LocalDensity provides Density(hostConfiguration.densityDpi / 160f, hostConfiguration.fontScale),
            LocalLayoutDirection provides if (hostConfiguration.layoutDirection == View.LAYOUT_DIRECTION_RTL) LayoutDirection.Rtl else LayoutDirection.Ltr,
            content = content,
        )
    }

    private fun moduleContext() = moduleContext(activity)

    private fun refreshMenu() {
        val resources = activity.resources
        val configuration = resources.configuration
        if (hostConfiguration != configuration) {
            hostConfiguration = Configuration(configuration)
            scanNeeded = true
            menuSize = -1
            // A new configuration re-measures every slot, so the collapsed geometry would be
            // computed against a stale width. Return to the expanded bar and start over.
            barCollapse.expand()
        }
        val nav = navigation ?: return
        val snapshot = hostBinding.navigation(nav)
        val menu = snapshot.menu
        val selected = snapshot.selectedId
        val night = configuration.uiMode and 0x30 == 0x20
        val fg = if (night) AndroidColor.WHITE else AndroidColor.BLACK
        val accentId = resourceId(ChromeResource.COLOR_PRIMARY)
        val hostAccent = if (accentId != 0) activity.getColor(accentId) else 0xfffa233b.toInt()
        val theme = activity.theme
        val size = menu.size()
        if (menuTheme !== theme || foreground != Color(fg) || accent != Color(hostAccent) || !menuMatches(menu, size)) {
            val nextTabs = ArrayList<GlassTab>(size)
            val nextIcons = ArrayList<Drawable?>(size)
            for (index in 0 until size) {
                val item = menu.getItem(index)
                if (!item.isVisible) continue
                val nativeIcon = item.icon
                val icon = nativeIcon?.constantState?.newDrawable(resources)?.mutate()?.apply { setTint(fg) } ?: nativeIcon
                nextIcons.add(nativeIcon)
                nextTabs.add(GlassTab(item.itemId, item.title?.toString().orEmpty(), icon, item.isEnabled,
                    isSearch = isSearchItem(item.itemId)))
            }
            menuSize = size
            menuIcons = nextIcons
            menuTheme = theme
            tabs = nextTabs
            foreground = Color(fg)
            accent = Color(hostAccent)
        }
        if (selectedId != selected) {
            scanNeeded = true
            barCollapse.expand()
            selectedId = selected
        }
    }

    private fun menuMatches(menu: Menu, size: Int): Boolean {
        if (size != menuSize) return false
        val currentTabs = tabs
        var visibleIndex = 0
        for (index in 0 until size) {
            val item = menu.getItem(index)
            if (!item.isVisible) continue
            val tab = currentTabs.getOrNull(visibleIndex) ?: return false
            if (item.itemId != tab.id || !TextUtils.equals(item.title ?: "", tab.title) ||
                item.isEnabled != tab.enabled || item.icon != menuIcons[visibleIndex]) return false
            visibleIndex++
        }
        return visibleIndex == currentTabs.size
    }

    /**
     * The legacy host exposes only a [Menu] and its item IDs, so the search destination is
     * identified from the item's own resource entry name. Unreadable or unmatched names
     * report false on purpose: the scroll collapse then keeps every tab inside one capsule
     * instead of detaching a control that cannot be proven to be search.
     */
    private fun isSearchItem(itemId: Int): Boolean =
        runCatching { activity.resources.getResourceEntryName(itemId).contains("search", ignoreCase = true) }
            .getOrDefault(false)

    protected fun collapseProgress(): Float = barCollapse.progress

    /** The Mini's vertical channel also determines the amount of space reserved for the row. */
    protected val collapseVerticalProgress: Float get() = barCollapse.verticalProgress

    private fun selectTab(id: Int): Int {
        if (tabs.none { it.id == id && it.enabled }) return selectedId
        // Choosing a destination returns the bar to its expanded form: the collapsed capsule
        // shows one glyph, so a selection made from it would otherwise be unverifiable.
        barCollapse.expand()
        runCatching {
            navigation?.let { hostBinding.selectNavigation(it, id) }
            refreshMenu()
        }.onFailure(::scheduleFailure)
        return selectedId
    }

    override fun onPreDraw(): Boolean {
        if (closed || failureScheduled) return true
        val returningMini = standaloneMiniReturn?.pending == true
        var updateChrome = false
        try {
            val now = android.os.SystemClock.uptimeMillis()
            if (now >= nextSettingsCheck) {
                nextSettingsCheck = now + 500
                val settings = config.settings()
                if (glassSettings != settings) standaloneGeometryDirty = true
                glassSettings = settings
                updateGlassMaterial(glassSettings)
                if (!sessionEligible()) {
                    activity.window.decorView.post { close() }
                    return true
                }
                barCollapse.configure(glassSettings, collapseSupported)
            }
            updateChrome = !standalone || !activated || hierarchyDirty || standaloneGeometryDirty || barCollapse.isRunning ||
                hostConfiguration != activity.resources.configuration || navFrame?.layoutParams?.height != navigationFrameHeight()
            if (updateChrome) states.forEach { (view, state) -> state.observeNative(view) }
            if (hierarchyDirty) attachAvailableViews()
            if (updateChrome) refreshMenu()
            if (!activated && backdrop?.ready == true && navGlass?.isLaidOut == true && glassMenuReady) {
                activate()
                return false // Layout the new occupied area before exposing either surface.
            }
            if (activated) {
                var navGlassRevealed = false
                if (updateChrome) {
                    val menuReady = glassMenuReady
                    val navAlpha = if (menuReady) 1f else 0f
                    navGlass?.alpha = navAlpha
                    navScrim?.alpha = navAlpha
                    navGlassRevealed = menuReady && navGlass?.visibility != View.VISIBLE
                    navGlass?.let { glass ->
                        val visibility = if (menuReady) View.VISIBLE else View.GONE
                        if (glass.visibility != visibility) glass.visibility = visibility
                    }
                    navigation?.alpha = if (menuReady) 0f else 1f
                    updateGeometry()
                    // Flush the last collapse slot even when the spring settled between pre-draws.
                    standaloneGeometryDirty = barCollapse.isRunning
                    if (!barCollapse.isRunning && reconcileCollapsedPlayer()) return false
                }
                val sourceNeedsLayout = updateChrome && updateUnderlap()
                val transitionNeedsLayout = updateTransition(updateChrome)
                updateCaptureStrip()
                val waitingForCapture = glassConsumersVisible && backdrop?.ready == false && canRefreshBackdrop()
                if (captureWait.timedOut(now, waitingForCapture)) {
                    val message = "Glass backdrop resume timed out; restoring native drawing"
                    scheduleFailure(if (firstFrame) PhoneGlassStartupTimeout(message) else IllegalStateException(message))
                    return !returningMini
                }
                // Insets can be reapplied when the native player finishes collapsing.
                // setLayoutParams only schedules layout: do not expose the old, shorter
                // content bounds (and window background beneath them) in this frame.
                if (navGlassRevealed || sourceNeedsLayout || transitionNeedsLayout || waitingForCapture) {
                    if (waitingForCapture) activity.window.decorView.postInvalidateOnAnimation()
                    return false
                }
                if (!geometry.sideBySide) {
                    // Follow the actual View position in both directions, including the first
                    // drawable frame at slide == 0 after capture or layout has resumed.
                    val sliding = slide != 0f
                    backdrop?.updateMovingConsumerPosition(
                        (sliding || navBackdropWasSliding) && backdropConsumerVisible(navGlass),
                    )
                    navBackdropWasSliding = sliding
                }
                backdrop?.syncLiveConsumerPositions()
                firstFrame = false
            } else if (backdrop?.ready == true) {
                // Keep the initial capture for activation, but stop recording while
                // the menu has not produced a visible glass surface yet.
                backdrop?.setCaptureEnabled(
                    backdropConsumerVisible(navGlass) || backdropConsumerVisible(navScrim) ||
                        backdropConsumerVisible(miniGlass) || (standalone && foregroundActive && standaloneSampling),
                )
            }
        } catch (error: Throwable) { scheduleFailure(error) }
        finally { if (updateChrome) states.forEach { (view, state) -> state.captureOwned(view) } }
        return !returningMini || !failureScheduled
    }

    private fun activate() {
        val nav = navigation ?: return
        val frame = navFrame ?: return
        // First layout may have dispatched its slide callback before this session existed.
        // Read the laid-out native state before changing peek height or hiding any layer.
        val sheet = find(ChromeResource.PLAYER_SHEET_CONTAINER) ?: return
        if (!sheet.isLaidOut) return
        playerSheet = sheet
        val behavior = checkNotNull(playerBehavior)
        if (!standalone) slide = initialSlide(sheet, behavior)
        sheetMoving = slide > 0f && slide < 1f
        save(nav)
        save(frame)
        nav.alpha = 0f
        nav.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        frame.background = null
        frame.clipChildren = false
        frame.clipToPadding = false
        allowGlassOverflow(frame)
        suppressNativeChromeSeams()
        source?.let { save(it) }
        nativePeek.initialize(nativePeekBaseline())
        activated = true
        prepareMini()
        navGlass?.alpha = 1f
        navScrim?.alpha = 1f
        updateGeometry()
        updateUnderlap()
        updateTransition()
        // The dual-pane boundary sync yields geometry ownership once activation completes.
        onGlassOwnership(hostRoot)
        config.reportHealth(FeatureHealth(ModuleConstants.FEATURE_PHONE_LIQUID_GLASS, FeatureState.ACTIVE,
            "液态玻璃已挂载：Regular 底板、底栏透镜及迷你播放器；真机视觉验收另行记录", targetBuild(activity).displayName))
    }

    private fun prepareMini() {
        miniRoot?.let(::allowGlassOverflow)
        miniRoot?.let { save(it); it.background = null; it.clipChildren = false; it.clipToPadding = false }
        miniRoot?.let { root ->
            root.layoutParams = root.layoutParams.apply { height = dp(geometry.miniHeightDp) }
        }
        miniContent?.let { content ->
            save(content)
            val params = content.layoutParams
            val contentHeight = dp(minOf(GlassPolicy.MINI_HEIGHT_DP, geometry.miniHeightDp))
            params.height = contentHeight
            if (params is ViewGroup.MarginLayoutParams) {
                val slot = capsuleMarginsPx(navFrame?.width ?: 0, mini = true)
                params.leftMargin = slot[0]; params.rightMargin = slot[1]
                val topOffset = (dp(geometry.miniHeightDp) - contentHeight) / 2
                if (topOffset != 0) params.topMargin = topOffset
            }
            content.layoutParams = params
            listOf(ChromeResource.VIDEO_SURFACE_CONTAINER, ChromeResource.MINI_PLAYER_PLAY_BTN, ChromeResource.MINI_PLAYER_NEXT_BTN).forEach { name ->
                val id = resourceId(name)
                content.findViewById<View>(id)?.let { child ->
                    save(child)
                    child.layoutParams = child.layoutParams.apply {
                        width = dp(32)
                        height = dp(32)
                    }
                }
            }
        }
        listOf(ChromeResource.PLAYER_ROOT, ChromeResource.PLAYER_TOP_SHADOW, ChromeResource.BACKGROUND_LAYERS, ChromeResource.MOTION_SWITCHER, ChromeResource.PLAYER_FRAGMENTS_HOST).mapNotNull(::find).forEach(::save)
    }

    protected fun miniDropPx(): Float = barCollapse.miniDropPx(dp(geometry.miniHeightDp).toFloat())

    protected fun phonePlayerMiniSlot(root: View): PlayerMiniSlot? {
        if (closed || !root.isLaidOut || root.width <= 0 || root.height <= 0 || navFrame == null) return null
        val width = root.width
        val expandedSlot = capsuleMarginsPx(width, mini = true)
        val slot = barCollapse.miniMargins(expandedSlot, hasDetachedSearch,
            hostConfiguration.layoutDirection == View.LAYOUT_DIRECTION_RTL)
        val horizontal = barCollapse.miniHorizontalProgress
        val vertical = barCollapse.verticalProgress
        val inset = bottomInset
        val frame = phonePlayerMiniSlotBounds(width, root.height, density, inset, bottomGapDp, geometry,
            vertical, miniDropPx(), slot[0], slot[1]) ?: return null
        return PlayerMiniSlot(frame, inset, horizontal, vertical, barCollapse.contentProgress, miniGlass, input, miniHintScale)
    }

    private fun navigationFrameHeight() = dp(GlassPolicy.NAV_HEIGHT_DP + bottomGapDp) + bottomInset

    private fun updateGeometry() {
        val height = navigationFrameHeight()
        navFrame?.let { frame ->
            // A generic copy constructor drops the host ConstraintLayout's bottom anchor.
            if (frame.layoutParams.height != height) frame.layoutParams = frame.layoutParams.apply { this.height = height }
            // The capsule slots may follow the host width (see the tablet row);
            // resync every surface whenever a resolved slot edge changes.
            val navSlot = capsuleMarginsPx(frame.width, mini = false)
            val expandedMiniSlot = capsuleMarginsPx(frame.width, mini = true)
            // Mini margins never become negative: the parent's width bounds even its rebound.
            // Keep the expanded floor while the player is closed; recompute from the live window width.
            val expandedMiniWidth = frame.width - expandedMiniSlot[0] - expandedMiniSlot[1]
            miniBackdropSize = if (barCollapse.hasPresentation && expandedMiniWidth > 0) {
                IntSize(frame.width, dp(geometry.miniHeightDp))
            } else IntSize.Zero
            val miniSlot = barCollapse.miniMargins(expandedMiniSlot, hasDetachedSearch,
                hostConfiguration.layoutDirection == View.LAYOUT_DIRECTION_RTL)
            fun applySlot(view: View?, slot: IntArray) {
                val surface = view ?: return
                val params = surface.layoutParams as? ViewGroup.MarginLayoutParams ?: return
                if (params.leftMargin != slot[0] || params.rightMargin != slot[1]) {
                    params.leftMargin = slot[0]; params.rightMargin = slot[1]
                    val nativeRoot = miniRoot
                    if (surface === miniContent && barCollapse.hasPresentation && (isCollapsed || standalone) &&
                        nativeRoot != null && surface.parent === nativeRoot && nativeRoot.isLaidOut &&
                        nativeRoot.isAttachedToWindow && nativeRoot.isShown &&
                        nativeRoot.width > 0 && nativeRoot.height > 0) {
                        // Use the Mini's last laid-out bounds through the final spring position.
                        // Requesting window layout here would also block the local sheet offset.
                        surface.forceLayout()
                        nativeRoot.forceLayout()
                        nativeRoot.measure(View.MeasureSpec.makeMeasureSpec(nativeRoot.width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(nativeRoot.height, View.MeasureSpec.EXACTLY))
                        nativeRoot.layout(nativeRoot.left, nativeRoot.top, nativeRoot.right, nativeRoot.bottom)
                        nativeRoot.invalidate()
                    } else surface.layoutParams = params
                }
            }
            val slotsChanged = !navSlot.contentEquals(navMarginPx) || !miniSlot.contentEquals(miniMarginPx)
            if (slotsChanged) {
                navMarginPx = navSlot
                miniMarginPx = miniSlot
                applySlot(navGlass, navSlot)
                applySlot(miniGlass, miniSlot)
            }
            // A new mini_player can arrive without a frame-width change. Its native
            // content must still occupy the cached slot, without resetting the
            // animated miniGlass margins on every transition frame.
            if (slotsChanged || slottedMiniContent !== miniContent) {
                applySlot(miniContent, miniSlot)
                slottedMiniContent = miniContent
            }
        }
        if (standalone && !barCollapse.isRunning) miniSlotRevision++
        syncPeek()
        if (reconcilePeek) syncMiniPresentation()
    }

    private fun syncPeek() {
        if (!standalone) {
            val peek = peekHeight()
            if (lastPeek != peek) {
                writePeek(peek)
                lastPeek = peek
            }
        }
    }

    /**
     * True only when the current menu offers a detachable search tab, i.e. search is the last
     * tab and detaching it still leaves a real tab strip behind. Mirrors
     * [NavigationSnapshot.searchTab] for the legacy menu path, which builds its own tab list.
     */
    private val hasDetachedSearch: Boolean
        get() = tabs.size > 2 && tabs.last().isSearch

    override fun peekHeight(): Int =
        GlassPolicy.occupiedHeight(density, bottomInset, miniVisible, bottomGapDp, geometry,
            collapse = collapseVerticalProgress) + if (miniVisible) dimen(ChromeResource.SHADOW_HEIGHT) else 0

    override fun observeNativePeek(height: Int) = nativePeek.observe(height)

    private fun writePeek(height: Int) = nativePeek.writeByModule {
        playerBehavior?.let { hostBinding.writePeek(it, height) }
    }

    private fun underlapInputsChanged(root: ViewGroup): Boolean =
        (scrollTargets.isEmpty() && composeScenes.isEmpty()) ||
        underlapPageChildren.any { (parent, children) ->
            parent.childCount != children.size || children.indices.any { parent.getChildAt(it) !== children[it] }
        } || underlapViewports.any { (view, viewport) ->
            val (width, height, shown) = viewport
            view.width != width || view.height != height || view.isShown != shown ||
                !view.isAttachedToWindow || (view !== root && !isDescendant(view, root))
        }

    private fun updateUnderlap(): Boolean {
        val root = source ?: return false
        // Keep the native viewport stable through all three springs, including the Mini stagger.
        if (barCollapse.isRunning) return false
        var sourceNeedsLayout = false
        // 1586 applies the navigation-bar inset as a margin on this source, even
        // in an edge-to-edge window. Extend the scene, not the controls, beneath
        // the gesture area. Leave larger margins (e.g. IME avoidance) untouched.
        (root.layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
            if (bottomInset > 0 && params.bottomMargin == bottomInset) {
                save(root)
                params.bottomMargin = 0
                root.layoutParams = params
                sourceNeedsLayout = true
            }
        }
        if (scanNeeded) {
            scanNeeded = false
            val targets = ArrayList<View>()
            val scenes = ArrayList<View>()
            underlapPageChildren.clear()
            underlapViewports.clear()
            fun watchViewport(view: View) {
                underlapViewports[view] = Triple(view.width, view.height, view.isShown)
            }
            fun watchChildren(view: ViewGroup) {
                underlapPageChildren[view] = List(view.childCount, view::getChildAt)
            }
            watchViewport(root)
            val pending = ArrayDeque<ViewGroup>()
            pending.add(root)
            while (pending.isNotEmpty()) {
                val parent = pending.removeLast()
                if (parent === root || parent.parent === root) watchChildren(parent)
                for (index in 0 until parent.childCount) {
                    val view = parent.getChildAt(index)
                    val compose = hostBinding.isComposeScene(view)
                    val scrolling = !compose && hostBinding.isScrollContainer(view)
                    val pager = scrolling && isViewPagerPageHost(view)
                    if (parent === root || compose || scrolling) watchViewport(view)
                    when {
                        compose -> {
                            // Keep hidden scenes and notice when their semantics owner is created.
                            scenes.add(view)
                            if (view is ViewGroup) watchChildren(view)
                        }
                        scrolling && !pager && view.isShown && view.height > 0 && view.height >= root.height / 2 ->
                            targets.add(view)
                        view is ViewGroup -> {
                            if (pager) watchChildren(view)
                            pending.add(view)
                        }
                    }
                }
            }
            val entries = states.entries.iterator()
            while (entries.hasNext()) {
                val (view, state) = entries.next()
                if (!state.scrollPadding) continue
                if (!isDescendant(view, root)) {
                    state.restoreScroll(view)
                    entries.remove()
                } else if (state.scrollPaddingActive && targets.none { it === view }) {
                    state.restoreScroll(view)
                    state.scrollPaddingActive = false
                }
            }
            scrollTargets = targets
            composeScenes = scenes
            barCollapse.updateTargets(targets, scenes.mapNotNull(hostBinding::verticalScrollTouchTarget).distinct())
        }
        val terminal = scrollTargets
        // Library / New / parts of Search are Compose scenes in 1586. They do
        // not expose RecyclerView children. Padding their View viewport removes
        // the very pixels the backdrop needs; their own content owns scrolling.
        val occupied = if (navFrame?.isShown == true) GlassPolicy.occupiedHeight(density, bottomInset, miniVisible, bottomGapDp, geometry, collapse = collapseVerticalProgress) else 0
        val composeSceneVisible = composeScenes.any { it.isShown && it.height > 0 }
        if (terminal.isEmpty() && !composeSceneVisible) {
            underlap = false
            if (root.paddingBottom != occupied) root.setPadding(root.paddingLeft, root.paddingTop, root.paddingRight, occupied)
            return sourceNeedsLayout
        }
        underlap = true
        if (root.paddingBottom != 0) root.setPadding(root.paddingLeft, root.paddingTop, root.paddingRight, 0)
        if (root.clipToPadding) root.clipToPadding = false
        terminal.forEach { view ->
            val initial = save(view).also { it.scrollPadding = true; it.scrollPaddingActive = true }
            val desired = initial.bottomPadding + occupied
            if (view.paddingBottom != desired) view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, desired)
            // RecyclerView requests layout even when setClipToPadding receives
            // the current value. Writing it on each pre-draw keeps the window
            // laying out and recording the backdrop while the list is idle.
            if (view is ViewGroup && view.clipToPadding) view.clipToPadding = false
        }
        return sourceNeedsLayout
    }

    private fun updateTransition(updateChrome: Boolean = true): Boolean {
        val progress = slide.coerceIn(0f, 1f)
        if (updateChrome) {
            suppressNativeChromeSeams()
            navFrame?.background = null
            // Keep the elevation used to order drawing and touch dispatch.
            navFrame?.let { if (it.outlineProvider != null) it.outlineProvider = null }
            if (!standalone) miniRoot?.background = null
            driveNavFrameExit(progress)
        }
        fun blend(start: Float, end: Float): Float {
            val t = ((progress - start) / (end - start)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
        val materialProgress = blend(0f, MiniMaterialEnd)
        glassExpansion = materialProgress
        if (standalone) {
            glassConsumersVisible = foregroundActive &&
                (standaloneSampling || backdropConsumerVisible(navGlass))
            return backdrop?.setCaptureEnabled(glassConsumersVisible) == true && glassConsumersVisible
        }
        val miniAlpha = if (!miniVisible && progress == 0f) 0f else 1f - blend(MiniMaterialEnd, MiniHiddenSlide)
        val hideTransparentMiniGlass = miniAlpha <= 0f
        updateMiniForeground(adaptiveForeground && foregroundActive && isCollapsed && miniVisible && backdrop?.ready == true)
        var revivedMiniGlass = false
        miniGlass?.let { glass ->
            if (!hideTransparentMiniGlass) {
                val sheet = glass.parent as? FrameLayout
                if (sheet != null && sheet !== miniRoot) {
                    if (miniVisible && progress == 0f) {
                        sampleMiniOffset(sheet)
                    }
                    // Keep the tablet's original capsule anchor, but stop the
                    // horizontal morph at 80% of the sheet width. This reduces
                    // the fading surface area without changing its timing.
                    val sideInset = if (geometry.sideBySide) sheet.width * 0.10f * materialProgress else 0f
                    val openingMargins = openingMiniMarginPx ?: miniMarginPx
                    val targetWeight = miniTargetWeight(progress)
                    val offset = lerpMiniAnchor(openingMiniOffsetInSheet, targetMiniOffsetInSheet(), targetWeight)
                    val left = (lerpMiniAnchor(openingMargins[0].toFloat(), miniMarginPx[0].toFloat(), targetWeight) *
                        (1f - materialProgress) + sideInset).roundToInt()
                    val right = (lerpMiniAnchor(openingMargins[1].toFloat(), miniMarginPx[1].toFloat(), targetWeight) *
                        (1f - materialProgress) + sideInset).roundToInt()
                    val top = (offset * (1f - materialProgress)).roundToInt()
                    val collapsedHeight = dp(geometry.miniHeightDp)
                    val height = (collapsedHeight + (sheet.height - collapsedHeight) * progress).roundToInt().coerceAtLeast(collapsedHeight)
                    val params = glass.layoutParams as FrameLayout.LayoutParams
                    if (params.height != height || params.topMargin != top || params.leftMargin != left || params.rightMargin != right) {
                        params.height = height; params.topMargin = top
                        params.leftMargin = left; params.rightMargin = right
                        glass.layoutParams = params
                    }
                }
            }
            if (glass.contentAlpha != miniAlpha) glass.contentAlpha = miniAlpha
            val visibility = if (hideTransparentMiniGlass) View.GONE else View.VISIBLE
            if (glass.visibility != visibility) {
                revivedMiniGlass = visibility == View.VISIBLE
                if (!revivedMiniGlass) resetMiniPress()
                glass.visibility = visibility
            }
        }
        updateMiniHint(if (progress == 0f && miniVisible && foregroundActive) barCollapse.hintProgress else 0f)
        find(ChromeResource.PLAYER_SHEET_CONTAINER)?.let { v ->
            val original = save(v)
            val desired = if (progress == 0f) null else original.outlineProvider
            if (v.outlineProvider !== desired) v.outlineProvider = desired
        }
        find(ChromeResource.PLAYER_TOP_SHADOW)?.let { applyLayerAlpha(it, materialProgress) }
        find(ChromeResource.BACKGROUND_LAYERS)?.let { background ->
            applyLayerAlpha(background, materialProgress)
            if ((hostBinding as? FragmentPhoneChromePort)?.canHideCollapsedPlayerBackground == true) {
                val nativeVisibility = save(background).visibility
                val visibility = if (progress == 0f && nativeVisibility == View.VISIBLE) View.INVISIBLE else nativeVisibility
                if (background.visibility != visibility) background.visibility = visibility
            }
        }
        find(ChromeResource.PLAYER_FRAGMENTS_HOST)?.let { v ->
            applyLayerAlpha(v, playerFragmentsAlphaFactor(progress, materialProgress))
        }
        // The motion subtree includes rectangular legibility/blur overlays and can
        // still have thumbnail-sized bounds early in the native transition. Reveal
        // it only after the glass has faded and the opaque player background is back.
        find(ChromeResource.MOTION_SWITCHER)?.let { v ->
            applyLayerAlpha(v, blend(0.6f, 0.85f))
        }
        find(ChromeResource.PLAYER_ROOT)?.background = if (materialProgress < 1f) null else states[find(ChromeResource.PLAYER_ROOT)]?.background
        // The flat tablet row is parked offscreen at 60%; the stacked phone row
        // moves under native control, so test its actual window bounds instead.
        val consumerVisible = !(geometry.sideBySide && progress >= 0.6f) &&
            ((revivedMiniGlass && miniAlpha > 0f) ||
                backdropConsumerVisible(navGlass) || backdropConsumerVisible(navScrim) ||
                backdropConsumerVisible(miniGlass))
        glassConsumersVisible = consumerVisible
        // On the way back, capture the source while native player content still
        // covers the screen. The mini glass stays GONE until the original 60% boundary.
        val prewarmCapture = !consumerVisible && returningToMini && progress in 0.6f..0.85f
        val captureResumed = backdrop?.setCaptureEnabled(consumerVisible || prewarmCapture || standaloneSampling) == true
        return revivedMiniGlass || (consumerVisible && captureResumed)
    }

    // Both views travel with the sheet. Only the Mini's own translation changes this offset.
    private fun targetMiniOffsetInSheet(): Float = miniOffsetInSheet + (miniDropPx() - sampledMiniDropPx)

    private fun miniTargetWeight(progress: Float): Float = when {
        progress == 0f || openingMiniMarginPx == null -> 1f
        !returningToMini -> 0f
        miniReturnStartSlide >= MiniMaterialEnd -> 1f
        // A drag reversed before the material finishes opening still shows its frozen anchor.
        else -> 1f - (progress / miniReturnStartSlide).coerceIn(0f, 1f)
    }

    private fun lerpMiniAnchor(start: Float, end: Float, weight: Float): Float =
        start + (end - start) * weight

    private fun sampleMiniOffset(sheet: FrameLayout) {
        val root = miniRoot ?: return
        val parent = root.parent as? View
        sheet.getLocationInWindow(windowLocation)
        if (parent != null && (barCollapse.hasPresentation || restoreMiniHint != null)) {
            // Fragment Phone's sheet and material island travel together. Read the Mini's
            // translated layout origin via its parent so the temporary hint scale is excluded.
            parent.getLocationInWindow(visibleGlassLocation)
            miniOffsetInSheet = visibleGlassLocation[1] - windowLocation[1] + root.y - parent.scrollY
        } else {
            root.getLocationInWindow(visibleGlassLocation)
            miniOffsetInSheet = (visibleGlassLocation[1] - windowLocation[1]).toFloat()
        }
        sampledMiniDropPx = miniDropPx()
    }

    private fun updateMiniHint(progress: Float) {
        if (progress == 0f) {
            miniHintProgress = 0f
            restoreMiniHint?.invoke()
            restoreMiniHint = null
            return
        }
        val root = miniRoot ?: return
        val glass = miniGlass ?: return
        miniHintProgress = progress
        if (restoreMiniHint == null) {
            val nativeScaleX = root.scaleX
            val nativeScaleY = root.scaleY
            val nativePivotSet = root.isPivotSet
            val nativePivotX = root.pivotX
            val nativePivotY = root.pivotY
            restoreMiniHint = {
                root.scaleX = nativeScaleX; root.scaleY = nativeScaleY
                if (nativePivotSet) {
                    root.pivotX = nativePivotX; root.pivotY = nativePivotY
                } else root.resetPivot()
            }
        }
        val scale = miniHintScale
        root.pivotX = root.width * 0.5f
        root.pivotY = glass.height.toFloat().takeIf { it > 0f } ?: root.height.toFloat()
        root.scaleX = scale; root.scaleY = scale
    }

    private fun backdropConsumerVisible(view: View?): Boolean {
        if (view == null || !view.isAttachedToWindow || !view.isShown || view.width <= 0 || view.height <= 0) return false
        var ancestor: View? = view
        while (ancestor != null) {
            if (ancestor.alpha <= 0f) return false
            ancestor = ancestor.parent as? View
        }
        if (view is GlassHostView && view.contentAlpha <= 0f) return false
        if (!view.getGlobalVisibleRect(visibleGlassRect)) return false
        // clipChildren=false can report an offscreen row as globally visible.
        // Its translated screen bounds must still intersect this window.
        view.getLocationOnScreen(visibleGlassLocation)
        val window = activity.window.decorView
        window.getLocationOnScreen(windowLocation)
        return visibleGlassLocation[0] < windowLocation[0] + window.width &&
            visibleGlassLocation[0] + view.width > windowLocation[0] &&
            visibleGlassLocation[1] < windowLocation[1] + window.height &&
            visibleGlassLocation[1] + view.height > windowLocation[1]
    }

    private fun canRefreshBackdrop(): Boolean = source?.let {
        it.isAttachedToWindow && it.width > 0 && it.height > 0
    } == true

    private fun updateCaptureStrip() {
        if (standalone) return
        val backdrop = backdrop ?: return
        if (slide != 0f || barCollapse.isRunning) return
        val source = source ?: return
        val borrowing = backdrop.isBorrowingHostRenderNode
        backdropStrip.update(
            backdrop, source,
            navGlass?.takeIf(::backdropConsumerVisible),
            miniGlass?.takeIf(::backdropConsumerVisible),
            navScrim?.takeIf(::backdropConsumerVisible),
            sharedPhoneStrip = borrowing,
        )
    }

    override fun onSlide(progress: Float) {
        val next = progress.coerceIn(0f, 1f)
        val startsOpening = next > 0f && slide == 0f
        val hasCollapsePresentation = barCollapse.hasPresentation
        val takesOver = (hasCollapsePresentation || openingMiniMarginPx != null) &&
            slide < MiniHiddenSlide && next >= MiniHiddenSlide
        if (standalone) {
            if (startsOpening && hasCollapsePresentation) barCollapse.resetInput()
            if (takesOver) barCollapse.snapToTarget()
            if (slide == 0f || slide == 1f || next == 0f || next == 1f || takesOver) standaloneGeometryDirty = true
            slide = next
            sheetMoving = next > 0f && next < 1f
            return
        }
        if (next < slide - 0.001f) {
            if (!returningToMini) miniReturnStartSlide = slide
            returningToMini = true
        } else if ((startsOpening && hasCollapsePresentation) || takesOver || next > slide + 0.001f) {
            val openingMargins = openingMiniMarginPx
            if (returningToMini && slide < MiniMaterialEnd && openingMargins != null && !takesOver) {
                val weight = miniTargetWeight(slide)
                openingMiniMarginPx = IntArray(2) { i ->
                    lerpMiniAnchor(openingMargins[i].toFloat(), miniMarginPx[i].toFloat(), weight).roundToInt()
                }
                openingMiniOffsetInSheet = lerpMiniAnchor(openingMiniOffsetInSheet, targetMiniOffsetInSheet(), weight)
            }
            returningToMini = false
        }
        if (startsOpening) {
            if (hasCollapsePresentation) {
                barCollapse.resetInput()
                openingMiniMarginPx = miniMarginPx.copyOf()
                openingMiniOffsetInSheet = miniOffsetInSheet
                updateMiniHint(0f)
            }
            backdrop?.setCaptureStrip(null)
        }
        slide = next
        sheetMoving = next > 0f && next < 1f
        if (takesOver && hasCollapsePresentation) barCollapse.snapToTarget()
        if (takesOver || next == 0f) openingMiniMarginPx = null
    }

    override fun redirectedLayerAlpha(view: Any?, alpha: Float): Float? {
        if (closed || writingLayerAlpha) return null
        return layerAlphas[view]?.hostWrite(alpha)
    }

    private fun applyLayerAlpha(view: View, factor: Float) {
        save(view)
        val state = layerAlphas.getOrPut(view) { NativeLayerAlpha(view.alpha) }
        state.factor = factor
        if (view.alpha != state.effective) {
            writingLayerAlpha = true
            try { view.alpha = state.effective } finally { writingLayerAlpha = false }
        }
    }

    override fun redirectedPadding(view: Any?): Int? = if (activated && view === source) {
        when {
            underlap -> 0
            barCollapse.isRunning -> source?.paddingBottom
            navFrame?.isShown == true -> GlassPolicy.occupiedHeight(density, bottomInset, miniVisible, bottomGapDp, geometry, collapse = collapseVerticalProgress)
            else -> 0
        }
    } else null

    // Only the tablet form narrows the full-width host touch surfaces.
    override fun shouldPassThroughTouch(view: View, event: MotionEvent): Boolean = false

    override fun shouldBypassPlayerIntercept(event: MotionEvent): Boolean = false

    /** The phone mini stays native; the tablet form separately narrows its host touch surface. */
    override fun dispatchCollapsedMiniTouch(view: View, event: MotionEvent): Boolean? = null

    private fun miniGlassPosition(event: MotionEvent): Pair<Float, Float>? {
        val glass = miniGlass ?: return null
        if (glass.width <= 0 || glass.height <= 0) return null
        val location = IntArray(2)
        glass.getLocationOnScreen(location)
        return (
            (event.rawX - location[0]).coerceIn(0f, glass.width.toFloat()) to
                (event.rawY - location[1]).coerceIn(0f, glass.height.toFloat())
            )
    }

    /** Observes one root event; the host still owns dispatch and every native mini control. */
    open fun observeContentTouch(event: MotionEvent): Boolean? {
        barCollapse.observeTouch(event) {
            val miniHit = GlassBarTouchRegions.mini(event, barCollapse.miniHorizontalProgress, miniRoot, miniContent, miniGlass)
            miniHit ||
                GlassBarTouchRegions.navigation(event, navGlass, barCollapse.progress, density,
                    hostConfiguration.layoutDirection == View.LAYOUT_DIRECTION_RTL, tabs.size,
                    hasDetachedSearch, barCollapse.appearance)
        }
        return null
    }

    override fun observeTouch(event: MotionEvent) {
        if (!activated) return
        val position = miniGlassPosition(event) ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { contentDownX = event.x; contentDownY = event.y; observingPress = true }
            MotionEvent.ACTION_MOVE -> if (abs(event.y - contentDownY) > ViewConfiguration.get(activity).scaledTouchSlop && abs(event.y - contentDownY) > abs(event.x - contentDownX)) {
                if (observingPress) input.event(MotionEvent.ACTION_CANCEL, position.first, position.second)
                observingPress = false
            }
        }
        if (observingPress) input.event(event.actionMasked, position.first, position.second)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) observingPress = false
    }

    final override fun updateGlassMaterial(settings: ModuleSettings) {
        val gap = ModuleSettings.normalizePhoneLiquidGlassBottomGapDp(settings.phoneLiquidGlassBottomGapDp)
        if (gap != bottomGapDp) standaloneGeometryDirty = true
        bottomGapDp = gap
        glassDiffusion = settings.glassDiffusion
        clearGlass = settings.clearGlass
        adaptiveForeground = settings.glassAdaptiveForegroundEnabled
        if (!adaptiveForeground) updateMiniForeground(false)
    }

    override fun foreground(active: Boolean) {
        foregroundActive = active
        if (active) {
            standaloneGeometryDirty = true
            glassSettings = config.settings()
            updateGlassMaterial(glassSettings)
            nextSettingsCheck = android.os.SystemClock.uptimeMillis() + 500L
            hostBinding.invalidateViews()
            hierarchyDirty = true
            scanNeeded = true
        }
        if (!active) {
            resetMiniPress()
            updateMiniHint(0f)
            updateMiniForeground(false)
            captureWait.timedOut(0L, false)
            barCollapse.resetInput()
        }
        navGlass?.foreground(active); navScrim?.foreground(active); miniGlass?.foreground(active)
    }

    private fun updateMiniForeground(enabled: Boolean) {
        if (miniForegroundEnabled != enabled) {
            miniForegroundEnabled = enabled
            if (!enabled) miniForeground?.reset()
        }
        if (enabled) miniForeground?.refresh()
    }

    protected open fun findPlayerBehavior(): Any? = hostBinding.playerBehavior(false)

    private fun scheduleFailure(error: Throwable) {
        if (failureScheduled || closed) return
        failureScheduled = true
        standaloneMiniReturn?.finish()
        releaseGlassOwnership(hostRoot)
        activity.window.decorView.post { if (!closed) failure(error) }
    }

    override fun close() {
        if (closed) return
        closed = true
        standaloneMiniReturn?.finish()
        updateMiniHint(0f)
        updateMiniForeground(false)
        activated = false
        playerSheet = null
        attachHandler.removeCallbacks(retryAttach)
        retryPending = false
        observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
        observer?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layoutListener)
        barCollapse.close()
        scrollTargets = emptyList()
        composeScenes = emptyList()
        underlapPageChildren.clear()
        underlapViewports.clear()
        backdrop?.close()
        listOfNotNull(navGlass, navScrim, miniGlass).forEach { (it.parent as? ViewGroup)?.removeView(it) }
        miniForeground = null
        states.forEach { (view, state) -> state.restore(view) }
        states.clear()
        overflowClips.close()
        transformOwners.values.forEach { it.values.forEach(AutoCloseable::close) }
        transformOwners.clear()
        layerAlphas.forEach { (view, state) -> view.alpha = state.native }
        layerAlphas.clear()
        if (!standalone) nativePeek.latest?.let { runCatching { writePeek(it) } }
        releaseGlassOwnership(hostRoot)
        hostBinding.close()
        activity.window.decorView.requestLayout()
    }

    private fun isDescendant(child: View, parent: View): Boolean {
        var ancestor = child.parent
        while (ancestor != null) {
            if (ancestor === parent) return true
            ancestor = ancestor.parent
        }
        return false
    }

    /** ViewPager2 hosts its pages in an internal RecyclerView. Padding that RecyclerView
     * shrinks every page instead of adding scroll space, so the page content stops above
     * the glass and the bar samples empty background. Pad the lists inside the pages. */
    private fun isViewPagerPageHost(view: View): Boolean = hostBinding.isPagerPageHost(view)

    private class NativeViewState(view: View) {
        private val currentValues = HashMap<String,Any?>(24)
        private val ownership = dev.amenhancer.module.host.OwnedHostState(snapshot(view))
        val background get() = ownership.nativeValue("background") as? android.graphics.drawable.Drawable
        val bottomPadding get() = ownership.nativeValue("paddingBottom") as Int
        val outlineProvider get() = ownership.nativeValue("outline") as? android.view.ViewOutlineProvider
        val visibility get() = ownership.nativeValue("visibility") as Int
        var scrollPadding = false
        var scrollPaddingActive = false
        fun observeNative(view: View) = ownership.observeNative(snapshot(view))
        fun captureOwned(view: View) = ownership.captureOwned(snapshot(view))
        fun restoreInteraction(view: View) {
            view.visibility = visibility
            view.importantForAccessibility = ownership.nativeValue("accessibility") as Int
        }
        fun restoreScroll(view: View) {
            val restored=ownership.restoreValues(snapshot(view))
            view.setPadding(view.paddingLeft,view.paddingTop,view.paddingRight,restored.getValue("paddingBottom") as Int)
            if (view is ViewGroup) view.clipToPadding=restored.getValue("clipPadding") as Boolean
        }
        fun restore(view: View) {
            val values=ownership.restoreValues(snapshot(view))
            view.background=values["background"] as? android.graphics.drawable.Drawable
            view.alpha=values.getValue("alpha") as Float
            view.visibility=values.getValue("visibility") as Int
            view.importantForAccessibility=values.getValue("accessibility") as Int
            view.outlineProvider=values["outline"] as? android.view.ViewOutlineProvider
            val params=view.layoutParams
            params.width=values.getValue("width") as Int; params.height=values.getValue("height") as Int
            if (params is ViewGroup.MarginLayoutParams) params.setMargins(values.getValue("leftMargin") as Int,
                values.getValue("topMargin") as Int,values.getValue("rightMargin") as Int,values.getValue("bottomMargin") as Int)
            view.layoutParams=params
            view.setPadding(values.getValue("paddingLeft") as Int,values.getValue("paddingTop") as Int,
                values.getValue("paddingRight") as Int,values.getValue("paddingBottom") as Int)
            if (view is ViewGroup) { view.clipChildren=values.getValue("clipChildren") as Boolean;view.clipToPadding=values.getValue("clipPadding") as Boolean }
        }
        private fun snapshot(view: View): Map<String,Any?> = currentValues.apply {
            put("background",view.background);put("alpha",view.alpha);put("visibility",view.visibility)
            put("accessibility",view.importantForAccessibility);put("outline",view.outlineProvider)
            put("width",view.layoutParams.width);put("height",view.layoutParams.height)
            (view.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
                put("leftMargin",it.leftMargin);put("topMargin",it.topMargin);put("rightMargin",it.rightMargin);put("bottomMargin",it.bottomMargin)
            }
            put("paddingLeft",view.paddingLeft);put("paddingTop",view.paddingTop);put("paddingRight",view.paddingRight);put("paddingBottom",view.paddingBottom)
            (view as? ViewGroup)?.let { put("clipChildren",it.clipChildren);put("clipPadding",it.clipToPadding) }
        }
    }

    private companion object {
        const val MiniMaterialEnd = 0.35f
        const val MiniHiddenSlide = 0.6f
    }
}

internal fun moduleContext(activity: Activity): Context {
    // Package-name lookup is filtered inside the host process. The framework supplies
    // the installed module's ApplicationInfo, including its readable APK paths.
    val info = checkNotNull(ModernXposedRuntime.activeModule()).moduleApplicationInfo
    val apkResources = activity.packageManager.getResourcesForApplication(info)
    @Suppress("DEPRECATION")
    val isolatedResources = Resources(apkResources.assets, activity.resources.displayMetrics, Configuration(activity.resources.configuration))
    val moduleTheme = isolatedResources.newTheme().apply {
        applyStyle(info.theme.takeIf { it != 0 } ?: android.R.style.Theme_Material_Light_NoActionBar, true)
    }
    return object : ContextWrapper(activity) {
        override fun getResources(): Resources = isolatedResources
        override fun getAssets() = isolatedResources.assets
        override fun getClassLoader(): ClassLoader = GlassHostView::class.java.classLoader!!
        override fun getTheme(): Resources.Theme = moduleTheme
    }
}
