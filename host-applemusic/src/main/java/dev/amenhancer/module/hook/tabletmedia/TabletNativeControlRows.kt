package dev.amenhancer.module.hook.tabletmedia

import android.view.View
import android.view.ViewGroup
import dev.amenhancer.module.hook.dualPaneField
import java.lang.reflect.Field
import java.util.IdentityHashMap

/** Mutate the existing host params; generic LayoutParams copies lose native constraints. */
internal class TabletNativeControlRows : AutoCloseable {
    private data class Original(val params: ViewGroup.LayoutParams, val top: Int, val bottom: Int,
        val constraints: Map<Field, Int>)
    private val originals = IdentityHashMap<View, Original>()
    private data class Percent(val params: ViewGroup.LayoutParams, val field: Field, val value: Float)
    private val percentages = IdentityHashMap<View, Percent>()
    private data class Padding(val start: Int, val top: Int, val end: Int, val bottom: Int, val relative: Boolean) {
        fun apply(view: View) {
            if (relative) view.setPaddingRelative(start, top, end, bottom)
            else view.setPadding(start, top, end, bottom)
        }
    }
    private var paddedList: View? = null
    private var nativePadding: Padding? = null
    private var appliedPadding: Padding? = null

    private fun readPadding(view: View): Padding =
        Padding(view.paddingStart, view.paddingTop, view.paddingEnd, view.paddingBottom, true)
            .takeIf { view.isPaddingRelative }
            ?: Padding(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom, false)

    fun lyricRightPadding(view: View?, right: Int) {
        if (view !== paddedList) restoreLyricPadding()
        if (view == null) return
        val current = readPadding(view)
        val native = if (current == appliedPadding) checkNotNull(nativePadding) else current
        val rtl = native.relative && view.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val nativeRight = if (rtl) native.start else native.end
        if (right <= nativeRight) {
            restoreLyricPadding()
            return
        }
        val next = Padding(if (rtl) native.end else native.start, native.top, right, native.bottom, false)
        paddedList = view
        nativePadding = native
        appliedPadding = next
        if (current != next) next.apply(view)
    }

    private fun restoreLyricPadding() {
        paddedList?.let { if (readPadding(it) == appliedPadding) nativePadding?.apply(it) }
        paddedList = null
        nativePadding = null
        appliedPadding = null
    }
    private fun anchors(params: ViewGroup.LayoutParams): List<Field> {
        val fields = listOf("topToTop", "topToBottom", "bottomToTop", "bottomToBottom")
        val obfuscated = listOf("i", "j", "k", "l")
        return fields.mapIndexed { index, name -> checkNotNull(dualPaneField(params.javaClass, name)
            ?: if (params.javaClass.name == "androidx.constraintlayout.widget.ConstraintLayout\$b")
                dualPaneField(params.javaClass, obfuscated[index]) else null) }
    }
    private fun save(view: View): Original {
        val params = view.layoutParams
        originals[view]?.takeIf { it.params !== params }?.let { originals.remove(view) }
        return originals.getOrPut(view) {
            val margin = params as? ViewGroup.MarginLayoutParams
            Original(params, margin?.topMargin ?: 0, margin?.bottomMargin ?: 0,
                anchors(params).associateWith { it.getInt(params) })
        }
    }
    fun percentage(view: View, value: Float): Boolean {
        val p = view.layoutParams
        if (p.height != 0) return false
        val field = dualPaneField(p.javaClass, "matchConstraintPercentHeight") ?: if
            (p.javaClass.name == "androidx.constraintlayout.widget.ConstraintLayout\$b") dualPaneField(p.javaClass, "S") else null
        field ?: return false
        val saved = percentages[view]?.takeIf { it.params === p }
            ?: Percent(p, field, field.getFloat(p)).also { percentages[view] = it }
        if (field.getFloat(p) == value) return false
        saved.field.setFloat(p, value); view.layoutParams = p
        return true
    }
    fun lyricViewport(view: View, top: Int, bottom: Int): Boolean {
        val saved = save(view)
        val p = saved.params as ViewGroup.MarginLayoutParams
        val fields = anchors(p); val values = listOf(0, -1, -1, 0)
        var changed = p.topMargin != top || p.bottomMargin != bottom
        fields.forEachIndexed { index, field ->
            if (field.getInt(p) != values[index]) { field.setInt(p, values[index]); changed = true }
        }
        p.topMargin = top; p.bottomMargin = bottom
        if (changed) view.layoutParams = p
        return changed
    }
    fun retain(views: Collection<View>) {
        originals.keys.toList().filter { it !in views }.forEach(::restore)
        percentages.keys.toList().filter { it !in views }.forEach(::restorePercent)
    }
    private fun restore(view: View) {
        val saved = originals.remove(view) ?: return
        if (view.layoutParams !== saved.params) return
        val p = saved.params
        (p as? ViewGroup.MarginLayoutParams)?.let { it.topMargin = saved.top; it.bottomMargin = saved.bottom }
        saved.constraints.forEach { (field, value) -> field.setInt(p, value) }
        view.layoutParams = p
    }
    private fun restorePercent(view: View) {
        val saved = percentages.remove(view) ?: return
        if (view.layoutParams !== saved.params) return
        saved.field.setFloat(saved.params, saved.value); view.layoutParams = saved.params
    }
    override fun close() {
        restoreLyricPadding()
        originals.keys.toList().forEach(::restore)
        percentages.keys.toList().forEach(::restorePercent)
    }
}
