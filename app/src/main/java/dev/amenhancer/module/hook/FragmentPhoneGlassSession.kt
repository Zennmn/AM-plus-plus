package dev.amenhancer.module.hook

import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import dev.amenhancer.glass.GlassPolicy
import dev.amenhancer.module.config.TargetConfigClient

internal fun standaloneNavigationExit(progress: Float, extent: Int) = progress * extent

/** Reference BetaPhoneGlassSession presentation, with native contracts behind a semantic port. */
@RequiresApi(33)
internal class FragmentPhoneGlassSession(
    private val surface: FragmentPlayerSurfacePort,
    config: TargetConfigClient,
    private val standalonePlayer: Boolean,
    private val ready: () -> Unit,
    private val failure: (Throwable) -> Unit,
) : PhoneGlassSession(surface.activity, config, checkNotNull(surface.phoneChrome), failure), FragmentGlassSessionLifecycle {
    private val native = checkNotNull(surface.phoneChrome)
    private val root = native.contentRoot
    private var frame: FragmentPhoneMaterialIsland? = null
    private var material: FragmentPhoneMaterialIsland? = null
    private var closed = false
    private var visibleMini = false
    private var reported = false
    private val hooks = native.observeGlass(object : FragmentPhoneGlassCallbacks {
        override val replacing get() = activated && !closed
        override fun alpha(view: View, value: Float) = redirectedLayerAlpha(view, value)
        override fun padding(view: View) = redirectedPadding(view)
        override fun desiredPeek(owner: Any): Int? =
            if (!standalone && owner === playerBehavior && activated && !closed) peekHeight() else null
        override fun peek(owner: Any, value: Int): Int? {
            if (standalone || owner !== playerBehavior || closed) return null
            observeNativePeek(value)
            return desiredPeek(owner)
        }
    })
    private val subscription = surface.observe { snapshot ->
        if (!closed && !standalone && snapshot.expansion != slide) onSlide(snapshot.expansion)
    }

    init { try { attachAvailableViews() } catch (error: Throwable) { close(); throw error } }

    override fun sessionEligible() = !closed && root.isAttachedToWindow && native.eligible() && glassSettings.phoneLiquidGlassEnabled
    override val navigationScrimEnabled: Boolean = false
    override fun resolveBottomNavigationRoot(): View = root
    override fun find(role: ChromeResource): View? = when (role) {
        ChromeResource.BOTTOM_NAVIGATION_ROOT_STACKED -> root
        ChromeResource.BOTTOM_NAVIGATION_TABS_FRAME -> navigationFrame()
        else -> native.find(role)
    }
    override fun nativePeekBaseline(): Int = findPlayerBehavior()?.let(native::nativePeekBaseline) ?: super.nativePeekBaseline()
    override fun reconcileCollapsedPlayer(): Boolean =
        !standalone && playerBehavior?.let(native::reconcileCollapsedSheet) == true
    override val miniVisible: Boolean get() {
        if (standalone) return true
        if (slide <= .001f) visibleMini = miniRoot?.isShown == true &&
            (!standalonePlayer || miniContent?.isShown == true)
        return visibleMini
    }
    fun playerMiniSlot(): PlayerMiniSlot? = phonePlayerMiniSlot(root)
    private fun navigationFrame(): FrameLayout = frame ?: FragmentPhoneMaterialIsland(activity).apply {
        clipChildren = false; clipToPadding = false
        z = checkNotNull(native.find(ChromeResource.BOTTOM_NAVIGATION)).z
        root.addView(this, native.navigationFrameParams(
            ((GlassPolicy.NAV_HEIGHT_DP + glassSettings.phoneLiquidGlassBottomGapDp) * density).toInt() + bottomInset))
        frame = this
    }
    override fun miniMaterialParent(root: FrameLayout): FrameLayout {
        val player = checkNotNull(native.find(ChromeResource.PLAYER_ROOT) as? ViewGroup)
        material?.takeIf { it.parent === player }?.let { return it }
        material?.close(); material?.let { (it.parent as? ViewGroup)?.removeView(it) }
        return FragmentPhoneMaterialIsland(activity).apply {
            player.addView(this, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            material = this
        }
    }
    // Only the navigation row moves down when the standalone sheet takes the Mini with it.
    override fun driveNavFrameExit(progress: Float) {
        val extent = GlassPolicy.occupiedHeight(density, bottomInset, !standalone && miniVisible, bottomGapDp, geometry,
            collapse = collapseVerticalProgress)
        navFrame?.translationY = if (standalone) standaloneNavigationExit(progress, extent)
            else FragmentPhoneGlassPolicy.navigationExit(progress, extent)
        navFrame?.alpha = if (standalone) 1f - progress else 1f
    }
    override fun onSlide(progress: Float) {
        if (!progress.isFinite()) return
        super.onSlide(progress)
        if (!standalone) root.invalidate()
    }
    override fun suppressNativeChromeSeams() {
        super.suppressNativeChromeSeams()
        clearNativeBackground(native.find(ChromeResource.MINI_PLAYER_CONTENT))
        hideSeam(native.find(ChromeResource.NAVIGATION_TABS_DIVIDER))
        if (!native.supportsPeekReconciliation) syncMiniPresentation()
    }
    override fun syncMiniPresentation() = native.syncMiniPresentation(miniRoot, miniDropPx())
    override fun onPreDraw(): Boolean {
        val draw = super.onPreDraw()
        // Flush after the shared renderer changes the material bounds, even when the
        // island's own pre-draw listener ran first after a hierarchy reattachment.
        if (draw && !closed) {
            try { frame?.applyPendingLayout(); material?.applyPendingLayout() }
            catch (error: Throwable) { close(); failure(error); return true }
            syncBackdropConsumers()
        }
        reconcileNativeMaterials()
        if (activated && !reported) { reported = true; ready() }
        return draw
    }
    override fun observeMiniTouch(event: MotionEvent): Boolean? {
        if (!standalone) observeTouch(event)
        return null
    }

    /** Null until glass navigation replaces the native touch row. */
    fun navigationTouch(event: MotionEvent): Boolean? =
        if (activated && glassMenuReady && !closed) navigationHit(event) else null

    override fun observeContentTouch(event: MotionEvent): Boolean? =
        super<PhoneGlassSession>.observeContentTouch(event)

    private fun reconcileNativeMaterials() {
        // BlurView can reuse a recorded RenderNode without entering draw(). Own the actual
        // native alpha too, so a resume-time setAlpha(1) cannot reveal it behind the glass.
        surface.setNavigationGlassReady(activated && glassMenuReady && !closed)
        surface.setMiniGlassReady(activated && !closed)
    }
    override fun foreground(active: Boolean) {
        super.foreground(active)
        if (closed || !active) return
        try {
            attachAvailableViews()
            reconcileNativeMaterials()
            root.invalidate()
        } catch (error: Throwable) { close(); failure(error) }
    }
    override fun close() {
        if (closed) return
        closed = true
        surface.setNavigationGlassReady(false); surface.setMiniGlassReady(false)
        subscription.close(); hooks.close()
        super.close()
        frame?.close(); frame?.let { (it.parent as? ViewGroup)?.removeView(it) }; frame = null
        material?.close(); material?.let { (it.parent as? ViewGroup)?.removeView(it) }; material = null
    }
}

/** Module material islands keep per-frame glass measurement out of native page/player layout. */
private class FragmentPhoneMaterialIsland(context: android.content.Context) : FrameLayout(context), ViewTreeObserver.OnPreDrawListener {
    init { clipChildren = false; clipToPadding = false }
    private var pending = false
    @android.annotation.SuppressLint("MissingSuperCall")
    override fun requestLayout() {
        if (!isAttachedToWindow || width <= 0 || height <= 0) { super.requestLayout(); return }
        pending = true; forceLayout(); invalidate()
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); viewTreeObserver.addOnPreDrawListener(this) }
    override fun onDetachedFromWindow() { close(); super.onDetachedFromWindow() }
    override fun onPreDraw(): Boolean {
        applyPendingLayout()
        return true
    }
    fun applyPendingLayout() {
        if (pending && width > 0 && height > 0) {
            pending = false
            measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
            layout(left, top, right, bottom)
        }
    }
    fun close() { viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(this) }
}
