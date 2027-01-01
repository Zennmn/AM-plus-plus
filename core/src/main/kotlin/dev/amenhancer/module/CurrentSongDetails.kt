package dev.amenhancer.module

import dev.amenhancer.module.model.LyricsTextMatch

/** Verified current-item metadata shared by target hooks and embedded settings. */
data class CurrentSongDetails(
    val appleMusicId: Long,
    val title: String? = null,
    val artist: String? = null,
    val durationMs: Long? = null,
    /** Resolved display names for lyric searches only. The host identity stays unchanged. */
    val corrected: LyricsTextMatch? = null,
) {
    internal fun textMatch(): LyricsTextMatch? =
        if (title.isNullOrBlank() || artist.isNullOrBlank()) null else LyricsTextMatch(title, artist)

    fun lyricsQueries(): List<LyricsTextMatch> =
        listOfNotNull(corrected?.takeIf { it.title.isNotBlank() && it.artist.isNotBlank() }, textMatch()).distinct()
}
