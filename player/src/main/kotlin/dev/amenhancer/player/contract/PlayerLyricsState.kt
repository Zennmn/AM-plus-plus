package dev.amenhancer.player.contract

import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.LyricTypography

/** The renderer applies offsetMs to both playback and line seek positions. */
data class PlayerLyricsState(
    val song: LyricSong? = null,
    val typography: LyricTypography = LyricTypography(),
    val fontWeight: Int = 600,
    val distanceBlur: Boolean = true,
    val blurOffsetPx: Int = 0,
    val translation: Boolean = true,
    val pronunciation: Boolean = true,
    val offsetMs: Long = 0,
    val onLyricLongPress: ((Long) -> Boolean)? = null,
)
