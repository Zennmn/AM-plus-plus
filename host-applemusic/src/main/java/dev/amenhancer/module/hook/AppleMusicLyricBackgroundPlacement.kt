package dev.amenhancer.module.hook

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.os.Build
import android.os.Looper
import android.util.FloatProperty
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import io.github.proify.lyricon.amprovider.xposed.internal.WeakIdentityMap
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.sqrt

internal fun installLyricBackgroundPlacement(profile: AppleMusicHostProfile, loader: ClassLoader): TargetCapabilityInstall {
    val names = profile.document.optJSONObject("lyricBackgroundPlacement")
        ?: return TargetCapabilityInstall.Unsupported("Background vocal placement has no verified host contract")
    val scope = HookRegistrationScope()
    return try {
        check(names.getInt("contractVersion") == 3)
        val placement = LyricBackgroundPlacement(FragmentProfileMembers(loader, names, "lyricBackgroundPlacement",
            FragmentMemberRequirements(
                methods = setOf("bind", "mapPosition", "reader", "readLine", "lineGet", "mainWords", "backgroundWords",
                    "vectorSize", "vectorGet", "wordGet", "wordBegin", "plainBind", "karaokeMotion", "plainMotion",
                    "karaokeScaleBinding"),
                fields = setOf("holderBinding", "holderView", "mainView", "backgroundView", "backgroundHeight",
                    "topToTop", "topToBottom", "bottomToTop", "bottomToBottom", "karaokeScale", "plainScale",
                    "karaokeReader", "karaokeActiveRows", "karaokeIn", "karaokeOut", "plainIn", "plainOut"),
                constructors = setOf("karaokeAdapter", "plainAdapter"),
            )))
        placement.install(scope)
        scope.activate()
        TargetCapabilityInstall.Active("Lyric line scale and early background vocal placement")
    } catch (error: Throwable) {
        scope.close()
        ModernXposedRuntime.log("Background vocal placement unavailable", error)
        TargetCapabilityInstall.Degraded("Background vocal placement: ${error.message ?: error.javaClass.simpleName}")
    }
}

private class LyricBackgroundPlacement(private val members: FragmentProfileMembers) {
    private class BoundRow(adapter: Any, document: Any?, val position: Int) {
        private val adapter = WeakReference(adapter)
        private val document = WeakReference(document)

        fun matches(adapter: Any, document: Any?, position: Int) =
            this.adapter.get() === adapter && this.document.get() === document && this.position == position
    }

    private val bind = members.method("bind")
    private val mapPosition = members.method("mapPosition")
    private val reader = members.method("reader")
    private val readLine = members.method("readLine")
    private val lineGet = members.method("lineGet")
    private val mainWords = members.method("mainWords")
    private val backgroundWords = members.method("backgroundWords")
    private val vectorSize = members.method("vectorSize")
    private val vectorGet = members.method("vectorGet")
    private val wordGet = members.method("wordGet")
    private val wordBegin = members.method("wordBegin")
    private val holderBinding = members.field("holderBinding")
    private val holderView = members.field("holderView")
    private val mainView = members.field("mainView")
    private val backgroundView = members.field("backgroundView")
    private val backgroundHeight = members.field("backgroundHeight")
    private val karaokeReader = members.field("karaokeReader")
    private val karaokeActiveRows = members.field("karaokeActiveRows")
    private val topToTop = members.field("topToTop")
    private val topToBottom = members.field("topToBottom")
    private val bottomToTop = members.field("bottomToTop")
    private val bottomToBottom = members.field("bottomToBottom")
    private val slides = WeakHashMap<View, BackgroundSlide>()
    private val boundRows = WeakIdentityMap<View, BoundRow>()
    private val lineScale = LyricLineScaleMotion()
    private val nativeMotionActive = ThreadLocal<Boolean>()
    private val karaokeScaleListeners = listOf(members.field("karaokeIn"), members.field("karaokeOut"))
        .associateBy { it.declaringClass }
    private val plainScaleListeners = mapOf(
        members.field("plainIn").declaringClass to true, members.field("plainOut").declaringClass to false,
    )

    fun install(scope: HookRegistrationScope) {
        // The two native builders call the framework start wrapper directly.
        val module = checkNotNull(ModernXposedRuntime.activeModule())
        check(module.deoptimize(members.method("karaokeMotion")) && module.deoptimize(members.method("plainMotion")))
        for (kind in listOf("karaokeMotion", "plainMotion")) {
            check(ModernXposedRuntime.hookMethod(members.method(kind), object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (Looper.myLooper() !== Looper.getMainLooper()) return
                    param.extras["previousNativeMotion"] = nativeMotionActive.get()
                    nativeMotionActive.set(true)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    if (Looper.myLooper() !== Looper.getMainLooper()) return
                    if (param.extras.remove("previousNativeMotion") == true) nativeMotionActive.set(true)
                    else nativeMotionActive.remove()
                    if (kind != "karaokeMotion" || param.throwable != null) return
                    val adapter = param.thisObject ?: return
                    val main = mainView.get(holderBinding.get(param.args[0])) as View
                    val row = boundRows[main] ?: return
                    val index = param.args[1] as Int
                    if (row.matches(adapter, karaokeReader.get(adapter), index)) {
                        lineScale.retarget(main, karaokeScaleTarget(adapter, index))
                    }
                }
            }, scope))
        }
        for (kind in listOf("karaoke", "plain")) {
            val scale = members.field("${kind}Scale")
            check(ModernXposedRuntime.hookMethod(members.constructor("${kind}Adapter"), object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable == null) scale.setFloat(param.thisObject, 0.97f)
                }
            }, scope))
        }
        check(ModernXposedRuntime.hookMethod(AnimatorSet::class.java.getDeclaredMethod("start"), object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (nativeMotionActive.get() != true || Looper.myLooper() !== Looper.getMainLooper()) return
                val animator = param.thisObject as AnimatorSet
                for (listener in animator.listeners.orEmpty()) {
                    val karaokeHolder = karaokeScaleListeners[listener.javaClass]
                    if (karaokeHolder != null) {
                        val main = mainView.get(holderBinding.get(karaokeHolder.get(listener))) as View
                        lineScale.adopt(animator, target = null, main = main)
                        return
                    }
                    val scaleUp = plainScaleListeners[listener.javaClass] ?: continue
                    lineScale.adopt(animator, if (scaleUp) 100.0 else 97.0)
                    return
                }
            }
        }, scope))
        check(ModernXposedRuntime.hookMethod(members.method("karaokeScaleBinding"), object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (Looper.myLooper() !== Looper.getMainLooper()) return
                val main = mainView.get(param.thisObject) as View
                if (boundRows[main] == null) return
                param.extras["lineScale"] = floatArrayOf(main.scaleX, main.scaleY)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val scale = param.extras.remove("lineScale") as? FloatArray ?: return
                // Consume the generated binding's dirty flags without keeping its scale endpoints.
                val main = mainView.get(param.thisObject) as View
                if (main.scaleX != scale[0]) main.scaleX = scale[0]
                if (main.scaleY != scale[1]) main.scaleY = scale[1]
            }
        }, scope))
        check(ModernXposedRuntime.hookMethod(members.method("plainBind"), object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val adapter = param.thisObject ?: return
                val holder = param.args[0] ?: return
                val root = holderView.get(holder) as View
                if (rememberRow(root, adapter, reader.invoke(adapter), param.args[1] as Int)) lineScale.release(root)
            }
        }, scope))
        check(ModernXposedRuntime.hookMethod(bind, object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable != null) return
                val adapter = param.thisObject ?: return
                val holder = param.args[0] ?: return
                val binding = holderBinding.get(holder) ?: return
                if (!backgroundView.declaringClass.isInstance(binding)) return
                val background = backgroundView.get(binding) as View
                val main = mainView.get(binding) as View
                val document = karaokeReader.get(adapter)
                val index = mapPosition.invoke(adapter, param.args[1], true) as Int
                if (document != null && index >= 0) {
                    val target = karaokeScaleTarget(adapter, index)
                    if (rememberRow(main, adapter, document, index)) lineScale.reset(main, target)
                    else lineScale.retarget(main, target)
                } else {
                    boundRows.remove(main)
                    lineScale.release(main)
                }
                val height = backgroundHeight.getInt(holder)
                val front = height > 0 && background.visibility == View.VISIBLE && runCatching {
                    document != null && index >= 0 && backgroundBeginsFirst(document, index)
                }.onFailure {
                    ModernXposedRuntime.log("Could not read lyric start times for background placement", it)
                }.getOrDefault(false)
                layout(main, background, front, height)
            }
        }, scope))
    }

    private fun rememberRow(view: View, adapter: Any, document: Any?, position: Int): Boolean {
        if (boundRows[view]?.matches(adapter, document, position) == true) return false
        boundRows[view] = BoundRow(adapter, document, position)
        return true
    }

    private fun karaokeScaleTarget(adapter: Any, index: Int): Double =
        if (index in (karaokeActiveRows.get(adapter) as Set<*>)) 100.0 else 97.0

    private fun backgroundBeginsFirst(document: Any, index: Int): Boolean {
        val pointer = readLine.invoke(document, index) ?: return false
        val line = lineGet.invoke(pointer) ?: return false
        val background = firstWordBegin(backgroundWords.invoke(line, false)) ?: return false
        val main = firstWordBegin(mainWords.invoke(line)) ?: return false
        // AMLL compares the original first words because the containing groups may share a start time.
        return background < main
    }

    private fun firstWordBegin(vector: Any?): Int? {
        if (vector == null || (vectorSize.invoke(vector) as Long) == 0L) return null
        val pointer = vectorGet.invoke(vector, 0L) ?: return null
        val word = wordGet.invoke(pointer) ?: return null
        return (wordBegin.invoke(word) as Int).takeIf { it >= 0 }
    }

    private fun layout(main: View, background: View, front: Boolean, height: Int) {
        val previous = slides[background]
        if (front) {
            val slide = previous ?: run {
                if (!placeAbove(background, main, drawLast = main)) return
                BackgroundSlide(background).also {
                    it.moveSpacingBelow(background, main)
                    slides[background] = it
                    background.addOnLayoutChangeListener(it)
                }
            }
            slide.fullHeight = height
            val requestedHeight = background.layoutParams.height
            slide.update(background, if (requestedHeight >= 0) requestedHeight else height)
        } else if (previous != null) {
            placeAbove(main, background, drawLast = background)
            background.removeOnLayoutChangeListener(previous)
            previous.restore(background)
            slides.remove(background)
        }
    }

    private fun placeAbove(top: View, bottom: View, drawLast: View): Boolean {
        val parent = top.parent as? ViewGroup ?: return false
        if (bottom.parent !== parent || top.id == View.NO_ID || bottom.id == View.NO_ID) return false
        val upper = top.layoutParams
        val lower = bottom.layoutParams
        val constraintParams = topToTop.declaringClass
        if (!constraintParams.isInstance(upper) || !constraintParams.isInstance(lower)) return false
        topToTop.setInt(upper, 0)
        topToBottom.setInt(upper, View.NO_ID)
        bottomToTop.setInt(upper, bottom.id)
        bottomToBottom.setInt(upper, View.NO_ID)
        topToTop.setInt(lower, View.NO_ID)
        topToBottom.setInt(lower, top.id)
        bottomToTop.setInt(lower, View.NO_ID)
        bottomToBottom.setInt(lower, 0)
        top.layoutParams = upper
        bottom.layoutParams = lower
        parent.bringChildToFront(drawLast)
        return true
    }
}

private class BackgroundSlide(background: View) : View.OnLayoutChangeListener {
    private val baseTranslation = background.translationY
    private val paddingTop = background.paddingTop
    private val paddingBottom = background.paddingBottom
    var fullHeight = 0

    fun moveSpacingBelow(background: View, main: View) {
        val nativeGap = main.paddingBottom + paddingTop
        val total = paddingTop + paddingBottom
        val below = (nativeGap - main.paddingTop).coerceIn(0, total)
        setVerticalPadding(background, total - below, below)
    }

    fun restore(background: View) {
        setVerticalPadding(background, paddingTop, paddingBottom)
        background.translationY = baseTranslation
    }

    private fun setVerticalPadding(view: View, top: Int, bottom: Int) {
        if (view.paddingTop == top && view.paddingBottom == bottom) return
        view.setPaddingRelative(view.paddingStart, top, view.paddingEnd, bottom)
    }

    fun update(view: View, visibleHeight: Int) {
        // Native height provides the reveal progress. The upper background travels from 80% of its height to zero.
        val translation = baseTranslation + (fullHeight - visibleHeight).coerceAtLeast(0) * 0.8f
        if (view.translationY != translation) view.translationY = translation
    }

    override fun onLayoutChange(view: View, left: Int, top: Int, right: Int, bottom: Int,
        oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int) {
        update(view, bottom - top)
    }
}

private val SCALE_PROPERTIES = setOf("scaleX", "scaleY")
private val TimingOnlyProperty = object : FloatProperty<View>("lyricMotionTiming") {
    override fun get(view: View) = 0f
    override fun setValue(view: View, value: Float) = Unit
}

private fun parkVisualProperties(animator: ObjectAnimator) {
    // Keep the host's AnimatorSet membership, delays and completion callbacks.
    animator.setProperty(TimingOnlyProperty)
    animator.setValues(PropertyValuesHolder.ofFloat(TimingOnlyProperty, 0f, 1f))
}

private class LyricLineScaleMotion {
    private val moves = WeakHashMap<View, ScaleMove>()
    private var frameScheduled = false
    private val frame = Choreographer.FrameCallback { update() }

    fun adopt(animator: AnimatorSet, target: Double?, main: View? = null) {
        for (child in animator.childAnimations) {
            if (child !is ObjectAnimator || child.values.size != 2 ||
                child.values.any { it.propertyName !in SCALE_PROPERTIES }
            ) continue
            val view = child.target as? View ?: continue
            if (main != null && view !== main) continue
            parkVisualProperties(child)
            if (target != null) retarget(view, target)
        }
    }

    fun release(root: View) {
        moves.entries.removeAll { (view, move) ->
            val rebinding = view === root || generateSequence(view.parent) { it.parent }.any { it === root }
            if (rebinding && view.scaleX == move.lastScale) setScale(view, move.spring.target)
            rebinding
        }
    }

    fun reset(view: View, target: Double) {
        moves.remove(view)
        setScale(view, target)
    }

    fun retarget(view: View, target: Double) {
        val old = moves[view]?.takeIf { it.lastScale == view.scaleX }
        if (old?.spring?.target == target) return
        val now = AnimationUtils.currentAnimationTimeMillis()
        val from = view.scaleX * 100.0
        val velocity = old?.let { it.spring.velocity(it.seconds(now)) } ?: 0.0
        if (!view.isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled() ||
            (view.scaleX == (target / 100.0).toFloat() && velocity == 0.0)
        ) {
            reset(view, target)
            return
        }
        // AMLL line scale uses mass 2, damping 25 and stiffness 100.
        val trajectory = SpringTrajectory(from, target, velocity, 6.25, sqrt(50.0 - 6.25 * 6.25), 50.0)
        val scale = if (Build.VERSION.SDK_INT >= 33) ValueAnimator.getDurationScale() else 1f
        moves[view] = ScaleMove(trajectory, now, scale, view.scaleX)
        schedule()
    }

    private fun update() {
        frameScheduled = false
        val now = AnimationUtils.currentAnimationTimeMillis()
        val iterator = moves.entries.iterator()
        while (iterator.hasNext()) {
            val (view, move) = iterator.next()
            if (view.scaleX != move.lastScale) {
                iterator.remove()
                continue
            }
            val time = move.seconds(now)
            val next = move.spring.position(time)
            if (!view.isAttachedToWindow || move.spring.arrived(time, next)) {
                setScale(view, move.spring.target)
                iterator.remove()
            } else {
                move.lastScale = setScale(view, next)
            }
        }
        if (moves.isNotEmpty()) schedule()
    }

    private fun setScale(view: View, percent: Double): Float {
        val scale = (percent / 100.0).toFloat()
        if (view.scaleX != scale) view.scaleX = scale
        if (view.scaleY != scale) view.scaleY = scale
        return scale
    }

    private fun schedule() {
        if (!frameScheduled) {
            frameScheduled = true
            Choreographer.getInstance().postFrameCallback(frame)
        }
    }

    private class ScaleMove(val spring: SpringTrajectory, private val start: Long, private val durationScale: Float,
        var lastScale: Float,
    ) {
        fun seconds(now: Long) = (now - start).coerceAtLeast(0L) / (1_000.0 * durationScale)
    }
}
