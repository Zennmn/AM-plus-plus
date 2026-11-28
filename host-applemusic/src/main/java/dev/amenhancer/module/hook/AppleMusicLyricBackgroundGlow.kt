package dev.amenhancer.module.hook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.TimeAnimator
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.res.Resources
import android.graphics.Rect
import android.os.Build
import android.os.Looper
import android.util.ArrayMap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.util.IdentityHashMap
import java.util.WeakHashMap
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong

internal fun installLyricBackgroundGlow(
    profile: AppleMusicHostProfile,
    loader: ClassLoader,
    resources: Resources,
    nativeEnabled: Boolean,
    cjkEnabled: Boolean,
): TargetCapabilityInstall {
    val names = profile.document.optJSONObject("lyricBackgroundGlow")
        ?: return TargetCapabilityInstall.Unsupported("Background word glow has no verified host contract")
    val scope = HookRegistrationScope()
    return try {
        check(names.getInt("contractVersion") == 2)
        val radius = resources.getIdentifier(names.getString("shadowRadiusResource"), "dimen", profile.packageName)
        val wordLayout = resources.getIdentifier(names.getString("wordLayoutResource"), "layout", profile.packageName)
        val glyphContainer = resources.getIdentifier(names.getString("glyphContainerResource"), "layout", profile.packageName)
        check(radius != 0 && wordLayout != 0 && glyphContainer != 0)
        val glow = LyricBackgroundGlow(
            FragmentProfileMembers(loader, names, "lyricBackgroundGlow", FragmentMemberRequirements(
                methods = setOf("transition", "bind", "resetRow", "wordBindings", "classify", "rtl",
                    "bindWords", "buildGlyphs", "wordLift", "immediateLift", "baselineBottom"),
                fields = setOf("backgroundWords", "backgroundLanguage", "holderView", "wordText", "spanDuration",
                    "wordDuration", "wordLength", "groupId", "splitBindings", "sweep", "mainText", "backgroundText",
                    "blockedScript", "blockedGlowScript", "glowInterpolator", "backgroundBinding", "wordPositions",
                    "liftTarget", "resettingWord"),
                constructors = setOf("transform", "rise", "fall", "endRise", "spacing", "lifecycle", "liftLifecycle"),
            )),
            radius, wordLayout, glyphContainer, nativeEnabled, cjkEnabled,
            profile.document.optJSONObject("cjk")?.optInt("maxSpanGlowCharacters", 1) ?: 1,
        )
        glow.install(scope)
        scope.activate()
        TargetCapabilityInstall.Active("Native long-word glow for XBG")
    } catch (error: Throwable) {
        scope.close()
        ModernXposedRuntime.log("XBG glow unavailable", error)
        TargetCapabilityInstall.Degraded("XBG glow: ${error.message ?: error.javaClass.simpleName}")
    }
}

private class LyricBackgroundGlow(
    members: FragmentProfileMembers,
    private val radiusResource: Int,
    private val wordLayout: Int,
    private val glyphContainerLayout: Int,
    private val nativeEnabled: Boolean,
    private val cjkEnabled: Boolean,
    private val maxCjkCharacters: Int,
) {
    private val transition = members.method("transition")
    private val bind = members.method("bind")
    private val resetRow = members.method("resetRow")
    private val wordBindings = members.method("wordBindings")
    private val classify = members.method("classify")
    private val rtl = members.method("rtl")
    private val bindWords = members.method("bindWords")
    private val buildGlyphs = members.method("buildGlyphs")
    private val wordLift = members.method("wordLift")
    private val immediateLift = members.method("immediateLift")
    private val baselineBottom = members.method("baselineBottom")
    private val backgroundWords = members.field("backgroundWords")
    private val backgroundLanguage = members.field("backgroundLanguage")
    private val holderView = members.field("holderView")
    private val wordText = members.field("wordText")
    private val spanDuration = members.field("spanDuration")
    private val wordDuration = members.field("wordDuration")
    private val wordLength = members.field("wordLength")
    private val groupId = members.field("groupId")
    private val splitBindings = members.field("splitBindings")
    private val sweep = members.field("sweep")
    private val mainText = members.field("mainText")
    private val backgroundText = members.field("backgroundText")
    private val backgroundBinding = members.field("backgroundBinding")
    private val wordPositions = members.field("wordPositions")
    private val liftTarget = members.field("liftTarget")
    private val resettingWord = members.field("resettingWord")
    private val blockedScript by lazy { checkNotNull(members.field("blockedScript").get(null)) }
    private val blockedGlowScript by lazy { checkNotNull(members.field("blockedGlowScript").get(null)) }
    private val interpolator by lazy { members.field("glowInterpolator").get(null) as TimeInterpolator }
    private val transform = members.constructor("transform")
    private val rise = members.constructor("rise")
    private val fall = members.constructor("fall")
    private val endRise = members.constructor("endRise")
    private val spacing = members.constructor("spacing")
    private val lifecycle = members.constructor("lifecycle")
    private val liftLifecycle = members.constructor("liftLifecycle")
    private val glyphText = buildGlyphs.parameterTypes[4].let { type ->
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, _, args -> backgroundText.get(args[0]) }
    }
    private val glyphBound = buildGlyphs.parameterTypes[5].let { type ->
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, _, _ -> null }
    }
    private val lastGlowedWord = WeakHashMap<Any, WeakReference<Any>>()
    private val runningGlows = WeakHashMap<Any, MutableList<RunningGlow>>()
    private var deferredLiftViews: List<TextView>? = null
    private var reportedFailure = false

    fun install(scope: HookRegistrationScope) {
        if (nativeEnabled) {
            check(ModernXposedRuntime.hookMethod(bindWords, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null || param.args[3] != wordLayout) return
                    val words = param.result as? ArrayMap<*, *> ?: return
                    runCatching { bindGlowGlyphs(checkNotNull(param.thisObject), words) }.onFailure(::reportFailure)
                }
            }, scope))
        }
        // The normal XBG sweep would start the same spring immediately, before any glyph delay.
        check(ModernXposedRuntime.activeModule()?.deoptimize(immediateLift) == true) {
            "XBG word lift caller could not be deoptimized"
        }
        check(ModernXposedRuntime.hookMethod(wordLift, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val deferred = deferredLiftViews ?: return
                val view = (param.args[2] as Array<*>).singleOrNull() as? TextView ?: return
                if (view in deferred) param.result = null
            }
        }, scope))
        check(ModernXposedRuntime.hookMethod(transition, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (Looper.myLooper() !== Looper.getMainLooper()) return
                param.extras["xbgPreviousLift"] = deferredLiftViews
                deferredLiftViews = null
                if (param.args[4] != true) return
                runCatching {
                    val holder = param.args[0] ?: return
                    val words = backgroundWords.get(holder) as? ArrayMap<*, *> ?: return
                    val wordId = param.args[2] as Int
                    val entry = words[wordId] ?: return
                    if (wordDuration.getInt(entry) < 1_000 || sweep.get(entry) != null || !ValueAnimator.areAnimatorsEnabled()) return
                    val group = wordGroup(words, wordId, entry)
                    val current = runningGlows[holder]?.firstOrNull { it.groupHead === group.first() }
                    if (current != null) {
                        deferredLiftViews = current.views
                        return
                    }
                    if (lastGlowedWord[holder]?.get() === group.first()) return
                    val candidate = prepareGlow(holder, entry, group, param.args[3] as Int) ?: return
                    param.extras["xbgGlow"] = candidate
                    deferredLiftViews = candidate.views
                }.onFailure(::reportFailure)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                if (Looper.myLooper() !== Looper.getMainLooper()) return
                @Suppress("UNCHECKED_CAST")
                val previousLift = param.extras["xbgPreviousLift"] as List<TextView>?
                deferredLiftViews = previousLift
                val candidate = param.extras["xbgGlow"] as? GlowCandidate ?: return
                if (param.throwable == null && sweep.get(candidate.entry) is Animator) {
                    runCatching {
                        startGlow(checkNotNull(param.thisObject), checkNotNull(param.args[0]), param.args[2] as Int, candidate)
                    }.onFailure(::reportFailure)
                }
            }
        }, scope))
        check(ModernXposedRuntime.hookMethod(bind, object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable != null) return
                val holder = param.args[0] ?: return
                val active = runningGlows[holder] ?: return
                val words = backgroundWords.get(holder) as? ArrayMap<*, *>
                for (glow in active.toList()) {
                    if (words?.get(glow.wordId) !== glow.entry) glow.animator.cancel()
                }
            }
        }, scope))
        check(ModernXposedRuntime.hookMethod(resetRow, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val holder = param.args[0] ?: return
                lastGlowedWord.remove(holder)
                runningGlows.remove(holder)?.toList()?.forEach { it.animator.cancel() }
            }
        }, scope))
    }

    private fun reportFailure(error: Throwable) {
        if (reportedFailure) return
        reportedFailure = true
        ModernXposedRuntime.log("Could not animate XBG glow", error)
    }

    private fun bindGlowGlyphs(adapter: Any, words: ArrayMap<*, *>) {
        val owners = IdentityHashMap<Any, Int>()
        for (entry in words.values) {
            val binding = backgroundBinding.get(entry) ?: continue
            owners[binding] = (owners[binding] ?: 0) + 1
        }
        for (i in 0 until words.size) {
            val entry = checkNotNull(words.valueAt(i))
            val duration = wordDuration.getInt(entry)
            if (duration < 1_000) continue
            val group = wordGroup(words, words.keyAt(i) as Int, entry)
            if (group.first() !== entry) continue
            val length = wordLength.getInt(entry)
            val text = wordText.get(entry) as String
            if (!allowsNativeGlow(text) || length < 2) continue
            if (length > 7 && !qualifiesSplitWord(group, length, duration)) continue
            for (word in group) {
                val binding = backgroundBinding.get(word) ?: continue
                if (owners[binding] != 1) continue
                val view = backgroundText.get(binding) as TextView
                val source = view.text.toString()
                if (source.count(Char::isLetterOrDigit) < 2) continue
                val parent = view.parent as? ViewGroup ?: continue
                @Suppress("UNCHECKED_CAST")
                val positions = wordPositions.get(word) as MutableMap<Any, Any>
                val position = positions[binding] ?: continue
                val wrapper = LayoutInflater.from(view.context).inflate(glyphContainerLayout, parent, false) as LinearLayout
                wrapper.layoutDirection = if (rtl.invoke(null, source) == true) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                val glyphs = buildGlyphs.invoke(adapter, source, true, wrapper, wordLayout, glyphText, glyphBound) as ArrayList<*>
                if (glyphs.size <= 1) continue
                val index = parent.indexOfChild(view)
                val layout = view.layoutParams
                parent.removeViewAt(index)
                parent.addView(wrapper, index, layout)
                // The wrapper replaces one flex item. Each glyph uses its original gradient position.
                positions.remove(binding)
                for (glyph in glyphs) positions[checkNotNull(glyph)] = position
                backgroundBinding.set(word, null)
                splitBindings.set(word, glyphs)
            }
        }
    }

    private fun allowsNativeGlow(text: String): Boolean = nativeEnabled &&
        classify.invoke(null, text, blockedScript) != true && classify.invoke(null, text, blockedGlowScript) != true

    private fun prepareGlow(holder: Any, entry: Any, group: List<Any>, nativeDuration: Int): GlowCandidate? {
        val duration = wordDuration.getInt(entry)
        val length = wordLength.getInt(entry)
        if (length <= 0) return null
        val text = wordText.get(entry) as String
        val timing = CjkKaraokeWordTiming(text, nativeDuration, duration, length,
            (splitBindings.get(entry) as? Collection<*>)?.size ?: 0, isBackground = true)
        val singleCjk = cjkEnabled && isSingleUnmergedCjkWord(timing, allowBackground = true)
        val cjk = singleCjk || (cjkEnabled && isUnmergedCjkSpan(timing, maxCjkCharacters, allowBackground = true))
        if (!cjk && !allowsNativeGlow(text)) return null
        if (cjk && classify.invoke(null, text, blockedGlowScript) == true) return null

        val row = holderView.get(holder) as View
        if (!row.isAttachedToWindow) return null
        val split = length > 7 && nativeEnabled && qualifiesSplitWord(group, length, duration)
        if (length > 7 && !split) return null

        val bindings = group.flatMap { word ->
            (wordBindings.invoke(null, word, true) as List<*>).filterNotNull()
        }
        if (bindings.isEmpty()) return null
        val views = bindings.map { binding ->
            val field = if (mainText.declaringClass.isInstance(binding)) mainText else backgroundText
            if (!field.declaringClass.isInstance(binding)) return null
            val view = field.get(binding) as? TextView ?: return null
            if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return null
            view
        }
        if (views.distinct().size != views.size) return null
        val pivots = if (split) sharedPivots(views) ?: return null else null
        val isRtl = rtl.invoke(null, backgroundLanguage.get(holder)) as Boolean
        return GlowCandidate(row, entry, group.first(), duration, bindings, views, pivots, singleCjk, isRtl)
    }

    private fun startGlow(adapter: Any, holder: Any, wordId: Int, candidate: GlowCandidate) {
        for (active in runningGlows[holder].orEmpty().toList()) {
            if (candidate.views.any(active.views::contains)) active.animator.cancel()
        }
        val glow = buildGlow(adapter, candidate)
        val active = RunningGlow(wordId, candidate.entry, candidate.groupHead, candidate.views, glow)
        runningGlows.getOrPut(holder, ::ArrayList).add(active)
        glow.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                val running = runningGlows[holder] ?: return
                running.remove(active)
                if (running.isEmpty()) runningGlows.remove(holder)
            }
        })
        lastGlowedWord[holder] = WeakReference(candidate.groupHead)
        glow.start()
    }

    private fun wordGroup(words: ArrayMap<*, *>, wordId: Int, entry: Any): List<Any> {
        val group = groupId.get(entry) ?: return listOf(entry)
        val index = words.indexOfKey(wordId)
        var first = index
        var last = index
        while (first > 0 && words.valueAt(first - 1)?.let(groupId::get) == group) first--
        while (last + 1 < words.size && words.valueAt(last + 1)?.let(groupId::get) == group) last++
        return (first..last).map { checkNotNull(words.valueAt(it)) }
    }

    private fun qualifiesSplitWord(group: List<Any>, length: Int, duration: Int): Boolean {
        val spans = group.map { (wordText.get(it) as String).trim() to spanDuration.getInt(it) }
        val text = spans.joinToString("") { it.first }
        return text.length == length && spans.sumOf { it.second.toLong() } == duration.toLong() &&
            AppleMusicCjkKaraokeAnimationTarget.eligibleSplitWordGlow(text, spans)
    }

    private fun buildGlow(adapter: Any, candidate: GlowCandidate): AnimatorSet {
        val (row, entry, _, duration, bindings, views, pivots, singleCjk, isRtl) = candidate
        val split = pivots != null
        val count = views.size
        val radius = row.resources.getDimension(radiusResource)
        val growth = 1f + 0.14f * (duration / 1_000f - 1f).coerceIn(0f, 1f)
        val phaseDuration = duration.coerceAtMost(3_000).toLong()
        val stride = if (split) 0f else (0.4f * duration / count).coerceAtMost(400f)
        val fallStart = duration * (2.0 / count)
        val offsets = FloatArray(count)
        val spread = if (!split && count > 1) {
            val center = (count - 1) / 2f
            TimeAnimator().apply {
                setTimeListener(spacing.newInstance(
                    ceil(center).toInt() - 1, offsets, center, bindings, isRtl, floor(center).toInt() + 1,
                ) as TimeAnimator.TimeListener)
            }
        } else null
        val riseCurve = if (split) {
            TimeInterpolator { interpolator.getInterpolation((it * AppleMusicCjkKaraokeAnimationTarget.SPLIT_WORD_GLOW_RISE_SPEED).coerceAtMost(1f)) }
        } else interpolator

        val glow = AnimatorSet()
        val lifetime = GlowLifetime(row, glow, views, pivots, spread, views.map { view ->
            view.height - (baselineBottom.invoke(view) as Int)
        })
        val targetY = liftTarget.getFloat(adapter)
        val phases = ArrayList<Animator>(count * 2)
        for ((index, view) in views.withIndex()) {
            val effect = transform.newInstance(view, radius, offsets)
            val delay = (stride * index).toDouble()
            val grow = ValueAnimator.ofFloat(0f, 1f).apply {
                startDelay = delay.roundToLong()
                this.duration = phaseDuration
                interpolator = riseCurve
                addUpdateListener(rise.newInstance(effect, growth, index) as ValueAnimator.AnimatorUpdateListener)
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationStart(animation: Animator) {
                        if (view.translationY == targetY || resettingWord.getBoolean(entry)) return
                        val lift = wordLift.invoke(null, view.translationY, targetY, arrayOf<View>(view)) as Animator
                        lift.addListener(liftLifecycle.newInstance(entry) as Animator.AnimatorListener)
                        lifetime.startLift(lift)
                    }
                })
            }
            val shrink = ValueAnimator.ofFloat(0f, 1f).apply {
                startDelay = (delay + fallStart).roundToLong().let { if (singleCjk) minOf(it, phaseDuration) else it }
                this.duration = phaseDuration
                interpolator = this@LyricBackgroundGlow.interpolator
                addUpdateListener(fall.newInstance(view, effect, index) as ValueAnimator.AnimatorUpdateListener)
                addListener(endRise.newInstance(grow, view) as Animator.AnimatorListener)
            }
            phases.add(grow)
            phases.add(shrink)
        }
        return glow.apply {
            playTogether(phases)
            // Apple keeps independent glow animations in the native word's special-animator list.
            addListener(lifecycle.newInstance(entry, spread) as Animator.AnimatorListener)
            addListener(lifetime)
        }
    }

    private fun sharedPivots(views: List<TextView>): List<Float>? {
        val parent = generateSequence(views.first().parent) { it.parent }.filterIsInstance<ViewGroup>()
            .firstOrNull { ancestor -> views.all { view -> generateSequence(view.parent) { it.parent }.any { it === ancestor } } }
            ?: return null
        val bounds = views.map { view ->
            Rect(0, 0, view.width, view.height).also { parent.offsetDescendantRectToMyCoords(view, it) }
        }
        if (bounds.maxOf { it.top } - bounds.minOf { it.top } > views.maxOf { it.height } / 2) return null
        val center = (bounds.minOf { it.left } + bounds.maxOf { it.right }) / 2f
        return bounds.map { center - it.left }
    }

    private data class GlowCandidate(
        val row: View, val entry: Any, val groupHead: Any, val duration: Int, val bindings: List<Any>,
        val views: List<TextView>, val pivots: List<Float>?, val singleCjk: Boolean, val isRtl: Boolean,
    )

    private class RunningGlow(val wordId: Int, val entry: Any, val groupHead: Any, val views: List<TextView>, val animator: Animator)
}

private class GlowLifetime(
    private val row: View,
    private val glow: Animator,
    views: List<TextView>,
    private val pivots: List<Float>?,
    private val spacing: TimeAnimator?,
    private val baselines: List<Int>,
) : AnimatorListenerAdapter(), View.OnAttachStateChangeListener {
    private val glyphs = views.map(::GlowGlyph)
    private val lifts = ArrayList<Animator>(views.size)
    private var cancelled = false

    fun startLift(lift: Animator) {
        if (cancelled) return
        lifts.add(lift)
        lift.start()
    }

    override fun onAnimationStart(animation: Animator) {
        row.addOnAttachStateChangeListener(this)
        for ((index, glyph) in glyphs.withIndex()) glyph.anchor(pivots?.get(index), baselines[index].toFloat())
        spacing?.start()
    }

    override fun onAnimationCancel(animation: Animator) {
        cancelled = true
        lifts.forEach(Animator::cancel)
    }

    override fun onAnimationEnd(animation: Animator) {
        row.removeOnAttachStateChangeListener(this)
        if (!cancelled) lifts.forEach(Animator::end)
        for (glyph in glyphs) glyph.restore(cancelled)
    }

    override fun onViewAttachedToWindow(view: View) = Unit
    override fun onViewDetachedFromWindow(view: View) = glow.cancel()
}

private class GlowGlyph(private val view: TextView) {
    private val scaleX = view.scaleX
    private val scaleY = view.scaleY
    private val translationX = view.translationX
    private val translationY = view.translationY
    private val hasPivot = Build.VERSION.SDK_INT >= 28 && view.isPivotSet
    private val pivotX = view.pivotX
    private val pivotY = view.pivotY
    private val shadowRadius = view.shadowRadius
    private val shadowDx = view.shadowDx
    private val shadowDy = view.shadowDy
    private val shadowColor = view.shadowColor

    fun anchor(sharedX: Float?, baseline: Float) {
        if (sharedX != null) view.pivotX = sharedX
        view.pivotY = baseline
    }

    fun restore(cancelled: Boolean) {
        view.scaleX = scaleX
        view.scaleY = scaleY
        view.translationX = translationX
        if (cancelled) view.translationY = translationY
        if (Build.VERSION.SDK_INT >= 28 && !hasPivot) {
            view.resetPivot()
        } else {
            view.pivotX = pivotX
            view.pivotY = pivotY
        }
        view.setShadowLayer(shadowRadius, shadowDx, shadowDy, shadowColor)
    }
}
