package io.github.kid141252010.fantastic.lyrics

import android.util.DisplayMetrics
import android.util.TypedValue

/**
 * Optional host dimensions for [NativeLyricsView]. Null values use the built-in layout
 * for the current lyric type. Font sizes are in sp. Spacing and physical left/right
 * insets are in dp. [textSizeOffsetSp] shifts the lead lyric size and scales all roles
 * proportionally; [lineSpacingOffsetDp] shifts the resolved line spacing. The backing
 * voice inherits explicit annotation sizes unless [inheritBackgroundAnnotationSizes] is
 * disabled or the backing size is set.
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
    val inheritBackgroundAnnotationSizes: Boolean = true,
    val textSizeOffsetSp: Float = 0f,
    val lineSpacingOffsetDp: Float = 0f,
) {
    init {
        require(listOfNotNull(mainTextSizeSp, backgroundTextSizeSp, translationTextSizeSp,
            pronunciationTextSizeSp, backgroundTranslationTextSizeSp, backgroundPronunciationTextSizeSp)
            .all { it.isFinite() && it > 0f }) { "Lyric text sizes must be finite and positive" }
        require(listOfNotNull(lineSpacingDp, leftContentInsetDp, rightContentInsetDp)
            .all { it.isFinite() && it >= 0f }) { "Lyric spacing and insets must be finite and nonnegative" }
        require(textSizeOffsetSp.isFinite() && lineSpacingOffsetDp.isFinite()) {
            "Lyric typography offsets must be finite"
        }
    }
}

internal fun LyricTypography.textScale(baseMainSp: Float): Float =
    if (textSizeOffsetSp == 0f) 1f else ((baseMainSp + textSizeOffsetSp) / baseMainSp).coerceAtLeast(0.5f)

internal fun LyricTypography.timedMainTextPx(metrics: DisplayMetrics): Float {
    val base = (mainTextSizeSp ?: LyricMotion.karaokeMainSp).coerceAtLeast(1f)
    return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, (base * textScale(base)).coerceAtLeast(1f), metrics)
}
