package dev.amenhancer.module.hook

import android.app.Activity
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.host.OwnedHostProperty
import java.util.IdentityHashMap

internal class FragmentSurfaceBinding(
    private val owner: Any,
    override val activity: Activity,
    private val root: ViewGroup,
    private val contract: FragmentContentContract,
    callbacks: IdentityHashMap<Any, Any>,
    private val statusBarInsets: PlayerStatusBarInsets?,
    private val rebind: () -> Unit,
) : FragmentPlayerSurfacePort {
    private val ids = HashMap<String, Int>()
    private fun id(role: String) = ids.getOrPut(role) {
        root.resources.getIdentifier(contract.resources.getString(role), "id", ModuleConstants.TARGET_PACKAGE)
            .also { check(it != 0) { "Missing Fragment chrome resource $role" } }
    }
    private fun find(role: String): View? = root.findViewById(id(role))
    private val top = find("topNavigation")
    private val nav = top ?: checkNotNull(find("bottomNavigation"))
    private val placement = if (top != null) NavigationPlacement.TOP else NavigationPlacement.BOTTOM
    private val source = checkNotNull(find("backdropSource"))
    private val sheet = checkNotNull(find("playerSheet"))
    private var navBlur = find(if (top != null) "topNavigationBlur" else "bottomNavigationBlur")
    private var miniBlur: View? = null
    private var mini: View? = null
    private var miniTouch: View? = null
    private var playerIdentity: Any? = null
    private var materialParent: ViewGroup? = null
    private var playerContent: View? = null
    private var playerBackground: View? = null
    private var playerMotion: View? = null
    private val accentId = root.resources.getIdentifier(contract.names.getString("accentColor"), "color", ModuleConstants.TARGET_PACKAGE)
    private val chrome = contract as? FragmentChromeContract
    private val hasTabletChrome = chrome != null && placement == NavigationPlacement.TOP
    private val chromeNavigation = chrome?.let { FragmentChromeNavigation(owner, nav, placement, it, callbacks) }
    override val navigation get() = checkNotNull(chromeNavigation)
    override val pageFamily = HostPageFamily.FRAGMENT_VIEW
    override val viewSessionIdentity: Any get() = root
    /** All roles of the same View accumulate here before any setter runs. */
    private class NativeView(val view: View) {
        val alpha = FragmentNativeAlphaLease({ view.alpha }, { view.alpha = it })
        private fun <T> property(read: () -> T, write: (T) -> Unit) =
            OwnedHostProperty(read) { if (read() != it) write(it) }
        private val accessibility = property({ view.importantForAccessibility }, { view.importantForAccessibility = it })
        private val background = property({ view.background }, { view.background = it })
        private val outline = property({ view.outlineProvider }, { view.outlineProvider = it })
        private val outlineClip = property({ view.clipToOutline }, { view.clipToOutline = it })
        private val children = (view as? ViewGroup)?.let { group -> property({ group.clipChildren }, { group.clipChildren = it }) }
        private val padding = (view as? ViewGroup)?.let { group -> property({ group.clipToPadding }, { group.clipToPadding = it }) }
        private val pivot = property({
            if (Build.VERSION.SDK_INT >= 28 && view.isPivotSet) view.pivotX to view.pivotY else null
        }, { point ->
            if (point != null) {
                if (view.pivotX != point.first) view.pivotX = point.first
                if (view.pivotY != point.second) view.pivotY = point.second
            } else if (Build.VERSION.SDK_INT >= 28) view.resetPivot()
        })
        private val transform = FragmentContentTransformOwner(
            { FragmentContentTransform(view.scaleX, view.scaleY, view.translationX, view.translationY) }, {
                if (view.scaleX != it.scaleX) view.scaleX = it.scaleX
                if (view.scaleY != it.scaleY) view.scaleY = it.scaleY
                if (view.translationX != it.translationX) view.translationX = it.translationX
                if (view.translationY != it.translationY) view.translationY = it.translationY
            })
        var used = false
        var glass = false
        var takeover = false
        var factor = 1f
        var hidden = false
        var gone = false
        var inaccessible = false
        var transparent = false
        var overflow = false
        var clearOutline = false
        var unclipOutline = false
        var offset = 0f
        var scale = 1f
        var pivotY = 0f
        var press: FragmentContentTransform? = null
        private var lastVisibility: Int? = null
        private var originalVisibility = view.visibility
        val hostVisibility get() = if (view.visibility == lastVisibility) originalVisibility else view.visibility

        fun revealContent() {
            originalVisibility = View.VISIBLE
            if (lastVisibility == null && view.visibility == View.INVISIBLE) view.visibility = View.VISIBLE
        }

        fun restoreOpacity() {
            alpha.observe()
            if (alpha.native >= 1f) return
            val effective = alpha.hostWrite(1f) ?: 1f
            if (view.alpha != effective) view.alpha = effective
        }

        fun reset() {
            used = false
            glass = false
            takeover = false
            factor = 1f
            hidden = false
            gone = false
            inaccessible = false
            transparent = false
            overflow = false
            clearOutline = false
            unclipOutline = false
            offset = 0f
            scale = 1f
            pivotY = 0f
        }

        fun applyTransform() {
            val p = press
            if (p == null && scale == 1f && offset == 0f) transform.close()
            else transform.apply(scale * (p?.scaleX ?: 1f), scale * (p?.scaleY ?: 1f),
                p?.translationX ?: 0f, offset + (p?.translationY ?: 0f))
        }

        fun apply(pressEnabled: Boolean) {
            alpha.scale(if (glass || takeover) 0f else factor)
            originalVisibility = hostVisibility
            lastVisibility = when {
                gone -> View.GONE
                hidden && originalVisibility == View.VISIBLE -> View.INVISIBLE
                else -> null
            }
            val visible = lastVisibility ?: originalVisibility
            if (view.visibility != visible) view.visibility = visible
            if (inaccessible) accessibility.set(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) else accessibility.close()
            if (transparent) background.set(null) else background.close()
            if (clearOutline) outline.set(null) else outline.close()
            if (unclipOutline) outlineClip.set(false) else outlineClip.close()
            if (overflow) {
                children?.set(false)
                padding?.set(false)
            } else {
                children?.close()
                padding?.close()
            }
            if (scale != 1f) pivot.set(view.width * .5f to pivotY) else pivot.close()
            if (!pressEnabled) press = null
            applyTransform()
        }
    }

    private val views = IdentityHashMap<View, NativeView>()
    private fun record(view: View) = views.getOrPut(view) { NativeView(view) }.also { it.used = true }
    private var writing = false
    private inline fun write(action: () -> Unit) {
        val previous = writing
        writing = true
        try { action() } finally { writing = previous }
    }
    private var replacedNav: View? = null
    private var replacedMini: View? = null
    private var pressedContent: View? = null
    private var playerOwned = false
    private var navReady = false
    private var discarded = false
    private var closed = false
    private val progress = FragmentPlayerProgress()
    private val expansion get() = progress.value
    private var miniStartup: FragmentMiniStartup? = null
    private var chromeRevision = 0L
    private var rebindPending = false
    private var restoreMini = false
    private var tabletMiniAtRest = false
    private var phoneSource: View? = null
    override val tabletChrome: FragmentTabletChromeBinding? by lazy {
        if (!hasTabletChrome || chrome == null) null else FragmentTabletChromeBinding(root, { region ->
            when (region) {
                TabletChromeRegion.NAVIGATION -> nav
                TabletChromeRegion.NAVIGATION_MATERIAL -> navBlur
                TabletChromeRegion.MINI -> mini
                TabletChromeRegion.MINI_MATERIAL -> miniBlur
                TabletChromeRegion.BACKDROP -> source
                TabletChromeRegion.SHEET -> sheet
                TabletChromeRegion.PLAYER -> materialParent
            }
        }, chrome,
            { playerIdentity?.let(contract.playerBehavior::get) })
    }
    override fun resetPhoneChrome() {
        write { phone?.close() }
        phone = null
        phoneSource = null
    }
    private var phone: FragmentPhoneChromeBinding? = null
    override val phoneChrome: FragmentPhoneChromeBinding?
        get() = if (chrome == null || placement != NavigationPlacement.BOTTOM) null
            else phone ?: FragmentPhoneChromeBinding(owner, activity, root, chrome).also {
                phone = it
                phoneSource = it.find(ChromeResource.NAVIGATION_HOST_GROUP)
            }

    private var back: (() -> Boolean)? = null
    private var predictiveBack: FragmentPlayerPredictiveBack? = null
    private var coordinator: View? = null
    private var nativeMini: View? = null
    private var playerTransitioning = false
    override fun standalonePlayback(): StandalonePlaybackPort {
        val playback = checkNotNull(FragmentChromeFactory.playback)
        fun resource(key: String) = root.resources.getIdentifier(playback.resources.getString(key), "id", ModuleConstants.TARGET_PACKAGE)
        check(root.id == resource("root"))
        val anchor = checkNotNull(root.findViewById<View>(resource("coordinator")))
        check(anchor.parent === root)
        coordinator = anchor
        playerMotion = sheet.findViewById(id("playerMotion"))
        ids["nativeMini"] = resource("mini")
        nativeMini = sheet.findViewById(id("nativeMini"))
        return playback.Session(owner, activity, anchor, sheet, contract,
            { back?.invoke() == true }, { predictiveBack }, { nativeMini ?: miniTouch ?: mini }, onMotionState = { state ->
                chromeRevision++
                playerTransitioning = state in 1..2
                root.invalidate()
            }, ::nativeEndpoint)
    }

    internal fun nativeEndpoint(endpoint: Float, state: Int?) {
        restoreMini = endpoint == 0f && state == 4
        tabletMiniAtRest = restoreMini && hasTabletChrome && root.resources.configuration.run {
            screenWidthDp > screenHeightDp && screenHeightDp >= 600
        }
        if (restoreMini) {
            chromeRevision++
            progress.slide(0f)
            root.invalidate()
        }
    }

    // The endpoint callback can omit the intermediate slide that reveals the Mini. Correct the
    // native baseline only after resolving the new tree, before testing material visibility.
    private fun reconcileMini() {
        if (!restoreMini || expansion != 0f || back != null) return
        val panel = nativeMini ?: miniTouch ?: return
        val content = mini ?: return
        // A tablet can reattach the panel one layout after the endpoint.
        val visible = panel.visibility == View.VISIBLE
        restoreMini = tabletMiniAtRest && !visible
        if (!visible) return
        write {
            val child = record(content)
            if (child.hostVisibility == View.INVISIBLE) child.revealContent()
            record(panel).restoreOpacity()
            // The same skipped native slide also leaves the blur anchor at zero,
            // preventing tablet glass from ever qualifying for replacement.
            if (tabletMiniAtRest) miniBlur?.let { record(it).restoreOpacity() }
        }
    }

    override fun freezePlayerBarInsets(visibleTypes: Int, restoreWindow: (Int) -> Unit): AutoCloseable? =
        if (Build.VERSION.SDK_INT >= 30) statusBarInsets?.freeze(activity.window, visibleTypes, restoreWindow) else null

    override fun ownPlayer(back: (() -> Boolean)?) {
        this.back = back
        if (back == null) {
            predictiveBack = null
            playerTransitioning = false
        }
        root.invalidate()
    }

    override fun ownPredictiveBack(callbacks: FragmentPlayerPredictiveBack?) {
        predictiveBack = callbacks
    }

    fun discardPlayerView() { discarded = playerOwned && root.isAttachedToWindow }
    fun blocksPlayerTouch(view: View) = playerOwned && view === coordinator

    init {
        check(root !== sheet && root !== source) { "Glass requires a content-root sibling island" }
        resolveMini()
    }

    override fun syncAnchors(): FragmentPlayerSurfaceSnapshot? {
        if (closed) return null
        val currentNav = find(if (top == null) "bottomNavigation" else "topNavigation")
        val currentSource = find("backdropSource")
        val currentSheet = find("playerSheet")
        val currentCoordinator = coordinator?.let { root.findViewById<View>(it.id) }
        val currentPhoneSource = phone?.let { root.findViewById<View>(it.resourceId(ChromeResource.NAVIGATION_HOST_GROUP)) }
        if (currentNav !== nav || currentSource !== source || currentSheet !== sheet || currentCoordinator !== coordinator ||
            currentPhoneSource !== phoneSource) {
            // These identities also belong to the playback or navigation port. Rebind them together.
            if (!rebindPending && currentNav != null && currentSource != null && currentSheet != null &&
                (coordinator == null || currentCoordinator != null) && (phone == null || currentPhoneSource != null)) {
                rebindPending = true
                root.post { if (!closed) rebind() }
            }
            return null
        }
        navBlur = find(if (top == null) "bottomNavigationBlur" else "topNavigationBlur")
        resolveMini()
        reconcileMini()
        views.values.forEach {
            val before = it.alpha.native
            it.alpha.observe()
            if (before != it.alpha.native) chromeRevision++
        }
        if (hasTabletChrome && !playerTransitioning) chromeNavigation?.refresh()
        return snapshot()
    }

    private fun resolveMini() {
        if (coordinator != null) nativeMini = sheet.findViewById(id("nativeMini"))
        val blur = find("miniBlur")
        val next = sheet.findViewById<View>(id("miniContent"))
        if (tabletMiniAtRest && (blur !== miniBlur || next !== mini)) restoreMini = true
        if (blur !== miniBlur) {
            miniStartup?.close()
            miniBlur = blur
            miniStartup = if (chrome == null || blur == null) null else
                FragmentMiniStartup(owner, root, blur, chrome).also { it.start() }
        }
        mini = next
        playerIdentity = contract.playerOf.invoke(owner)
        // Android <include android:id="mini_player"> replaces the inflated touch-panel ID.
        miniTouch = (next?.parent as? android.widget.FrameLayout) ?: sheet.findViewById(id("miniTouchPanel"))
        materialParent = sheet.findViewById<View>(id("playerRoot")) as? ViewGroup
        playerContent = sheet.findViewById(id("playerContent"))
        playerBackground = sheet.findViewById(id("playerBackground"))
        playerMotion = sheet.findViewById(id("playerMotion"))
    }

    override fun regions() = PlayerRegions(nav, placement, mini, sheet, true)
    override fun snapshot(): FragmentPlayerSurfaceSnapshot {
        // Native state changes can update progress directly, without an onSlide callback.
        // While the independent player owns the sheet, native slide callbacks run at the anchors.
        if (back == null) {
            playerIdentity?.let { player -> contract.playerSlide.get(player)?.let { callback ->
                val nativeProgress = contract.slideProgress.getFloat(callback)
                val expanded = contract.playerBehavior.get(player)?.let { contract.behaviorState.getInt(it) == 3 } == true
                progress.seed(nativeProgress, expanded)
            } }
        }
        val night = root.resources.configuration.uiMode and 0x30 == 0x20
        return FragmentPlayerSurfaceSnapshot(root, source, nav, navBlur, mini, nativeMini ?: miniTouch, miniBlur, sheet, materialParent, playerContent,
            expansion, record(nav).alpha.native, if (accentId != 0) activity.getColor(accentId) else 0xfffa233b.toInt(),
            if (night) android.graphics.Color.WHITE else android.graphics.Color.BLACK, chromeRevision)
    }

    fun isPlayer(player: Any?): Boolean {
        if (player == null) return false
        if (playerIdentity === player) return true
        val current = contract.playerOf.invoke(owner)
        playerIdentity = current
        return current === player
    }
    fun ownsSheet(view: View): Boolean = sheet === view
    fun replacesBlur(view: View): Boolean = !closed && (view === replacedNav || view === replacedMini)
    fun slide(value: Float) {
        if (closed || !progress.slide(value)) return
        if (expansion != 0f) {
            restoreMini = false
            tabletMiniAtRest = false
        }
        root.invalidate()
    }
    fun isMiniTouchPanel(view: View): Boolean = miniTouch === view
    private val isolatesNavigationTouch: Boolean
        get() = placement == NavigationPlacement.BOTTOM && phoneChrome?.supportsScrollCollapse == true
    /** Hide native navigation input with its replacement; empty glass space remains page input. */
    fun blocksNavigationTouch(view: View): Boolean =
        view === nav && !closed && navReady && isolatesNavigationTouch
    /**
     * The content root is the page's ancestor, so its dispatch observes every gesture in the page
     * exactly once, before any child consumes it. That makes it the right place to watch a
     * Compose page's scrolling, which never reaches a native scroll container.
     */
    fun isContentRoot(view: View): Boolean = root === view
    /** Record the requested value before Android can early-return on an effective 0 -> 0. */
    fun nativeAlphaWrite(view: View, alpha: Float): Float? {
        if (closed || writing) return null
        val lease = views[view]?.alpha ?: return null
        val changed = lease.native != alpha
        val effective = lease.hostWrite(alpha)
        if (changed) {
            chromeRevision++
            root.invalidate()
        }
        return effective
    }

    override fun nativeOpacity(view: View): Float {
        var current = view
        var result = 1f
        while (current !== root) {
            val state = views[current]
            if ((state?.hostVisibility ?: current.visibility) != View.VISIBLE) return 0f
            result *= (state?.alpha?.native ?: current.alpha).coerceIn(0f, 1f)
            current = current.parent as? View ?: return 0f
        }
        return if (root.isShown) result else 0f
    }

    override fun transformMini(content: View, sx: Float, sy: Float, x: Float, y: Float) {
        if (closed || content !== pressedContent) return
        val state = views[content] ?: return
        state.press = if (sx == 1f && sy == 1f && x == 0f && y == 0f) null else FragmentContentTransform(sx, sy, x, y)
        write { state.applyTransform() }
    }

    override fun commitChrome(state: FragmentChromeState) {
        if (closed) return
        if (state.navReady && !navReady && isolatesNavigationTouch) {
            val now = SystemClock.uptimeMillis()
            val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
            try { nav.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
        }
        navReady = state.navReady
        playerOwned = back != null
        replacedNav = navBlur.takeIf { navReady }
        replacedMini = miniBlur.takeIf { state.miniReady || playerOwned }
        pressedContent = mini.takeIf { state.miniReady && !playerOwned && state.nativeSlide == 0f }
        views.values.forEach { it.reset() }
        record(nav).apply {
            glass = navReady
            hidden = navReady && hasTabletChrome
            gone = navReady && !hasTabletChrome
            inaccessible = navReady
        }
        navBlur?.let { record(it).glass = navReady }
        miniBlur?.let {
            val material = record(it)
            material.glass = material.glass || state.miniReady
            material.takeover = playerOwned
            material.inaccessible = material.inaccessible || playerOwned
        }
        coordinator?.let { record(it).apply { takeover = playerOwned; inaccessible = playerOwned } }
        mini?.let { record(it).transparent = state.miniReady || playerOwned }
        val miniRoot = nativeMini ?: miniTouch
        miniRoot?.let { record(it) }
        // At collapse the host can write INVISIBLE over our own INVISIBLE and skip
        // resetting the background alpha while the cover is unmeasured. Keep the
        // full-size siblings hidden even on frames without a ready Mini backdrop.
        // The host's 42 ms task checks the switcher's own visibility.
        val hideFullArt = playerOwned || tabletMiniAtRest
        playerBackground?.let { record(it).hidden = hideFullArt }
        playerMotion?.let { record(it).hidden = hideFullArt }
        val phone = this.phone
        if (navReady) phone?.find(ChromeResource.NAVIGATION_TABS_DIVIDER)?.let { record(it).gone = true }
        fun overflow(start: View?) {
            var parent = start
            while (parent != null && (if (hasTabletChrome) parent !== root else parent.layoutParams != null)) {
                if (parent is ViewGroup) record(parent).overflow = true
                parent = parent.parent as? View
            }
        }
        if (!hasTabletChrome && navReady) overflow(root)
        if (state.miniReady) {
            overflow(materialParent)
            if (!hasTabletChrome) miniRoot?.let {
                overflow(it)
                record(it).apply {
                    transparent = true
                    offset = state.miniOffset
                    scale = state.hintScale
                    pivotY = state.hintPivot
                }
            }
        }
        state.nativeSlide?.let { slide ->
            val frame = FragmentPlayerSurfaceMotion.tabletFrame(slide)
            playerBackground?.let { record(it).apply {
                factor = frame.expansion
                hidden = hidden || (slide == 0f && phone?.canHideCollapsedPlayerBackground == true)
            } }
            playerMotion?.let { record(it).factor = frame.motion }
            playerContent?.let { record(it).factor = frame.expansion }
            if (!hasTabletChrome) {
                phone?.find(ChromeResource.PLAYER_TOP_SHADOW)?.let { record(it).factor = frame.expansion }
                record(sheet).clearOutline = slide == 0f
            }
            materialParent?.let { record(it).apply {
                transparent = frame.expansion < 1f
                unclipOutline = hasTabletChrome && transparent
            } }
        }
        write {
            phone?.syncMiniPresentation(mini.takeIf { state.miniReady })
            val iterator = views.values.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                item.apply(item.view === pressedContent)
                if (!item.used) iterator.remove()
            }
        }
    }

    override fun close() {
        if (closed) return
        reconcileMini()
        closed = true
        miniStartup?.close()
        chromeNavigation?.close()
        tabletChrome?.close()
        back = null
        predictiveBack = null
        write {
            phone?.close()
            views.values.forEach {
                it.reset()
                // An outgoing expanded root can still draw during its exit transition.
                it.hidden = discarded && it.view === coordinator
                it.apply(false)
            }
        }
        views.clear()
    }
}
