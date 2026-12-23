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
import dev.amenhancer.glass.GlassGeometry
import dev.amenhancer.glass.GlassHostView
import dev.amenhancer.glass.GlassNavigation
import dev.amenhancer.glass.GlassPolicy
import dev.amenhancer.glass.GlassTab
import dev.amenhancer.glass.NativeButtonInput
import dev.amenhancer.glass.NativeLiquidButton
import dev.amenhancer.glass.GlassCollapseShapes
import dev.amenhancer.module.config.TargetConfigClient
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

internal fun standaloneNavigationExit(progress: Float, extent: Int) = progress * extent

/** Phone presentation backed by the Fragment host's semantic ports. */
@RequiresApi(33)
internal class FragmentPhoneGlassSession(
    private val surface: FragmentPlayerSurfacePort,
    private val config: TargetConfigClient,
    private val standalonePlayer: Boolean,
    private val ready: () -> Unit,
    private val failure: (Throwable) -> Unit,
) : FragmentGlassSessionLifecycle {
    override val activity = surface.activity
    private val hostBinding = checkNotNull(surface.phoneChrome)
    private val root = hostBinding.contentRoot
    private var material: FragmentPhoneMaterialIsland? = null
    private var visibleMini = false
    private var reported = false
    private val layouts = IdentityHashMap<View, PhoneLayout>()
    private val visibleGlassRect = android.graphics.Rect()
    private val visibleGlassLocation = IntArray(2)
    private val windowLocation = IntArray(2)
    private var glassConsumersVisible = false
    private var navFrame: FragmentPhoneMaterialIsland? = null
    private var navigation: View? = null
    private var source: ViewGroup? = null
    // Temporary ownership only. Keep the original mini mounted through the handoff.
    private var standalone by mutableStateOf(false)
    internal val playerBackdrop get() = backdrop?.takeIf { !closed && (activated || (standalone && it.ready)) }

    private var backdrop: ViewBackdrop? = null
    private val backdropStrip = GlassBackdropStrip()
    private var navGlass: GlassHostView? = null
    private var miniGlass: GlassHostView? = null
    private var miniRoot: FrameLayout? = null
    private var miniContent: View? = null
    private var miniForeground: GlassMiniForeground? = null
    private var playerBehavior: Any? = null
    private var observer: ViewTreeObserver? = null
    private var closed = false
    private var failureScheduled = false
    private var activated = false
    private var tabs by mutableStateOf(emptyList<GlassTab>())
    private var selectedId by mutableIntStateOf(View.NO_ID)
    private var accent by mutableStateOf(Color.Red)
    private var foreground by mutableStateOf(Color.Black)
    private var hostConfiguration by mutableStateOf(Configuration(activity.resources.configuration))
    private var menuSize = -1
    private var menuIcons = emptyList<Drawable?>()
    private var menuTheme: Resources.Theme? = null
    private val input = NativeButtonInput()
    private var slide = 0f
    private var navBackdropWasSliding = false
    private var sheetMoving by mutableStateOf(false)
    private var returningToMini = false
    private var miniReturnStartSlide = 0f
    private var foregroundActive by mutableStateOf(true)
    private var miniForegroundEnabled by mutableStateOf(false)
    private val isCollapsed: Boolean get() = slide <= 0.001f
    private val glassMenuReady: Boolean get() = tabs.size > 1 && tabs.any { it.id == selectedId }
    private var glassExpansion by androidx.compose.runtime.mutableFloatStateOf(0f)
    private var miniHintProgress by androidx.compose.runtime.mutableFloatStateOf(0f)
    private val miniHintScale get() = 1f - 0.05f * miniHintProgress
    private var miniOffsetInSheet = 0f
    private var sampledMiniDropPx = 0f
    private var openingMiniOffsetInSheet = 0f
    private var openingMiniMarginPx: IntArray? = null
    private var navMarginPx = intArrayOf(0, 0)
    private var miniMarginPx = intArrayOf(0, 0)
    private var slottedMiniContent: View? = null
    private var lastPeek = -1
    private val nativePeek = NativePeekHeight()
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
    private var glassSettings = config.settings()
    private var adaptiveForeground by mutableStateOf(glassSettings.glassAdaptiveForegroundEnabled)
    private val adaptiveNavigation by derivedStateOf { adaptiveForeground && foregroundActive && glassExpansion < 1f }
    private val reconcilePeek = hostBinding.supportsPeekReconciliation
    private val barCollapse = GlassBarCollapseController(activity, hostBinding,
        inputActive = { activated && !closed && !standalone && slide == 0f },
        onSettled = {
            if (reconcilePeek) {
                lastPeek = -1
                standaloneGeometryDirty = true
            }
        }, failure = ::scheduleFailure)
    private val collapseSupported: Boolean get() = hostBinding.supportsScrollCollapse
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
    private val density get() = activity.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    private val bottomInset get() = activity.window.decorView.rootWindowInsets?.getInsets(WindowInsets.Type.navigationBars())?.bottom ?: 0
    private var standaloneSampling = false

    fun setStandaloneMotion(owned: Boolean, sampling: Boolean, progress: Float) {
        val ownershipChanged = standalone != owned
        val progressChanged = (owned || standalone) && slide != progress
        val samplingChanged = standaloneSampling != sampling
        if (owned && ownershipChanged) {
            barCollapse.resetInput()
            resetMiniPress()
            updateMiniHint(0f)
            openingMiniMarginPx = null
            returningToMini = false
        }
        standalone = owned
        standaloneSampling = sampling
        if (ownershipChanged) standaloneGeometryDirty = true
        if (progressChanged) onSlide(progress)
        if (ownershipChanged && !owned) lastPeek = -1
        if (ownershipChanged || samplingChanged || progressChanged) root.invalidate()
    }

    private fun resetMiniPress() {
        observingPress = false
        input.resetPress()
    }
    // AM++: user-adjustable glass lift/material, captured with the session so every
    // height consumer (frame, content padding, peek) agrees within a frame.
    private var bottomGapDp = GlassPolicy.BOTTOM_DP
    private var glassDiffusion by mutableFloatStateOf(glassSettings.glassDiffusion)
    private var clearGlass by mutableStateOf(glassSettings.clearGlass)
    private var miniBackdropSize by mutableStateOf(IntSize.Zero)
    private val geometry = GlassGeometry.Phone

    private fun capsuleMarginsPx(): IntArray {
        val side = dp(geometry.horizontalDp)
        return intArrayOf(side, side)
    }

    // Resource IDs are stable for this Activity's host APK. Keep values and Views live so
    // configuration changes and replaced page/player hierarchies still take effect.
    private fun resourceId(role: ChromeResource): Int = hostBinding.resourceId(role)
    private fun dimen(role: ChromeResource): Int = hostBinding.dimension(role)
    private fun save(view: View) = layouts.getOrPut(view) { PhoneLayout(view) }

    private val hooks = hostBinding.observeGlass(object : FragmentPhoneGlassCallbacks {
        override val replacing get() = activated && !closed
        override fun padding(view: View) = redirectedPadding(view)
        override fun desiredPeek(owner: Any): Int? =
            if (!standalone && owner === playerBehavior && activated && !closed) peekHeight() else null
        override fun peek(owner: Any, value: Int): Int? {
            if (standalone || owner !== playerBehavior || closed) return null
            observeNativePeek(value)
            return desiredPeek(owner)
        }
    })
    init { try { attachAvailableViews() } catch (error: Throwable) { close(); throw error } }

    private fun sessionEligible() = !closed && root.isAttachedToWindow && hostBinding.eligible() && glassSettings.phoneLiquidGlassEnabled
    private fun find(role: ChromeResource): View? = when (role) {
        ChromeResource.BOTTOM_NAVIGATION_ROOT_STACKED -> root
        ChromeResource.BOTTOM_NAVIGATION_TABS_FRAME -> navigationFrame()
        else -> hostBinding.find(role)
    }
    private fun nativePeekBaseline(): Int = findPlayerBehavior()?.let(hostBinding::nativePeekBaseline) ?: (bottomInset + dimen(ChromeResource.NAVIGATION_TABS_HEIGHT) + dimen(ChromeResource.MINIPLAYER_HEIGHT))
    private fun reconcileCollapsedPlayer(): Boolean =
        !standalone && playerBehavior?.let(hostBinding::reconcileCollapsedSheet) == true
    private val miniVisible: Boolean get() {
        if (standalone) return true
        if (slide <= .001f) visibleMini = miniRoot?.isShown == true &&
            (!standalonePlayer || miniContent?.isShown == true)
        return visibleMini
    }
    fun playerMiniSlot(): PlayerMiniSlot? = phonePlayerMiniSlot(root)
    private fun navigationFrame(): FrameLayout = navFrame ?: FragmentPhoneMaterialIsland(activity).apply {
        clipChildren = false; clipToPadding = false
        z = checkNotNull(hostBinding.find(ChromeResource.BOTTOM_NAVIGATION)).z
        root.addView(this, hostBinding.navigationFrameParams(
            ((GlassPolicy.NAV_HEIGHT_DP + glassSettings.phoneLiquidGlassBottomGapDp) * density).toInt() + bottomInset))
        navFrame = this
    }
    private fun miniMaterialParent(player: ViewGroup): FrameLayout {
        material?.takeIf { it.parent === player }?.let { return it }
        material?.let { (it.parent as? ViewGroup)?.removeView(it) }
        return FragmentPhoneMaterialIsland(activity).apply {
            player.addView(this, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            material = this
        }
    }
    // Only the navigation row moves down when the standalone sheet takes the Mini with it.
    private fun driveNavFrameExit(progress: Float) {
        val extent = GlassPolicy.occupiedHeight(density, bottomInset, !standalone && miniVisible, bottomGapDp, geometry,
            collapse = collapseVerticalProgress)
        val frame = navFrame ?: return
        val y = if (standalone) standaloneNavigationExit(progress, extent)
            else FragmentPhoneGlassPolicy.navigationExit(progress, extent)
        val opacity = if (standalone) 1f - progress else 1f
        if (frame.translationY != y) frame.translationY = y
        if (frame.alpha != opacity) frame.alpha = opacity
    }
    override fun observeMiniTouch(event: MotionEvent): Boolean? {
        if (!standalone) observeTouch(event)
        return null
    }

    /** Null until glass navigation replaces the native touch row. */
    fun navigationTouch(event: MotionEvent): Boolean? =
        if (navigationReady && !closed) navigationHit(event) else null

    private fun initialSlide(sheet: View, behavior: Any): Float = hostBinding.sheetSnapshot(behavior).let {
        InitialGlassSlide.resolve(it.state, sheet.top, it.collapsedTop, it.expandedTop)
    }

    private fun glassViewsAttached(): Boolean {
        val frame = navFrame ?: return false
        val mini = miniRoot ?: return false
        val content = miniContent ?: return false
        if (!activated || !frame.isAttachedToWindow || !mini.isAttachedToWindow ||
            !content.isAttachedToWindow || !isDescendant(content, mini)) return false
        return isDescendant(frame, root) && isDescendant(mini, root)
    }

    private fun attachAvailableViews() {
        if (closed || failureScheduled) return
        hierarchyDirty = false
        if (!sessionEligible()) {
            close()
            return
        }
        if (navGlass == null) {
            bottomGapDp = ModuleSettings.normalizePhoneLiquidGlassBottomGapDp(glassSettings.phoneLiquidGlassBottomGapDp)
            updateGlassMaterial(glassSettings)
            val frame = find(ChromeResource.BOTTOM_NAVIGATION_TABS_FRAME) as? FrameLayout ?: return
            val nav = find(ChromeResource.BOTTOM_NAVIGATION) ?: return
            val content = find(ChromeResource.NAVIGATION_HOST_GROUP) as? ViewGroup ?: return
            check(!isDescendant(frame, content)) { "Backdrop source contains the glass consumer" }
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
            val bg = ViewBackdrop.withHostRenderNode(content, ::scheduleFailure, compositeCaptureStrip = true) {
                hostBinding.contentBackdropNode(content) as? android.graphics.RenderNode
            }
            backdrop = bg
            bg.chromeMotion = { sheetMoving || !adaptiveNavigation }
            refreshMenu()
            val glass = GlassHostView(moduleContext(), traceName = "AM++/nav").also {
                navGlass = it
                it.onRenderFailure = ::scheduleFailure
                it.routeTouch = { if (navigationReady) null else false }
            }
            glass.alpha = 0f
            glass.content {
                HostConfiguration {
                    val view = LocalView.current
                    val navigationPlacement = Modifier.onGloballyPositioned { bg.trackMovingConsumer(view, it) }
                    GlassNavigation(tabs, selectedId, accent, foreground, bg, ::selectTab,
                        diffusion = glassDiffusion, clear = clearGlass,
                        // A null progress keeps navigation in its expanded layout.
                        collapseProgress = if (barCollapse.hasPresentation) ::collapseProgress else null,
                        onExpandRequest = barCollapse::expand,
                        collapseReboundScale = barCollapse.appearance.collapseReboundScale,
                        expandReboundScale = barCollapse.appearance.expandReboundScale,
                        adaptiveForeground = adaptiveNavigation,
                        modifier = navigationPlacement,
                        collapseHint = { if (glassExpansion == 0f) barCollapse.hintProgress else 0f })
                }
            }
            val navSlot = capsuleMarginsPx()
            frame.addView(glass, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(GlassPolicy.NAV_HEIGHT_DP), Gravity.TOP).apply {
                leftMargin = navSlot[0]; rightMargin = navSlot[1]
            })
            observer = activity.window.decorView.viewTreeObserver.also {
                it.addOnGlobalLayoutListener(layoutListener)
            }
        }
        barCollapse.attach(activity.window.decorView.viewTreeObserver)
        val root = (find(ChromeResource.MINI_PLAYER) ?: find(ChromeResource.MINI_PLAYER_TOUCH_PANEL)) as? FrameLayout
        val content = root?.findViewById<View>(resourceId(ChromeResource.MINI_PLAYER_CONTENT))
        val player = find(ChromeResource.PLAYER_ROOT) as? ViewGroup ?: return
        if (root != null && content != null && (root !== miniRoot || content !== miniContent || material?.parent !== player)) {
            updateMiniHint(0f)
            miniGlass?.let { (it.parent as? ViewGroup)?.removeView(it) }
            miniForeground?.reset()
            miniRoot?.let { layouts.remove(it)?.restore(it) }
            miniContent?.let { old ->
                val entries = layouts.entries.iterator()
                while (entries.hasNext()) {
                    val (view, layout) = entries.next()
                    if (view === old || isDescendant(view, old)) {
                        layout.restore(view)
                        entries.remove()
                    }
                }
            }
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
                            if (miniGlass === glass) surface.transformMini(content, sx, sy, x, y)
                        }
                    }
                }
            }
            // The native mini container disappears early in the opening animation.
            // Keep the material behind the whole sheet, independent of that container.
            val surfaceParent = miniMaterialParent(player)
            surfaceParent.addView(glass, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(geometry.miniHeightDp), Gravity.TOP).apply {
                val slot = capsuleMarginsPx()
                leftMargin = slot[0]; rightMargin = slot[1]
            })
            if (activated) prepareMini()
        }
        layouts.forEach { (view,state) -> state.captureOwned(view) }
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
     * The phone adapter exposes a [Menu] and its item IDs. The search destination is
     * identified from the item's own resource entry name. Unreadable or unmatched names
     * report false on purpose: the scroll collapse then keeps every tab inside one capsule
     * instead of detaching a control that cannot be proven to be search.
     */
    private fun isSearchItem(itemId: Int): Boolean =
        runCatching { activity.resources.getResourceEntryName(itemId).contains("search", ignoreCase = true) }
            .getOrDefault(false)

    private fun collapseProgress(): Float = barCollapse.progress

    /** The Mini's vertical channel also determines the amount of space reserved for the row. */
    private val collapseVerticalProgress: Float get() = barCollapse.verticalProgress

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

    private var nativeSlide = 0f
    private var navigationReady = false
    private var miniMatches = false
    private var layoutPending = false
    private var prewarm = false
    private val layoutWait = dev.amenhancer.module.host.GlassCaptureWait()

    override fun syncAnchors(snapshot: FragmentPlayerSurfaceSnapshot) {
        if (closed || failureScheduled) return
        nativeSlide = snapshot.expansion
        miniMatches = miniRoot != null && miniRoot === snapshot.miniTouchPanel &&
            miniContent != null && miniContent === snapshot.miniContent && material?.parent === snapshot.materialParent &&
            miniGlass?.parent === material && miniGlass?.isAttachedToWindow == true
        if (!miniMatches && snapshot.miniContent != null && snapshot.materialParent != null) hierarchyDirty = true
        if (hierarchyDirty && !retryPending) {
            hostBinding.invalidateViews()
            retryPending = true
            root.post(retryAttach)
        }
    }

    override fun prepareChrome(): FragmentChromeState {
        layoutPending = false
        if (closed || failureScheduled) return FragmentChromeState()
        val now = android.os.SystemClock.uptimeMillis()
        if (now >= nextSettingsCheck) {
            nextSettingsCheck = now + 500
            val settings = config.settings()
            if (glassSettings != settings) standaloneGeometryDirty = true
            glassSettings = settings
            updateGlassMaterial(glassSettings)
            if (!sessionEligible()) {
                root.post { close() }
                return FragmentChromeState()
            }
            barCollapse.configure(glassSettings, collapseSupported)
        }
        if (!standalone && slide != nativeSlide) onSlide(nativeSlide)
        val updateChrome = !standalone || !activated || hierarchyDirty || standaloneGeometryDirty || barCollapse.isRunning ||
            hostConfiguration != activity.resources.configuration || navFrame?.layoutParams?.height != navigationFrameHeight()
        if (updateChrome) {
            layouts.forEach { (view, state) -> state.observeNative(view) }
            refreshMenu()
            if (!activated && backdrop?.ready == true && navGlass?.isLaidOut == true && glassMenuReady) {
                activate()
                layoutPending = activated
            }
            if (activated) {
                updateGeometry()
                standaloneGeometryDirty = barCollapse.isRunning
                if (!barCollapse.isRunning && reconcileCollapsedPlayer()) layoutPending = true
                if (updateUnderlap()) layoutPending = true
            }
            layouts.forEach { (view, state) -> state.captureOwned(view) }
        }
        if (!activated) return FragmentChromeState()
        updateMiniHint(if (!standalone && slide == 0f && miniVisible && foregroundActive) barCollapse.hintProgress else 0f)
        val sampled = foregroundActive && backdrop?.ready == true && canRefreshBackdrop()
        val nav = sampled && glassMenuReady && navGlass?.isLaidOut == true && navFrame?.parent === root &&
            navigation?.let(surface::nativeOpacity) != 0f
        val mini = sampled && miniMatches && material?.isLaidOut == true &&
            (standalone || slide > 0f || miniVisible && !layoutPending && miniRoot?.isLayoutRequested == false)
        return FragmentChromeState(nav, mini, slide.takeIf { mini && !standalone },
            dimen(ChromeResource.SHADOW_HEIGHT) + miniDropPx(), miniHintScale,
            miniGlass?.height?.toFloat()?.takeIf { it > 0f } ?: miniRoot?.height?.toFloat() ?: 0f)
    }

    override fun prepareCapture(): ViewBackdrop? {
        val bg = backdrop ?: return null
        if (closed || failureScheduled) return null
        prewarm = false
        if (activated) {
            driveNavFrameExit(slide)
            // Sample the translated Mini only after the host has applied this frame's drop.
            updateTransition()
            updateCaptureStrip()
        } else glassConsumersVisible = glassMenuReady
        val enabled = foregroundActive && (glassConsumersVisible || prewarm ||
            glassMenuReady && isCollapsed && !navigationReady && !standalone)
        bg.setCaptureEnabled(enabled)
        return bg.takeIf { enabled }
    }

    override val waitForLayout get() = layoutPending && !failureScheduled && !closed

    override fun publish(state: FragmentChromeState): FragmentChromeState {
        if (closed) return state
        navFrame?.applyPendingLayout()
        material?.applyPendingLayout()
        navigationReady = state.navReady
        navGlass?.let { glass ->
            val alpha = if (navigationReady) navigation?.let(surface::nativeOpacity) ?: 0f else 0f
            if (glass.alpha != alpha) glass.alpha = alpha
        }
        if (!state.miniReady && !standalone && miniGlass?.contentAlpha != 0f) miniGlass?.contentAlpha = 0f
        updateMiniForeground(adaptiveForeground && foregroundActive && !standalone && state.miniReady && isCollapsed && miniVisible)
        val sliding = slide != 0f
        backdrop?.updateMovingConsumerPosition((sliding || navBackdropWasSliding) && backdropConsumerVisible(navGlass))
        navBackdropWasSliding = sliding
        backdrop?.syncLiveConsumerPositions()
        if (navigationReady && !reported) { reported = true; ready() }
        if (layoutWait.timedOut(android.os.SystemClock.uptimeMillis(), layoutPending)) {
            scheduleFailure(PhoneGlassStartupTimeout("Phone chrome layout timed out"))
        }
        return state
    }

    private fun activate() {
        // First layout may have dispatched its slide callback before this session existed.
        // Read the laid-out native state before changing peek height or hiding any layer.
        val sheet = find(ChromeResource.PLAYER_SHEET_CONTAINER) ?: return
        if (!sheet.isLaidOut) return
        val behavior = checkNotNull(playerBehavior)
        if (!standalone) slide = initialSlide(sheet, behavior)
        sheetMoving = slide > 0f && slide < 1f
        source?.let { save(it).tracksViewport = true }
        nativePeek.initialize(nativePeekBaseline())
        activated = true
        prepareMini()
    }

    private fun prepareMini() {
        miniRoot?.let { save(it) }
        miniRoot?.let { root ->
            root.layoutParams = root.layoutParams.apply { height = dp(geometry.miniHeightDp) }
        }
        miniContent?.let { content ->
            save(content)
            val params = content.layoutParams
            val contentHeight = dp(minOf(GlassPolicy.MINI_HEIGHT_DP, geometry.miniHeightDp))
            params.height = contentHeight
            if (params is ViewGroup.MarginLayoutParams) {
                val slot = capsuleMarginsPx()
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
    }

    private fun miniDropPx(): Float = barCollapse.miniDropPx(dp(geometry.miniHeightDp).toFloat())

    private fun phonePlayerMiniSlot(root: View): PlayerMiniSlot? {
        if (closed || !root.isLaidOut || root.width <= 0 || root.height <= 0 || navFrame == null) return null
        val width = root.width
        val expandedSlot = capsuleMarginsPx()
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
            val navSlot = capsuleMarginsPx()
            val expandedMiniSlot = capsuleMarginsPx()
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
     * [NavigationSnapshot.searchTab] for this menu path, which builds its own tab list.
     */
    private val hasDetachedSearch: Boolean
        get() = tabs.size > 2 && tabs.last().isSearch

    private fun peekHeight(): Int =
        GlassPolicy.occupiedHeight(density, bottomInset, miniVisible, bottomGapDp, geometry,
            collapse = collapseVerticalProgress) + if (miniVisible) dimen(ChromeResource.SHADOW_HEIGHT) else 0

    private fun observeNativePeek(height: Int) = nativePeek.observe(height)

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
        // The host applies the navigation-bar inset as a margin on this source, even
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
            val entries = layouts.entries.iterator()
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
        // Library / New / parts of Search are Compose scenes. They do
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

    private fun updateTransition() {
        val progress = slide.coerceIn(0f, 1f)
        fun blend(start: Float, end: Float): Float {
            val t = ((progress - start) / (end - start)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
        val materialProgress = blend(0f, MiniMaterialEnd)
        glassExpansion = materialProgress
        if (standalone) {
            glassConsumersVisible = foregroundActive &&
                (standaloneSampling || backdropConsumerVisible(navGlass))
            return
        }
        val miniAlpha = if (!miniVisible && progress == 0f) 0f else 1f - blend(MiniMaterialEnd, MiniHiddenSlide)
        val hideTransparentMiniGlass = miniAlpha <= 0f
        var revivedMiniGlass = false
        miniGlass?.let { glass ->
            if (!hideTransparentMiniGlass) {
                val sheet = glass.parent as? FrameLayout
                if (sheet != null && sheet !== miniRoot) {
                    if (miniVisible && progress == 0f) {
                        sampleMiniOffset(sheet)
                    }
                    val openingMargins = openingMiniMarginPx ?: miniMarginPx
                    val targetWeight = miniTargetWeight(progress)
                    val offset = lerpMiniAnchor(openingMiniOffsetInSheet, targetMiniOffsetInSheet(), targetWeight)
                    val left = (lerpMiniAnchor(openingMargins[0].toFloat(), miniMarginPx[0].toFloat(), targetWeight) *
                        (1f - materialProgress)).roundToInt()
                    val right = (lerpMiniAnchor(openingMargins[1].toFloat(), miniMarginPx[1].toFloat(), targetWeight) *
                        (1f - materialProgress)).roundToInt()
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
        val consumerVisible = (revivedMiniGlass && miniAlpha > 0f) ||
            backdropConsumerVisible(navGlass) || backdropConsumerVisible(miniGlass)
        glassConsumersVisible = consumerVisible
        // On the way back, capture the source while native player content still
        // covers the screen. The mini glass stays GONE until the original 60% boundary.
        prewarm = !consumerVisible && returningToMini && progress in 0.6f..0.85f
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
        if (parent != null && (barCollapse.hasPresentation || miniHintProgress != 0f)) {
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

    private fun updateMiniHint(progress: Float) { miniHintProgress = progress }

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
        val backdrop = backdrop ?: return
        if (standalone || slide != 0f) {
            backdrop.setCaptureStrip(null)
            return
        }
        if (barCollapse.isRunning) return
        val source = source ?: return
        val borrowing = backdrop.isBorrowingHostRenderNode
        backdropStrip.update(
            backdrop, source,
            navGlass?.takeIf(::backdropConsumerVisible),
            miniGlass?.takeIf(::backdropConsumerVisible),
            sharedPhoneStrip = borrowing,
        )
    }

    private fun onSlide(progress: Float) {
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
        }
        slide = next
        sheetMoving = next > 0f && next < 1f
        if (takesOver && hasCollapsePresentation) barCollapse.snapToTarget()
        if (takesOver || next == 0f) openingMiniMarginPx = null
    }

    private fun redirectedPadding(view: Any?): Int? = if (activated && view === source) {
        when {
            underlap -> 0
            barCollapse.isRunning -> source?.paddingBottom
            navFrame?.isShown == true -> GlassPolicy.occupiedHeight(density, bottomInset, miniVisible, bottomGapDp, geometry, collapse = collapseVerticalProgress)
            else -> 0
        }
    } else null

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

    private fun navigationHit(event: MotionEvent): Boolean =
        GlassBarTouchRegions.navigation(event, navGlass, barCollapse.progress, density,
            hostConfiguration.layoutDirection == View.LAYOUT_DIRECTION_RTL, tabs.size,
            hasDetachedSearch, barCollapse.appearance)

    /** Observes one root event; the host still owns dispatch and every native mini control. */
    override fun observeContentTouch(event: MotionEvent): Boolean? {
        barCollapse.observeTouch(event) {
            val miniHit = GlassBarTouchRegions.mini(event, barCollapse.miniHorizontalProgress, miniRoot, miniContent, miniGlass)
            miniHit || navigationHit(event)
        }
        return null
    }

    private fun observeTouch(event: MotionEvent) {
        if (!activated || !miniMatches) return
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

    override fun updateGlassMaterial(settings: ModuleSettings) {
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
            barCollapse.resetInput()
        }
        navGlass?.foreground(active); miniGlass?.foreground(active)
        root.invalidate()
    }

    private fun updateMiniForeground(enabled: Boolean) {
        if (miniForegroundEnabled != enabled) {
            miniForegroundEnabled = enabled
            if (!enabled) miniForeground?.reset()
        }
        if (enabled) miniForeground?.refresh()
    }

    private fun findPlayerBehavior(): Any? = hostBinding.playerBehavior(false)

    private fun scheduleFailure(error: Throwable) {
        if (failureScheduled || closed) return
        failureScheduled = true
        activity.window.decorView.post { if (!closed) failure(error) }
    }

    override fun close() {
        if (closed) return
        closed = true
        updateMiniHint(0f)
        updateMiniForeground(false)
        activated = false
        attachHandler.removeCallbacks(retryAttach)
        retryPending = false
        observer?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layoutListener)
        barCollapse.close()
        scrollTargets = emptyList()
        composeScenes = emptyList()
        underlapPageChildren.clear()
        underlapViewports.clear()
        backdrop?.close()
        listOfNotNull(navGlass, miniGlass).forEach { (it.parent as? ViewGroup)?.removeView(it) }
        miniForeground = null
        layouts.forEach { (view, state) -> state.restore(view) }
        layouts.clear()
        hooks.close()
        navFrame?.let { (it.parent as? ViewGroup)?.removeView(it) }
        material?.let { (it.parent as? ViewGroup)?.removeView(it) }
        if (!standalone) nativePeek.latest?.let { height ->
            runCatching { writePeek(height) }.onFailure { ModernXposedRuntime.log("Restoring phone peek failed", it) }
        }
        surface.resetPhoneChrome()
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

    /** Dimensions, slot margins and scroll underlap only. Surface properties belong to the port. */
    private class PhoneLayout(view: View) {
        private val values = HashMap<String, Any?>()
        private val ownership = dev.amenhancer.module.host.OwnedHostState(snapshot(view))
        val bottomPadding get() = ownership.nativeValue("paddingBottom") as Int
        var tracksViewport = false
        var scrollPadding = false
        var scrollPaddingActive = false

        fun observeNative(view: View) = ownership.observeNative(snapshot(view))
        fun captureOwned(view: View) = ownership.captureOwned(snapshot(view))

        fun restoreScroll(view: View) {
            val restored = ownership.restoreValues(snapshot(view))
            val bottom = restored.getValue("paddingBottom") as Int
            if (view.paddingBottom != bottom) view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, bottom)
            if (view is ViewGroup && view.clipToPadding != restored["clipPadding"]) {
                view.clipToPadding = restored.getValue("clipPadding") as Boolean
            }
        }

        fun restore(view: View) {
            if (scrollPadding || tracksViewport) restoreScroll(view)
            if (scrollPadding) return
            val current = snapshot(view)
            val restored = ownership.restoreValues(current)
            if (current == restored) return
            val params = view.layoutParams
            params.width = restored.getValue("width") as Int
            params.height = restored.getValue("height") as Int
            if (params is ViewGroup.MarginLayoutParams) {
                params.setMargins(restored.getValue("left") as Int, restored.getValue("top") as Int,
                    restored.getValue("right") as Int, restored.getValue("bottom") as Int)
            }
            view.layoutParams = params
        }

        private fun snapshot(view: View) = values.apply {
            val params = view.layoutParams
            put("width", params.width)
            put("height", params.height)
            if (params is ViewGroup.MarginLayoutParams) {
                put("left", params.leftMargin)
                put("top", params.topMargin)
                put("right", params.rightMargin)
                put("bottom", params.bottomMargin)
            }
            put("paddingBottom", view.paddingBottom)
            if (view is ViewGroup) put("clipPadding", view.clipToPadding)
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

/** Module material islands keep per-frame glass measurement out of native page/player layout. */
private class FragmentPhoneMaterialIsland(context: android.content.Context) : FrameLayout(context) {
    init { clipChildren = false; clipToPadding = false }
    private var pending = false
    @android.annotation.SuppressLint("MissingSuperCall")
    override fun requestLayout() {
        if (!isAttachedToWindow || width <= 0 || height <= 0) { super.requestLayout(); return }
        pending = true; forceLayout(); invalidate()
    }
    fun applyPendingLayout() {
        if (pending && width > 0 && height > 0) {
            pending = false
            measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
            layout(left, top, right, bottom)
        }
    }
}
