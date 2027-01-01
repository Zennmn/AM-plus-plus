package dev.amenhancer.module.hook

import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.lyrics.LyricsCreditLine
import dev.amenhancer.module.lyrics.LyricsCreditLines
import dev.amenhancer.module.lyrics.source.PlatformSong
import dev.amenhancer.module.model.LyricsTextMatch
import io.github.zennmn.lyrickt.LyricSong

internal fun introCreditNames(details: CurrentSongDetails?, match: PlatformSong?): List<LyricsTextMatch> =
    LyricsCreditLines.introNames(details, match)

/** Only trim the displayed copy. Preserve every retained line, its clocks and its annotations. */
internal fun LyricSong.withoutCreditLines(identities: List<LyricsTextMatch>): LyricSong {
    val range = LyricsCreditLines.vocalRange(
        lines.map { line ->
            val tokens = line.main.tokens
            val firstBegin = tokens.firstOrNull()?.begin
            LyricsCreditLine(
                text = line.main.text,
                hasBackground = line.background.text.isNotBlank(),
                hasTimedWords = tokens.any { it.isTimed },
                hasDistinctWordTimings = firstBegin != null && tokens.any { it.isTimed && it.begin != firstBegin },
            )
        },
        identities,
    )
    if (range.first == 0 && range.last + 1 == lines.size) return this
    return copy(lines = lines.subList(range.first, range.last + 1))
}
