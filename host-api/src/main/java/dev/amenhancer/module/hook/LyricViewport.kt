package dev.amenhancer.module.hook

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.util.TypedValue
import dev.amenhancer.module.model.LyricsInlinePronunciationAlignment
import dev.amenhancer.module.model.LyricsTypographyOverrides
import io.github.zennmn.lyrickt.InlinePronunciationLayout
import io.github.zennmn.lyrickt.LyricTypography
import kotlin.math.roundToInt

data class LyricViewport(
    val focusCenter: Float?,
    val typography: LyricTypography,
    val handsetScrollOffsetPx: Int? = null,
)
data class TabletTypographyMetrics(
    val playerWidth: Int,
    val playerHeight: Int,
    val lyricWidth: Int,
    val rightClearance: Int,
    val density: Float,
    val fontScale: Float,
)

class HandsetLyricInsets(context: Context) {
    private fun dimension(context: Context, name: String, defaultDp: Int): Int {
        val resources = context.resources
        val id = resources.getIdentifier(name, "dimen", context.packageName)
        return if (id != 0) resources.getDimensionPixelSize(id)
        else (defaultDp * resources.displayMetrics.density).roundToInt()
    }

    private val rowTop = dimension(context, "lyrics_text_padding_top", 2)
    val staticMargin = dimension(context, "lyrics_static_top_margin", 30)

    fun viewport(height: Int) = LyricViewport(null, LyricTypography(), handsetScrollOffset(height, rowTop))
}

fun handsetScrollOffset(height: Int, rowTop: Int) = ((height * .08f).roundToInt() - rowTop).coerceAtLeast(0)

fun lyricFocusCenter(center: Float, height: Int) = center.roundToInt().toFloat().coerceIn(0f, height.toFloat())

fun LyricViewport.topInset(plainText: Boolean, padding: Int, staticMargin: Int) =
    handsetScrollOffsetPx?.let { padding + if (plainText) staticMargin else it }

fun LyricViewport.style(
    plainText: Boolean, overrides: LyricsTypographyOverrides, pronunciationAsPrimary: Boolean,
): LyricTypography {
    val base = if (plainText) LyricTypography(
        leftContentInsetDp = typography.leftContentInsetDp,
        rightContentInsetDp = typography.rightContentInsetDp,
    ) else typography
    return base.copy(
        textSizeOffsetSp = overrides.textSizeOffsetSp.toFloat(),
        lineSpacingOffsetDp = overrides.lineSpacingOffsetDp.toFloat(),
        inheritBackgroundAnnotationSizes = false,
        pronunciationAsPrimary = pronunciationAsPrimary,
        inlinePronunciationLayout = when (overrides.inlinePronunciationAlignment) {
            LyricsInlinePronunciationAlignment.CENTERED -> InlinePronunciationLayout.CENTERED
            LyricsInlinePronunciationAlignment.ALIGNED -> InlinePronunciationLayout.AMLL
        },
    )
}

fun tabletTypography(viewport: TabletTypographyMetrics, metrics: DisplayMetrics): LyricTypography =
    tabletTypography(viewport) { px ->
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 34) TypedValue.deriveDimension(TypedValue.COMPLEX_UNIT_SP, px, metrics)
        else px / metrics.scaledDensity
    }

fun tabletTypography(viewport: TabletTypographyMetrics, sp: (Float) -> Float): LyricTypography {
    val density = viewport.density
    val referenceScale = TabletArtworkLayoutPolicy.REFERENCE_PIXEL_SCALE
    val widthPx = viewport.playerWidth.toFloat()
    val heightPx = viewport.playerHeight.toFloat()
    val mainPx = TabletLyricVisualPolicy.textSizePx(widthPx, heightPx, minFontPx = 14f * referenceScale)
    val mainDp = mainPx / density
    val minimumSubline = 10f * referenceScale
    val backgroundPx = maxOf(mainPx * .7f, minimumSubline)
    val rightPadding = if (widthPx <= 1600f * referenceScale || heightPx <= 1000f * referenceScale) .08f else .15f

    return LyricTypography(
        mainTextSizeSp = sp(mainPx),
        backgroundTextSizeSp = sp(backgroundPx),
        translationTextSizeSp = sp(maxOf(mainPx * .5f, minimumSubline)),
        pronunciationTextSizeSp = sp(mainPx * .5f),
        backgroundTranslationTextSizeSp = sp(maxOf(backgroundPx * .5f, minimumSubline)),
        backgroundPronunciationTextSizeSp = sp(backgroundPx * .5f),
        // AMLL's row wrapper adds .4em at each end. The timed native row already includes 12dp.
        lineSpacingDp = (mainDp * .8f - 12f).coerceAtLeast(0f),
        leftContentInsetDp = mainDp,
        rightContentInsetDp = maxOf(mainDp + viewport.lyricWidth / density * rightPadding,
            viewport.rightClearance / density),
    )
}
