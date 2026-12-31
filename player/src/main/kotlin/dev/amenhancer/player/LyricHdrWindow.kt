package dev.amenhancer.player

import android.content.pm.ActivityInfo.COLOR_MODE_HDR
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.Window
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import io.github.zennmn.lyrickt.NativeLyricsView.Companion.MAX_HDR_HEADROOM
import java.util.function.Consumer

// A non-null state also tells the other controls to clamp their additive blend to SDR.
// Only the lyrics view observes the numerical ratio while the display adjusts.
internal val LocalLyricHdr = compositionLocalOf<FloatState?> { null }

/** Check the panel's capability, not its current ratio (often 1 before requesting HDR). */
fun supportsLyricHdr(display: Display?): Boolean =
    Build.VERSION.SDK_INT >= 36 && display != null && display.isHdr && display.isHdrSdrRatioAvailable &&
        display.highestHdrSdrRatio > 1f

@Composable
internal fun rememberLyricHdr(window: Window, cover: Bitmap?, poster: Bitmap?, outgoing: Bitmap?): FloatState? {
    if (Build.VERSION.SDK_INT < 36) return null
    val view = LocalView.current
    val display = view.display ?: return null
    // An HDR window would also activate any Ultra HDR album art drawn by HWUI.
    val compatible = remember(view, display, cover, poster, outgoing) {
        fun Bitmap?.hdr() = this != null && !isRecycled && hasGainmap()
        view.isHardwareAccelerated && supportsLyricHdr(display) && !cover.hdr() && !poster.hdr() && !outgoing.hdr()
    }
    if (!compatible) return null

    val ratio = remember(window, display) { mutableFloatStateOf(1f) }
    DisposableEffect(window, display) {
        val listener = Consumer<Display> { current ->
            val limit = window.desiredHdrHeadroom.takeIf { it >= 1f } ?: MAX_HDR_HEADROOM
            ratio.floatValue = if (window.colorMode == COLOR_MODE_HDR) {
                minOf(current.hdrSdrRatio, limit, MAX_HDR_HEADROOM).coerceAtLeast(1f)
            } else 1f
        }
        var registered = false
        var restore: AutoCloseable? = null
        fun release() {
            try {
                if (registered) display.unregisterHdrSdrRatioChangedListener(listener)
            } finally {
                registered = false
                restore?.close()
                restore = null
            }
        }
        try {
            display.registerHdrSdrRatioChangedListener(view.context.mainExecutor, listener)
            registered = true
            restore = requestLyricHdr(window)
            listener.accept(display)
        } catch (error: RuntimeException) {
            release()
            Log.w("AM++", "HDR lyrics unavailable on this display", error)
        }
        onDispose { release() }
    }
    return ratio
}

/** Respect an existing HDR owner and any stricter headroom limit chosen by the host. */
@RequiresApi(35)
internal fun requestLyricHdr(window: Window): AutoCloseable {
    val previousMode = window.colorMode
    val previousRatio = window.desiredHdrHeadroom
    if (previousMode == COLOR_MODE_HDR || previousRatio == 1f) return AutoCloseable {}
    val requested = if (previousRatio > 1f) minOf(previousRatio, MAX_HDR_HEADROOM) else MAX_HDR_HEADROOM
    window.desiredHdrHeadroom = requested
    try {
        window.colorMode = COLOR_MODE_HDR
    } catch (error: RuntimeException) {
        window.desiredHdrHeadroom = previousRatio
        throw error
    }
    return AutoCloseable {
        if (window.desiredHdrHeadroom == requested) {
            if (window.colorMode == COLOR_MODE_HDR) window.colorMode = previousMode
            window.desiredHdrHeadroom = previousRatio
        }
    }
}
