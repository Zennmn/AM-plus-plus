package dev.amenhancer.module.hook

import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.graphics.Matrix
import android.graphics.Rect
import android.os.Build
import android.os.Looper
import android.util.Log
import android.util.SparseIntArray
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import java.lang.ref.WeakReference
import java.util.Arrays
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** The native focus callback runs synchronously inside a confirmed lyric jump. */
internal val confirmedLyricSeekFocus = ThreadLocal<Any>()

internal fun installLyricScrollMotion(profile: AppleMusicHostProfile, loader: ClassLoader): TargetCapabilityInstall {
    val names = profile.document.optJSONObject("lyricScrollMotion")
        ?: return TargetCapabilityInstall.Unsupported("Lyric scroll motion has no verified host contract")
    val scope = HookRegistrationScope()
    return try {
        check(names.getInt("contractVersion") == 9)
        val host = LyricScrollHost(FragmentProfileMembers(loader, names, "lyricScrollMotion", FragmentMemberRequirements(
            methods = setOf("focus", "move", "moveStart", "moveCancel", "moveEnd", "endHolder", "endAll",
                "rowPosition", "rowHolder", "rowType", "scrollState", "layout", "backgroundExpand", "backgroundCollapse",
                "createView", "destroyView", "layoutChildren", "findRow", "scrollWithinLayout", "itemCount",
                "invalidateDecorations", "decorate", "itemDecorInsets", "controls",
                "mapPosition", "reader", "readLine", "lineGet", "lineBegin", "runPendingMoves"),
            fields = setOf("focusFragment", "binding", "recycler", "fragmentAnimator", "layoutManager", "pendingPosition",
                "adapter", "focusStart", "focusEnd", "forceFollow", "deferScroll", "holderView", "holderType",
                "moveHolder", "moveDeltaX", "moveDeltaY", "nativeMovingRows", "backgroundHeight", "karaokeBinding",
                "backgroundView", "expandHolder", "collapseHolder", "layoutRecycler", "layoutHeight", "pendingOffset",
                "preLayout", "pendingRemovals"),
        )), names.getInt("lineRowType"), names.getInt("wordRowType"), names.getInt("creditsRowType"),
            names.getInt("instrumentalRowType"))
        host.install(scope)
        scope.activate()
        TargetCapabilityInstall.Active("Native lyric focus alignment and per-row spring settling")
    } catch (error: Throwable) {
        scope.close()
        ModernXposedRuntime.log("Native lyric scroll motion unavailable", error)
        TargetCapabilityInstall.Degraded("Native lyric scroll motion: ${error.message ?: error.javaClass.simpleName}")
    }
}

private class LyricScrollHost(
    private val members: FragmentProfileMembers,
    private val lineRowType: Int,
    private val wordRowType: Int,
    private val creditsRowType: Int,
    private val instrumentalRowType: Int,
) {
    private val focusFragment = members.field("focusFragment")
    private val binding = members.field("binding")
    private val recycler = members.field("recycler")
    private val fragmentAnimator = members.field("fragmentAnimator")
    private val layoutManager = members.field("layoutManager")
    private val pendingPosition = members.field("pendingPosition")
    private val pendingOffset = members.field("pendingOffset")
    private val layoutRecycler = members.field("layoutRecycler")
    private val layoutHeight = members.field("layoutHeight")
    private val preLayout = members.field("preLayout")
    private val adapter = members.field("adapter")
    private val focusStart = members.field("focusStart")
    private val focusEnd = members.field("focusEnd")
    private val forceFollow = members.field("forceFollow")
    private val deferScroll = members.field("deferScroll")
    private val holderView = members.field("holderView")
    private val holderType = members.field("holderType")
    private val moveHolder = members.field("moveHolder")
    private val moveDeltaX = members.field("moveDeltaX")
    private val moveDeltaY = members.field("moveDeltaY")
    private val nativeMovingRows = members.field("nativeMovingRows")
    private val pendingRemovals = members.field("pendingRemovals")
    private val endHolder = members.method("endHolder")
    private val backgroundHeight = members.field("backgroundHeight")
    private val karaokeBinding = members.field("karaokeBinding")
    private val backgroundView = members.field("backgroundView")
    private val rowHolder = members.method("rowHolder")
    private val findRow = members.method("findRow")
    private val scrollWithinLayout = members.method("scrollWithinLayout")
    private val itemCount = members.method("itemCount")
    private val itemDecorInsets = members.method("itemDecorInsets")
    private val invalidateDecorations = members.method("invalidateDecorations")
    private val controls = members.method("controls")
    private val rowPosition = members.method("rowPosition")
    private val rowType = members.method("rowType")
    private val scrollState = members.method("scrollState")
    private val mapPosition = members.method("mapPosition")
    private val reader = members.method("reader")
    private val readLine = members.method("readLine")
    private val lineGet = members.method("lineGet")
    private val lineBegin = members.method("lineBegin")
    private val alignments = WeakHashMap<Any, Alignment>()
    private val queuedMoves = WeakHashMap<Any, PendingMove>()
    private val runningMoves = WeakHashMap<Any, RunningMove>()
    private val reflows = WeakHashMap<ViewGroup, Reflow>()
    private val focusAnchors = WeakHashMap<ViewGroup, FocusAnchor>()
    private val sourceMatrix = Matrix()
    private val listMatrix = Matrix()
    private val inverseMatrix = Matrix()
    private val point = FloatArray(2)
    private val windowLocation = IntArray(2)
    private var tailScheduled = false
    private val tailFrame = Choreographer.FrameCallback { updateTails() }

    fun install(scope: HookRegistrationScope) {
        fun hook(role: String, callback: ModernMethodHook) {
            check(ModernXposedRuntime.hookMethod(members.method(role), callback, scope)) { "Cannot hook $role" }
        }
        hook("createView", object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable != null) return
                val fragment = param.thisObject ?: return
                val list = lyricList(fragment) ?: return
                focusAnchors[list] = FocusAnchor(WeakReference(fragment))
            }
        })
        hook("destroyView", object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val fragment = param.thisObject ?: return
                val list = lyricList(fragment) ?: return
                focusAnchors.remove(list)
                reflows.remove(list)
            }
        })
        hook("layoutChildren", object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (focusAnchors.isEmpty()) return
                val layout = param.thisObject ?: return
                val list = layoutRecycler.get(layout) as? ViewGroup ?: return
                val anchor = focusAnchors[list] ?: return
                val state = param.args[1] ?: return
                if (preLayout.getBoolean(state)) return
                param.extras["focusLayout"] = prepareFocusLayout(list, layout, anchor, state)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val placement = param.extras["focusLayout"] as? FocusLayout ?: return
                if (param.throwable != null) return
                placeMeasuredFocus(checkNotNull(param.thisObject), placement, checkNotNull(param.args[0]),
                    checkNotNull(param.args[1]))
            }
        })
        hook("decorate", object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable != null || preLayout.getBoolean(param.args[3])) return
                val list = param.args[2] as ViewGroup
                val anchor = focusAnchors[list] ?: return
                val viewport = anchor.viewport ?: return
                val index = position(param.args[1] as View)
                val insets = param.args[0] as Rect
                if (index == 0) insets.top = viewport.leadingSpace(list)
                if (index >= 0 && index == anchor.count - 1) {
                    insets.bottom = maxOf(insets.bottom, viewport.trailingSpace)
                }
            }
        })

        hook("focus", object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (Looper.myLooper() !== Looper.getMainLooper()) return
                val fragment = focusFragment.get(param.thisObject) ?: return
                val animator = fragmentAnimator.get(fragment) ?: return
                val seekFocus = confirmedLyricSeekFocus.get() === fragment
                if (!seekFocus && (forceFollow.getBoolean(fragment) || deferScroll.getBoolean(fragment))) {
                    alignments.remove(animator)
                    return
                }
                param.extras["seekFocus"] = seekFocus
                param.extras["previousFocus"] = focusStart.getInt(fragment)
                param.extras["previousFocusEnd"] = focusEnd.getInt(fragment)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val previous = param.extras["previousFocus"] as? Int ?: return
                if (param.throwable != null) return
                val fragment = focusFragment.get(param.thisObject) ?: return
                val animator = fragmentAnimator.get(fragment) ?: return
                val focus = focusStart.getInt(fragment)
                val seekFocus = param.extras["seekFocus"] == true
                if (focus == previous && !seekFocus) return
                alignments.remove(animator)
                if (focus < 0) return
                val layout = layoutManager.get(fragment) ?: return
                if (pendingPosition.getInt(layout) != focus) return
                val list = lyricList(fragment) ?: return
                if (!seekFocus && scrollState.invoke(list) != 0) return
                val lyrics = adapter.get(fragment) ?: return
                if (!isLyric(rowType.invoke(lyrics, focus) as Int)) return
                val previousEnd = param.extras["previousFocusEnd"] as Int
                val currentEnd = focusEnd.getInt(fragment)
                val singleGroup = !seekFocus && previousEnd <= previous && currentEnd == focus
                val hasBackground = hasVisibleBackground(list, previous..previousEnd, focus..currentEnd)
                alignments[animator] = Alignment(WeakReference(layout), WeakReference(list),
                    WeakReference(lyrics), focus, interval(lyrics, focus), singleGroup, hasBackground).apply {
                    awaitingSeekMoves = seekFocus
                }
            }
        })

        hook("runPendingMoves", object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val owner = param.thisObject ?: return
                val alignment = alignments[owner]?.takeIf { it.awaitingSeekMoves } ?: return
                alignment.awaitingSeekMoves = false
                val removals = pendingRemovals.get(owner) as List<*>
                val interludes = removals.filter { holderType.getInt(it) == instrumentalRowType }
                // The native movement batch otherwise waits for the one-second instrumental outro.
                interludes.forEach { endHolder.invoke(owner, it) }
                if (Log.isLoggable(LyricHighlightProbe.TAG, Log.DEBUG)) {
                    Log.d(LyricHighlightProbe.TAG, "seek focus-moves row=${alignment.focus} ended-interludes=${interludes.size}")
                }
            }
        })

        hook("move", object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val holder = param.args[0] ?: return
                val running = runningMoves.remove(holder) ?: return
                val alignment = alignments[param.thisObject] ?: return
                val row = reflows[alignment.list.get()]?.takeIf { it.alignment === alignment }?.rows?.get(holder)
                if (alignment.staggerEnabled || alignment.hasBackground || row != null) {
                    val previous = running.snapshot()
                    param.extras["previousMove"] = previous
                    if (row != null && row.position == previous?.position) row.interrupted = previous
                }
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val holder = param.args[0] ?: return
                queuedMoves.remove(holder)
                val owner = param.thisObject ?: return
                val alignment = alignments[owner] ?: return
                if (param.result != true || param.args[1] != param.args[3]) return
                val type = holderType.getInt(holder)
                if (!isMovingRow(type)) return
                val align = alignment.layout.get()?.let { pendingPosition.getInt(it) == alignment.focus } == true
                val position = position(holderView.get(holder) as View)
                val reflow = reflows[alignment.list.get()]?.takeIf { it.alignment === alignment }
                    ?.rows?.get(holder)?.position == position
                if (!align && !reflow) return
                if (align) {
                    val shift = (param.args[4] as Int) - (param.args[2] as Int)
                    if (isLyric(type)) alignment.recordShift(shift)
                    if (shift == 0 && !reflow) return
                    if (alignment.staggerEnabled && alignment.delays == null) alignment.delays = stagger(alignment)
                }
                val previous = (param.extras["previousMove"] as? MoveSnapshot)?.takeIf { it.position == position }
                queuedMoves[holder] = PendingMove(owner, alignment, position, previous, reflow && !align)
            }
        })

        hook("moveStart", object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (queuedMoves.isEmpty()) return
                val listener = param.thisObject ?: return
                val holder = moveHolder.get(listener) ?: return
                val move = queuedMoves.remove(holder) ?: return
                val deltaY = moveDeltaY.getInt(listener)
                if (moveDeltaX.getInt(listener) != 0 || deltaY == 0) return
                val animation = param.args[0] as? ValueAnimator ?: return
                val duration = animation.duration
                if (duration <= 0 || !ValueAnimator.areAnimatorsEnabled()) return
                val list = move.alignment.list.get() ?: return
                val view = holderView.get(holder) as View
                val spring = move.alignment.spring
                if (move.position < 0 || view.parent !== list || position(view) != move.position) return
                if (!move.alignment.staggerEnabled && !move.alignment.hasBackground && !move.reflow) {
                    animation.interpolator = spring.bounded(duration)
                    return
                }
                val delay = if (move.reflow || !move.alignment.staggerEnabled) 0
                    else move.alignment.delays?.get(move.position) ?: 0
                val hold = (delay - animation.startDelay).coerceAtLeast(0L) / 1000.0
                val running = RunningMove(move.owner, animation, view, list, move.position, spring, hold,
                    move.previous, -deltaY.toDouble())
                runningMoves[holder] = running
                animation.interpolator = running
            }
        })

        for ((role, field) in listOf("backgroundExpand" to "expandHolder", "backgroundCollapse" to "collapseHolder")) {
            val updateHolder = members.field(field)
            hook(role, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable == null && (alignments.isNotEmpty() || focusAnchors.isNotEmpty())) {
                        captureReflow(updateHolder.get(param.thisObject))
                    }
                }
            })
        }
        hook("layout", object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (reflows.isEmpty()) return
                val list = param.thisObject as ViewGroup
                val reflow = reflows.remove(list) ?: return
                if (param.throwable == null) applyReflow(list, reflow)
            }
        })

        hook("moveCancel", object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (runningMoves.isEmpty()) return
                val holder = moveHolder.get(param.thisObject) ?: return
                val move = runningMoves[holder] ?: return
                if (move.animation?.get() === param.args[0]) runningMoves.remove(holder)
            }
        })

        hook("moveEnd", object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (runningMoves.isEmpty()) return
                val holder = moveHolder.get(param.thisObject) ?: return
                val move = runningMoves[holder] ?: return
                if (move.animation?.get() !== param.args[0]) return
                if (param.throwable == null && position(move.view) == move.position && move.beginTail()
                ) {
                    scheduleTails()
                } else {
                    move.clearOffset()
                    runningMoves.remove(holder)
                }
            }
        })

        hook("endHolder", object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val holder = param.args[0] ?: return
                queuedMoves.remove(holder)
                runningMoves.remove(holder)?.clearTail()
            }
        })

        hook("endAll", object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val owner = param.thisObject
                alignments.remove(owner)?.list?.get()?.let { reflows.remove(it) }
                queuedMoves.entries.removeAll { it.value.owner === owner }
                runningMoves.entries.removeAll {
                    val move = it.value
                    (move.owner === owner).also { matches -> if (matches) move.clearTail() }
                }
            }
        })
    }

    private fun lyricList(fragment: Any): ViewGroup? = binding.get(fragment)?.let { recycler.get(it) as? ViewGroup }

    private fun prepareFocusLayout(list: ViewGroup, layout: Any, anchor: FocusAnchor, state: Any): FocusLayout? {
        val fragment = anchor.fragment.get() ?: return null
        val lyrics = adapter.get(fragment) ?: return null
        val pending = pendingPosition.getInt(layout)
        val requested = pending >= 0
        val following = !forceFollow.getBoolean(fragment) && !deferScroll.getBoolean(fragment) &&
            scrollState.invoke(list) == 0
        val index = if (requested) pending else focusStart.getInt(fragment)
        if (!requested && (!following || index != anchor.index || anchor.adapter?.get() !== lyrics)) return null
        val count = itemCount.invoke(state) as Int
        if (index !in 0 until count || !isLyric(rowType.invoke(lyrics, index) as Int)) {
            anchor.index = -1
            return null
        }
        val adapterChanged = anchor.adapter?.get() !== lyrics
        if (requested) {
            anchor.adapter = WeakReference(lyrics)
            anchor.index = index
        }

        val viewport = focusViewport(list, fragment, layoutHeight.getInt(layout), anchor.viewport) ?: return null
        val edgesChanged = viewport != anchor.viewport || count != anchor.count || adapterChanged
        val edgeRefresh = anchor.edgeRefresh
        anchor.edgeRefresh = false
        anchor.viewport = viewport
        anchor.count = count
        if (edgesChanged) {
            // Edge offsets may be cached on attached holders. Invalidate outside RecyclerView's layout pass.
            list.post {
                if (list.isAttachedToWindow && focusAnchors[list] === anchor && anchor.viewport == viewport &&
                    anchor.count == count && anchor.adapter?.get() === lyrics) {
                    anchor.edgeRefresh = true
                    invalidateDecorations.invoke(list)
                }
            }
        }
        if (requested) {
            val measured = if (viewport.centered) (findRow.invoke(layout, index) as? View)?.height ?: 0 else 0
            val leading = if (index == 0) viewport.leadingSpace(list) else 0
            pendingOffset.setInt(layout, viewport.rowTop(measured) - list.paddingTop - leading)
        } else if ((edgesChanged || edgeRefresh || viewport.centered) && !reflows.containsKey(list) && ValueAnimator.areAnimatorsEnabled()) {
            val owner = fragmentAnimator.get(fragment) ?: return null
            val alignment = reflowAlignment(owner, layout, list, lyrics, index)
            recordReflow(list, owner, alignment)
        }
        val realign = requested || edgesChanged || edgeRefresh || reflows.containsKey(list)
        return if (realign || viewport.centered) FocusLayout(anchor, viewport, lyrics, index, realign) else null
    }

    private fun placeMeasuredFocus(layout: Any, placement: FocusLayout, recycler: Any, state: Any) {
        val view = findRow.invoke(layout, placement.index) as? View ?: return
        val anchor = placement.anchor
        val resized = placement.viewport.centered && view.height != anchor.groupHeight
        val delta = view.top - placement.viewport.rowTop(view.height)
        if (delta != 0 && (placement.realign || resized)) {
            // Move the native layout before RecyclerView records the new holder positions for ItemAnimator.
            val scrolled = scrollWithinLayout.invoke(layout, delta, recycler, state) as Int
            val remaining = delta - scrolled
            if (placement.viewport.centered && remaining > 0) {
                val tail = findRow.invoke(layout, anchor.count - 1) as? View
                if (tail != null) {
                    val list = layoutRecycler.get(layout) as ViewGroup
                    val insets = itemDecorInsets.invoke(list, tail) as Rect
                    // LinearLayoutManager reads these live insets when computing its scroll limit.
                    insets.bottom = maxOf(insets.bottom + remaining, placement.viewport.trailingSpace)
                    scrollWithinLayout.invoke(layout, remaining, recycler, state)
                }
            }
        }
        anchor.adapter = WeakReference(placement.adapter)
        anchor.index = placement.index
        anchor.groupHeight = view.height
    }

    private fun focusViewport(list: ViewGroup, fragment: Any, height: Int, previous: FocusViewport?): FocusViewport? {
        val top = list.paddingTop
        val bottom = height - list.paddingBottom
        if (height <= 0 || bottom <= top) return null
        val pane = FragmentTabletDualPaneCoordinator.lyricPane(list)
        if (pane != null) {
            val cover = pane.lyricAnchorArtwork()
                ?: return previous?.takeIf { it.centered && it.y in top..bottom }?.copy(bottom = bottom)
            val center = localY(list, cover, cover.height * 0.5f) ?: return null
            return if (center in top.toFloat()..bottom.toFloat()) FocusViewport(center.roundToInt(), bottom, true) else null
        }
        val footer = controls.invoke(fragment) as? View
        val footerTop = footer?.takeIf { it.isShown && it.height > 0 }?.let { localY(list, it, 0f)?.roundToInt() }
        val contentBottom = footerTop?.takeIf { it in (top + 1) until bottom } ?: bottom
        return FocusViewport(top + ((contentBottom - top) * 0.10f).roundToInt(), bottom, false)
    }

    private fun localY(list: ViewGroup, view: View, y: Float): Float? {
        if (Build.VERSION.SDK_INT < 29) {
            view.getLocationInWindow(windowLocation)
            val sourceY = windowLocation[1]
            list.getLocationInWindow(windowLocation)
            return sourceY - windowLocation[1] + y * view.scaleY
        }
        sourceMatrix.reset()
        listMatrix.reset()
        view.transformMatrixToGlobal(sourceMatrix)
        list.transformMatrixToGlobal(listMatrix)
        if (!listMatrix.invert(inverseMatrix)) return null
        point[0] = view.width * 0.5f
        point[1] = y
        sourceMatrix.mapPoints(point)
        inverseMatrix.mapPoints(point)
        return point[1]
    }

    private fun hasVisibleBackground(list: ViewGroup, previous: IntRange, current: IntRange): Boolean {
        for (index in 0 until list.childCount) {
            val view = list.getChildAt(index)
            val position = position(view)
            if (position !in previous && position !in current) continue
            val holder = rowHolder.invoke(null, view)
            if (backgroundHeight.declaringClass.isInstance(holder) && backgroundHeight.getInt(holder) > 0) return true
        }
        return false
    }

    private fun captureReflow(holder: Any) {
        val item = holderView.get(holder) as View
        val list = item.parent as? ViewGroup ?: return
        if (reflows.containsKey(list) || !list.isAttachedToWindow) return
        val anchor = focusAnchors[list] ?: return
        val fragment = anchor.fragment.get() ?: return
        val layout = layoutManager.get(fragment) ?: return
        val lyricAdapter = adapter.get(fragment) ?: return
        val focus = focusStart.getInt(fragment)
        val owner = fragmentAnimator.get(fragment) ?: return
        val alignment = alignments[owner]?.takeIf { it.focus == focus && it.adapter.get() === lyricAdapter }
        if (alignment == null && (focus < 0 || anchor.index != focus || anchor.adapter?.get() !== lyricAdapter)) return
        val pending = pendingPosition.getInt(layout)
        if (forceFollow.getBoolean(fragment) || deferScroll.getBoolean(fragment) ||
            (pending >= 0 && pending != focus) ||
            scrollState.invoke(list) != 0 || !ValueAnimator.areAnimatorsEnabled()) return
        val binding = karaokeBinding.get(holder)
        if (!backgroundView.declaringClass.isInstance(binding)) return
        val background = backgroundView.get(binding) as View
        // setLayoutParams schedules traversal. A second backing vocal in the same frame shares these old coordinates.
        if (background.layoutParams.height == background.height) return
        recordReflow(list, owner, alignment ?: reflowAlignment(owner, layout, list, lyricAdapter, focus))
    }

    private fun reflowAlignment(owner: Any, layout: Any, list: ViewGroup, lyrics: Any, focus: Int): Alignment {
        val existing = alignments[owner]
        if (existing != null && existing.focus == focus && existing.adapter.get() === lyrics) return existing
        return Alignment(WeakReference(layout), WeakReference(list), WeakReference(lyrics),
            focus, interval(lyrics, focus), singleGroup = false, hasBackground = false).also { alignments[owner] = it }
    }

    private fun recordReflow(list: ViewGroup, owner: Any, alignment: Alignment) {
        val reflow = Reflow(WeakReference(owner), alignment)
        for (index in 0 until list.childCount) {
            val view = list.getChildAt(index)
            if (view.visibility != View.VISIBLE || view.y + view.height <= 0 || view.y >= list.height) continue
            val row = rowHolder.invoke(null, view) ?: continue
            if (!isMovingRow(holderType.getInt(row))) continue
            val position = position(view)
            if (position >= 0) reflow.rows[row] = ReflowRow(position, view.top)
        }
        reflows[list] = reflow
    }

    private fun applyReflow(list: ViewGroup, reflow: Reflow) {
        val owner = reflow.owner.get() ?: return
        if (alignments[owner] !== reflow.alignment || scrollState.invoke(list) != 0) return
        val nativeMoves = nativeMovingRows.get(owner) as List<*>
        val now = AnimationUtils.currentAnimationTimeMillis()
        for ((holder, row) in reflow.rows) {
            val view = holderView.get(holder) as View
            if (view.parent !== list || view.visibility != View.VISIBLE || position(view) != row.position ||
                queuedMoves.containsKey(holder)) continue
            val running = runningMoves[holder]
            if (running != null && running.position == row.position) {
                running.rebase(now)
                continue
            }
            if (view.translationY != 0f || holder in nativeMoves) continue
            val previous = row.interrupted
            val offset = row.top - view.top + (previous?.offset ?: 0.0)
            if (offset == 0.0 && (previous == null || previous.velocity == 0.0)) continue
            runningMoves[holder] = RunningMove(owner, null, view, list, row.position, reflow.alignment.spring, 0.0,
                previous, offset).also { it.startTail(now) }
            scheduleTails()
        }
    }

    private fun scheduleTails() {
        if (!tailScheduled) {
            tailScheduled = true
            Choreographer.getInstance().postFrameCallback(tailFrame)
        }
    }

    private fun updateTails() {
        tailScheduled = false
        val frameTime = AnimationUtils.currentAnimationTimeMillis()
        val moves = runningMoves.values.iterator()
        while (moves.hasNext()) {
            val move = moves.next()
            if (!move.inTail) continue
            if (move.view.parent === move.list && position(move.view) == move.position && move.updateTail(frameTime)) {
                scheduleTails()
            } else {
                move.clearTail()
                moves.remove()
            }
        }
    }

    private fun isLyric(type: Int): Boolean = type == lineRowType || type == wordRowType

    private fun isMovingRow(type: Int): Boolean = isLyric(type) || type == creditsRowType

    private fun position(view: View): Int = rowPosition.invoke(null, view) as Int

    private fun stagger(alignment: Alignment): SparseIntArray {
        val delays = SparseIntArray()
        val list = alignment.list.get() ?: return delays
        val adapter = alignment.adapter.get() ?: return delays
        val positions = IntArray(list.childCount)
        var count = 0
        var credits = -1
        for (index in 0 until list.childCount) {
            val child = list.getChildAt(index)
            if (child.bottom < 0 || child.visibility != View.VISIBLE) continue
            val position = position(child)
            if (position < 0) continue
            val type = rowType.invoke(adapter, position) as Int
            if (isLyric(type)) positions[count++] = position
            if (type == creditsRowType) credits = position
        }
        Arrays.sort(positions, 0, count)
        var delay = 0.0
        var step = 50.0
        var previous = -1
        for (index in 0 until count) {
            val position = positions[index]
            if (position == previous) continue
            delays.append(position, delay.roundToInt())
            delay += step
            if (position >= alignment.focus) step /= 1.05
            previous = position
        }
        // Credits share the preceding lyric's delay without adding a stagger step.
        if (previous >= 0 && credits > previous) delays.append(credits, delays.get(previous))
        return delays
    }

    private fun interval(adapter: Any, focus: Int): Long? {
        val index = mapPosition.invoke(adapter, focus, true) as Int
        if (index <= 0) return null
        val document = reader.invoke(adapter) ?: return null
        fun startAt(index: Int): Int? {
            val pointer = readLine.invoke(document, index) ?: return null
            val line = lineGet.invoke(pointer) ?: return null
            return lineBegin.invoke(line) as Int
        }
        val start = startAt(index) ?: return null
        val previous = startAt(index - 1) ?: return null
        return start.toLong() - previous
    }

    private data class PendingMove(val owner: Any, val alignment: Alignment, val position: Int,
        val previous: MoveSnapshot?, val reflow: Boolean)

    private class FocusAnchor(val fragment: WeakReference<Any>) {
        var adapter: WeakReference<Any>? = null
        var viewport: FocusViewport? = null
        var index = -1
        var groupHeight = 0
        var count = 0
        var edgeRefresh = false
    }

    private data class FocusViewport(val y: Int, val bottom: Int, val centered: Boolean) {
        fun rowTop(height: Int): Int = if (centered) (y - height * 0.5f).roundToInt() else y
        fun leadingSpace(list: View): Int = (y - list.paddingTop).coerceAtLeast(0)
        val trailingSpace: Int get() = (bottom - y).coerceAtLeast(0)
    }

    private data class FocusLayout(val anchor: FocusAnchor, val viewport: FocusViewport, val adapter: Any,
        val index: Int, val realign: Boolean)

    private class Reflow(val owner: WeakReference<Any>, val alignment: Alignment) {
        val rows = WeakHashMap<Any, ReflowRow>()
    }

    private class ReflowRow(val position: Int, val top: Int) {
        var interrupted: MoveSnapshot? = null
    }

    private class Alignment(
        val layout: WeakReference<Any>,
        val list: WeakReference<ViewGroup>,
        val adapter: WeakReference<Any>,
        val focus: Int,
        interval: Long?,
        singleGroup: Boolean,
        val hasBackground: Boolean,
    ) {
        private var layoutShift: Int? = null
        var staggerEnabled = singleGroup
            private set
        var delays: SparseIntArray? = null
        var awaitingSeekMoves = false
        val spring = LyricSpring(interval)

        fun recordShift(shift: Int) {
            val previous = layoutShift
            // Reflow of a group's height shifts rows by different amounts. Keep the native phasing there.
            if (previous != null && shift != previous) staggerEnabled = false
            layoutShift = shift
        }

    }
}

private const val SAMPLE_STEPS = 128

private class RunningMove(
    val owner: Any,
    animation: ValueAnimator?,
    val view: View,
    val list: ViewGroup,
    val position: Int,
    private val spring: LyricSpring,
    hold: Double,
    previous: MoveSnapshot?,
    private val from: Double,
) : TimeInterpolator {
    val animation = animation?.let { WeakReference(it) }
    private val duration = (animation?.duration ?: 0L) / 1000.0
    private var top = view.top
    private var height = view.height
    private val waiting = previous?.let { old ->
        spring.trajectory(from, from + old.target - old.offset, old.velocity)
    }
    private var moving = spring.trajectory(waiting?.position(hold) ?: from, 0.0, waiting?.velocity(hold) ?: 0.0)
    private var moveStart = hold
    private var time = 0.0
    private var lastFrameTime = Long.MIN_VALUE
    private var scale = if (Build.VERSION.SDK_INT >= 33) ValueAnimator.getDurationScale() else 1f
    private var lastOffset = from.toFloat()
    var inTail = false
        private set

    override fun getInterpolation(input: Float): Float {
        val frameTime = AnimationUtils.currentAnimationTimeMillis()
        if (input < 1f) {
            val elapsed = input * duration
            if (Build.VERSION.SDK_INT < 33 && lastFrameTime != Long.MIN_VALUE && frameTime > lastFrameTime && elapsed > time) {
                scale = ((frameTime - lastFrameTime) / (1000.0 * (elapsed - time))).toFloat()
            }
            time = elapsed
            lastFrameTime = frameTime
        } else {
            // The final native fraction is clamped. Keep the elapsed part of that frame for the spring.
            advanceFrame(frameTime)
            time = time.coerceAtLeast(duration)
        }
        val progress = (1.0 - offset(time) / from).toFloat()
        lastOffset = from.toFloat() - progress * from.toFloat()
        return progress
    }

    fun snapshot(): MoveSnapshot? {
        // The new layout has already placed the row. The old translation is still on the view.
        if (view.parent !== list || !sameOffset()) return null
        if (time >= moveStart) return MoveSnapshot(position, view.translationY.toDouble(), moving.velocity(time - moveStart), 0.0)
        val active = waiting ?: return MoveSnapshot(position, from, 0.0, from)
        return MoveSnapshot(position, view.translationY.toDouble(), active.velocity(time), active.target)
    }

    fun rebase(frameTime: Long) {
        val previous = snapshot() ?: return
        val delta = top - view.top
        top = view.top
        height = view.height
        if (delta == 0) return
        // The layout already moved the view. Preserve the drawn Y and its spring velocity before the next draw.
        if (inTail) advanceFrame(frameTime)
        val offset = previous.offset + delta
        moving = spring.trajectory(offset, 0.0, previous.velocity)
        moveStart = time
        writeOffset(offset.toFloat())
    }

    fun startTail(frameTime: Long) {
        inTail = true
        lastFrameTime = frameTime
        view.translationY = lastOffset
    }

    fun beginTail(): Boolean {
        if (!ownsOffset() || hasArrived(lastOffset.toDouble())) return false
        inTail = true
        lastOffset = view.translationY
        return true
    }

    fun updateTail(frameTime: Long): Boolean {
        if (!ownsOffset()) return false
        advanceFrame(frameTime)
        val exactOffset = offset(time)
        if (hasArrived(exactOffset)) return false
        writeOffset(exactOffset.toFloat())
        return true
    }

    private fun writeOffset(offset: Float) {
        if (view.translationY != offset) view.translationY = offset
        lastOffset = offset
    }

    private fun advanceFrame(frameTime: Long) {
        if (lastFrameTime != Long.MIN_VALUE && frameTime > lastFrameTime) {
            time += (frameTime - lastFrameTime) / (1000.0 * scale)
        }
        lastFrameTime = frameTime
    }

    fun clearTail() {
        if (inTail) clearOffset()
    }

    fun clearOffset() {
        if (sameOffset()) view.translationY = 0f
    }

    private fun ownsOffset(): Boolean = view.isAttachedToWindow && view.parent === list &&
        view.visibility == View.VISIBLE && view.top == top && view.height == height && sameOffset()

    private fun sameOffset(): Boolean = abs(view.translationY - lastOffset) < 0.05f

    private fun hasArrived(offset: Double): Boolean = time >= moveStart && moving.arrived(time - moveStart, offset)

    private fun offset(time: Double): Double =
        if (time < moveStart) waiting?.position(time) ?: from else moving.position(time - moveStart)
}

private data class MoveSnapshot(val position: Int, val offset: Double, val velocity: Double, val target: Double)

private class LyricSpring(interval: Long?) {
    private val rate: Double
    private val frequency: Double
    private val stiffnessOverMass: Double
    private var boundedDuration = 0L
    private var boundedCurve: TimeInterpolator? = null

    init {
        val mass = 0.9
        val stiffness = if (interval == null) 90.0 else {
            val ratio = 1.0 - (interval.coerceIn(100L, 800L) - 100) / 700.0
            170.0 + 50.0 * ratio.pow(0.2)
        }
        val damping = if (interval == null) 15.0 else sqrt(stiffness) * 2.2
        stiffnessOverMass = stiffness / mass
        val criticalRate = sqrt(stiffnessOverMass)
        val decay = damping / (2 * mass)
        frequency = sqrt((stiffnessOverMass - decay * decay).coerceAtLeast(0.0))
        rate = if (frequency == 0.0) criticalRate else decay
    }

    fun trajectory(from: Double, to: Double, velocity: Double) =
        SpringTrajectory(from, to, velocity, rate, frequency, stiffnessOverMass)

    fun bounded(duration: Long): TimeInterpolator {
        val cached = boundedCurve
        if (cached != null && boundedDuration == duration) return cached
        val path = trajectory(0.0, 1.0, 0.0)
        val end = path.position(duration / 1000.0)
        val samples = FloatArray(SAMPLE_STEPS + 1) { index ->
            val fraction = index.toDouble() / SAMPLE_STEPS
            val progress = path.position(duration * fraction / 1000.0) / end
            // Reflows still use the host's deadline. Bring their endpoint velocity to zero within it.
            val settle = ((fraction - 0.8) / 0.2).coerceIn(0.0, 1.0)
            val blend = settle * settle * (3.0 - 2.0 * settle)
            (progress + (1.0 - progress) * blend).toFloat()
        }
        return TimeInterpolator { fraction ->
            val x = fraction * SAMPLE_STEPS
            val index = x.toInt().coerceIn(0, SAMPLE_STEPS - 1)
            samples[index] + (samples[index + 1] - samples[index]) * (x - index)
        }.also {
            boundedDuration = duration
            boundedCurve = it
        }
    }
}

internal class SpringTrajectory(
    from: Double,
    val target: Double,
    velocity: Double,
    private val rate: Double,
    private val frequency: Double,
    private val stiffnessOverMass: Double,
) {
    private val distance = from - target
    private val slope = velocity + rate * distance

    fun position(time: Double): Double = target + exp(-rate * time) * shape(time)

    fun velocity(time: Double): Double {
        val derivative = if (frequency == 0.0) slope else {
            slope * cos(frequency * time) - distance * frequency * sin(frequency * time)
        }
        return exp(-rate * time) * (derivative - rate * shape(time))
    }

    fun arrived(time: Double, position: Double): Boolean {
        val distance = position - target
        if (abs(distance) >= 0.01) return false
        val velocity = velocity(time)
        return abs(velocity) < 0.01 && abs(-stiffnessOverMass * distance - 2 * rate * velocity) < 0.01
    }

    private fun shape(time: Double): Double = if (frequency == 0.0) distance + slope * time else {
        distance * cos(frequency * time) + slope * sin(frequency * time) / frequency
    }
}
