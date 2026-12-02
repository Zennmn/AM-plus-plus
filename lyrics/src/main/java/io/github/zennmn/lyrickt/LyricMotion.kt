package io.github.zennmn.lyrickt

/** Host typography and common render interpolation helpers. */
internal object LyricMotion {
    const val legacyMainSp = 20f
    const val karaokeMainSp = 34f
    const val karaokeContentInsetDp = 32f
    const val karaokeRowTopPaddingDp = 2f
    const val karaokeRowBottomPaddingDp = 10f
    const val backgroundSp = 22f
    const val karaokePronunciationSp = 20f
    const val backgroundPronunciationSp = 14f
    const val pronunciationRowPaddingDp = 8f
    const val secondaryTextAlpha = 115 // Player credits and attribution, not karaoke translation masks.
    const val legacyTranslationColor = 0x99ebebf5.toInt()
    const val legacyTranslationAlpha = legacyTranslationColor ushr 24
    const val mainAnnotationTrackingEm = -46f / 2048f
    const val backgroundAnnotationTrackingEm = -22f / 2048f
    const val legacyTranslationTrackingEm = -32f / 2048f
    const val karaokeTranslationSp = 20f
    const val backgroundTranslationSp = 14f
    const val legacyTranslationSp = 15f
    const val karaokeTranslationMarginDp = 10f
    const val backgroundTranslationMarginDp = 2f
    const val legacyTranslationMarginDp = 4f
    const val normalScale = .97f

    fun fraction(elapsed: Long, duration: Long): Float =
        if (duration <= 0) { if (elapsed >= 0) 1f else 0f } else (elapsed.toFloat() / duration).coerceIn(0f, 1f)
}
