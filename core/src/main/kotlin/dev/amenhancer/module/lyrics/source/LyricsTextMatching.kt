package dev.amenhancer.module.lyrics.source

import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.model.LyricsTextMatch
import java.text.Normalizer
import java.util.Locale

internal fun CurrentSongDetails.textMatch(): LyricsTextMatch? =
    if (title.isNullOrBlank() || artist.isNullOrBlank()) null else LyricsTextMatch(title, artist)

fun CurrentSongDetails.lyricsQueries(): List<LyricsTextMatch> =
    listOfNotNull(corrected?.takeIf { it.title.isNotBlank() && it.artist.isNotBlank() }, textMatch()).distinct()

private val feature = Regex("""(?<![\p{L}\d])(?:feat(?:uring)?|ft)(?:\.|(?=\s|:))""")
private val separators = Regex("""[,、;/&+×]|(?<=[\p{L}\d]\s)(?:x|and)(?=\s[\p{L}\d])""")
private val whitespace = Regex("""[\p{Z}\s]+""")
private val punctuation = Regex("""[\p{Z}\s\p{P}·]+""")
private val cjkGap = Regex(
    """(?<=[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uac00-\ud7af]) +(?=[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uac00-\ud7af])""",
)
private val latinHan = Regex("""([a-z0-9](?:[a-z0-9 ]*[a-z0-9])?)\s*([\u3400-\u4dbf\u4e00-\u9fff]{2,})""")
private val hanLatin = Regex("""([\u3400-\u4dbf\u4e00-\u9fff]{2,})\s*([a-z0-9](?:[a-z0-9 ]*[a-z0-9])?)""")
private val explicit = Regex(
    """\(\s*explicit(?:\s+(?:version|ver\.?|edit))?\s*\)|\[\s*explicit(?:\s+(?:version|ver\.?|edit))?\s*]|【\s*explicit(?:\s+(?:version|ver\.?|edit))?\s*】""",
)
private val versions = Regex("""(?<![a-z])(?:live|remix|acoustic|instrumental|off\s*vocal|cover|demo|remaster(?:ed)?|karaoke|unplugged|sped up|slowed)(?![a-z])|(?:伴奏|翻唱|现场|現場)版?""")

private fun normalize(raw: String) =
    Normalizer.normalize(raw, Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace(whitespace, " ").trim()

private fun key(raw: String) = raw.replace("’", "").replace("'", "").replace(punctuation, " ").trim()

private fun credits(raw: String) = raw.replace(feature, ",").split(separators)
    .map { key(it).replace(cjkGap, "") }.filter(String::isNotEmpty).toSet()

private fun titleKey(title: String): String = versions.replace(key(title)) { match ->
    when (val version = match.value.removeSuffix("版")) {
        "现场", "現場" -> "live"
        "伴奏", "off vocal", "offvocal", "karaoke" -> "instrumental"
        "翻唱" -> "cover"
        "remastered" -> "remaster"
        else -> version
    }
}

private val brackets = mapOf('(' to ')', '[' to ']', '【' to '】')

private fun splitTitle(raw: String): Pair<String, Set<String>> {
    val title = explicit.replace(normalize(raw), " ")
    val marker = feature.find(title) ?: return titleKey(title) to emptySet()
    val start = marker.range.first
    val guestStart = marker.range.last + 1
    val openings = mutableListOf<Int>()
    for ((i, char) in title.withIndex()) {
        if (char in brackets) {
            openings.add(i)
        } else if (openings.isNotEmpty() && brackets[title[openings.last()]] == char) {
            val open = openings.removeAt(openings.lastIndex)
            if (open < start && i >= guestStart) {
                return titleKey(title.replaceRange(open, i + 1, " ")) to credits(title.substring(guestStart, i))
            }
        }
    }
    return titleKey(title.take(start)) to credits(title.substring(guestStart))
}

internal class LyricsTextMatcher(query: LyricsTextMatch) {
    private val title = splitTitle(query.title)
    private val name = title.first
    private val artists = credits(normalize(query.artist)) + title.second
    private val modifiers = modifiers(name)

    fun matches(titles: List<String>, artists: List<String>, allowSharedArtist: Boolean = false): Boolean {
        if (name.isEmpty() || this.artists.isEmpty() || artists.isEmpty()) return false
        val aliases = titles.map(::splitTitle)
        val matching = aliases.filter { it.first == name }
        if (matching.isEmpty() || aliases.any { modifiers(it.first) != modifiers }) return false
        val people = artists.map { credits(normalize(it)) }.filter { it.isNotEmpty() }
        if (people.isEmpty()) return false
        return matching.any { (_, guests) ->
            // A list can contain individual credits or alternate spellings of one credit.
            val combined = people.flatten().toSet() + guests
            creditsEqual(combined, this.artists) ||
                people.any { creditsEqual(it + guests, this.artists) } ||
                (allowSharedArtist && creditsOverlap(combined, this.artists))
        }
    }

    private fun modifiers(name: String) = versions.findAll(name).map { it.value }.toSet()
}

private fun bilingualCredit(credit: String): Pair<String, String>? {
    val pair = latinHan.matchEntire(credit)?.let { it.groupValues[1] to it.groupValues[2] }
        ?: hanLatin.matchEntire(credit)?.let { it.groupValues[2] to it.groupValues[1] }
        ?: return null
    return pair.takeIf { it.first.count { c -> c in 'a'..'z' } >= 2 }
}

private fun creditMatches(a: String, b: String): Boolean {
    if (a == b) return true
    val left = bilingualCredit(a)
    val right = bilingualCredit(b)
    return when {
        left != null && right != null -> left == right
        left != null -> b == left.first || b == left.second
        right != null -> a == right.first || a == right.second
        else -> false
    }
}

private fun creditsOverlap(candidate: Set<String>, expected: Set<String>): Boolean =
    (candidate.size >= 2 || expected.size >= 2) &&
        candidate.any { left -> expected.any { right -> creditMatches(left, right) } }

private fun creditsEqual(candidate: Set<String>, expected: Set<String>): Boolean {
    if (candidate == expected) return true
    if (candidate.size != expected.size) return false
    val extraCandidate = candidate - expected
    val extraExpected = expected - candidate
    if (extraCandidate.size == 1) return creditMatches(extraCandidate.single(), extraExpected.single())
    val source = extraCandidate.toList()
    val target = extraExpected.toList()
    val used = BooleanArray(target.size)
    fun matchAt(index: Int): Boolean {
        if (index == source.size) return true
        for (i in target.indices) {
            if (!used[i] && creditMatches(source[index], target[i])) {
                used[i] = true
                if (matchAt(index + 1)) return true
                used[i] = false
            }
        }
        return false
    }
    return matchAt(0)
}
