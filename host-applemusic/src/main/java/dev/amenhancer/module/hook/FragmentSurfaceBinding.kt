package dev.amenhancer.module.hook

import android.app.Activity
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.host.OwnedHostProperty
import java.util.IdentityHashMap

internal fun restoreCollapsedMini(endpoint: Float, behaviorState: Int?, miniRoot: View?, miniContent: View?) {
    if (endpoint != 0f || behaviorState != 4 || miniRoot?.visibility != View.VISIBLE) return
    // d(0f) skips the intermediate slide that reveals content and can exit before restoring alpha.
    if (miniContent?.visibility == View.INVISIBLE) miniContent.visibility = View.VISIBLE
    if (miniRoot.alpha < 1f) miniRoot.alpha = 1f
}

internal class FragmentSurfaceBinding(
    private val owner: Any,
    override val activity: Activity,
    private val root: ViewGroup,
    private val contract: FragmentContentContract,
    callbacks: IdentityHashMap<Any, Any>,
    private val fail: (Throwable) -> Unit,
) : FragmentPlayerSurfacePort, ViewTreeObserver.OnPreDrawListener {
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
    private val navBlur = find(if (top != null) "topNavigationBlur" else "bottomNavigationBlur")
    private val miniBlur = find("miniBlur")
    private var mini: View? = null
    private var miniTouch: View? = null
    private var playerIdentity: Any? = null
    private var materialParent: ViewGroup? = null
    private var playerContent: View? = null
    private var playerBackground: View? = null
    private var playerMotion: View? = null
    private var playerOutline: OwnedHostProperty<Boolean>? = null
    private val accentId = root.resources.getIdentifier(contract.names.getString("accentColor"), "color", ModuleConstants.TARGET_PACKAGE)
    private val observers = LinkedHashSet<(FragmentPlayerSurfaceSnapshot) -> Unit>()
    private val chrome = contract as? FragmentChromeContract
    private val chromeNavigation = chrome?.let { FragmentChromeNavigation(owner, nav, placement, it, callbacks) }
    override val navigation get() = checkNotNull(chromeNavigation)
    override val pageFamily = HostPageFamily.FRAGMENT_VIEW
    override val viewSessionIdentity: Any get() = root
    private val alphas = IdentityHashMap<View, FragmentNativeAlphaLease>()
    private fun alphaLease(view: View) = FragmentNativeAlphaLease({ view.alpha }, { view.alpha = it })
    private val backgrounds = IdentityHashMap<View, OwnedHostProperty<android.graphics.drawable.Drawable?>>()
    private val clip = OwnedHostProperty({ nav.clipBounds?.let(::Rect) }, { nav.clipBounds = it })
    private val accessibility = OwnedHostProperty({ nav.importantForAccessibility }, { nav.importantForAccessibility = it })
    private var miniReady = false
    private var navReady = false
    private var closed = false
    private val progress = FragmentPlayerProgress()
    private val expansion get() = progress.value
    private var writing = false
    private val tree = root.viewTreeObserver
    private var navigationLayoutChanged = false
    private val layout = ViewTreeObserver.OnGlobalLayoutListener {
        resolveMini()
        navigationLayoutChanged = true
    }
    private val miniStartup = if (chrome == null || miniBlur == null) null else FragmentMiniStartup(owner, root, miniBlur, chrome)
    override val tabletChrome: FragmentTabletChromeBinding? by lazy {
        if (chrome == null || placement != NavigationPlacement.TOP) null else FragmentTabletChromeBinding(root, { region ->
            when (region) {
                TabletChromeRegion.NAVIGATION -> nav
                TabletChromeRegion.NAVIGATION_MATERIAL -> navBlur
                TabletChromeRegion.MINI -> mini
                TabletChromeRegion.MINI_MATERIAL -> miniBlur
                TabletChromeRegion.BACKDROP -> source
                TabletChromeRegion.SHEET -> sheet
                TabletChromeRegion.PLAYER -> materialParent
            }
        }, ::find, { FragmentTabletDualPaneCoordinator.coverReady(materialParent) }, chrome,
            { playerIdentity?.let(contract.playerBehavior::get) })
    }
    override fun resetPhoneChrome() { phone?.close(); phone = null }
    private var phone: FragmentPhoneChromeBinding? = null
    override val phoneChrome: FragmentPhoneChromeBinding?
        get() = if (chrome == null || placement != NavigationPlacement.BOTTOM) null
            else phone ?: FragmentPhoneChromeBinding(owner, activity, root, chrome).also { phone = it }

    private var back: (() -> Boolean)? = null
    private var predictiveBack: FragmentPlayerPredictiveBack? = null
    private var coordinator: View? = null
    private var nativeMini: View? = null
    private var playerTransitioning = false
    private var motionStateChanged = false
    private val hidden = IdentityHashMap<View, OwnedHostProperty<Int>>()
    private val hiddenBackgrounds = IdentityHashMap<View, OwnedHostProperty<Int>>()

    override fun standalonePlayback(): StandalonePlaybackPort {
        val playback = checkNotNull(FragmentChromeFactory.playback)
        fun resource(key: String) = root.resources.getIdentifier(playback.resources.getString(key), "id", ModuleConstants.TARGET_PACKAGE)
        check(root.id == resource("root"))
        val anchor = checkNotNull(root.findViewById<View>(resource("coordinator")))
        check(anchor.parent === root)
        coordinator = anchor
        ids["nativeMini"] = resource("mini")
        nativeMini = find("nativeMini")
        return playback.Session(owner, activity, anchor, sheet, contract,
            { back?.invoke() == true }, { predictiveBack }, { nativeMini ?: miniTouch ?: mini }, onMotionState = { state ->
                playerTransitioning = state in 1..2
                motionStateChanged = true
            }) { endpoint, state ->
            restoreCollapsedMini(endpoint, state, nativeMini ?: miniTouch, mini)
        }
    }

    override fun ownPlayer(back: (() -> Boolean)?) {
        this.back = back
        if (back == null) {
            predictiveBack = null
            playerTransitioning = false
            motionStateChanged = false
        }
        applyOwnership()
    }

    override fun ownPredictiveBack(callbacks: FragmentPlayerPredictiveBack?) {
        predictiveBack = callbacks
    }

    fun blocksPlayerTouch(view: View) = back != null && view === coordinator

    private fun updatePlayerOwnership() {
        if (back != null) {
            // The coordinator already contains both the mini and full player. Leave descendant
            // alpha factors with the phone/tablet glass session so they survive a round trip.
            for (view in listOfNotNull(coordinator, miniBlur)) {
                alphas.getOrPut(view) { alphaLease(view) }.hide(true)
                val access = hidden.getOrPut(view) {
                    OwnedHostProperty({ view.importantForAccessibility }, { view.importantForAccessibility = it })
                }
                if (view.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS)
                    access.set(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS)
            }
            // Pause native LyricsBackgroundLayerView frame callbacks while the standalone player owns the sheet.
            playerBackground?.let { view ->
                if (view.visibility == View.VISIBLE) {
                    hiddenBackgrounds.getOrPut(view) {
                        OwnedHostProperty({ view.visibility }, { view.visibility = it })
                    }.set(View.INVISIBLE)
                }
            }
        } else {
            if (hidden.isNotEmpty()) {
                hidden.forEach { (view, access) -> alphas.getValue(view).hide(false); access.close() }
                hidden.clear()
            }
            if (hiddenBackgrounds.isNotEmpty()) {
                hiddenBackgrounds.values.forEach { it.close() }
                hiddenBackgrounds.clear()
            }
        }
    }

    init {
        check(root !== sheet && root !== source) { "Glass requires a content-root sibling island" }
        listOfNotNull(nav, navBlur, miniBlur).forEach { alphas[it] = alphaLease(it) }
        resolveMini()
        tree.addOnPreDrawListener(this)
        tree.addOnGlobalLayoutListener(layout)
        miniStartup?.start()
    }

    private fun resolveMini() {
        if (coordinator != null) nativeMini = find("nativeMini")
        val next = find("miniContent")
        if (next !== mini) {
            setMiniGlassReady(false)
            mini = next
        }
        playerIdentity = contract.playerOf.invoke(owner)
        // Android <include android:id="mini_player"> replaces the inflated touch-panel ID.
        miniTouch = (next?.parent as? android.widget.FrameLayout) ?: find("miniTouchPanel")
        materialParent = find("playerRoot") as? ViewGroup
        playerContent = find("playerContent")
        playerBackground = find("playerBackground")
        playerMotion = find("playerMotion")
        listOfNotNull(playerBackground, playerMotion, playerContent).forEach { alphas.getOrPut(it) { alphaLease(it) } }
        if (playerOutline == null) materialParent?.let { player ->
            playerOutline = OwnedHostProperty({ player.clipToOutline }, { player.clipToOutline = it })
        }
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
            expansion, alphas.getValue(nav).native, if (accentId != 0) activity.getColor(accentId) else 0xfffa233b.toInt(),
            if (night) android.graphics.Color.WHITE else android.graphics.Color.BLACK)
    }

    fun isPlayer(player: Any?): Boolean {
        if (player == null) return false
        if (playerIdentity === player) return true
        val current = contract.playerOf.invoke(owner)
        playerIdentity = current
        return current === player
    }
    fun ownsSheet(view: View): Boolean = sheet === view
    fun replacesBlur(view: View): Boolean = !closed && (tabletChrome?.replacesBlur(view) == true ||
        phoneChrome?.replacesBlur(view) == true ||
        (navReady && view === navBlur) || (miniReady && view === miniBlur))
    fun slide(value: Float) {
        if (!progress.slide(value) || closed) return
        // Like the reference branch: drive material opacity on every native callback, not
        // only a later layout/poll which may skip the entire 35–60% fade interval.
        val state = snapshot()
        publish(state)
        root.invalidate()
    }
    private fun deliver(observer: (FragmentPlayerSurfaceSnapshot) -> Unit, state: FragmentPlayerSurfaceSnapshot) {
        runCatching { observer(state) }.onFailure {
            ModernXposedRuntime.log("Fragment player surface observer failed", it)
        }
    }
    private fun publish(state: FragmentPlayerSurfaceSnapshot) {
        observers.toList().forEach { deliver(it, state) }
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
    /** Called before View.setAlpha: remember even host writes equal to our hidden value. */
    fun nativeAlphaWrite(view: View, alpha: Float): Float? {
        if (closed || writing) return null
        tabletChrome?.alphaWrite(view, alpha)?.let { return it }
        phoneChrome?.alpha(view, alpha)?.let { return it }
        val lease = alphas[view] ?: return null
        return lease.hostWrite(alpha)
    }

    override fun setNavigationGlassReady(ready: Boolean) {
        if (closed || navReady == ready) return
        if (ready && isolatesNavigationTouch) {
            // Cancel any native press before the dispatch gate closes. Otherwise a release of
            // glass ownership could deliver an UP to a tab whose DOWN preceded the takeover.
            val now = SystemClock.uptimeMillis()
            val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
            try { nav.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
        }
        navReady = ready
        applyOwnership()
    }
    override fun setMiniGlassReady(ready: Boolean) {
        if (closed || miniReady == ready) return
        miniReady = ready
        applyOwnership()
        if (!ready) {
            writing = true
            try {
                listOfNotNull(playerBackground, playerMotion, playerContent).forEach { alphas[it]?.scale(1f) }
                materialParent?.let { backgrounds.remove(it)?.close() }
                playerOutline?.close()
            } finally { writing = false }
        }
    }

    override fun setPlayerGlassProgress(materialExpansion: Float, motionAlpha: Float) {
        if (closed || placement != NavigationPlacement.TOP || !miniReady) return
        writing = true
        try {
            val factor = materialExpansion.coerceIn(0f, 1f)
            playerBackground?.let { alphas.getValue(it).scale(factor) }
            playerMotion?.let { alphas.getValue(it).scale(motionAlpha.coerceIn(0f, 1f)) }
            val readyCover = FragmentTabletDualPaneCoordinator.coverReady(materialParent)
            playerContent?.let { alphas.getValue(it).scale(if (expansion > 0f && readyCover) 1f else factor) }
            materialParent?.let { player ->
                if (factor < 1f) {
                    backgrounds.getOrPut(player) { OwnedHostProperty({ player.background }, { player.background = it }) }.set(null)
                    playerOutline?.set(false)
                } else { backgrounds.remove(player)?.close(); playerOutline?.close() }
            }
        } finally { writing = false }
    }

    private fun applyOwnership() {
        if (closed) return
        writing = true
        try {
            alphas.getValue(nav).hide(navReady)
            if (navReady) accessibility.set(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS)
            else accessibility.close()
            navBlur?.let { alphas.getValue(it).hide(navReady) }
            updatePlayerOwnership()
            miniBlur?.let { alphas.getValue(it).hide(miniReady || back != null) }
            mini?.let { view ->
                if (miniReady) backgrounds.getOrPut(view) {
                    OwnedHostProperty({ view.background }, { view.background = it })
                }.set(null)
                else backgrounds.remove(view)?.close()
            }
        } finally { writing = false }
    }

    override fun onPreDraw(): Boolean {
        if (closed) return true
        val refreshSurface = back == null || navigationLayoutChanged || motionStateChanged
        if (!refreshSurface && playerTransitioning) return true
        try {
            alphas.values.forEach { it.observe() }
            // The fading bar retains its menu during motion. Layout and explicit selection can refresh it.
            if (back == null || !playerTransitioning || navigationLayoutChanged) {
                chromeNavigation?.refresh()
            }
            applyOwnership()
            if (refreshSurface) {
                navigationLayoutChanged = false
                motionStateChanged = false
                publish(snapshot())
            }
        } catch (error: Throwable) { root.post { fail(error) } }
        return true
    }
    override fun observe(observer: (FragmentPlayerSurfaceSnapshot) -> Unit): HostSubscription {
        if (closed) return HostSubscription {}
        observers += observer
        deliver(observer, snapshot())
        return HostSubscription { observers -= observer }
    }
    override fun close() {
        if (closed) return
        closed = true
        miniStartup?.close()
        if (tree.isAlive) { tree.removeOnPreDrawListener(this); tree.removeOnGlobalLayoutListener(layout) }
        observers.clear()
        chromeNavigation?.close()
        tabletChrome?.close()
        phone?.close()
        back = null
        predictiveBack = null
        writing = true
        try {
            updatePlayerOwnership()
            alphas.values.forEach { it.hide(false) }
            backgrounds.values.forEach { it.close() }
            clip.close(); accessibility.close(); playerOutline?.close()
        } finally { writing = false }
        mini = null; miniTouch = null
    }

}
