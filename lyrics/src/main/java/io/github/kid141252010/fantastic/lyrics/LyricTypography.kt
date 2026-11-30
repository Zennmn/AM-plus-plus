package io.github.kid141252010.fantastic.lyrics

import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.View

/**
 * Optional host dimensions for [NativeLyricsView]. Null values use the built-in layout
 * for the current lyric type. Font sizes are in sp. Spacing and physical left/right
 * insets are in dp. Set annotation sizes for both voices, or override the backing voice.
 */
public data class LyricTypography(
    val mainTextSizeSp: Float? = null,
    val backgroundTextSizeSp: Float? = null,
    val translationTextSizeSp: Float? = null,
    val pronunciationTextSizeSp: Float? = null,
    val lineSpacingDp: Float? = null,
    val leftContentInsetDp: Float? = null,
    val rightContentInsetDp: Float? = null,
    val backgroundTranslationTextSizeSp: Float? = null,
    val backgroundPronunciationTextSizeSp: Float? = null,
) {
    init {
        require(listOfNotNull(mainTextSizeSp, backgroundTextSizeSp, translationTextSizeSp,
            pronunciationTextSizeSp, backgroundTranslationTextSizeSp, backgroundPronunciationTextSizeSp)
            .all { it.isFinite() && it > 0f }) { "Lyric text sizes must be finite and positive" }
        require(listOfNotNull(lineSpacingDp, leftContentInsetDp, rightContentInsetDp)
            .all { it.isFinite() && it >= 0f }) { "Lyric spacing and insets must be finite and nonnegative" }
    }
}

internal fun LyricTypography.timedMainTextPx(metrics: DisplayMetrics): Float =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
        (mainTextSizeSp ?: LyricMotion.karaokeMainSp).coerceAtLeast(1f), metrics)

internal fun View.timedLyricInsetPx(fontPx: Float): Float {
    val metrics = resources.displayMetrics
    val windowWidth = rootView.width.takeIf { rootView !== this && it > 0 } ?: metrics.widthPixels
    return if (windowWidth / metrics.density <= 500f) 20f * metrics.density else fontPx
}
