package dev.amenhancer.module.hook

import android.view.View
import android.view.ViewGroup

/** Semantic native regions for the reference tablet session. Host IDs stay in the adapter. */
enum class TabletChromeRegion { NAVIGATION, NAVIGATION_MATERIAL, MINI, MINI_MATERIAL, BACKDROP, SHEET, PLAYER }

interface FragmentTabletChromePort {
    fun view(region: TabletChromeRegion): View?
    fun contentBackdropNode(source: View): Any? = null
    fun replaceNavigation(ready: Boolean)
    fun replaceMini(ready: Boolean)
    fun playerLayers(frame: FragmentTabletGlassFrame, slide: Float)
    fun allowOverflow()
    fun transformMini(sx: Float, sy: Float, x: Float, y: Float)
    /** Replaces the native mini bottom spacing; system-bar insets and native artwork stay owned by AM. */
    fun setMiniBottomGap(gapPx: Int): Boolean
    fun opacity(view: View): Float
    fun navigationOpacity(): Float
    fun restore()
}

/** A direct child that can be captured in place of an undecorated target. */
fun ViewGroup.hasEquivalentBackdropContent(source: View): Boolean =
    childCount == 1 && getChildAt(0) === source && source.isShown &&
        source.left == 0 && source.top == 0 && source.matrix.isIdentity && source.alpha == 1f && source.z == 0f &&
        width == source.width && height == source.height && alpha == 1f &&
        scrollX == 0 && scrollY == 0 && paddingLeft == 0 && paddingTop == 0 && paddingRight == 0 && paddingBottom == 0 &&
        background == null && foreground == null
