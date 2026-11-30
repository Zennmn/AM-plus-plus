package io.github.kid141252010.fantastic.lyrics

/** Host typography and common render interpolation helpers. */
internal object LyricMotion {
    const val legacyMainSp = 20f // Lyrics_body / Title3Emphasized
    const val karaokeMainSp = 34f // lyrics_line_text_size
    const val karaokeContentInsetDp = 32f
    const val karaokeRowTopPaddingDp = 2f
    const val karaokeRowBottomPaddingDp = 10f
    const val backgroundSp = 22f // lyrics_line_secondary_text_size
    const val karaokePronunciationSp = 20f // lyrics_word_pronunciation / Title3Emphasized
    const val backgroundPronunciationSp = 14f // lyrics_word_pronunciation_bg / SubheadBoldShort
    const val pronunciationRowPaddingDp = 8f // lyrics_pronunciation_line_break_padding_vert
    const val secondaryTextAlpha = 115 // Player credits and attribution, not karaoke translation masks.
    const val legacyTranslationColor = 0x99ebebf5.toInt() // lyrics_body / secondary_label_color_dark
    const val legacyTranslationAlpha = legacyTranslationColor ushr 24
    const val mainAnnotationTrackingEm = -46f / 2048f // sf_font_tracking_font_units at 20sp
    const val backgroundAnnotationTrackingEm = -22f / 2048f // 14sp
    const val legacyTranslationTrackingEm = -32f / 2048f // 15sp
    const val karaokeTranslationSp = 20f // lyrics_translation_line_karaoke -> Title3Emphasized
    const val backgroundTranslationSp = 14f // lyrics_bg_translation_line_karaoke -> SubheadBoldShort
    const val legacyTranslationSp = 15f // lyrics_body -> SubheadEmphasized
    const val karaokeTranslationMarginDp = 10f // smaller_margin_10
    const val backgroundTranslationMarginDp = 2f // smaller_margin_2
    const val legacyTranslationMarginDp = 4f
    const val normalScale = .97f

    fun fraction(elapsed: Long, duration: Long): Float =
        if (duration <= 0) { if (elapsed >= 0) 1f else 0f } else (elapsed.toFloat() / duration).coerceIn(0f, 1f)
}
