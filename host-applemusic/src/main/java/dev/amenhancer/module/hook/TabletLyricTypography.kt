package dev.amenhancer.module.hook

import android.content.res.Resources
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import dev.amenhancer.module.ModuleConstants
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.WeakHashMap
import kotlin.math.abs

internal object TabletLyricTypography {
    private val states = WeakHashMap<ViewGroup, TypographyState>()
    private val eligibilityByResources = WeakHashMap<Resources, Pair<Int, Boolean>>()
    private val textIdsByResources = WeakHashMap<Resources, LyricTextIds>()

    fun applyToInflatedLayout(root: View) {
        if (!isTargetTabletLandscape(root)) return
        applyLyricTextSizes(root)
    }

    fun applyToLyricRow(row: View) {
        applyLyricTextSizes(row)
        applyLyricRowSpacing(row)
    }

    fun attach(fragment: Any, recyclerGetter: java.lang.reflect.Method) {
        val recycler = runCatching {
            recyclerGetter.invoke(fragment) as? ViewGroup
        }.getOrNull() ?: return
        if (!isTargetTabletLandscape(recycler)) return
        val state = synchronized(states) {
            states.getOrPut(recycler) { TypographyState(recycler) }
        }
        state.installIfNeeded()
        state.scheduleApply()
    }

    private class TypographyState(recycler: ViewGroup) {
        private val recyclerRef = WeakReference(recycler)
        private val attachRefreshGate = DelayedApplyGate()
        private var installed = false

        @Suppress("unused")
        private var childAttachListener: Any? = null

        fun installIfNeeded() {
            if (installed) return
            installed = true
            val recycler = recyclerRef.get() ?: return
            installChildAttachObserver(recycler)
        }

        fun scheduleApply() {
            val recycler = recyclerRef.get() ?: return
            recycler.post(::applyRows)
            recycler.postDelayed(::applyRows, 120L)
            recycler.postDelayed(::applyRows, 320L)
        }

        private fun applyRows() {
            val recycler = recyclerRef.get() ?: return
            if (!recycler.isAttachedToWindow) return
            repeat(recycler.childCount) { index ->
                applyToLyricRow(recycler.getChildAt(index))
            }
        }

        private fun installChildAttachObserver(recycler: ViewGroup) {
            val listenerClass = runCatching {
                Class.forName(
                    "androidx.recyclerview.widget.RecyclerView\$OnChildAttachStateChangeListener",
                    false,
                    recycler.javaClass.classLoader,
                )
            }.getOrNull() ?: return
            val handler = InvocationHandler { proxy, method, args ->
                when (method.name) {
                    "onChildViewAttachedToWindow" -> {
                        (args?.firstOrNull() as? View)?.let(::applyToLyricRow)
                        scheduleAttachedApply()
                        null
                    }
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "AppleMusicEnhancerTabletLyricTypographyListener"
                    else -> null
                }
            }
            val listener = runCatching {
                Proxy.newProxyInstance(listenerClass.classLoader, arrayOf(listenerClass), handler)
            }.getOrNull() ?: return
            runCatching {
                recycler.javaClass
                    .getMethod("addOnChildAttachStateChangeListener", listenerClass)
                    .invoke(recycler, listener)
            }.onSuccess {
                childAttachListener = listener
            }
        }

        private fun scheduleAttachedApply() {
            val recycler = recyclerRef.get() ?: return
            if (!attachRefreshGate.tryAcquire(recycler)) return
            recycler.postDelayed({
                attachRefreshGate.release(recycler)
                applyRows()
            }, 80L)
        }
    }

    private fun isTargetTabletLandscape(view: View): Boolean {
        val resources = view.resources
        val orientation = resources.configuration.orientation
        return synchronized(eligibilityByResources) {
            eligibilityByResources[resources]?.takeIf { it.first == orientation }?.second
                ?: TabletModeQualifier.isEligible(view.context).also { eligible ->
                    eligibilityByResources[resources] = orientation to eligible
                }
        }
    }

    private data class LyricTextIds(val line: Int, val word: Int, val background: Int)

    private fun applyLyricTextSizes(root: View) {
        val resources = root.resources
        val ids = synchronized(textIdsByResources) {
            textIdsByResources.getOrPut(resources) {
                fun id(name: String) = resources.getIdentifier(name, "id", ModuleConstants.TARGET_PACKAGE)
                LyricTextIds(id("song_lyrics_line"), id("song_lyrics_word"), id("song_lyrics_bg_word"))
            }
        }
        val metrics = resources.displayMetrics
        val targetSizeSp = TabletLyricVisualPolicy.textSizeSp(
            viewportWidthPx = metrics.widthPixels.toFloat(),
            viewportHeightPx = metrics.heightPixels.toFloat(),
            scaledDensity = metrics.density * resources.configuration.fontScale,
        )
        val targetSizePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            targetSizeSp,
            metrics,
        )
        // Keep the backing vocals proportional to the resolved primary size, with a logical-pixel floor.
        val backgroundSizePx = maxOf(targetSizePx * 0.6f, 10f * metrics.density)
        fun visit(view: View) {
            if (view is TextView && view.id > 0) {
                val sizePx = when (view.id) {
                    ids.line, ids.word -> targetSizePx
                    ids.background -> backgroundSizePx
                    else -> 0f
                }
                if (sizePx > 0f && abs(view.textSize - sizePx) > 0.5f) {
                    view.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx)
                }
            }
            (view as? ViewGroup)?.let { parent ->
                repeat(parent.childCount) { childIndex -> visit(parent.getChildAt(childIndex)) }
            }
        }
        visit(root)
    }

    private fun applyLyricRowSpacing(row: View) {
        if (row.getTag(dev.amenhancer.host.applemusic.R.id.am_enhancer_lyric_spacing_applied) == true) return
        val params = row.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val spacingPx = (
            TabletLyricVisualPolicy.ITEM_SPACING_EXTRA_DP * row.resources.displayMetrics.density + 0.5f
            ).toInt()
        params.bottomMargin += spacingPx
        row.layoutParams = params
        row.setTag(dev.amenhancer.host.applemusic.R.id.am_enhancer_lyric_spacing_applied, true)
    }
}
