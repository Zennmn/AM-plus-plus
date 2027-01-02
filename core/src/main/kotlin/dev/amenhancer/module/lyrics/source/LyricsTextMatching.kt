package dev.amenhancer.module.lyrics.source

import dev.amenhancer.module.model.LyricsTextMatch
import java.text.Normalizer
import java.util.Locale

private val combiningDiacritics = Regex("""[\u0300-\u036f\u1ab0-\u1aff\u1dc0-\u1dff]+""")
private val whitespace = Regex("""[\p{Z}\s]+""")
private val punctuation = Regex("""[\p{Z}\s\p{P}·]+""")
private val cjkGap = Regex(
    """(?<=[\u3005\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uac00-\ud7af]) +(?=[\u3005\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uac00-\ud7af])""",
)
private val dottedInitialism = Regex("""(?<![a-z0-9])[a-z](?:\.[a-z])+\.?(?![a-z0-9])""")
private val tightHyphen = Regex("""(?<=[a-z0-9])-(?=[a-z0-9])""")
private val tightShortSlash = Regex("""(?<![a-z0-9])[a-z]{2}/[a-z]{2}(?![a-z0-9])""")

private val artistSeparators = Regex(
    """[,、;&+×]|(?<![a-z])/(?![a-z])|(?<=[a-z]{3})/|/(?=[a-z]{3})|(?<=[\p{L}\d]\s)(?:x|and)(?=\s[\p{L}\d])""",
)
private val searchArtistSeparators = Regex(
    """[,、;&+×]|(?<![a-z])/(?![a-z])|(?<=[a-z]{3})/|/(?=[a-z]{3})|(?<=[\p{L}\d]\s)(?:x|and)(?=\s[\p{L}\d])""",
    RegexOption.IGNORE_CASE,
)

private val bracketFeature = Regex(
    """(?<![\p{L}\d])(?:(prod\.?\s+by|prod\.)|(?:feat(?:uring)?|ft)(?:\.|(?=\s|:))|w/|(with)(?=\s))""",
    RegexOption.IGNORE_CASE,
)
private val bareFeature = Regex(
    """(?<![\p{L}\d])(?:(prod\.?\s+by|prod\.)|(?:feat(?:uring)?|ft)(?:\.|(?=\s|:))|w/)""",
    RegexOption.IGNORE_CASE,
)
private val artistFeature = Regex(
    """(?<![\p{L}\d])(?:(?:feat(?:uring)?|ft)(?:\.|(?=\s|:))|w/|prod\.?\s+by|prod\.)""",
    RegexOption.IGNORE_CASE,
)

private val leadingGuestAnnotation = Regex(
    """^(?:prod\.?\s+by|prod\.|(?:feat(?:uring)?|ft)(?:\.|(?=\s|:))|w/|with(?=\s))""",
    RegexOption.IGNORE_CASE,
)

private val bookTitle = Regex("""《[^》]*》""")
private val quotedText = Regex("""["“][^"”]*["”]""")

private const val STRONG_VERSION_ENGLISH =
    """live|remix|mix|dj|acoustic|unplugged|instrumental|off\s*vocal|karaoke|cover|demo|sped\s*up|speed\s*up|slowed|tv\s*size|short\s*(?:ver\.?|version)"""
private const val STRONG_VERSION_TAIL =
    """(?<![a-z0-9])8d(?![a-z0-9])|(?:伴奏|纯音乐|純音樂|翻唱|现场|現場|混音|铃声|鈴聲)版?"""

private val strongVersionPattern = Regex(
    """(?<![a-z])(?:$STRONG_VERSION_ENGLISH)(?![a-z])|$STRONG_VERSION_TAIL""",
    RegexOption.IGNORE_CASE,
)
private val coverAnnotationPattern = Regex("""(?:原唱|翻自)""")
private val remasterPattern = Regex("""(?<![a-z])remaster(?:ed)?(?![a-z])""", RegexOption.IGNORE_CASE)
private val remasterClause = Regex(
    """(?<![a-z0-9])(?:(\d{4})\s+)?remaster(?:ed)?(?:(?:,\s*|\s+)(\d{4}))?(?:\s+(?:version|ver\.?|mix|edition|audio))?(?![a-z])""",
    RegexOption.IGNORE_CASE,
)
private val titleVersionNormalize = Regex(
    """(?<![a-z])(?:$STRONG_VERSION_ENGLISH|remaster(?:ed)?)(?![a-z])|$STRONG_VERSION_TAIL""",
)
private val guestTrailingVersionDelim = Regex(
    """^(.*?)\s*[-–—/|]\s*(.+)$""",
)
private val guestTrailingVersionWord = Regex(
    """^(.*?)\s+((?:remix|acoustic|unplugged|instrumental|live|remaster(?:ed)?))$""",
    RegexOption.IGNORE_CASE,
)

private val harmlessTag = Regex(
    """^(?:explicit(?:\s+(?:version|ver\.?|edit))?|(?:album|single|original|studio)\s+(?:version|ver\.?|edit)|original\s+mix|(?:apple\s+)?digital\s+master|bonus\s+track|radio\s+(?:edit|version|ver\.?)|full\s+(?:version|ver\.?|length)|official\s+audio)$""",
    RegexOption.IGNORE_CASE,
)
private val soundtrackRole = Regex(
    """主题曲|主題曲|片头曲|片頭曲|片尾曲|插曲|推广曲|推廣曲|宣传曲|宣傳曲|印象曲|角色歌|原声带|原聲帶|原声|原聲|配乐|配樂|(?<![a-z])(?:ost|op\d*|ed\d*|bgm)(?![a-z])""",
    RegexOption.IGNORE_CASE,
)
private val bareChineseSoundtrack = Regex(
    """^(?:(?:tv|动画|動畫|动漫|動漫|电影|電影|电视剧|電視劇|网剧|網劇|网络剧|網絡劇|影视剧|影視劇|游戏|遊戲|手游|手遊|番剧|番劇|剧场版|劇場版|国漫|國漫|日剧|日劇|韩剧|韓劇|美剧|美劇|纪录片|紀錄片|综艺|綜藝|广告|廣告|宣传|宣傳|官方|中文|英文|日文|韩文|韓文|第?\d+[话話集季部]?)\s*)*(?:主题曲|主題曲|片头曲|片頭曲|片尾曲|插曲|推广曲|推廣曲|宣传曲|宣傳曲|印象曲|角色歌|原声带|原聲帶|原声|原聲|配乐|配樂|ost|op\d*|ed\d*|bgm)$""",
    RegexOption.IGNORE_CASE,
)
private val englishSoundtrack = Regex(
    """^(?:from\s+(?:["“'「]|the\s+).+|theme\s+from\s+.+|(?:original\s+)?(?:motion\s+picture|television|film|movie|anime|game)?\s*soundtrack(?:\s+version)?)$""",
    RegexOption.IGNORE_CASE,
)
private val trailingChineseSoundtrack = Regex(
    """\s+((?:tv|动画|動畫|动漫|動漫|电影|電影|电视剧|電視劇|网剧|網劇|网络剧|網絡劇|影视剧|影視劇|游戏|遊戲|手游|手遊|番剧|番劇|剧场版|劇場版|国漫|國漫|日剧|日劇|韩剧|韓劇|美剧|美劇|纪录片|紀錄片|综艺|綜藝)*\s*《[^》]+》[^()\[\]【】]*)$""",
    RegexOption.IGNORE_CASE,
)
private val languageOrCleanQualifier = Regex(
    """(?<![a-z])(?:clean|mixed|extended|orchestra|orchestral|reprise|a\s*cappella|acapella|part\s*\d+|pt\.?\s*\d+)(?:\s+(?:ver\.?|version))?(?![a-z])|(?<![a-z])piano(?:\s+(?:ver\.?|version|arr\.?|arrangement|edit|solo))(?![a-z])|^piano$|(?<![a-z])(?:japanese|english|chinese|korean|cantonese|mandarin)\s+(?:ver\.?|version)(?![a-z])|^(?:japanese|english|chinese|korean|cantonese|mandarin)$|(?:粤语|粵語|国语|國語|日语|日語|日文|英语|英語|英文|韩语|韓語|韩文|韓文|中文)(?:版|\s*(?:ver\.?|version))""",
    RegexOption.IGNORE_CASE,
)
private val nonBilingualQualifier = Regex(
    """^(?:clean|explicit|part\s*\d+|pt\.?\s*\d+|vol\.?\s*\d+|ver\.?\s*\d*|version\s*\d*|edit|intro|outro|interlude|reprise|prologue|epilogue|bonus|single|album|ep|deluxe|standard|ost|op\d*|ed\d*|bgm|\d+)$""",
    RegexOption.IGNORE_CASE,
)
private val albumSuffixBracket = Regex(
    """\s*[\(\[【]\s*(?:single|ep|explicit|deluxe(?:\s+(?:edition|version))?|standard(?:\s+(?:edition|version))?|original\s+(?:motion\s+picture|television)?\s*soundtrack)\s*[\)\]】]""",
    RegexOption.IGNORE_CASE,
)
private val albumSuffixDash = Regex("""\s*[-–—]\s*(?:single|ep)$""", RegexOption.IGNORE_CASE)

private val bracketedPair = Regex("""^([^()\[\]【】]+?)\s*[\(\[【]\s*([^()\[\]【】]+?)\s*[\)\]】]$""")
private val slashPair = Regex("""^([^/]+?)\s*/\s*([^/]+?)$""")
private val latinCjk = Regex("""([a-z0-9](?:[a-z0-9 ]*[a-z0-9])?)\s*([\u3005\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uac00-\ud7af]{2,})""")
private val cjkLatin = Regex("""([\u3005\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uac00-\ud7af]{2,})\s*([a-z0-9](?:[a-z0-9 ]*[a-z0-9])?)""")

private val genericTitles = setOf("intro", "outro", "interlude", "prologue", "epilogue", "untitled", "skit", "bonus track")

private val brackets = mapOf('(' to ')', '[' to ']', '【' to '】')

private enum class TextScript { LATIN, HAN, JAPANESE, KOREAN, OTHER }

internal data class TitleKey(
    val standard: String,
    val compact: String,
) {
    fun isEmpty(): Boolean = standard.isEmpty()

    fun matches(other: TitleKey): Boolean =
        standard.isNotEmpty() && other.standard.isNotEmpty() && (
            standard == other.standard ||
                compact == other.compact ||
                standard == other.compact ||
                compact == other.standard
            )
}

internal data class ParsedTitle(
    val key: TitleKey,
    val baseKey: TitleKey,
    val bilingualKeys: List<TitleKey>,
    val strongModifiers: Set<String>,
    val hasRemaster: Boolean,
    val guests: List<Credit>,
    val optionalProducers: List<Credit>,
) {
    val allModifiers: Set<String> =
        if (hasRemaster) strongModifiers + "remaster" else strongModifiers
}

internal data class Credit(
    val standard: String,
    val compact: String,
    val bilingual: Pair<String, String>?,
    val compactBilingual: Pair<String, String>?,
)

internal data class ParsedArtistText(
    val whole: Credit?,
    val parts: List<Credit>,
) {
    fun isEmpty(): Boolean = whole == null && parts.isEmpty()
}

internal fun normalizeLyricText(raw: String): String {
    var text = Normalizer.normalize(raw, Normalizer.Form.NFKC)
    if (text.any { it > '\u007f' }) {
        val stripped = Normalizer.normalize(text, Normalizer.Form.NFD).replace(combiningDiacritics, "")
        text = Normalizer.normalize(stripped, Normalizer.Form.NFC)
    }
    return text.lowercase(Locale.ROOT).replace(whitespace, " ").trim()
}

private fun key(raw: String): String =
    raw.replace("’", "").replace("'", "").replace(punctuation, " ").trim()

private fun compactForm(raw: String): String = raw
    .replace(dottedInitialism) { it.value.replace(".", "") }
    .replace(tightHyphen, "")
    .replace(tightShortSlash) { it.value.replace("/", "") }

private fun canonicalVersion(raw: String): String {
    val value = raw.lowercase(Locale.ROOT).removeSuffix("版").replace(whitespace, " ").trim()
    return when (value) {
        "现场", "現場" -> "live"
        "混音" -> "remix"
        "伴奏", "纯音乐", "純音樂", "off vocal", "offvocal", "karaoke" -> "instrumental"
        "翻唱" -> "cover"
        "铃声", "鈴聲" -> "ringtone"
        "remastered" -> "remaster"
        "speed up", "spedup" -> "sped up"
        "tvsize" -> "tv size"
        "short ver.", "short version", "short ver" -> "short ver"
        else -> value
    }
}

private fun maskProtectedTitles(text: String): String =
    bookTitle.replace(quotedText.replace(text, " "), " ")

internal fun extractStrongModifiers(raw: String, includeCoverAnnotations: Boolean = false): Set<String> {
    val normalized = normalizeLyricText(raw)
    val stripped = stripHarmlessTags(normalized)
    val masked = maskProtectedTitles(stripped)
    return buildSet {
        for (match in strongVersionPattern.findAll(masked)) {
            add(canonicalVersion(match.value))
        }
        if (includeCoverAnnotations && coverAnnotationPattern.containsMatchIn(masked)) {
            add("cover")
        }
    }
}

internal fun hasRemasterMarker(raw: String): Boolean {
    val normalized = normalizeLyricText(raw)
    return remasterPattern.containsMatchIn(maskProtectedTitles(stripHarmlessTags(normalized)))
}

internal fun hasSubstantiveVersionHint(raw: String): Boolean {
    val normalized = normalizeLyricText(raw)
    if (normalized.isEmpty()) return false
    val masked = maskProtectedTitles(normalized)
    if (isHarmlessAnnotation(normalized)) return false
    return strongVersionPattern.containsMatchIn(masked) ||
        coverAnnotationPattern.containsMatchIn(masked) ||
        remasterPattern.containsMatchIn(masked)
}

internal fun hasLanguageOrCleanQualifier(raw: String): Boolean {
    val normalized = normalizeLyricText(raw)
    if (normalized.isEmpty()) return false
    return languageOrCleanQualifier.containsMatchIn(maskProtectedTitles(normalized).trim())
}

internal fun isStandaloneAliasText(raw: String): Boolean {
    val normalized = normalizeLyricText(raw)
    if (normalized.isEmpty()) return false
    if (leadingGuestAnnotation.containsMatchIn(normalized)) return false
    if (hasSubstantiveVersionHint(normalized)) return false
    if (isHarmlessAnnotation(normalized)) return false
    if (hasLanguageOrCleanQualifier(normalized)) return false
    if (nonBilingualQualifier.matches(normalized)) return false
    return true
}

private fun isHarmlessAnnotation(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return false
    if (harmlessTag.matches(trimmed)) return true
    val outsideBooks = bookTitle.replace(trimmed, " ")
    val outsideQuotes = quotedText.replace(outsideBooks, " ")
    if (strongVersionPattern.containsMatchIn(outsideQuotes) ||
        coverAnnotationPattern.containsMatchIn(outsideQuotes) ||
        remasterPattern.containsMatchIn(outsideQuotes) ||
        languageOrCleanQualifier.containsMatchIn(outsideQuotes)
    ) {
        return false
    }
    if (bookTitle.containsMatchIn(trimmed) && soundtrackRole.containsMatchIn(outsideBooks)) return true
    if (bareChineseSoundtrack.matches(trimmed)) return true
    if (englishSoundtrack.matches(trimmed)) return true
    return false
}

private fun stripHarmlessTags(input: String): String {
    var text = input.trim()
    // Strip harmless bracketed annotations (iteratively from inner/outer matched pairs).
    while (true) {
        var changed = false
        val openings = mutableListOf<Int>()
        for (i in text.indices) {
            val c = text[i]
            if (c in brackets) {
                openings.add(i)
            } else if (openings.isNotEmpty() && brackets[text[openings.last()]] == c) {
                val open = openings.removeAt(openings.lastIndex)
                val inner = text.substring(open + 1, i).trim()
                if (isHarmlessAnnotation(inner)) {
                    val candidate = text.replaceRange(open, i + 1, " ").replace(whitespace, " ").trim()
                    if (candidate.isNotEmpty()) {
                        text = candidate
                        changed = true
                        break
                    }
                }
            }
        }
        if (!changed) break
    }
    // Strip trailing unbracketed harmless annotations after " - " or Chinese soundtrack tails.
    while (true) {
        var changed = false
        val dashIdx = listOf(" - ", " — ", " – ").maxOfOrNull { text.lastIndexOf(it) } ?: -1
        if (dashIdx > 0) {
            val head = text.substring(0, dashIdx).trim()
            val tail = text.substring(dashIdx + 3).trim()
            if (head.isNotEmpty() && isHarmlessAnnotation(tail)) {
                text = head
                changed = true
            }
        }
        if (!changed) {
            val match = trailingChineseSoundtrack.find(text)
            if (match != null && match.range.first > 0 && isHarmlessAnnotation(match.groupValues[1])) {
                val head = text.substring(0, match.range.first).trim()
                if (head.isNotEmpty()) {
                    text = head
                    changed = true
                }
            }
        }
        if (!changed) break
    }
    return text
}

private data class GuestExtraction(
    val title: String,
    val guests: List<String>,
    val optionalProducers: List<String>,
)

private fun splitGuestAndTrailingVersion(rawGuest: String): Pair<String, String?> {
    guestTrailingVersionDelim.matchEntire(rawGuest.trim())?.let { match ->
        val left = match.groupValues[1].trim()
        val right = match.groupValues[2].trim()
        val rightMasked = maskProtectedTitles(right)
        if (left.isNotEmpty() && (strongVersionPattern.containsMatchIn(rightMasked) || remasterPattern.containsMatchIn(rightMasked))) {
            return left to right
        }
    }
    guestTrailingVersionWord.matchEntire(rawGuest.trim())?.let { match ->
        val left = match.groupValues[1].trim()
        val right = match.groupValues[2].trim()
        if (left.isNotEmpty()) return left to right
    }
    return rawGuest.trim() to null
}

private fun extractTitleGuestsRaw(input: String): GuestExtraction {
    var text = input.trim()
    val guests = mutableListOf<String>()
    val optionalProducers = mutableListOf<String>()

    // 1. Extract guest/producer clauses inside brackets while preserving any sibling version prefix/suffix.
    while (true) {
        var changed = false
        val openings = mutableListOf<Int>()
        for (i in text.indices) {
            val c = text[i]
            if (c in brackets) {
                openings.add(i)
            } else if (openings.isNotEmpty() && brackets[text[openings.last()]] == c) {
                val open = openings.removeAt(openings.lastIndex)
                val inner = text.substring(open + 1, i)
                val marker = bracketFeature.find(inner) ?: continue
                val isProducer = marker.groups[1] != null
                val isWith = marker.groups[2] != null
                val prefix = inner.substring(0, marker.range.first).trim().trimEnd('-', '–', '—', '/', '|', ',', '&').trim()
                // Only treat "with" as a credit marker at bracket start or after a version prefix
                // so bilingual subtitles like "(Dance With Me)" stay intact.
                if (isWith && prefix.isNotEmpty() && !hasSubstantiveVersionHint(prefix)) continue
                val rawGuest = inner.substring(marker.range.last + 1).trim().trimStart(':').trim()
                val (guestPart, trailingVersion) = splitGuestAndTrailingVersion(rawGuest)
                if (guestPart.isNotEmpty()) {
                    if (isProducer) optionalProducers += guestPart else guests += guestPart
                }
                val kept = listOfNotNull(
                    prefix.takeIf(String::isNotEmpty),
                    trailingVersion?.takeIf(String::isNotEmpty),
                ).joinToString(" ")
                val replacement = if (kept.isNotEmpty()) " ($kept) " else " "
                text = text.replaceRange(open, i + 1, replacement).replace(whitespace, " ").trim()
                changed = true
                break
            }
        }
        if (!changed) break
    }

    // 2. Extract unbracketed feat./ft./featuring/w//prod. while preserving any trailing version bracket.
    val bare = bareFeature.find(text)
    if (bare != null && bare.range.first > 0) {
        val isProducer = bare.groups[1] != null
        val head = text.substring(0, bare.range.first).trim()
        var tail = text.substring(bare.range.last + 1).trim().trimStart(':').trim()
        val preservedTail = StringBuilder()
        // Keep trailing brackets containing version/remaster modifiers (e.g. "Song feat. B (Remix)").
        while (tail.isNotEmpty()) {
            val closeChar = tail.last()
            val openChar = brackets.entries.firstOrNull { it.value == closeChar }?.key ?: break
            val openIdx = tail.lastIndexOf(openChar)
            if (openIdx <= 0) break
            val inner = tail.substring(openIdx + 1, tail.length - 1).trim()
            val masked = maskProtectedTitles(inner)
            if (strongVersionPattern.containsMatchIn(masked) || remasterPattern.containsMatchIn(masked)) {
                preservedTail.insert(0, " ${tail.substring(openIdx)}")
                tail = tail.substring(0, openIdx).trim()
            } else {
                break
            }
        }
        val (guestPart, trailingVersion) = splitGuestAndTrailingVersion(tail)
        if (guestPart.isNotEmpty()) {
            if (isProducer) optionalProducers += guestPart else guests += guestPart
        }
        if (trailingVersion != null) preservedTail.insert(0, " ($trailingVersion)")
        text = "$head$preservedTail".replace(whitespace, " ").trim()
    }

    return GuestExtraction(text, guests, optionalProducers)
}

private fun normalizeRemasterOrder(raw: String): String =
    remasterClause.replace(raw) { match ->
        val year = match.groups[1]?.value ?: match.groups[2]?.value
        if (year != null) "remaster $year" else "remaster"
    }

private fun titleKeyOf(raw: String): TitleKey {
    val normalized = normalizeRemasterOrder(raw)
    val std = titleVersionNormalize.replace(key(normalized)) { canonicalVersion(it.value) }.replace(cjkGap, "")
    val cmp = titleVersionNormalize.replace(key(compactForm(normalized))) { canonicalVersion(it.value) }.replace(cjkGap, "")
    return TitleKey(std, cmp)
}

private fun primaryScript(text: String): TextScript {
    var hasLatin = false
    var hasHan = false
    var hasKana = false
    var hasHangul = false
    for (c in text) {
        when {
            c in 'a'..'z' || c in 'A'..'Z' -> hasLatin = true
            c in '\u3040'..'\u30ff' -> hasKana = true
            c in '\uac00'..'\ud7af' -> hasHangul = true
            c in '\u3400'..'\u4dbf' || c in '\u4e00'..'\u9fff' -> hasHan = true
        }
    }
    return when {
        hasHangul -> TextScript.KOREAN
        hasKana -> TextScript.JAPANESE
        hasHan -> TextScript.HAN
        hasLatin -> TextScript.LATIN
        else -> TextScript.OTHER
    }
}

private fun isMeaningfulTitlePart(part: String): Boolean {
    val norm = normalizeLyricText(part)
    if (norm.isEmpty() || nonBilingualQualifier.matches(norm)) return false
    if (hasSubstantiveVersionHint(norm) || hasLanguageOrCleanQualifier(norm)) return false
    val cjk = norm.count { isCjkChar(it) }
    val latin = norm.count { it in 'a'..'z' }
    return cjk >= 1 || latin >= 2
}

internal fun splitBilingualTitleParts(cleanedTitle: String): List<String> {
    val trimmed = cleanedTitle.trim()
    val pair = bracketedPair.matchEntire(trimmed)?.let { it.groupValues[1].trim() to it.groupValues[2].trim() }
        ?: slashPair.matchEntire(trimmed)?.let { it.groupValues[1].trim() to it.groupValues[2].trim() }
        ?: return emptyList()
    val (first, second) = pair
    if (!isMeaningfulTitlePart(first) || !isMeaningfulTitlePart(second)) return emptyList()
    val leftScript = primaryScript(first)
    val rightScript = primaryScript(second)
    if (leftScript == TextScript.OTHER || rightScript == TextScript.OTHER || leftScript == rightScript) {
        return emptyList()
    }
    return listOf(first, second)
}

internal fun parseLyricTitle(raw: String): ParsedTitle {
    val normalized = normalizeLyricText(raw)
    val strippedFirst = stripHarmlessTags(normalized)
    val extracted = extractTitleGuestsRaw(strippedFirst)
    val cleaned = stripHarmlessTags(extracted.title)
    val masked = maskProtectedTitles(cleaned)
    val strongModifiers = buildSet {
        for (match in strongVersionPattern.findAll(masked)) {
            add(canonicalVersion(match.value))
        }
    }
    val hasRemaster = remasterPattern.containsMatchIn(masked)
    val fullKey = titleKeyOf(cleaned)
    val baseKey = if (hasRemaster) {
        val withoutRemaster = titleKeyOf(remasterClause.replace(cleaned, " "))
        if (withoutRemaster.isEmpty()) fullKey else withoutRemaster
    } else {
        fullKey
    }
    val effectiveHasRemaster = hasRemaster && baseKey != fullKey
    val bilingualKeys = splitBilingualTitleParts(cleaned)
        .map(::titleKeyOf)
        .filter { !it.isEmpty() && !it.matches(fullKey) }
    val guests = extracted.guests.flatMap { parseArtistText(it).parts }.distinctBy { it.standard }
    val optionalProducers = extracted.optionalProducers.flatMap { parseArtistText(it).parts }.distinctBy { it.standard }
    return ParsedTitle(
        key = fullKey,
        baseKey = baseKey,
        bilingualKeys = bilingualKeys,
        strongModifiers = strongModifiers,
        hasRemaster = effectiveHasRemaster,
        guests = guests,
        optionalProducers = optionalProducers,
    )
}

/** Cleans a title for platform search while keeping original casing/script and strong version markers. */
internal fun cleanSearchTitle(raw: String): String {
    val nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC).replace(whitespace, " ").trim()
    if (nfkc.isEmpty()) return ""
    val strippedFirst = stripHarmlessTags(nfkc)
    val extracted = extractTitleGuestsRaw(strippedFirst)
    var cleaned = stripHarmlessTags(extracted.title)
    // Strip soft remaster tags from search queries so both remastered and original entries are recalled.
    if (remasterPattern.containsMatchIn(maskProtectedTitles(cleaned))) {
        val noRemaster = remasterClause.replace(cleaned, " ")
            .replace(Regex("""[\(\[【]\s*[\)\]】]"""), " ")
            .replace(Regex("""\s*[-–—/|]\s*$"""), "")
            .replace(whitespace, " ")
            .trim()
        if (noRemaster.isNotEmpty()) cleaned = noRemaster
    }
    cleaned = cleaned.trimEnd('-', '–', '—', '/', '|').trim()
    return cleaned.ifEmpty { nfkc }
}

/** Extracts the leading primary artist for platform search without breaking names like AC/DC. */
internal fun primarySearchArtist(raw: String): String {
    val nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC).replace(whitespace, " ").trim()
    if (nfkc.isEmpty()) return ""
    val beforeFeature = artistFeature.find(nfkc)?.let { nfkc.substring(0, it.range.first).trim() }
        ?.takeIf(String::isNotEmpty) ?: nfkc
    return beforeFeature.split(searchArtistSeparators)
        .map(String::trim)
        .firstOrNull(String::isNotEmpty)
        ?: nfkc
}

private fun isCjkChar(c: Char): Boolean =
    c in '\u3040'..'\u30ff' || c in '\u3400'..'\u4dbf' || c in '\u4e00'..'\u9fff' || c in '\uac00'..'\ud7af'

internal fun isDistinctiveTitle(raw: String): Boolean {
    val parsed = parseLyricTitle(raw)
    val base = parsed.baseKey.standard
    if (base.isEmpty() || base in genericTitles) return false
    val withoutVersions = titleVersionNormalize.replace(base, " ").replace(whitespace, " ").trim()
    if (withoutVersions.isEmpty() || withoutVersions in genericTitles) return false
    val cjkCount = withoutVersions.count(::isCjkChar)
    val latinCount = withoutVersions.count { it in 'a'..'z' }
    return cjkCount >= 2 || latinCount >= 4
}

internal fun albumKey(raw: String): TitleKey {
    var text = normalizeLyricText(raw)
    if (text.isEmpty()) return TitleKey("", "")
    text = albumSuffixBracket.replace(text, " ")
    text = albumSuffixDash.replace(text, "").trim()
    val std = key(text).replace(cjkGap, "")
    val cmp = key(compactForm(text)).replace(cjkGap, "")
    return TitleKey(std, cmp)
}

internal fun scriptSetOf(raw: String): Set<String> {
    val norm = normalizeLyricText(raw)
    return buildSet {
        for (c in norm) {
            when {
                c in 'a'..'z' -> add("LATIN")
                c in '\u3040'..'\u30ff' -> add("KANA")
                c in '\uac00'..'\ud7af' -> add("HANGUL")
                c in '\u3400'..'\u4dbf' || c in '\u4e00'..'\u9fff' -> add("HAN")
            }
        }
    }
}

private fun isValidBilingualPair(left: String, right: String): Boolean {
    if (left.isEmpty() || right.isEmpty() || left == right) return false
    val ls = primaryScript(left)
    val rs = primaryScript(right)
    if (ls == TextScript.OTHER || rs == TextScript.OTHER || ls == rs) return false
    fun sideOk(text: String, script: TextScript): Boolean = when (script) {
        TextScript.LATIN -> text.count { it in 'a'..'z' } >= 2
        TextScript.HAN, TextScript.JAPANESE, TextScript.KOREAN -> text.count(::isCjkChar) >= 2
        TextScript.OTHER -> false
    }
    return sideOk(left, ls) && sideOk(right, rs)
}

private fun unbracketedBilingual(keyed: String): Pair<String, String>? {
    val pair = latinCjk.matchEntire(keyed)?.let { it.groupValues[1] to it.groupValues[2] }
        ?: cjkLatin.matchEntire(keyed)?.let { it.groupValues[2] to it.groupValues[1] }
        ?: return null
    return pair.takeIf { it.first.count { c -> c in 'a'..'z' } >= 2 }
}

private fun buildCredit(normalizedRaw: String, preserveSeparatorSpace: Boolean): Credit? {
    if (normalizedRaw.isBlank()) return null
    val bracketMatch = bracketedPair.matchEntire(normalizedRaw)
    val bracketStd = bracketMatch?.let { match ->
        val left = key(match.groupValues[1]).replace(cjkGap, "")
        val right = key(match.groupValues[2]).replace(cjkGap, "")
        if (isValidBilingualPair(left, right)) left to right else null
    }
    val bracketCmp = bracketMatch?.let { match ->
        val left = key(compactForm(match.groupValues[1])).replace(cjkGap, "")
        val right = key(compactForm(match.groupValues[2])).replace(cjkGap, "")
        if (isValidBilingualPair(left, right)) left to right else null
    }
    val std = if (preserveSeparatorSpace) {
        key(normalizedRaw.replace(cjkGap, ""))
    } else {
        key(normalizedRaw).replace(cjkGap, "")
    }
    val cmp = if (preserveSeparatorSpace) {
        key(compactForm(normalizedRaw.replace(cjkGap, "")))
    } else {
        key(compactForm(normalizedRaw)).replace(cjkGap, "")
    }
    if (std.isEmpty() && cmp.isEmpty()) return null
    return Credit(
        standard = std,
        compact = cmp,
        bilingual = bracketStd ?: unbracketedBilingual(std),
        compactBilingual = bracketCmp ?: unbracketedBilingual(cmp),
    )
}

internal fun parseArtistText(raw: String): ParsedArtistText {
    val normalized = normalizeLyricText(raw)
    if (normalized.isEmpty()) return ParsedArtistText(null, emptyList())
    val hasSep = artistSeparators.containsMatchIn(normalized)
    val whole = buildCredit(normalized, preserveSeparatorSpace = hasSep)
    val parts = normalized.replace(artistFeature, ",")
        .split(artistSeparators)
        .mapNotNull { segment -> buildCredit(segment.trim(), preserveSeparatorSpace = false) }
        .distinctBy { it.standard }
    return ParsedArtistText(whole, parts)
}

private fun pairEquals(a: Pair<String, String>, b: Pair<String, String>): Boolean =
    (a.first == b.first && a.second == b.second) || (a.first == b.second && a.second == b.first)

private fun pairContains(pair: Pair<String, String>, single: String): Boolean =
    single == pair.first || single == pair.second

internal fun creditMatches(a: Credit, b: Credit): Boolean {
    if (a.standard == b.standard || a.compact == b.compact ||
        a.standard == b.compact || a.compact == b.standard
    ) return true
    val left = listOfNotNull(a.bilingual, a.compactBilingual)
    val right = listOfNotNull(b.bilingual, b.compactBilingual)
    return when {
        left.isNotEmpty() && right.isNotEmpty() -> left.any { l -> right.any { r -> pairEquals(l, r) } }
        left.isNotEmpty() -> left.any { l -> pairContains(l, b.standard) || pairContains(l, b.compact) }
        right.isNotEmpty() -> right.any { r -> pairContains(r, a.standard) || pairContains(r, a.compact) }
        else -> false
    }
}

private fun distinctCredits(list: List<Credit>): List<Credit> {
    val result = mutableListOf<Credit>()
    for (credit in list) {
        if (result.none { it.standard == credit.standard }) result += credit
    }
    return result
}

private fun findSubsetsMatching(
    aliasParts: List<Credit>,
    targets: List<Credit>,
    used: BooleanArray,
    partIdx: Int,
    chosen: IntArray,
    out: MutableList<IntArray>,
) {
    if (partIdx == aliasParts.size) {
        out += chosen.copyOf()
        return
    }
    val credit = aliasParts[partIdx]
    for (t in targets.indices) {
        if (!used[t] && creditMatches(credit, targets[t])) {
            used[t] = true
            chosen[partIdx] = t
            findSubsetsMatching(aliasParts, targets, used, partIdx + 1, chosen, out)
            used[t] = false
        }
    }
}

/**
 * Matches per-singer alias slots directly against expected query credits without
 * expanding a Cartesian product across artists.
 */
internal fun artistSlotsMatchExact(
    candidateSlots: List<List<ParsedArtistText>>,
    candidateOptionalSlots: List<List<ParsedArtistText>>,
    queryWhole: Credit?,
    queryRequired: List<Credit>,
    queryOptional: List<Credit>,
): Boolean {
    if (candidateSlots.isEmpty() || queryRequired.isEmpty()) return false
    // Whole-string fast path preserves single-artist names with internal punctuation
    // (e.g. "Tyler, The Creator", "Earth, Wind & Fire", "AC/DC").
    if (candidateSlots.size == 1 && queryWhole != null &&
        candidateSlots[0].any { alias -> alias.whole != null && creditMatches(alias.whole, queryWhole) }
    ) {
        return true
    }
    val allTargets = distinctCredits(queryRequired + queryOptional)
    val requiredCount = queryRequired.size

    // Precompute the distinct index subsets each slot can consume in `allTargets`.
    fun slotOptions(slot: List<ParsedArtistText>): List<IntArray> {
        val options = mutableListOf<IntArray>()
        val seenKeys = HashSet<String>()
        for (alias in slot) {
            val parts = alias.parts
            if (parts.isEmpty() || parts.size > allTargets.size) continue
            val found = mutableListOf<IntArray>()
            findSubsetsMatching(parts, allTargets, BooleanArray(allTargets.size), 0, IntArray(parts.size), found)
            for (combo in found) {
                combo.sort()
                if (seenKeys.add(combo.contentToString())) options += combo
            }
        }
        return options
    }

    val requiredOptions = candidateSlots.map(::slotOptions)
    if (requiredOptions.any { it.isEmpty() }) return false
    val optionalOptions = candidateOptionalSlots.map(::slotOptions)

    val used = BooleanArray(allTargets.size)
    fun allRequiredCovered(): Boolean {
        for (i in 0 until requiredCount) {
            if (!used[i]) return false
        }
        return true
    }

    fun matchOptional(optIdx: Int): Boolean {
        if (allRequiredCovered()) return true
        if (optIdx == optionalOptions.size) return false
        // Skip this optional slot or use it to satisfy remaining required query credits.
        if (matchOptional(optIdx + 1)) return true
        for (option in optionalOptions[optIdx]) {
            if (option.any { used[it] }) continue
            for (idx in option) used[idx] = true
            if (matchOptional(optIdx + 1)) return true
            for (idx in option) used[idx] = false
        }
        return false
    }

    fun matchRequired(slotIdx: Int): Boolean {
        if (slotIdx == requiredOptions.size) {
            return matchOptional(0)
        }
        for (option in requiredOptions[slotIdx]) {
            if (option.any { used[it] }) continue
            for (idx in option) used[idx] = true
            if (matchRequired(slotIdx + 1)) return true
            for (idx in option) used[idx] = false
        }
        return false
    }

    return matchRequired(0)
}

internal fun artistSlotsOverlap(
    candidateSlots: List<List<ParsedArtistText>>,
    queryWhole: Credit?,
    queryRequired: List<Credit>,
): Boolean {
    if (candidateSlots.isEmpty() || queryRequired.isEmpty()) return false
    val candidateHasMulti = candidateSlots.size >= 2 ||
        candidateSlots.any { slot -> slot.any { it.parts.size >= 2 } }
    if (!candidateHasMulti && queryRequired.size < 2) return false
    return candidateSlots.any { slot ->
        slot.any { alias ->
            (queryWhole != null && alias.whole != null && creditMatches(alias.whole, queryWhole)) ||
                alias.parts.any { cand -> queryRequired.any { expected -> creditMatches(cand, expected) } }
        }
    }
}

internal class LyricsTextMatcher(query: LyricsTextMatch) {
    private val title = parseLyricTitle(query.title)
    private val artistParsed = parseArtistText(query.artist)
    private val queryWhole = artistParsed.whole.takeIf { title.guests.isEmpty() }
    private val requiredArtists = distinctCredits(artistParsed.parts + title.guests)
    private val optionalProducers = distinctCredits(title.optionalProducers)
    private val modifiers = title.allModifiers

    fun matches(titles: List<String>, artists: List<String>, allowSharedArtist: Boolean = false): Boolean {
        if (title.key.isEmpty() || requiredArtists.isEmpty() || artists.isEmpty()) return false
        val aliases = titles.map(::parseLyricTitle)
        val matching = aliases.filter { it.key.matches(title.key) }
        if (matching.isEmpty() || aliases.any { it.allModifiers != modifiers }) return false
        val people = artists.map(::parseArtistText).filter { !it.isEmpty() }
        if (people.isEmpty()) return false
        return matching.any { parsed ->
            val guestSlots = parsed.guests
                .filter { guest -> people.none { p -> p.parts.any { creditMatches(it, guest) } } }
                .map { listOf(ParsedArtistText(it, listOf(it))) }
            val optionalSlots = parsed.optionalProducers
                .filter { prod -> people.none { p -> p.parts.any { creditMatches(it, prod) } } }
                .map { listOf(ParsedArtistText(it, listOf(it))) }
            val combinedSlots = people.map { listOf(it) } + guestSlots
            // A list can contain individual credits or alternate spellings of one credit.
            artistSlotsMatchExact(combinedSlots, optionalSlots, queryWhole, requiredArtists, optionalProducers) ||
                people.any { single ->
                    val singleGuests = parsed.guests
                        .filter { guest -> single.parts.none { creditMatches(it, guest) } }
                        .map { listOf(ParsedArtistText(it, listOf(it))) }
                    artistSlotsMatchExact(
                        listOf(listOf(single)) + singleGuests,
                        optionalSlots,
                        queryWhole,
                        requiredArtists,
                        optionalProducers,
                    )
                } ||
                (allowSharedArtist && artistSlotsOverlap(combinedSlots, queryWhole, requiredArtists))
        }
    }
}
