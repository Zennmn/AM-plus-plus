package dev.amenhancer.module.hook

import android.app.Activity
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.host.OwnedHostProperty
import java.util.IdentityHashMap

private val EmptyNextPadding = listOf(0, 0, 0, 0)

internal inline fun applyCollapsedPeek(
    sheet: View, parentHeight: Int, current: Int, height: Int, write: (Int) -> Unit,
    layoutPending: Boolean = false, refreshTop: () -> Int,
) {
    if (current != height) write(height)
    // The native setter skips equal heights, even if the previous owner moved the sheet.
    val target = refreshTop()
    if (target !in 0..parentHeight || layoutPending && target != sheet.top) sheet.requestLayout()
    else if (target != sheet.top) sheet.offsetTopAndBottom(target - sheet.top)
}

/** Exact current-build phone contracts, cached per Fragment root. */
internal class FragmentPhoneChromeBinding(
    private val owner: Any,
    private val activity: Activity,
    override val contentRoot: ViewGroup,
    private val contract: FragmentChromeContract,
) : FragmentPhoneChromePort {
    private val names = contract.names.getJSONObject("phone")
    private val offsetCollapsedPeekUpdates = names.getJSONObject("behavior").optString("collapsedPeekMode") == "offset"
    override val canHideCollapsedPlayerBackground = names.getJSONObject("presentation").optBoolean("hideCollapsedPlayerBackground")
    private val resources = names.getJSONObject("resources")
    private val ids = ChromeResource.entries.associateWith { role -> resources.optJSONObject(role.name)?.let {
        activity.resources.getIdentifier(it.getString("name"), it.getString("type"), ModuleConstants.TARGET_PACKAGE)
    } ?: 0 }
    private val views = HashMap<ChromeResource, View?>()
    private val types = names.getJSONObject("views")
    private val scrollTypes = types.getJSONArray("scrollTypes").let { a -> (0 until a.length()).map(a::getString).toSet() }
    private val scrollClasses = IdentityHashMap<Class<*>, Boolean>()
    private val scrollOffsets = HostVerticalScrollOffsets()
    private val scrollBoundaries = HostScrollBoundaries()
    private val build = targetBuild(activity)
    override val supportsPeekReconciliation = offsetCollapsedPeekUpdates && FragmentChromeFactory.supportsPlayer(build)
    private val collapsed = contract.collapsedSheetTop
    private val peek = contract.peek
    private val autoPeek = contract.autoPeek
    private val expanded = contract.expandedSheetTop
    private val writePeek = contract.writePeek
    private val nav = checkNotNull(find(ChromeResource.BOTTOM_NAVIGATION))
    private val menu = contract.navigationMenu
    private val selected = contract.navigationSelected
    private val select = contract.navigationSelect
    private val drawerId = activity.resources.getIdentifier(names.getString("drawerQualifier"), "bool", ModuleConstants.TARGET_PACKAGE)
    private val blurViews = listOf("bottomNavigationBlur", "miniBlur").mapNotNull { role ->
        activity.resources.getIdentifier(contract.resources.getString(role), "id", ModuleConstants.TARGET_PACKAGE)
            .takeIf { it != 0 }?.let { contentRoot.findViewById<View>(it) }
    }
    private var callbacks: FragmentPhoneGlassCallbacks? = null
    private var closed = false
    private var writing = false
    private var mini: View? = null
    private val presentation = ArrayList<AutoCloseable>()
    private var elevation: OwnedHostProperty<Float>? = null
    private var nextPadding: OwnedHostProperty<List<Int>>? = null
    private var direction: OwnedHostProperty<Int>? = null
    private var translation: OwnedHostProperty<Float>? = null
    private var translationBaseline = 0f
    /** The root [translation] currently owns; ownership follows the view, not the content. */
    private var translationRoot: View? = null
    private var peekWrites = 0
    private var collapseOwner: Any? = null
    private var collapseSheet: View? = null
    private var collapseTarget = 0
    private fun extra(role: String, scope: View): View? = names.getJSONObject("presentation").optString(role).takeIf { it.isNotEmpty() }
        ?.let { activity.resources.getIdentifier(it, "id", ModuleConstants.TARGET_PACKAGE) }?.takeIf { it != 0 }
        ?.let { scope.findViewById<View>(it) ?: contentRoot.findViewById(it) }

    override val pageFamily = HostPageFamily.FRAGMENT_VIEW
    override val supportsScrollCollapse: Boolean
        get() = !TabletModeQualifier.isOfficialTablet(activity) &&
            dev.amenhancer.host.applemusic.AppleMusicHostProfiles.supportsGlassScrollCollapse(build.versionCode, build.versionName)
    override val viewSessionIdentity: Any get() = contentRoot
    override fun eligible(): Boolean {
        return FragmentPhoneGlassPolicy.eligible(android.os.Build.VERSION.SDK_INT,
            drawerId != 0 && activity.resources.getBoolean(drawerId), nav.isAttachedToWindow)
    }
    override fun regions() = PlayerRegions(nav, NavigationPlacement.BOTTOM, find(ChromeResource.MINI_PLAYER), find(ChromeResource.PLAYER_SHEET_CONTAINER), true)
    override fun resourceId(role: ChromeResource): Int = ids.getValue(role)
    override fun find(role: ChromeResource): View? {
        if (views.containsKey(role)) return views[role]
        val id = resourceId(role)
        if (id == 0) return null
        // Follow the semantic player hierarchy before searching sibling content pages.
        val scope = when (role) {
            ChromeResource.MINI_PLAYER_CONTENT ->
                find(ChromeResource.MINI_PLAYER) ?: find(ChromeResource.MINI_PLAYER_TOUCH_PANEL)
            ChromeResource.MINI_PLAYER_PLAY_BTN, ChromeResource.MINI_PLAYER_NEXT_BTN, ChromeResource.VIDEO_SURFACE_CONTAINER ->
                find(ChromeResource.MINI_PLAYER_CONTENT)
            ChromeResource.MINI_PLAYER, ChromeResource.MINI_PLAYER_TOUCH_PANEL, ChromeResource.BACKGROUND_LAYERS,
            ChromeResource.MOTION_SWITCHER, ChromeResource.PLAYER_FRAGMENTS_HOST, ChromeResource.PLAYER_TOP_SHADOW,
            ChromeResource.ARTWORK_CONTAINER, ChromeResource.FULLPLAYER_SONG_IMAGE ->
                find(ChromeResource.PLAYER_ROOT) ?: find(ChromeResource.PLAYER_SHEET_CONTAINER)
            ChromeResource.PLAYER_ROOT -> find(ChromeResource.PLAYER_SHEET_CONTAINER)
            else -> null
        }
        val view: View? = scope?.findViewById<View>(id) ?: contentRoot.findViewById<View>(id)
        views[role] = view
        return view
    }
    override fun dimension(role: ChromeResource): Int = resourceId(role).takeIf { it != 0 }
        ?.let(activity.resources::getDimensionPixelSize) ?: 0
    override fun contentBackdropNode(source: View): Any? =
        if (closed) null else contract.liveContentBackdropNode(source)

    override fun invalidateViews(keepAttached: Boolean) {
        if (!keepAttached) {
            views.clear()
            return
        }
        views.values.removeAll { view ->
            if (view == null || !view.isAttachedToWindow) return@removeAll true
            var ancestor: View? = view
            while (ancestor != null && ancestor !== contentRoot) ancestor = ancestor.parent as? View
            ancestor == null
        }
    }
    override fun playerBehavior(preferPlayerRuntime: Boolean): Any? = contract.playerOf.invoke(owner)?.let(contract.playerBehavior::get)
    override fun sheetSnapshot(owner: Any) = NativeSheetSnapshot(contract.behaviorState.getInt(owner), collapsed.getInt(owner), (expanded.invoke(owner) as Number).toInt())
    override fun nativePeekBaseline(owner: Any): Int = if (autoPeek.getBoolean(owner)) -1 else peek.getInt(owner)
    override fun writePeek(owner: Any, height: Int) {
        if (FragmentChromeFactory.playback?.ownsMotion(owner) == true) return
        if (offsetCollapsedPeek(owner, height)) return
        peekWrites++
        try { writePeek.invoke(owner, height, false) } finally { peekWrites-- }
    }
    private fun offsetCollapsedPeek(owner: Any, height: Int): Boolean {
        // Opt-in requires a profiled setter that only updates peek/offset and requests
        // layout in the collapsed state. Gestures, native settling and restoration
        // continue through that setter; never translate a moving native sheet.
        if (!offsetCollapsedPeekUpdates || closed || callbacks?.replacing != true || height < 0 ||
            autoPeek.getBoolean(owner) || contract.behaviorState.getInt(owner) != 4 ||
            owner !== playerBehavior(false)) return false
        val sheet = find(ChromeResource.PLAYER_SHEET_CONTAINER) ?: return false
        val parent = sheet.parent as? View ?: return false
        if (!sheet.isAttachedToWindow || !sheet.isLaidOut) return false
        val current = peek.getInt(owner)
        val layoutPending = sheet.isLayoutRequested || parent.isLayoutRequested
        if (layoutPending && current != height) return false
        if (!supportsPeekReconciliation) {
            if (layoutPending || kotlin.math.abs(sheet.top - collapsed.getInt(owner)) > 1) return false
            if (current == height) return true
        }
        applyCollapsedPeek(sheet, parent.height, current, height, { peek.setInt(owner, it) }, layoutPending) {
            contract.refreshCollapsedOffset.invoke(owner)
            collapsed.getInt(owner)
        }
        return true
    }
    fun prepareSheetSettle(owner: Any, sheet: View, targetState: Int) {
        if (closed || sheet !== find(ChromeResource.PLAYER_SHEET_CONTAINER) || owner !== playerBehavior(false)) return
        clearCollapseTarget()
        if (targetState != 4 || callbacks?.replacing != true) return
        val height = callbacks?.desiredPeek(owner) ?: return
        // Do this before native P() captures G(4), rather than waiting for the next pre-draw.
        writePeek(owner, height)
        // The same-value setter skips recalculation, so refresh the native offset explicitly.
        contract.refreshCollapsedOffset.invoke(owner)
        collapseOwner = owner
        collapseSheet = sheet
        collapseTarget = collapsed.getInt(owner)
    }
    private fun clearCollapseTarget() { collapseOwner = null; collapseSheet = null }
    override fun reconcileCollapsedSheet(owner: Any): Boolean {
        if (closed || callbacks?.replacing != true || FragmentChromeFactory.playback?.ownsMotion(owner) == true) {
            clearCollapseTarget()
            return false
        }
        val state = contract.behaviorState.getInt(owner)
        if (state != 2) clearCollapseTarget()
        if (state != 2 && state != 4) return false
        val sheet = find(ChromeResource.PLAYER_SHEET_CONTAINER) ?: return false
        if (!sheet.isAttachedToWindow || !sheet.isLaidOut) return false
        val parent = sheet.parent as? View ?: return false
        val target = collapsed.getInt(owner)
        if (target !in 0..parent.height) return false
        if (state == 2) {
            // Layout/insets can change collapsedTop after the native animation has started.
            // Only retarget a known native collapse, and only when its endpoint changed.
            if (collapseOwner === owner && collapseSheet === sheet && kotlin.math.abs(collapseTarget - target) > 1) {
                contract.settleSheet.invoke(owner, sheet, 4, false)
            }
            return false
        }
        if (sheet.top == target) return false
        if (supportsPeekReconciliation && offsetCollapsedPeek(owner, peek.getInt(owner))) return sheet.isLayoutRequested
        if (kotlin.math.abs(sheet.top - target) <= 1) return false
        // A peek update during settling changes collapsedTop, but not the drag helper's
        // captured destination. The same-value peek setter is a no-op after it settles.
        // Let native onLayout apply the latest target; never move a running gesture.
        if (!sheet.isLayoutRequested) sheet.requestLayout()
        return true
    }
    override fun navigation(view: View) = NativeNavigationSnapshot(menu.invoke(view) as Menu, selected.invoke(view) as Int)
    override fun selectNavigation(view: View, id: Int) { select.invoke(view, id) }
    override fun isScrollContainer(view: View) = scrollClasses.getOrPut(view.javaClass) {
        generateSequence(view.javaClass as Class<*>?) { it.superclass }.any { it.name in scrollTypes }
            .also { if (it) scrollOffsets.prepare(view.javaClass) }
    }
    override fun verticalScrollOffset(view: View): Int? =
        if (!closed && isScrollContainer(view)) scrollOffsets.read(view) else null
    override fun verticalScrollTouchTarget(view: View): View? = when {
        closed -> null
        isScrollContainer(view) -> view
        isComposeScene(view) -> scrollBoundaries.composeOwner(view)
        else -> null
    }
    override fun canScrollVertically(view: View, direction: Int): Boolean? =
        if (closed || !view.isAttachedToWindow) null else scrollBoundaries.canScroll(view, direction)
    override fun isComposeScene(view: View) = view.javaClass.name == types.getString("composeType")
    override fun isPagerPageHost(view: View) = (view.parent as? View)?.javaClass?.name == types.getString("pagerType")
    override fun navigationFrameParams(height: Int) = newBottomNavigationFrameParams(nav.layoutParams, height)

    private fun newBottomNavigationFrameParams(
        template: ViewGroup.LayoutParams,
        height: Int,
    ): ViewGroup.MarginLayoutParams {
        // Copy the native ConstraintLayout params to preserve the host's class loader.
        val type = template.javaClass
        val constructor = type.declaredConstructors.firstOrNull {
            it.parameterTypes.singleOrNull()?.isAssignableFrom(type) == true
        } ?: error("ConstraintLayout.LayoutParams copy constructor was not found: ${type.name}")
        constructor.isAccessible = true
        return (constructor.newInstance(template) as ViewGroup.MarginLayoutParams).apply {
            width = ViewGroup.LayoutParams.MATCH_PARENT
            this.height = height
            setMargins(0, 0, 0, 0)
            marginStart = 0
            marginEnd = 0
            for (name in listOf("leftToLeft", "rightToRight", "startToStart", "endToEnd", "bottomToBottom")) {
                setConstraint(name, 0)
            }
            for (name in listOf("leftToRight", "rightToLeft", "startToEnd", "endToStart",
                "topToTop", "topToBottom", "bottomToTop")) {
                setConstraint(name, -1)
            }
        }
    }

    private fun ViewGroup.LayoutParams.setConstraint(name: String, value: Int) {
        val field = generateSequence<Class<*>>(javaClass) { it.superclass }
            .firstNotNullOfOrNull { runCatching { it.getDeclaredField(name) }.getOrNull() }
            ?: error("ConstraintLayout.LayoutParams.$name was not found on ${javaClass.name}")
        field.isAccessible = true
        field.setInt(this, value)
    }
    override fun observeGlass(callbacks: FragmentPhoneGlassCallbacks): HostSubscription {
        check(!closed && this.callbacks == null)
        this.callbacks = callbacks
        return HostSubscription { if (this.callbacks === callbacks) this.callbacks = null }
    }
    fun alpha(view: View, value: Float): Float? = if (closed || writing) null else callbacks?.alpha(view, value)
    fun padding(view: View): Int? = if (closed || writing) null else callbacks?.padding(view)
    fun peek(owner: Any, value: Int): Int? = if (closed || peekWrites > 0) null else callbacks?.peek(owner, value)
    fun replacesBlur(view: View): Boolean = !closed && callbacks?.replacing == true && blurViews.any { it === view }

    override fun syncMiniPresentation(miniRoot: View?, miniDropPx: Float) {
        val content = find(ChromeResource.MINI_PLAYER_CONTENT) ?: return
        writing = true
        try {
            if (content !== mini) {
                restorePresentation()
                mini = content
                elevation = OwnedHostProperty({ content.elevation }, { content.elevation = it }).also(presentation::add)
                find(ChromeResource.MINI_PLAYER_NEXT_BTN)?.let { next ->
                    nextPadding = OwnedHostProperty({ listOf(next.paddingLeft, next.paddingTop, next.paddingRight, next.paddingBottom) },
                        { next.setPadding(it[0], it[1], it[2], it[3]) }).also(presentation::add)
                }
                extra("buttons", content)?.let { buttons ->
                    direction = OwnedHostProperty({ buttons.layoutDirection }, { buttons.layoutDirection = it }).also(presentation::add)
                }
            }
            // The mini root is owned independently of the content identity. It can arrive a frame
            // or more after the content does, and tying its ownership to the `content !== mini`
            // branch meant that a first call with a null root left `translation` null forever —
            // the module's resting offset was then never written and the collapsed row's centring
            // never reached the native controls, only the glass drawn over them.
            if (translationRoot !== miniRoot) {
                translation?.let { presentation.remove(it); it.close() }
                translation = null
                translationRoot = miniRoot
                miniRoot?.let { root ->
                    // Read plainly: at this point the module has never written to this root, so its
                    // translation is the native resting value by definition. Subtracting the drop
                    // here would be wrong — it would bake a negative offset into the baseline and
                    // cancel the very drop this call is meant to apply. `restorePresentation()`
                    // above has already returned any previous root to its native value, so a
                    // re-capture after a content change is equally clean.
                    translationBaseline = root.translationY
                    translation = OwnedHostProperty({ root.translationY }, { root.translationY = it }).also(presentation::add)
                }
            }
            elevation?.set(0f)
            nextPadding?.set(EmptyNextPadding)
            direction?.set(View.LAYOUT_DIRECTION_LTR)
            // The collapse drop is added to the baseline the module already writes, so the mini's
            // resting offset and its centring on the collapsed row are one value from one owner.
            translation?.set(translationBaseline + dimension(ChromeResource.SHADOW_HEIGHT) +
                if (miniDropPx.isFinite()) miniDropPx else 0f)
        } finally { writing = false }
    }
    private fun restorePresentation() {
        presentation.forEach(AutoCloseable::close); presentation.clear()
        mini = null; elevation = null; nextPadding = null; direction = null
        translation = null; translationRoot = null
    }
    override fun close() {
        if (closed) return
        closed = true; callbacks = null
        clearCollapseTarget()
        restorePresentation(); views.clear(); scrollClasses.clear(); scrollOffsets.clear(); scrollBoundaries.clear()
    }
}
