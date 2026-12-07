package dev.amenhancer.module.hook.tabletmedia

import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.hook.TabletLyricVisualPolicy
import java.util.IdentityHashMap
import kotlin.math.roundToInt

/** Selected media-plugin components, scoped to the host's native 1606 tablet session. */
internal class TabletPlayerComponents(
    private val root: ViewGroup, private val songHost: ViewGroup,
    private val rightHost: ViewGroup, private val songVisible: () -> Boolean,
    private val lyricsExpanded: () -> Boolean, private val lyricsClick: () -> Unit,
    private val currentLyricsAvailability: (() -> Boolean?)? = null,
    private val referenceControls: () -> Boolean = { false },
    private val translationActive: () -> Boolean = { false },
) : AutoCloseable {
    private val overlay = FrameLayout(root.context).apply { clipChildren = false; clipToPadding = false }
    private val rows = TabletNativeControlRows()
    private val point = IntArray(2)
    private val origin = IntArray(2)
    private val ids = HashMap<String, Int>()
    private fun id(name: String, type: String = "id") =
        ids.getOrPut(name) { root.resources.getIdentifier(name, type, ModuleConstants.TARGET_PACKAGE) }
    private fun find(parent: View, name: String): View? = id(name).takeIf { it != 0 }?.let { parent.findViewById(it) }
    private val progressContent = TabletProgressContent(::find)
    private fun dp(value: Int) = (value * root.resources.displayMetrics.density).roundToInt()
    private data class Hidden(val alpha: Float, val visibility: Int, val clickable: Boolean, val accessibility: Int)
    private val hidden = IdentityHashMap<View, Hidden>()
    private val translations = IdentityHashMap<View, Pair<Float, Float>>()
    private var translationButton: TabletTranslationButton? = null
    val translationAnchor get() = translationButton?.view?.takeIf { it.isShown && it.isEnabled }
    private var vocalBodyHeight = 0
    private val vocalRestSize get() = dp(36)
    private var closed = false
    private var placed = false
    private var songFooterBottomGap: Int? = null
    private val actionStyle = TabletNativeActionStyle()
    private val transportRipple = TabletTransportRipple()
    private var lyricsSource: View? = null
    private var queueSource: View? = null
    private val lyrics = nativeButton("selector_nowplaying_lyrics").apply {
        setOnClickListener { if (lyricsAvailable() == true) lyricsClick() }
        setOnLongClickListener { lyricsAvailable() == true && lyricsSource?.performLongClick() == true }
    }
    private val queue = nativeButton("selector_nowplaying_queue").apply {
        setOnClickListener { queueSource?.takeIf { it.isEnabled }?.performClick() }
        setOnLongClickListener { queueSource?.takeIf { it.isEnabled }?.performLongClick() == true }
    }
    private val volume = IosVolumeSliderView(root.context)
    private val views get() = listOf(lyrics, queue, volume)
    init {
        views.forEach { view -> view.visibility = View.INVISIBLE; overlay.addView(view, FrameLayout.LayoutParams(1, 1)) }
        overlay.visibility = View.INVISIBLE
        root.addView(overlay, ViewGroup.LayoutParams(-1, -1))
    }
    private fun button() = ImageButton(root.context).apply {
        background = null; scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(12), dp(12), dp(12), dp(12))
        imageTintList = ColorStateList.valueOf(Color.WHITE)
    }
    private fun nativeButton(drawable: String) = button().apply {
        // Keep Apple's intrinsic symbol size inside the existing 44dp touch target.
        scaleType = ImageView.ScaleType.CENTER; setPadding(0, 0, 0, 0)
        root.resources.getIdentifier(drawable, "drawable", ModuleConstants.TARGET_PACKAGE)
            .takeIf { it != 0 }?.let(::setImageResource)
    }
    private fun location(view: View): Pair<Int, Int> {
        view.getLocationInWindow(point)
        return point[0] - origin[0] to point[1] - origin[1]
    }
    private fun alpha(view: View): Float {
        var current: View? = view; var value = 1f
        while (current != null && current !== root) {
            val child = current
            value *= hidden[child]?.let { if (child.alpha == 0f) it.alpha else child.alpha } ?: child.alpha
            current = child.parent as? View
        }
        return value
    }
    private fun groups(start: View): List<ViewGroup> {
        val found = ArrayList<ViewGroup>()
        fun visit(view: View) {
            if (view is ViewGroup) {
                if (view.id == id("player_controls") && find(view, "play_pause") != null) found += view
                else for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        visit(start)
        return found
    }
    private fun controls(nativeGroups: List<ViewGroup> = groups(songHost)): ViewGroup? =
        nativeGroups.asSequence().filter { it.isShown && it.height > 0 }.maxByOrNull(::alpha)
    fun restingContentSpan(): Pair<Int, Int>? {
        val group = controls() ?: return null
        val progress = progressContent.resolve(group, requireShown = true) ?: return null
        val bounds = progressContent.boundsIn(songHost, progress)
        return bounds.left to bounds.width()
    }
    /** Current-item state overrides retained controls, which can still describe the previous song. */
    fun lyricsAvailable(): Boolean? = currentLyricsAvailability?.let { it() == true }
        ?: controls()?.let { find(it, "player_lyrics")?.isEnabled }

    /** Prepare retained panes before sheet opening or native shared-element capture. */
    fun prepare(start: View = songHost): Boolean = prepare(groups(start), hideActions = true)

    private fun prepare(nativeGroups: List<ViewGroup>, hideActions: Boolean): Boolean {
        var changed = false
        nativeGroups.maxByOrNull(::alpha)?.let {
            actionStyle.bind(lyrics, find(it, "player_lyrics") as? ImageView)
            actionStyle.bind(queue, find(it, "player_queue") as? ImageView)
        }
        nativeGroups.forEach {
            // Remember the native right-tool baseline before the left column gets its new height.
            if (songFooterBottomGap == null && root.height > 0 && it.height > 0 &&
                (it.parent as? View)?.id == id("player_container")) {
                root.getLocationInWindow(origin)
                songFooterBottomGap = (root.height - location(it).second - it.height).coerceAtLeast(0)
            }
            if (hideActions) nativeActions(it).forEach(::hideSource)
            transportButtons(it).forEach(transportRipple::apply)
            if (prepareGroup(it)) changed = true
        }
        return changed
    }
    private fun nativeActions(group: ViewGroup) =
        listOf("player_lyrics", "player_queue", "media_route_button", "badge_platter", "shuffle_repeat_badge",
            "shareplay_badge", "router_name_textview").mapNotNull { find(group, it) }
    private fun transportButtons(group: ViewGroup) =
        listOf("play_pause", "previous_rewind", "next_fast_forward").mapNotNull { find(group, it) as? ImageView }
    private fun suppressNativeActions(nativeGroups: List<ViewGroup>) {
        val retained = nativeGroups.flatMap(::nativeActions)
        hidden.keys.toList().filter { it !in retained }.forEach(::restoreSource)
        retained.forEach(::hideSource)
    }
    private fun percentTarget(group: ViewGroup): View? = (group.parent as? View)?.takeIf { it.id == id("controls") }
    private fun prepareGroup(group: ViewGroup): Boolean =
        if (referenceControls()) false else percentTarget(group)?.let { rows.percentage(it, .25f) } ?: false
    private fun hideSource(view: View) {
        val current = hidden[view]
        val visibility = view.visibility
        hidden[view] = if (current == null)
            Hidden(view.alpha, visibility, view.isClickable, view.importantForAccessibility)
        else current.copy(alpha = if (view.alpha != 0f) view.alpha else current.alpha,
            visibility = if (visibility != View.INVISIBLE) visibility else current.visibility)
        val cancelFeedback = current == null || visibility == View.VISIBLE || view.isPressed
        view.alpha = 0f; view.isClickable = false
        // Alpha alone leaves the old footer in hit testing and parent press propagation.
        // INVISIBLE keeps native constraints intact; never reveal a native GONE decoration.
        if (visibility == View.VISIBLE) view.visibility = View.INVISIBLE
        if (cancelFeedback) {
            view.cancelPendingInputEvents()
            view.isPressed = false
            view.jumpDrawablesToCurrentState()
        }
        view.importantForAccessibility = if (view is ViewGroup) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            else View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private fun restoreSource(view: View) {
        val saved = hidden.remove(view) ?: return
        if (view.alpha == 0f) view.alpha = saved.alpha
        if (view.visibility == View.INVISIBLE) view.visibility = saved.visibility
        view.isClickable = saved.clickable; view.importantForAccessibility = saved.accessibility
    }
    private fun place(view: View, left: Int, top: Int, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || left < 0 || top < 0 || left + width > root.width || top + height > root.height) {
            view.visibility = View.INVISIBLE; return
        }
        val p = view.layoutParams as FrameLayout.LayoutParams
        if (p.width != width || p.height != height || p.leftMargin != left || p.topMargin != top) {
            p.width = width; p.height = height; p.leftMargin = left; p.topMargin = top; view.layoutParams = p
        }
        layoutAt(view, left, top, width, height)
        view.visibility = View.VISIBLE
    }

    private fun layoutAt(view: View, left: Int, top: Int, width: Int, height: Int) {
        val needsMeasure = view.isLayoutRequested || view.measuredWidth != width || view.measuredHeight != height
        if (needsMeasure)
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        if (needsMeasure || view.left != left || view.top != top || view.width != width || view.height != height)
            view.layout(left, top, left + width, top + height)
    }

    private fun move(view: View, left: Int, top: Int) {
        val saved = translations.getOrPut(view) { view.translationX to view.translationY }
        val at = location(view)
        val nativeLeft = at.first - (view.translationX - saved.first).roundToInt()
        val nativeTop = at.second - (view.translationY - saved.second).roundToInt()
        view.translationX = saved.first + left - nativeLeft
        view.translationY = saved.second + top - nativeTop
    }
    private fun restoreTranslation(view: View) {
        translations.remove(view)?.let { (x, y) -> view.translationX = x; view.translationY = y }
    }

    private fun restoreTranslationButton() {
        translationButton?.let {
            restoreTranslation(it.view)
            it.close()
        }
        translationButton = null
    }

    var lyricRightClearance = 0
        private set

    private fun updateLyricViewport(gradients: View?, toolsEdge: Int) {
        if (gradients == null) {
            lyricRightClearance = 0
            rows.lyricRightPadding(null, 0)
            return
        }
        rows.lyricViewport(gradients, 0, 0)
        val vocal = find(rightHost, "vocal_ctrl")
        val translation = find(rightHost, "translations_button")
        val restVocalWidth = vocal?.let { it.paddingLeft + vocalRestSize + it.paddingRight } ?: 0
        val translationTouch = dp(TabletLyricVisualPolicy.TRANSLATION_TOUCH_DP)
        val restTranslationWidth = if (translation == null) 0 else if (vocal == null) translationTouch
            else vocal.paddingRight + vocalRestSize / 2 + translationTouch / 2
        val width = maxOf(restVocalWidth, restTranslationWidth)
        // Use resting bounds even when a native button temporarily hides or stretches during a drag.
        val right = location(gradients).first + gradients.width
        lyricRightClearance = if (width == 0) 0 else
            (right - (toolsEdge - width) + dp(8)).coerceIn(0, (gradients.width - dp(96)).coerceAtLeast(0))
        // 1614's tightest timed row already reserves 3.5dp margin and 12dp text padding.
        val rowInset = (15.5f * root.resources.displayMetrics.density).roundToInt()
        rows.lyricRightPadding(find(gradients, "lyrics_main_content"),
            (lyricRightClearance - gradients.paddingRight - rowInset).coerceAtLeast(0))
    }

    private fun updateRightTools(visible: Boolean, edge: Int) {
        val vocalView = find(rightHost, "vocal_ctrl")
        val vocal = vocalView?.takeIf { it.isShown && it.width > 0 }
        val limits = vocal?.let { find(rightHost, "vocal_ctrl_drag_limits") }
        val topInset = if (Build.VERSION.SDK_INT >= 30)
            root.rootWindowInsets?.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars())?.top ?: 0 else 0
        val toolsTop = (topInset - origin[1]).coerceAtLeast(0) + dp(12)
        vocal?.let {
            move(it, edge - it.width, toolsTop)
            limits?.let { limit ->
                val delta = translations.getValue(it)
                val saved = translations.getOrPut(limit) { limit.translationX to limit.translationY }
                limit.translationX = saved.first + it.translationX - delta.first
                limit.translationY = saved.second + it.translationY - delta.second
            }
        }
        val translation = (find(rightHost, "translations_button") as? ImageView)
            ?.takeIf { visible && it.isShown && it.width > 0 }
        if (translationButton?.view !== translation) restoreTranslationButton()
        val circleSize = dp(TabletLyricVisualPolicy.TRANSLATION_CIRCLE_DP)
        if (translation != null && translationButton == null) {
            val glyph = id("ic_navbar_translate_24x24", "drawable")
            if (glyph != 0) translationButton = TabletTranslationButton(translation, glyph,
                dp(TabletLyricVisualPolicy.TRANSLATION_TOUCH_DP), circleSize, dp(TabletLyricVisualPolicy.TRANSLATION_ICON_DP))
        }
        val translationControl = translationButton
        translationControl?.let {
            it.show(translationActive())
            if (it.view.width != it.size || it.view.height != it.size) {
                layoutAt(it.view, it.view.left, it.view.top, it.size, it.size)
            }
            val centerX = vocalView?.let { anchor ->
                // An unmeasured GONE singing control still has padding and a 36dp resting glyph.
                val width = anchor.width.takeIf { width -> width > 0 }
                    ?: (vocalRestSize + anchor.paddingLeft + anchor.paddingRight)
                val contentWidth = (width - anchor.paddingLeft - anchor.paddingRight).coerceAtLeast(0)
                if (contentWidth > 0) edge - anchor.paddingRight - contentWidth / 2 else edge - width / 2
            } ?: (edge - it.size / 2)
            if (vocal != null) vocalBodyHeight = vocal.height - vocal.paddingTop - vocal.paddingBottom
            val vocalBody = vocalBodyHeight.takeIf { height -> height > 0 } ?: vocalRestSize
            val translationTop = toolsTop + (vocalView?.paddingTop ?: 0) + vocalBody + dp(13) -
                (it.size - circleSize) / 2
            move(it.view, centerX - it.size / 2, translationTop)
        }
        translations.keys.toList().filter { it !== vocal && it !== limits && it !== translationControl?.view }
            .forEach(::restoreTranslation)
    }

    fun update(expansion: Float, transitioning: Boolean, lyricsAvailable: Boolean?) {
        if (closed) return
        val visible = root.isShown && expansion > .001f
        val rightInset = if (Build.VERSION.SDK_INT >= 30)
            root.rootWindowInsets?.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars())?.right ?: 0
            else 0
        val edge = root.width - rightInset - dp(24)
        val gradients = find(rightHost, "recycler_view_gradients")
        root.getLocationInWindow(origin)
        updateLyricViewport(gradients, edge)
        updateRightTools(visible, edge)
        if (referenceControls()) { volume.visibility = View.INVISIBLE; volume.setPageVisible(false) }
        if (placed && expansion > .001f && expansion < .999f) {
            // Media updates can re-show retained footer views during crossfade.
            // Reassert only cached identities here; never rescan the sheet hierarchy.
            hidden.keys.forEach(::hideSource)
            overlay.alpha = expansion; overlay.visibility = if (visible) View.VISIBLE else View.INVISIBLE
            lyrics.isEnabled = false; queue.isEnabled = false; volume.setPageVisible(false)
            return
        }
        // Both retained fragments can draw during a queue crossfade. Hide their
        // native actions before the transition fast path or any relayout return.
        val nativeGroups = groups(songHost)
        suppressNativeActions(nativeGroups)
        if (!transitioning) prepare(nativeGroups, hideActions = false)
        if (transitioning && placed) {
            overlay.alpha = expansion
            overlay.visibility = if (visible) View.VISIBLE else View.INVISIBLE
            listOf(lyrics, queue).forEach { it.isEnabled = false }
            volume.setPageVisible(false)
            return
        }
        val group = controls(nativeGroups) ?: run { overlay.visibility = View.INVISIBLE; return }
        val play = find(group, "play_pause") ?: return
        val previous = find(group, "previous_rewind") ?: return
        val next = find(group, "next_fast_forward") ?: return
        val nativeLyrics = find(group, "player_lyrics") ?: return
        val nativeQueue = find(group, "player_queue") ?: return
        if (group.isLayoutRequested) {
            // Keep the last measured controls while native media rebinds. Hiding
            // an already-placed overlay for one traversal makes every song flash.
            if (!placed || !visible) overlay.visibility = View.INVISIBLE
            else { overlay.alpha = alpha(group); overlay.visibility = View.VISIBLE }
            volume.setPageVisible(visible && expansion >= .999f && placed && volume.visibility == View.VISIBLE)
            return
        }
        val progress = listOf("seek_bar_controls", "live_radio_container").mapNotNull { find(group, it) }
            .firstOrNull { it.isShown && it.height > 0 } ?: return
        root.getLocationInWindow(origin)
        val column = location(group)
        // Keep the right actions at their current 44dp / 12dp-from-bottom positions.
        val footerTop = if (referenceControls())
            root.height - (songFooterBottomGap ?: 0) - dp(12) - dp(44)
            else column.second + group.height - dp(12) - dp(44)
        layoutAt(overlay, 0, 0, root.width, root.height)
        overlay.z = maxOf(songHost.z, rightHost.z) + dp(2)
        overlay.alpha = alpha(group)
        val size = dp(44)
        val queueLeft = root.width - rightInset - dp(44) - size
        val lyricsLeft = queueLeft - dp(8) - size
        val pairFits = lyricsLeft >= column.first + group.width + dp(16)
        lyricsSource = nativeLyrics; queueSource = nativeQueue
        lyrics.isEnabled = lyricsAvailable == true; queue.isEnabled = nativeQueue.isEnabled
        lyrics.contentDescription = nativeLyrics.contentDescription; queue.contentDescription = nativeQueue.contentDescription
        actionStyle.bind(lyrics, nativeLyrics as? ImageView)
        actionStyle.bind(queue, nativeQueue as? ImageView)
        lyrics.isSelected = lyricsExpanded() && lyricsAvailable != false; queue.isSelected = !songVisible()
        if (pairFits) {
            place(lyrics, lyricsLeft, footerTop, size, size); place(queue, queueLeft, footerTop, size, size)
        } else {
            val a = location(nativeLyrics); val b = location(nativeQueue)
            place(lyrics, a.first, footerTop, size, size); place(queue, b.first, footerTop, size, size)
        }
        val progressBounds = progressContent.bounds(progress) ?: return
        val progressAt = location(progressBounds.view)
        val progressLeft = progressAt.first + progressBounds.start
        val progressRight = progressAt.first + progressBounds.end
        // The invisible native actions retain their dimensions and constraints:
        // Preserve the volume row's existing 4dp + 2dp lift.
        val nativeFooterAt = location(nativeLyrics)
        val center = nativeFooterAt.second + nativeLyrics.height / 2
        val volumeCenter = center - dp(4) - dp(2)
        val contentBottom = (listOf(play, previous, next, progress)).maxOf { location(it).second + it.height }
        // Volume owns the replaced footer. Fit it first, keeping the visible glyph sizes.
        val slot = if (nativeLyrics.height > 0) TabletComponentGeometry.bottomVolume(progressLeft,
            progressRight, volumeCenter, contentBottom, minOf(root.height, column.second + group.height),
            root.resources.displayMetrics.density) else null
        if (referenceControls()) volume.visibility = View.INVISIBLE
        else if (slot != null) place(volume, slot.left, slot.top, slot.width, slot.height)
        else volume.visibility = View.INVISIBLE
        volume.setPageVisible(visible && expansion >= .999f && volume.visibility == View.VISIBLE)
        // Keep every retained pane prepared, including the collapsed sheet and outgoing queue.
        val retained = nativeGroups.mapNotNull(::percentTarget)
        rows.retain(retained + listOfNotNull(gradients))
        transportRipple.retain(nativeGroups.flatMap(::transportButtons))
        overlay.visibility = if (visible) View.VISIBLE else View.INVISIBLE; placed = true
    }
    private fun restore() {
        overlay.visibility = View.INVISIBLE; placed = false; volume.setPageVisible(false)
        restoreTranslationButton()
        hidden.keys.toList().forEach(::restoreSource); translations.keys.toList().forEach(::restoreTranslation)
        rows.close()
        transportRipple.close()
        actionStyle.clear()
        lyricsSource = null; queueSource = null
    }
    override fun close() {
        if (closed) return
        closed = true; restore(); volume.close(); root.removeView(overlay)
    }
}
