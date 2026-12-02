package io.github.zennmn.lyrickt

/** Host typography and common render interpolation helpers. */
internal object LyricMotion {
    const val staticMainSp = 20f
    const val staticBackgroundSp = 16f
    const val staticAnnotationSp = 15f
    const val staticBackgroundAnnotationSp = 13f
    const val staticCreditsSp = 14f
    const val staticAnnotationColor = 0x99ebebf5.toInt()
    const val staticBackgroundAnnotationColor = 0x73ebebf5
    const val staticAnnotationTrackingEm = -32f / 2048f
    const val staticAnnotationMarginDp = 4f
    const val staticBackgroundAnnotationMarginDp = 3f
    const val staticMainAlpha = 224
    const val staticBackgroundAlpha = 153
    const val karaokeMainSp = 34f
    const val karaokeContentInsetDp = 32f
    const val karaokeRowTopPaddingDp = 2f
    const val karaokeRowBottomPaddingDp = 10f
    const val backgroundSp = 22f
    const val karaokePronunciationSp = 20f
    const val backgroundPronunciationSp = 14f
    const val pronunciationRowPaddingDp = 8f
    const val secondaryTextAlpha = 115 // Player credits and attribution, not karaoke translation masks.
    const val mainAnnotationTrackingEm = -46f / 2048f
    const val backgroundAnnotationTrackingEm = -22f / 2048f
    const val karaokeTranslationSp = 20f
    const val backgroundTranslationSp = 14f
    const val karaokeTranslationMarginDp = 10f
    const val backgroundTranslationMarginDp = 2f
    const val normalScale = .97f

    fun fraction(elapsed: Long, duration: Long): Float =
        if (duration <= 0) { if (elapsed >= 0) 1f else 0f } else (elapsed.toFloat() / duration).coerceIn(0f, 1f)
}
