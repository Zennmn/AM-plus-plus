package dev.amenhancer.module.hook

import android.view.View
import android.view.ViewGroup

/** Native 7.0 phone seams for the shared, reference phone renderer. */
interface FragmentPhoneChromePort : ChromeHostBinding {
    val contentRoot: ViewGroup
    /** Borrow a validated platform recording; callers unwrap it only behind the Android API gate. */
    fun contentBackdropNode(source: View): Any? = null
    /** The profiled player background resumes its own animation when shown. */
    val canHideCollapsedPlayerBackground: Boolean get() = false
    val supportsPeekReconciliation: Boolean get() = false
    fun eligible(): Boolean
    fun navigationFrameParams(height: Int): ViewGroup.MarginLayoutParams
    fun nativePeekBaseline(owner: Any): Int
    /** Sync an active collapse target; true only when terminal layout must finish before drawing. */
    fun reconcileCollapsedSheet(owner: Any): Boolean
    /**
     * Owns the native mini player's presentation translation.
     *
     * [miniDropPx] is the module's scroll-collapse drop: the mini is shorter than the collapsed
     * row, so it sinks by half the difference to sit on the row's centre line instead of its top
     * edge. It is threaded through this one call because this method already owns
     * `miniRoot.translationY`; a second writer on that property is exactly the ownership conflict
     * the binding exists to prevent.
     */
    fun syncMiniPresentation(miniRoot: View?, miniDropPx: Float = 0f)
    fun observeGlass(callbacks: FragmentPhoneGlassCallbacks): HostSubscription
}

/** Scoped native writes; implementations never expose host members to the renderer. */
interface FragmentPhoneGlassCallbacks {
    val replacing: Boolean
    fun alpha(view: View, value: Float): Float?
    fun padding(view: View): Int?
    /** Module geometry query; unlike peek(), this is not a native height request to remember. */
    fun desiredPeek(owner: Any): Int?
    fun peek(owner: Any, value: Int): Int?
}
