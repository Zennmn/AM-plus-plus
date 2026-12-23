package dev.amenhancer.module.hook

import android.view.View
import android.view.ViewGroup
import dev.amenhancer.module.host.OwnedHostIntOffset

/** Native ownership from reference595581b, isolated from module Compose/session objects. */
internal class FragmentTabletChromeBinding(
    private val root: ViewGroup,
    private val region: (TabletChromeRegion) -> View?,
    private val contract: FragmentChromeContract,
    private val behavior: () -> Any?,
) : FragmentTabletChromePort {
    private var closed = false
    private val peekField = contract.peek
    private val autoPeekField = contract.autoPeek
    private val writePeek = contract.writePeek
    private val nativeGapId = root.resources.getIdentifier(
        contract.names.getJSONObject("tablet").getString("miniBottomGapDimension"), "dimen", root.context.packageName,
    ).also { check(it != 0) { "Native tablet mini bottom spacing missing" } }
    private var gapBehavior: Any? = null
    private var gapPeek: OwnedHostIntOffset? = null
    private var gapMaterial: View? = null
    private var gapMargin: OwnedHostIntOffset? = null

    fun peek(owner: Any, value: Int): Int? =
        if (owner === gapBehavior) gapPeek?.hostWrite(value) else null

    fun miniBottomMargin(view: View, value: Int): Int? =
        if (view === gapMaterial) gapMargin?.hostWrite(value) else null

    override fun setMiniBottomGap(gapPx: Int): Boolean {
        val material = region(TabletChromeRegion.MINI_MATERIAL)
        val owner = behavior()
        if (material == null || material.visibility != View.VISIBLE || owner == null) {
            restoreMiniGap()
            return false
        }
        if (owner !== gapBehavior) {
            gapPeek?.close()
            gapBehavior = owner
            gapPeek = OwnedHostIntOffset(
                { if (autoPeekField.getBoolean(owner)) -1 else peekField.getInt(owner) },
                { writePeek.invoke(owner, it, false) },
                // No current item and automatic peek must retain their native semantics.
                { native, offset -> if (native > 0) (native + offset).coerceAtLeast(0) else native },
            )
        }
        if (material !== gapMaterial) {
            gapMargin?.close()
            gapMaterial = material
            gapMargin = OwnedHostIntOffset(
                { (material.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin },
                { value -> material.layoutParams = (material.layoutParams as ViewGroup.MarginLayoutParams).apply {
                    bottomMargin = value
                } },
            )
        }
        // Native tablet binding/peek already include the 10dp spacing and system-bar inset.
        // Replace just that spacing; moving the sheet keeps mini touch/artwork coordinates native.
        val offset = gapPx - root.resources.getDimensionPixelSize(nativeGapId)
        return gapMargin!!.setOffset(offset) or gapPeek!!.setOffset(offset)
    }

    private fun restoreMiniGap() {
        gapPeek?.close(); gapPeek = null; gapBehavior = null
        gapMargin?.close(); gapMargin = null; gapMaterial = null
    }

    override fun view(region: TabletChromeRegion) = this.region(region)
    override fun contentBackdropNode(source: View): Any? =
        if (closed) null else contract.liveContentBackdropNode(source)

    override fun restore() = restoreMiniGap()
    fun close() {
        closed = true
        restore()
    }
}
