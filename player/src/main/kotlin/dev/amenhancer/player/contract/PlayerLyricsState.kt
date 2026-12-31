package dev.amenhancer.player.contract

import io.github.zennmn.lyrickt.LyricSong
import dev.amenhancer.module.model.LyricsTypographyOverrides
import io.github.zennmn.lyrickt.DefaultLyricInkTheme
import io.github.zennmn.lyrickt.LyricInkTheme

/** The renderer applies offsetMs to both playback and line seek positions. */
data class PlayerLyricsState(
    val song: LyricSong? = null,
    val typography: LyricsTypographyOverrides = LyricsTypographyOverrides(),
    val theme: LyricInkTheme = DefaultLyricInkTheme,
    val observeTypeface: ((() -> Unit) -> AutoCloseable)? = null,
    val lightweight: Boolean = false,
    val showHdrReference: Boolean = false,
    val pronunciationAsPrimary: Boolean = false,
    val distanceBlur: Boolean = true,
    val blurOffsetPx: Int = 0,
    val translation: Boolean = true,
    val pronunciation: Boolean = true,
    val offsetMs: Long = 0,
    val onLyricLongPress: ((Long) -> Boolean)? = null,
)
