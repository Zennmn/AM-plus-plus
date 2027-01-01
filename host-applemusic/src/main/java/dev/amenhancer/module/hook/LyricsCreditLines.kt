package dev.amenhancer.module.hook

import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.lyrics.source.PlatformSong
import dev.amenhancer.module.lyrics.source.lyricsQueries
import dev.amenhancer.module.model.LyricsTextMatch
import io.github.zennmn.lyrickt.LyricSong
import java.text.Normalizer

private val creditSpace = Regex("""[\s\p{Z}]+""")
private val headerPunctuation = Regex("""[\p{P}\p{Z}\s]+""")
private val titleAndArtist = Regex("""\S\s+[-–—－]\s+\S""")
private val bracketedRole = Regex("""^(?:【([^】]+)】|\[([^]]+)])\s*:?""")
private val roleSeparator = Regex("""[/、&・·+]|(?<=[\u3400-\u9fff])(?=[a-z])|(?<=[a-z])(?=[\u3400-\u9fff])""")
private val playingCue = Regex("""[独獨]奏|合奏|伴奏|[间間]奏|前奏|尾奏|solo|intro|outro""", RegexOption.IGNORE_CASE)
private val lowerCasePhrase = Regex("""[a-z][a-z\p{P} ]*""")

// Only a complete production label can stand on its own at the beginning of a song.
private val production = Regex(
    """(?:作[词詞]|作曲|[编編]曲)者?|填[词詞]|(?:作?[词詞]|填[词詞])[/、&・·+]?作?曲|歌[词詞][制製]作|""" +
        """(?:配唱|音[乐樂]|人[声聲])?[制製]作人|(?:音[乐樂])?[监監][制製]|[制製]作[统統][筹籌]|音[乐樂][总總][监監]|""" +
        """(?:[和合][声聲音]|弦[乐樂])(?:[编編][写寫排]|[设設][计計])|(?:人[声聲]|音[频頻乐樂])[编編][辑輯]|[制製][谱譜]|""" +
        """(?:(?:人[声聲]|[乐樂]器|弦[乐樂])?[录錄録]音|混音)(?:(?:工程)?[师師]|[室棚])|""" +
        """母[带帶](?:[后後]期)?(?:[制製]作|[处處]理)?(?:工程)?[师師]|母[带帶](?:[处處]理|[制製]作)|""" +
        """작사|작곡|편곡|프로듀서|프로듀싱|プロデュース|(?:音楽)?プロデューサー|ミックス|マスタリング|""" +
        """lyricist|composer|arranger|(?:vocal|executive)?producer|vocalartist|(?:music)?copyist|""" +
        """(?:(?:vocal|instrumental|strings?|orchestra)?recording|mixing|mastering)(?:engineer|studio)|""" +
        """(?:lyrics?|words?|music|lyrics?andmusic|musicandlyrics?|written|composed|arranged|produced|prod\.?|recorded|mixed|mastered)by""",
)
private val supporting = Regex(
    """[词詞]|曲|(?:音[乐樂])?[制製]作|(?:人[声聲])?[录錄録]音|混音(?:及?母[带帶])?|母[带帶](?:工程)?|[后後]期|""" +
        """[统統][筹籌]|[发發]行方?|出品人?|版[权權]|(?:出品|[发發]行|[制製]作)公司|op|sp|""" +
        """녹음|믹싱|마스터링|lyrics?|music|arrangement|recording|mixing|mastering""",
)
private val instrument = Regex(
    """(?:[电電]子?|木|原[声聲])?吉他|(?:[电電]子?|木|原[声聲])?[贝貝][斯司]|[钢鋼]琴|[键鍵][盘盤]|(?:架子)?鼓[组組]?|""" +
        """弦[乐樂](?:四重奏|[团團])?|(?:小|中|大|低音)?提琴|[萨薩]克斯|小[号號]|[长長][号號]|[圆圓][号號]|""" +
        """古[筝箏]|二胡|琵琶|笛子|[长長]笛|[唢嗩][呐吶]|合成器|""" +
        """(?:acoustic|electric|bass)?(?:guitars?|bass)|drums?|percussion|piano|keyboards?|synthesizer|""" +
        """strings?(?:quartet)?|violin|viola|cello|sax(?:ophone)?|trumpet|trombone|flute|horn|""" +
        """zither|ギター|ベース|ドラム|ピアノ|기타|베이스|드럼|피아노""",
)
// These may also be performance cues or prose. Only include them between recognized credits.
private val insideCredits = Regex(
    """人[声聲]|[和合][声聲音]|[主伴]唱|演奏|(?:backing|lead|background)?vocals?|ボーカル|보컬|""" +
        """[编編][写寫辑輯]|[企策][划劃]|文案|宣[传傳]""",
)
private val songInfo = Regex("""演唱|原唱|歌手|歌名|歌曲名|歌唱|歌|唄""")

private fun String.headerKey() = Normalizer.normalize(this, Normalizer.Form.NFKC)
    .replace(headerPunctuation, "").lowercase()

internal fun introCreditNames(details: CurrentSongDetails?, match: PlatformSong?): List<LyricsTextMatch> {
    val names = details?.lyricsQueries().orEmpty()
    if (match == null || match.title.isBlank() || match.artist.isBlank()) return names
    return (names + LyricsTextMatch(match.title, match.artist)).distinct()
}

private fun String.creditRole(): String? {
    val colon = indexOf(':')
    val split = if (colon >= 0) colon else {
        val by = indexOf(" by ", ignoreCase = true)
        if (by >= 0) by + 3 else indexOf(' ')
    }
    if (split <= 0) return null
    val label = substring(0, split).replace(" ", "").lowercase()
    val name = substring(split + 1).trim()
    if (name.none(Char::isLetterOrDigit) || name.any { it in "。!?" }) return null
    // Short labels and unpunctuated English bylines also occur in sung sentences.
    if (label.length == 1 && name.length > 4 && name.all { it in '\u3400'..'\u9fff' }) return null
    if (colon < 0 && label.first() in 'a'..'z' && !label.endsWith("by")) return null
    val parts = roleSeparator.split(label)
    val primary = production.matches(label) || (
        colon >= 0 && parts.any(production::matches) &&
            parts.all { production.matches(it) || supporting.matches(it) || insideCredits.matches(it) }
        )
    if ((!primary || colon < 0) && ' ' in name && lowerCasePhrase.matches(name)) return null
    if (production.matches(label)) return label
    if (colon >= 0 && (insideCredits.matches(label) || songInfo.matches(label))) return label
    // A bilingual or compound label is one credit, never two independent confirmations.
    if (!parts.all {
            production.matches(it) || supporting.matches(it) || instrument.matches(it) ||
                (colon >= 0 && insideCredits.matches(it))
        }
    ) return null
    if (parts.any(instrument::matches) && (colon < 0 || playingCue.matches(name))) return null
    return parts.firstOrNull(production::matches) ?: parts.first()
}

/** Inspect one contiguous edge only. Do not scan through an unknown line or a backing voice. */
private fun LyricSong.creditCount(intro: Boolean, names: List<String>): Int {
    var header = ""
    var unknownTitle = false
    var firstRole: String? = null
    var previousBare: String? = null
    var confirmed = false
    var count = 0
    for (i in if (intro) lines.indices else lines.indices.reversed()) {
        val line = lines[i]
        val raw = line.main.text.trim()
        if (line.background.text.isNotBlank() || '\n' in raw || '\r' in raw) break
        if (raw.isEmpty()) continue
        val text = Normalizer.normalize(raw, Normalizer.Form.NFKC)
            .replace(creditSpace, " ").replaceFirst(bracketedRole, "$1$2:")
        val length = if (intro) i + 1 else lines.size - i
        val role = text.creditRole()
        val words = line.main.tokens
        if (role == null) {
            if (!intro || firstRole != null || previousBare != null || unknownTitle) break
            // A timed title may be the only sung line before a closing credit block.
            val pair = titleAndArtist.containsMatchIn(text)
            val key = text.replace(headerPunctuation, "").lowercase()
            if (words.any { it.isTimed } && (!pair || key !in names)) break
            when {
                key.isNotEmpty() && header + key in names -> header += key
                header.isEmpty() && pair -> unknownTitle = true
                else -> break
            }
            continue
        }
        val delimited = ':' in text || roleSeparator.containsMatchIn(role)
        val explicit = delimited && production.matches(role)
        if (!explicit && ':' !in text && words.any { it.isTimed && it.begin != words.first().begin }) break
        if (insideCredits.matches(role)) {
            if (firstRole == null) break
            continue
        }
        if (songInfo.matches(role)) {
            val known = text.substringAfter(':').headerKey() in names
            if (!known && firstRole == null) {
                // The cached document can arrive before song metadata. Require two other roles.
                if (!intro) break
                unknownTitle = true
            }
            if (known && count > 0) count = length
            continue
        }

        // A bare role at either end needs a second bare role, e.g. "作词 甲" next to "作曲 乙".
        val bare = !delimited && !role.endsWith("by")
        val paired = bare && previousBare != null && previousBare != role
        if (firstRole == null && previousBare != null) {
            if (!paired) break
            firstRole = previousBare
        }
        previousBare = role.takeIf { bare }
        if (bare && !paired) continue

        if (firstRole == null) firstRole = role
        val namedCredit = header.isNotEmpty() && delimited && supporting.matches(role)
        if (intro && !unknownTitle && (explicit || namedCredit || role == "lyricsby")) confirmed = true
        if (role != firstRole && !(instrument.matches(role) && instrument.matches(firstRole))) confirmed = true
        if (confirmed) count = length
    }
    return count
}

/** Only trim the displayed copy. Preserve every retained line, its clocks and its annotations. */
internal fun LyricSong.withoutCreditLines(identities: List<LyricsTextMatch>): LyricSong {
    if (lines.size < 2) return this
    val names = identities.flatMap { query ->
        val title = query.title.headerKey()
        val artist = query.artist.headerKey()
        listOf(title, artist, title + artist, artist + title)
    }
    val first = creditCount(intro = true, names)
    val end = lines.size - creditCount(intro = false, names)
    if (first >= end || (first == 0 && end == lines.size)) return this
    val remaining = lines.subList(first, end)
    if (remaining.none { it.main.text.isNotBlank() || it.background.text.isNotBlank() }) return this
    return copy(lines = remaining)
}
