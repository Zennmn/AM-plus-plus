package dev.amenhancer.module.hook

import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import com.kyant.backdrop.backdrops.ViewBackdrop
import dev.amenhancer.glass.GlassHostView
import dev.amenhancer.glass.LiquidTranslationBounds
import dev.amenhancer.glass.LiquidTranslationMenu
import dev.amenhancer.glass.LiquidTranslationRow
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.host.OwnedHostProperty
import dev.amenhancer.module.model.ModuleSettings

@RequiresApi(33)
internal class TabletTranslationGlassSession(
    private val player: ViewGroup,
    private val config: TargetConfigClient,
    private val onClosed: (TabletTranslationGlassSession) -> Unit,
) : TabletTranslationGlass {
    private var closed = false
    private var captureFailed = false
    private var host: GlassHostView? = null
    private var backdrop: ViewBackdrop? = null
    private var anchor: ImageView? = null
    private var alpha: OwnedHostProperty<Float>? = null
    private var clickable: OwnedHostProperty<Boolean>? = null
    private var accessibility: OwnedHostProperty<Int>? = null
    private var active = false
    private var bounds by mutableStateOf<LiquidTranslationBounds?>(null)
    private var menu by mutableStateOf<TabletTranslationMenu?>(null)
    private var settings by mutableStateOf(config.settings())
    private var expanded by mutableStateOf(false)
    private var captureEnvelope = false
    private var movingTouchBounds: (() -> IntRect)? = null
    private var outsideGesture = false
    private var action: ((TabletTranslationAction) -> Unit)? = null
    private var backDispatcher: OnBackInvokedDispatcher? = null
    private val backCallback = OnBackInvokedCallback { collapse() }
    private val position = IntArray(2)
    private val origin = IntArray(2)
    private val window = Rect()
    private val rowIcons = HashMap<Int, Drawable?>()

    override fun update(anchor: ImageView, menu: TabletTranslationMenu, onAction: (TabletTranslationAction) -> Unit): Boolean {
        if (closed) return captureFailed
        updateMaterial(config.settings())
        if (closed) return false
        if (this.anchor != null && (this.anchor !== anchor ||
                (this.menu?.songId != null && this.menu?.songId != menu.songId))) return false
        val parent = player.parent as? ViewGroup ?: return false
        val density = parent.resources.displayMetrics.density
        anchor.getLocationOnScreen(position)
        parent.getLocationOnScreen(origin)
        val left = position[0] - origin[0]
        val top = position[1] - origin[1]
        val touch = IntRect(left, top, left + anchor.width, top + anchor.height)
        parent.getWindowVisibleDisplayFrame(window)
        window.offset(-origin[0], -origin[1])
        val viewport = IntRect(maxOf(0, window.left), maxOf(0, window.top),
            minOf(parent.width, window.right), minOf(parent.height, window.bottom))
        val nextBounds = LiquidTranslationBounds.place(touch, viewport, density,
            LiquidTranslationBounds.menuSize(density, menu.rows.size)) ?: return false
        this.anchor = anchor
        this.menu = menu
        this.action = onAction
        bounds = nextBounds
        if (host == null && !mount(parent, anchor, menu.buttonIconRes)) return false
        val view = checkNotNull(host)
        val source = checkNotNull(backdrop)
        updateCaptureStrip(parent, nextBounds)
        if (source.ready && view.isLaidOut && !view.isLayoutRequested && view.width > 0 &&
            anchor.visibility == View.VISIBLE && (active || anchor.alpha > 0f)) {
            if (anchor.alpha != 0f) alpha?.set(0f)
            if (anchor.isClickable) clickable?.set(false)
            if (anchor.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO) {
                accessibility?.set(View.IMPORTANT_FOR_ACCESSIBILITY_NO)
            }
            if (!active) {
                active = true
                player.invalidate()
                view.contentAlpha = 1f
                view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            }
        }
        return true
    }

    private fun updateCaptureStrip(parent: ViewGroup, geometry: LiquidTranslationBounds) {
        val capture = geometry.captureBounds(parent.resources.displayMetrics.density, captureEnvelope)
        val strip = Rect(capture.left, capture.top, capture.right, capture.bottom)
        parent.getLocationOnScreen(origin)
        player.getLocationOnScreen(position)
        strip.offset(origin[0] - position[0], origin[1] - position[1])
        checkNotNull(backdrop).setCaptureStrip(strip)
    }

    private fun setEnvelopeCapture(value: Boolean) {
        if (closed || captureEnvelope == value) return
        captureEnvelope = value
        (player.parent as? ViewGroup)?.let { updateCaptureStrip(it, checkNotNull(bounds)) }
    }

    private fun mount(parent: ViewGroup, anchor: ImageView, iconId: Int): Boolean {
        if (iconId == 0) return false
        val icon = anchor.resources.getDrawable(iconId, anchor.context.theme).mutate()
        val sampling = ViewBackdrop(player, onFailure = { error ->
            ModernXposedRuntime.log("Tablet translation glass capture failed", error)
            captureFailed = true
            close()
        })
        backdrop = sampling
        val view = GlassHostView(player.context, traceName = "AM++.tablet.translation")
        host = view
        alpha = OwnedHostProperty({ anchor.alpha }, anchor::setAlpha)
        clickable = OwnedHostProperty({ anchor.isClickable }, anchor::setClickable)
        accessibility = OwnedHostProperty({ anchor.importantForAccessibility }, anchor::setImportantForAccessibility)
        view.contentAlpha = 0f
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        view.routeTouch = ::routeTouch
        view.content { Content(icon, sampling) }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) = close()
        })
        parent.addView(view, parent.indexOfChild(player) + 1,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        view.z = player.z + 3f * parent.resources.displayMetrics.density
        sampling.start()
        return true
    }

    @Composable
    private fun Content(icon: Drawable, source: ViewBackdrop) {
        val geometry = bounds ?: return
        val state = menu ?: return
        val context = anchor?.context ?: host?.context
        LiquidTranslationMenu(source, geometry, icon, anchor?.contentDescription?.toString() ?: state.buttonLabel,
            state.rows.map { LiquidTranslationRow(it.label, context?.let { c -> rowIcon(c, it.iconRes) }) },
            state.translationActive, expanded, settings.glassDiffusion,
            settings.clearGlass, settings.glassAdaptiveForegroundEnabled,
            onToggle = { if (expanded) collapse() else expand() }, onSelect = { index ->
                if (active && expanded) {
                    collapse()
                    action?.invoke(state.rows[index].action)
                }
            }, onEnvelopeChanged = ::setEnvelopeCapture, onMovingTouchChanged = { movingTouchBounds = it })
    }

    private fun routeTouch(event: MotionEvent): Boolean? {
        if (!active) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val geometry = bounds ?: return false
            val point = IntOffset(event.x.toInt(), event.y.toInt())
            val inside = geometry.touch.contains(point) || (expanded && geometry.menu.contains(point)) ||
                movingTouchBounds?.invoke()?.contains(point) == true
            outsideGesture = expanded && !inside
            if (!expanded && !inside) return false
        }
        if (!outsideGesture) return null
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            outsideGesture = false
            if (event.actionMasked == MotionEvent.ACTION_UP) collapse()
        }
        return true
    }

    private fun expand() {
        if (!active || expanded) return
        setEnvelopeCapture(true)
        expanded = true
        host?.isClickable = true
        backDispatcher = host?.findOnBackInvokedDispatcher()?.also {
            it.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, backCallback)
        }
    }

    private fun collapse() {
        expanded = false
        host?.isClickable = false
        backDispatcher?.unregisterOnBackInvokedCallback(backCallback)
        backDispatcher = null
    }

    private fun rowIcon(context: android.content.Context, iconRes: Int): Drawable? =
        if (iconRes == 0) null else rowIcons.getOrPut(iconRes) {
            runCatching { context.resources.getDrawable(iconRes, context.theme)?.mutate() }.getOrNull()
        }

    fun updateMaterial(settings: ModuleSettings) {
        if (!settings.phoneLiquidGlassEnabled) close() else this.settings = settings
    }

    override fun close() {
        if (closed) return
        closed = true
        active = false
        collapse()
        backdrop?.close()
        alpha?.close()
        clickable?.close()
        accessibility?.close()
        host?.let { view -> (view.parent as? ViewGroup)?.removeView(view) }
        host = null
        anchor = null
        action = null
        movingTouchBounds = null
        onClosed(this)
    }
}
