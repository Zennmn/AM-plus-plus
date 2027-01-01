package dev.amenhancer.module.lyrics

import dev.amenhancer.module.lyrics.ChineseLyricsPronunciation.TransliterationPolicy
import dev.amenhancer.module.model.LyricsTextMatch
import java.lang.Character.UnicodeScript
import java.text.Normalizer
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * One context-aware transliteration pass over a Line/Word TTML document.
 *
 * The body remains byte-for-byte unchanged apart from keys that must be
 * generated so the new Apple transliteration track can refer to each line.
 * Existing translations and pronunciation are preserved; a usable
 * pronunciation anywhere in the song means no request is prepared.
 */
public class LlmTransliterationDocument private constructor(
    private val document: TransliterationDocument,
    private val vocalRange: IntRange,
    policy: TransliterationPolicy,
) {
    private val hidden = mutableSetOf<String>()
    private val cantoneseCandidates = mutableSetOf<String>()
    private var hasLatin = false

    // Keep original group IDs. A local main voice must not renumber its backing vocals.
    private val items = buildMap {
        for (lineIndex in vocalRange) {
            val line = document.lines[lineIndex]
            line.groups.forEachIndexed { index, group ->
                val id = line.groupId(index)
                val language = group.language ?: line.language
                var han = false
                var other = false
                for (unit in group.units) {
                    val text = unit.source
                    var offset = 0
                    while (offset < text.length) {
                        val cp = text.codePointAt(offset)
                        offset += Character.charCount(cp)
                        val letter = Character.isLetter(cp)
                        if (!letter && Character.getType(cp) !in MARK_TYPES) continue
                        when (UnicodeScript.of(cp)) {
                            UnicodeScript.LATIN -> if (letter) hasLatin = true
                            UnicodeScript.COMMON, UnicodeScript.INHERITED -> Unit
                            UnicodeScript.HAN -> han = true
                            else -> other = true
                        }
                    }
                }
                if (!han && !other) return@forEachIndexed
                if (policy.filtered && han && !other &&
                    ChineseLyricsPronunciation.isChineseVocal(language, document.language)
                ) {
                    if (policy == TransliterationPolicy.FILTERED_CANTONESE &&
                        !ChineseLyricsPronunciation.isNonCantonese(language.orEmpty())
                    ) {
                        cantoneseCandidates += id
                    } else {
                        hidden += id
                        return@forEachIndexed
                    }
                }
                put(id, group to language)
            }
        }
    }

    public val sourceLanguage: String? get() = document.language
    public val hasRequests: Boolean get() = items.isNotEmpty()
    public val isLatinOnly: Boolean get() = hasLatin && !hasRequests && hidden.isEmpty()
    public val onlyCantoneseCandidates: Boolean get() = hasRequests && items.size == cantoneseCandidates.size

    internal fun isWithinInputBounds(maxUnits: Int, maxUnitChars: Int, maxTotalChars: Int): Boolean {
        var units = 0
        var totalChars = 0
        for ((group, _) in items.values) {
            for (unit in group.units) {
                units += 1
                if (units > maxUnits || unit.source.length > maxUnitChars) return false
                totalChars += unit.source.length
                if (totalChars > maxTotalChars) return false
            }
        }
        return units > 0
    }

    internal fun prompt(title: String?, artist: String?, cantoneseOnly: Boolean = false): String {
        val hasTitle = !title.isNullOrBlank()
        val hasArtist = !artist.isNullOrBlank()
        val checkCantonese = cantoneseOnly || cantoneseCandidates.isNotEmpty()
        val songContext = if ((hasTitle && hasArtist) || (checkCantonese && (hasTitle || hasArtist))) {
            "Song: title=${JSONObject.quote(title)}, artist=${JSONObject.quote(artist)}"
        } else {
            "Song: none"
        }
        val task = if (cantoneseOnly) {
            """Identify the sung variety from the song metadata, vocabulary, and rhymes (treat simplified and
traditional script as neutral). For Cantonese, transliterate into Jyutping without tone numbers;
for Mandarin or any other variety, return only {"skip":true}."""
        } else if (cantoneseCandidates.isNotEmpty()) {
            """Transliterate every unmarked item. For items marked cantonese_only, use the song metadata,
vocabulary and rhymes to identify Cantonese. If Cantonese, include those items in Jyutping without
tone numbers and set lang to "$JYUTPING_LANGUAGE". Otherwise omit only those marked items and set
lang from the remaining lyrics. Never skip the whole response."""
        } else {
            """Convert the lyrics to a consistent Latin-script reading from sentence and musical context,
then project it onto the supplied units."""
        }
        val langRule = when {
            cantoneseOnly -> """Use "$JYUTPING_LANGUAGE" as lang (omit all other fields when skipping)."""
            cantoneseCandidates.isNotEmpty() || hidden.isNotEmpty() ->
                """Use the Latin BCP 47 tag of the returned groups only. Omitted Mandarin lines must not determine lang."""
            else -> """Use an explicit Latin BCP 47 lang tag (e.g. ja-Latn, ko-Latn, zh-Latn, ru-Latn)."""
        }
        val exampleLanguage = if (cantoneseOnly) JYUTPING_LANGUAGE else "ja-Latn"
        val (exampleInput, exampleOutput) = when {
            document.timing == TransliterationTiming.LINE && cantoneseOnly ->
                """{"items":[{"id":"G1","count":1,"units":["我愛你"]}]}""" to
                    """{"lang":"$exampleLanguage","items":[{"id":"G1","readings":["ngo oi nei"]}]}"""
            document.timing == TransliterationTiming.LINE ->
                """{"items":[{"id":"G1","count":1,"units":["映画の中"]}]}""" to
                    """{"lang":"$exampleLanguage","items":[{"id":"G1","readings":["eiga no naka"]}]}"""
            cantoneseOnly ->
                """{"items":[{"id":"G1","count":3,"units":["我","愛","你"]}]}""" to
                    """{"lang":"$exampleLanguage","items":[{"id":"G1","readings":["ngo ","oi ","nei"]}]}"""
            else ->
                """{"items":[{"id":"G1","count":4,"units":["映","画","の","中、"]},{"id":"G2","count":2,"units":["っと","ない？"]}]}""" to
                    """{"lang":"$exampleLanguage","items":[{"id":"G1","readings":["ei","ga ","no ","naka"]},{"id":"G2","readings":["tto ","nai"]}]}"""
        }
        val sourceHint = document.language?.takeIf { it.isNotBlank() && it != "und" }
        val context = if (sourceHint != null) {
            "$songContext\nMain language hint: $sourceHint"
        } else {
            songContext
        }
        val input = promptInput(items.keys)
        return """### TASK
$task
$context

### RULES
Only the supplied vocal groups need readings. IDs can have gaps. Do not add missing groups.
${coreRules(cantoneseOnly)}

### OUTPUT
Return only JSON, with no Markdown or explanation. $langRule
Example input:
$exampleInput
Example output:
$exampleOutput

### INPUT
$input"""
    }

    private fun coreRules(cantoneseOnly: Boolean): String {
        val timingRule = if (document.timing == TransliterationTiming.WORD) {
            "- Return exactly count strings per item, one per unit in order. Never split a multi-character or punctuated unit into extra strings. Put word-boundary spaces at reading edges."
        } else {
            "- Return one whole-line reading per item (count strings per item)."
        }
        val languageRule = if (cantoneseOnly) {
            """- Use Jyutping without tone numbers (lang "$JYUTPING_LANGUAGE")."""
        } else {
            """- Read each item in its own language using the lyrics and any language_hint. The song's main language may differ. Keep spelling consistent across repeated lines.
- Japanese: Hepburn with ASCII long vowels (ou/uu/aa, never ō/ū/ā); particles は->wa, へ->e, を->o; distribute split words, っ, and ー across every unit (知|っ|て->shi|t|te, 今|日->kyo|u, 絶|対->zet|tai) and keep single-unit readings whole (今日->kyou).
- Chinese: Hanyu Pinyin for Mandarin; Jyutping without tone numbers for Cantonese (lang "$JYUTPING_LANGUAGE"), distinguished by metadata and vocabulary rather than script. Other languages: consistent Latin transliteration."""
        }
        return """$timingRule
- Decide each word's pronunciation in sentence context before assigning readings. Every sung unit must have a visible Latin reading—never return "" or "\u200B" for a kanji/kana/letter unit; use "\u200B" only for a standalone punctuation/symbol unit.
- Strip non-Latin punctuation and brackets while preserving word boundaries and linguistic apostrophes (e.g. shin'ya). Copy Latin-script text, including split English syllables, verbatim.
$languageRule"""
    }

    private fun promptInput(ids: Set<String>, issues: Map<String, ReadingIssue> = emptyMap()): JSONObject {
        val rows = JSONArray()
        for (id in ids) {
            val (group, languageHint) = items.getValue(id)
            val issue = issues[id]
            val units = JSONArray()
            group.units.forEachIndexed { index, unit ->
                units.put(if (issue == null) unit.source else "$index:${unit.source}")
            }
            val row = JSONObject()
                .put("id", id)
                .put("count", group.units.size)
                .put("units", units)
            val hint = if (issue != null && id in cantoneseCandidates) "yue" else languageHint
            hint?.takeIf(String::isNotBlank)?.let { row.put("language_hint", it) }
            if (issue == null && !onlyCantoneseCandidates && id in cantoneseCandidates) row.put("cantonese_only", true)
            issue?.let { row.put("reason", it.repairHint) }
            rows.put(row)
        }
        return JSONObject()
            .put("timing", if (document.timing == TransliterationTiming.WORD) "Word" else "Line")
            .put("items", rows)
    }

    /** Keep valid groups and optionally request one correction before writing the track. */
    internal fun withResponse(
        answer: JSONObject,
        onInvalid: (String) -> Unit = {},
        repair: ((String) -> JSONObject?)? = null,
    ): String? {
        fun invalid(reason: String): String? {
            onInvalid(reason)
            return null
        }

        val language = normalizeLatinLanguageTag(answer.opt("lang") as? String) ?: return invalid("bad_language")
        val omitted = if (onlyCantoneseCandidates || ChineseLyricsPronunciation.isCantonese(language)) {
            emptySet()
        } else cantoneseCandidates
        val required = if (omitted.isEmpty()) items.keys else items.keys - omitted
        if (required.isEmpty()) return invalid("no_readings")
        val first = validateItems(answer, required) ?: return invalid("bad_items")
        val readings = if (first.issues.isEmpty()) {
            first.readings
        } else {
            if (repair == null) return invalid(first.diagnostic())
            val input = promptInput(first.issues.keys, first.issues)
            val repairLanguage = if (cantoneseCandidates.isNotEmpty() && !onlyCantoneseCandidates) {
                "each item's language and language_hint"
            } else language
            val jyutpingOnly = ChineseLyricsPronunciation.isCantonese(language) &&
                (cantoneseCandidates.isEmpty() || cantoneseCandidates.containsAll(first.issues.keys))
            val correction = repair(
                """Repair only the items below using $repairLanguage (unit prefixes like "0:" are indexes).
Return only JSON {"items":[{"id":"G1","readings":["..."]}]} using the actual IDs.

### RULES
${coreRules(jyutpingOnly)}

### INPUT
$input""",
            ) ?: return null
            val repaired = validateItems(correction, first.issues.keys) ?: return invalid("bad_items")
            if (repaired.issues.isNotEmpty()) return invalid(repaired.diagnostic())
            first.readings + repaired.readings
        }
        val track = renderTrack(document, language, readings, vocalRange, hidden + omitted)
        return injectTrack(document, track)?.takeIf(TtmlInputPolicy::isAcceptable) ?: invalid("inject_failed")
    }

    private fun validateItems(answer: JSONObject, ids: Set<String>): ValidatedItems? {
        val rows = answer.optJSONArray("items") ?: return null
        val byId = HashMap<String, JSONObject>()
        val duplicates = HashSet<String>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val id = row.opt("id") as? String ?: continue
            if (id in ids && byId.put(id, row) != null) duplicates += id
        }

        val readings = HashMap<String, List<String>>(ids.size)
        val issues = linkedMapOf<String, ReadingIssue>()
        for (id in ids) {
            val row = byId[id]
            val units = items.getValue(id).first.units
            val raw = row?.optJSONArray("readings")
            val values = ArrayList<String>(units.size)
            val issue = when {
                id in duplicates -> ReadingIssue("duplicate_item=$id", "duplicate ID, return it once")
                row == null -> ReadingIssue("missing_item", "missing item")
                raw == null -> ReadingIssue("missing_readings=$id", "missing readings array")
                raw.length() != units.size -> ReadingIssue(
                    "unit_count=$id(${raw.length()}/${units.size})",
                    "expected ${units.size} readings, got ${raw.length()}",
                )
                else -> readUnits(id, units, raw, values)
            }
            if (issue == null) readings[id] = values else issues[id] = issue
        }
        return ValidatedItems(readings, issues)
    }

    public companion object {
        private val MARK_TYPES = setOf(
            Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(),
        )

        /** Shared with the status presenter; uses the same existing-track rule as generation. */
        public fun hasPronunciation(ttml: String): Boolean =
            TtmlInputPolicy.isAcceptable(ttml) && hasUsablePronunciation(ttml)

        /** Inspect once and return the eligible transliteration pass, or null when it is unsafe. */
        public fun prepare(
            ttml: String,
            identities: List<LyricsTextMatch> = emptyList(),
            policy: TransliterationPolicy = TransliterationPolicy.STANDARD,
        ): LlmTransliterationDocument? {
            if (policy == TransliterationPolicy.HIDDEN || !TtmlInputPolicy.isAcceptable(ttml)) return null
            if (hasUsablePronunciation(ttml)) return null
            val document = parseDocument(ttml) ?: return null
            val vocalRange = document.vocalRange(identities)
            if (vocalRange.none { index ->
                    document.lines[index].groups.any { group -> group.units.isNotEmpty() }
                }
            ) {
                return null
            }
            return LlmTransliterationDocument(document, vocalRange, policy)
        }
    }
}

/** Add a generated pronunciation track without disturbing a translated or original body. */
public object LlmLyricsTrackComposer {
    /**
     * Use [translated] when present and otherwise [original]. A missing
     * [transliterated] document returns that base immediately, so translation
     * remains usable even when transliteration cannot parse the lyrics.
     */
    public fun compose(
        original: String,
        translated: String?,
        transliterated: String?,
        identities: List<LyricsTextMatch> = emptyList(),
    ): String? {
        if (!TtmlInputPolicy.isAcceptable(original)) return null
        val base = translated ?: original
        if (!TtmlInputPolicy.isAcceptable(base)) return null
        if (transliterated.isNullOrBlank()) return base
        if (!TtmlInputPolicy.isAcceptable(transliterated)) return null

        if (hasUsablePronunciation(base)) return base
        val baseDocument = parseDocument(base) ?: return null
        val sourceDocument = parseDocument(transliterated) ?: return null
        if (!sameLyrics(baseDocument, sourceDocument)) return null
        val track = parseTransliterationTrack(sourceDocument) ?: return null
        if (!trackMatchesDocument(track, sourceDocument, identities)) return null
        return injectTrack(baseDocument, track.raw)
            ?.takeIf(TtmlInputPolicy::isAcceptable)
    }
}

private enum class TransliterationTiming {
    WORD,
    LINE,
}

private data class TransliterationDocument(
    val ttml: String,
    val root: TtmlElement,
    val head: TtmlElement?,
    val body: TtmlElement,
    val timing: TransliterationTiming,
    val language: String?,
    val lines: List<TransliterationLine>,
)

private data class TransliterationLine(
    val key: String,
    val keyInsertion: Int,
    val language: String?,
    val firstGroupNumber: Int,
    val groups: List<TransliterationGroup>,
) {
    fun groupId(index: Int): String = "G${firstGroupNumber + index}"
}

private data class TransliterationGroup(
    val background: Boolean,
    val begin: String?,
    val end: String?,
    val units: List<TransliterationUnit>,
    val language: String? = null,
)

private data class TransliterationUnit(
    val source: String,
    val begin: String,
    val end: String,
    val afterRaw: String,
)

private data class ReadingIssue(val detail: String, val repairHint: String)

private data class ValidatedItems(
    val readings: Map<String, List<String>>,
    val issues: Map<String, ReadingIssue>,
) {
    fun diagnostic(): String = buildList {
        val (missing, invalid) = issues.values.partition { it.detail == "missing_item" }
        if (missing.isNotEmpty()) add("missing_items=${missing.size}")
        addAll(invalid.take(3).map(ReadingIssue::detail))
        if (invalid.size > 3) add("more_items=${invalid.size - 3}")
    }.joinToString(" ")
}

private data class ParagraphShape(
    val tag: TtmlTag,
    val element: TtmlElement,
    val begin: String,
    val end: String?,
    val declaredKey: String?,
    val decodedKey: String?,
    val keyInsertion: Int,
    val language: String?,
)

private data class RawChild(
    val tag: TtmlTag,
    val element: TtmlElement,
    val tail: String,
)

private data class MutableRawChild(
    val tag: TtmlTag,
    val element: TtmlElement,
    var tail: String = "",
)

private data class ElementLookup(
    val element: TtmlElement? = null,
    val valid: Boolean = true,
)

private data class TrackEdit(
    val start: Int,
    val end: Int,
    val replacement: String = "",
)

private data class ParsedTrack(
    val raw: String,
    val texts: List<TrackText>,
)

private data class TrackText(
    val key: String,
    val spans: List<TrackSpan>,
)

private data class TrackSpan(
    val begin: String,
    val end: String,
    val background: Boolean,
)

private val END_ATTRIBUTE = attributePattern("end")
private val FOR_ATTRIBUTE = attributePattern("for")
private val DEFAULT_NAMESPACE_ATTRIBUTE = attributePattern("xmlns")
private val WHITESPACE = Regex("\\s+")
internal const val JYUTPING_LANGUAGE = "zh-Latn-jyutping"
private val LATIN_LANGUAGE = Regex(
    "[A-Za-z]{2,8}-Latn(?:-[A-Za-z0-9]{1,8})*",
    RegexOption.IGNORE_CASE,
)
private val SHORT_LANGUAGE = Regex("([A-Za-z]{2,3})(?:-[A-Za-z]{4})?(?:-(?:[A-Za-z]{2}|[0-9]{3}))?")
private const val ZERO_WIDTH_SPACE = '\u200B'

private fun timingOf(root: TtmlElement): TransliterationTiming? = when (
    attribute(root.attributes, TIMING_ATTRIBUTE)?.trim()?.lowercase(Locale.ROOT)
) {
    "word" -> TransliterationTiming.WORD
    "line" -> TransliterationTiming.LINE
    else -> null
}

private fun parseDocument(ttml: String): TransliterationDocument? {
    if (!TtmlInputPolicy.isAcceptable(ttml)) return null
    val lower = ttml.lowercase(Locale.ROOT)
    if (lower.contains("<!doctype") || lower.contains("<!entity")) return null

    val root = uniqueElement(ttml, "tt", 0, ttml.length)
        .takeIf(ElementLookup::valid)?.element ?: return null
    val timing = timingOf(root) ?: return null
    val headLookup = uniqueElement(ttml, "head", root.contentStart, root.contentEnd)
    if (!headLookup.valid) return null
    val body = uniqueElement(ttml, "body", root.contentStart, root.contentEnd)
        .takeIf(ElementLookup::valid)?.element ?: return null
    val paragraphs = paragraphs(ttml, body) ?: return null
    if (paragraphs.isEmpty()) return null
    val lines = resolveLines(ttml, paragraphs, timing) ?: return null
    return TransliterationDocument(
        ttml = ttml,
        root = root,
        head = headLookup.element,
        body = body,
        timing = timing,
        language = languageOf(root.attributes),
        lines = lines,
    )
}

private fun paragraphs(ttml: String, body: TtmlElement): List<ParagraphShape>? {
    val result = mutableListOf<ParagraphShape>()
    val divStack = ArrayDeque<String>()
    var index = body.contentStart

    fun whitespaceOnly(from: Int, to: Int): Boolean =
        from >= to || decodeEntities(ttml.substring(from, to)).all(Char::isWhitespace)

    while (index < body.contentEnd) {
        val open = ttml.indexOf('<', index)
        if (open < 0 || open >= body.contentEnd) {
            if (!whitespaceOnly(index, body.contentEnd)) return null
            break
        }
        if (!whitespaceOnly(index, open)) return null
        val literal = TtmlScanner.literalEnd(ttml, open)
        if (literal > 0) {
            if (ttml.startsWith(CDATA_OPEN, open)) {
                val literalEnd = ttml.indexOf(CDATA_CLOSE, open + CDATA_OPEN.length)
                if (literalEnd < 0) return null
                val value = ttml.substring(open + CDATA_OPEN.length, literalEnd)
                if (!value.all(Char::isWhitespace)) return null
            }
            index = literal
            continue
        }
        val end = TtmlScanner.tagEnd(ttml, open)
        if (end < 0 || end >= body.contentEnd) return null
        val tag = TtmlScanner.tag(ttml, open, end)
        val name = localName(tag.name).lowercase(Locale.ROOT)
        if (tag.closing) {
            if (name != "div" || divStack.isEmpty() || divStack.last() != name) return null
            divStack.removeLast()
            index = end + 1
            continue
        }
        when (name) {
            "div" -> if (!tag.selfClosing) divStack.addLast(name)
            "p" -> {
                if (divStack.any { it != "div" }) return null
                val element = TtmlScanner.elementAt(ttml, tag) ?: return null
                val begin = attribute(tag.attributes, BEGIN_ATTRIBUTE)?.trim()
                    ?.takeIf(String::isNotEmpty) ?: return null
                if (!isClock(begin)) return null
                val declaredEnd = attribute(tag.attributes, END_ATTRIBUTE)?.trim()
                    ?.takeIf(String::isNotEmpty)
                if (declaredEnd != null && !isClock(declaredEnd)) return null
                val declaredKey = attribute(tag.attributes, KEY_ATTRIBUTE)
                    ?: attribute(tag.attributes, BARE_KEY_ATTRIBUTE)
                val decodedKey = declaredKey?.let(::decodeEntities)
                if (decodedKey != null && decodedKey.isBlank()) return null
                val namespace = attribute(tag.attributes, ITUNES_NAMESPACE_ATTRIBUTE)
                if (declaredKey == null && namespace != null && namespace != ITUNES_NAMESPACE) {
                    return null
                }
                val keyInsertion = if (declaredKey == null) {
                    if (element.selfClosing) {
                        var slash = end - 1
                        while (slash > open && ttml[slash].isWhitespace()) slash -= 1
                        slash
                    } else {
                        end
                    }
                } else {
                    -1
                }
                result += ParagraphShape(
                    tag = tag,
                    element = element,
                    begin = begin,
                    end = declaredEnd,
                    declaredKey = declaredKey,
                    decodedKey = decodedKey,
                    keyInsertion = keyInsertion,
                    language = languageOf(tag.attributes),
                )
                index = element.end
                continue
            }
            else -> return null
        }
        index = end + 1
    }
    if (divStack.isNotEmpty()) return null
    return result
}

private fun resolveLines(
    ttml: String,
    paragraphs: List<ParagraphShape>,
    timing: TransliterationTiming,
): List<TransliterationLine>? {
    val existingKeys = paragraphs.mapNotNull(ParagraphShape::decodedKey)
    if (existingKeys.distinct().size != existingKeys.size) return null
    val usedKeys = existingKeys.toMutableSet()
    listOf(KEY_ATTRIBUTE, BARE_KEY_ATTRIBUTE).forEach { pattern ->
        pattern.findAll(ttml).forEach { match ->
            usedKeys += decodeEntities(match.groups[1]?.value ?: match.groupValues[2])
        }
    }

    var nextKey = 1
    var nextGroup = 1
    return paragraphs.map { paragraph ->
        val key = paragraph.decodedKey ?: run {
            var generated: String
            do {
                generated = "ampp-llm-line-$nextKey"
                nextKey += 1
            } while (!usedKeys.add(generated))
            generated
        }
        val groups = when (timing) {
            TransliterationTiming.WORD -> parseWordGroups(ttml, paragraph)
            TransliterationTiming.LINE -> parseLineGroups(ttml, paragraph)
        } ?: return null
        if (timing == TransliterationTiming.LINE && paragraph.end == null) return null
        TransliterationLine(
            key = key,
            keyInsertion = paragraph.keyInsertion,
            language = paragraph.language,
            firstGroupNumber = nextGroup,
            groups = groups,
        ).also { nextGroup += groups.size }
    }
}

private fun parseWordGroups(
    ttml: String,
    paragraph: ParagraphShape,
): List<TransliterationGroup>? {
    val children = directChildren(ttml, paragraph.element, omitRomanization = true) ?: return null
    val groups = mutableListOf<TransliterationGroup>()
    var main = mutableListOf<TransliterationUnit>()
    var mainLanguage: String? = null

    fun flushMain() {
        if (main.isNotEmpty()) {
            groups += TransliterationGroup(
                background = false,
                begin = null,
                end = null,
                units = main,
                language = mainLanguage,
            )
            main = mutableListOf()
            mainLanguage = null
        }
    }

    for (child in children) {
        if (!localName(child.tag.name).equals("span", ignoreCase = true)) return null
        when (roleOf(child.tag.attributes)) {
            ROLE_TRANSLATION -> Unit
            ROLE_BACKGROUND -> {
                flushMain()
                groups += parseWordBackground(ttml, child) ?: return null
            }
            null -> {
                if (mainLanguage == null) mainLanguage = languageOf(child.tag.attributes)
                main += parseWordUnit(ttml, child) ?: return null
            }
            else -> return null
        }
    }
    flushMain()
    return groups
}

private fun parseWordUnit(ttml: String, child: RawChild): TransliterationUnit? {
    val begin = attribute(child.tag.attributes, BEGIN_ATTRIBUTE)?.trim()
        ?.takeIf(String::isNotEmpty) ?: return null
    val end = attribute(child.tag.attributes, END_ATTRIBUTE)?.trim()
        ?.takeIf(String::isNotEmpty) ?: return null
    if (!isClock(begin) || !isClock(end) || !timeOrdered(begin, end)) return null
    val source = leafText(ttml, child.element) ?: return null
    if (source.none { !it.isWhitespace() }) return null
    return TransliterationUnit(
        source = source,
        begin = begin,
        end = end,
        afterRaw = child.tail,
    )
}

private fun parseWordBackground(
    ttml: String,
    child: RawChild,
): TransliterationGroup? {
    if (child.element.selfClosing) return null
    val begin = attribute(child.tag.attributes, BEGIN_ATTRIBUTE)?.trim()?.takeIf(String::isNotEmpty)
    val end = attribute(child.tag.attributes, END_ATTRIBUTE)?.trim()?.takeIf(String::isNotEmpty)
    if (begin != null && (!isClock(begin) || end == null || !timeOrdered(begin, end))) return null
    if (begin == null && end != null) return null
    val nested = directChildren(ttml, child.element, omitRomanization = true) ?: return null
    val units = mutableListOf<TransliterationUnit>()
    var language = languageOf(child.tag.attributes)
    for (vocal in nested) {
        if (!localName(vocal.tag.name).equals("span", ignoreCase = true)) return null
        when (roleOf(vocal.tag.attributes)) {
            ROLE_TRANSLATION -> Unit
            null -> {
                if (language == null) language = languageOf(vocal.tag.attributes)
                units += parseWordUnit(ttml, vocal) ?: return null
            }
            else -> return null
        }
    }
    if (units.isEmpty()) return null
    return TransliterationGroup(true, begin, end, units, language)
}

private fun parseLineGroups(
    ttml: String,
    paragraph: ParagraphShape,
): List<TransliterationGroup>? {
    val paragraphEnd = paragraph.end ?: return null
    val groups = mutableListOf<TransliterationGroup>()
    val main = StringBuilder()
    var mainLanguage: String? = null
    var index = paragraph.element.contentStart

    fun flushMain() {
        val source = normalizeLineSource(main.toString())
        main.setLength(0)
        if (source.isEmpty()) return
        groups += TransliterationGroup(
            background = false,
            begin = paragraph.begin,
            end = paragraphEnd,
            units = listOf(TransliterationUnit(source, paragraph.begin, paragraphEnd, "")),
            language = mainLanguage,
        )
        mainLanguage = null
    }

    while (index < paragraph.element.contentEnd) {
        val open = ttml.indexOf('<', index)
        if (open < 0 || open >= paragraph.element.contentEnd) {
            main.append(decodeEntities(ttml.substring(index, paragraph.element.contentEnd)))
            break
        }
        if (open > index) main.append(decodeEntities(ttml.substring(index, open)))
        val literal = TtmlScanner.literalEnd(ttml, open)
        if (literal > 0) {
            if (ttml.startsWith(CDATA_OPEN, open)) {
                val close = ttml.indexOf(CDATA_CLOSE, open + CDATA_OPEN.length)
                if (close < 0) return null
                main.append(ttml.substring(open + CDATA_OPEN.length, close))
            }
            index = literal
            continue
        }
        val end = TtmlScanner.tagEnd(ttml, open)
        if (end < 0 || end >= paragraph.element.contentEnd) return null
        val tag = TtmlScanner.tag(ttml, open, end)
        if (tag.closing) return null
        val element = TtmlScanner.elementAt(ttml, tag) ?: return null
        val name = localName(tag.name).lowercase(Locale.ROOT)
        val role = roleOf(tag.attributes)
        when {
            name == "span" && (role == ROLE_TRANSLATION || role == ROLE_ROMAN) -> Unit
            name == "span" && role == ROLE_BACKGROUND -> {
                flushMain()
                if (element.selfClosing) return null
                val begin = attribute(tag.attributes, BEGIN_ATTRIBUTE)?.trim()
                    ?.takeIf(String::isNotEmpty) ?: paragraph.begin
                val endValue = attribute(tag.attributes, END_ATTRIBUTE)?.trim()
                    ?.takeIf(String::isNotEmpty) ?: paragraphEnd
                if (!isClock(begin) || !isClock(endValue) || !timeOrdered(begin, endValue)) {
                    return null
                }
                val source = normalizeLineSource(collectStyledText(ttml, element) ?: return null)
                if (source.isNotEmpty()) {
                    groups += TransliterationGroup(
                        background = true,
                        begin = begin,
                        end = endValue,
                        units = listOf(TransliterationUnit(source, begin, endValue, "")),
                        language = languageOf(tag.attributes),
                    )
                }
            }
            name == "span" && role == null -> {
                if (mainLanguage == null) mainLanguage = languageOf(tag.attributes)
                main.append(collectStyledText(ttml, element) ?: return null)
            }
            name == "br" -> main.append(' ')
            else -> return null
        }
        index = element.end
    }
    flushMain()
    return groups
}

private fun collectStyledText(ttml: String, parent: TtmlElement): String? {
    if (parent.selfClosing) return ""
    val value = StringBuilder()
    var index = parent.contentStart
    while (index < parent.contentEnd) {
        val open = ttml.indexOf('<', index)
        if (open < 0 || open >= parent.contentEnd) {
            value.append(decodeEntities(ttml.substring(index, parent.contentEnd)))
            break
        }
        if (open > index) value.append(decodeEntities(ttml.substring(index, open)))
        val literal = TtmlScanner.literalEnd(ttml, open)
        if (literal > 0) {
            if (ttml.startsWith(CDATA_OPEN, open)) {
                val close = ttml.indexOf(CDATA_CLOSE, open + CDATA_OPEN.length)
                if (close < 0) return null
                value.append(ttml.substring(open + CDATA_OPEN.length, close))
            }
            index = literal
            continue
        }
        val end = TtmlScanner.tagEnd(ttml, open)
        if (end < 0 || end >= parent.contentEnd) return null
        val tag = TtmlScanner.tag(ttml, open, end)
        if (tag.closing) return null
        val element = TtmlScanner.elementAt(ttml, tag) ?: return null
        val name = localName(tag.name).lowercase(Locale.ROOT)
        val role = roleOf(tag.attributes)
        when {
            name == "span" && (role == ROLE_TRANSLATION || role == ROLE_ROMAN) -> Unit
            name == "span" && role == ROLE_BACKGROUND -> return null
            name == "span" -> value.append(collectStyledText(ttml, element) ?: return null)
            name == "br" -> value.append(' ')
            else -> return null
        }
        index = element.end
    }
    return value.toString()
}

private fun directChildren(
    ttml: String,
    parent: TtmlElement,
    omitRomanization: Boolean = false,
): List<RawChild>? {
    if (parent.selfClosing) return emptyList()
    val children = mutableListOf<MutableRawChild>()
    val pending = StringBuilder()
    var index = parent.contentStart

    fun appendPending() {
        if (pending.isEmpty()) return
        if (children.isNotEmpty()) children.last().tail += pending.toString()
        pending.setLength(0)
    }

    while (index < parent.contentEnd) {
        val open = ttml.indexOf('<', index)
        if (open < 0 || open >= parent.contentEnd) {
            val raw = ttml.substring(index, parent.contentEnd)
            if (!decodeEntities(raw).all(Char::isWhitespace)) return null
            pending.append(raw)
            break
        }
        if (open > index) {
            val raw = ttml.substring(index, open)
            if (!decodeEntities(raw).all(Char::isWhitespace)) return null
            pending.append(raw)
        }
        val literal = TtmlScanner.literalEnd(ttml, open)
        if (literal > 0) {
            if (ttml.startsWith(CDATA_OPEN, open)) {
                val close = ttml.indexOf(CDATA_CLOSE, open + CDATA_OPEN.length)
                if (close < 0) return null
                val value = ttml.substring(open + CDATA_OPEN.length, close)
                if (!value.all(Char::isWhitespace)) return null
                pending.append(value)
            }
            index = literal
            continue
        }
        val end = TtmlScanner.tagEnd(ttml, open)
        if (end < 0 || end >= parent.contentEnd) return null
        val tag = TtmlScanner.tag(ttml, open, end)
        if (tag.closing) return null
        val element = TtmlScanner.elementAt(ttml, tag) ?: return null
        // Keep the whitespace on both sides when the inline annotation is removed.
        if (!omitRomanization || !localName(tag.name).equals("span", ignoreCase = true) ||
            roleOf(tag.attributes) != ROLE_ROMAN
        ) {
            appendPending()
            children += MutableRawChild(tag, element)
        }
        index = element.end
    }
    appendPending()
    return children.map { RawChild(it.tag, it.element, it.tail) }
}

private fun leafText(ttml: String, element: TtmlElement): String? {
    if (element.selfClosing) return ""
    val value = StringBuilder()
    var index = element.contentStart
    while (index < element.contentEnd) {
        val open = ttml.indexOf('<', index)
        if (open < 0 || open >= element.contentEnd) {
            value.append(decodeEntities(ttml.substring(index, element.contentEnd)))
            break
        }
        if (open > index) value.append(decodeEntities(ttml.substring(index, open)))
        val literal = TtmlScanner.literalEnd(ttml, open)
        if (literal > 0) {
            if (ttml.startsWith(CDATA_OPEN, open)) {
                val close = ttml.indexOf(CDATA_CLOSE, open + CDATA_OPEN.length)
                if (close < 0) return null
                value.append(ttml.substring(open + CDATA_OPEN.length, close))
            }
            index = literal
            continue
        }
        return null
    }
    return value.toString()
}

private fun renderTrack(
    document: TransliterationDocument,
    language: String,
    answers: Map<String, List<String>>,
    vocalRange: IntRange,
    hidden: Set<String>,
): String = buildString {
    append("<transliteration xml:lang=\"").append(escapeAttribute(language)).append("\">")
    for (lineIndex in vocalRange) {
        val line = document.lines[lineIndex]
        if (line.groups.isEmpty()) continue
        append("<text for=\"").append(escapeAttribute(line.key)).append("\">")
        line.groups.forEachIndexed { groupIndex, group ->
            val id = line.groupId(groupIndex)
            val readings = answers[id]
            if (group.background) {
                append("<span xmlns=\"").append(TTML_NAMESPACE)
                    .append("\" xmlns:ttm=\"").append(TTML_METADATA_NAMESPACE)
                    .append("\" ttm:role=\"").append(ROLE_BACKGROUND).append('"')
                group.begin?.let {
                    append(" begin=\"").append(escapeAttribute(it)).append('"')
                }
                group.end?.let {
                    append(" end=\"").append(escapeAttribute(it)).append('"')
                }
                append('>')
            }
            group.units.forEachIndexed { unitIndex, unit ->
                val normalized = readings?.get(unitIndex)
                val copiedLatin = if (normalized != null) {
                    copiesLatinSource(unit.source, normalized)
                } else id !in hidden && !isStandalonePunctuation(unit.source)
                val reading = if (copiedLatin) unit.source else normalized ?: ZERO_WIDTH_SPACE.toString()
                val start = reading.indexOfFirst { !it.isWhitespace() }
                val end = reading.indexOfLast { !it.isWhitespace() } + 1
                append(reading, 0, start)
                append("<span xmlns=\"").append(TTML_NAMESPACE)
                    .append("\" begin=\"").append(escapeAttribute(unit.begin))
                    .append("\" end=\"").append(escapeAttribute(unit.end)).append("\">")
                append(escapeText(reading.substring(start, end))).append("</span>")
                append(reading, end, reading.length)
                if (copiedLatin) append(unit.afterRaw)
            }
            if (group.background) append("</span>")
        }
        append("</text>")
    }
    append("</transliteration>")
}

private fun readUnits(
    id: String,
    units: List<TransliterationUnit>,
    raw: JSONArray,
    values: MutableList<String>,
): ReadingIssue? {
    units.forEachIndexed { index, unit ->
        val input = raw.opt(index) as? String
            ?: return ReadingIssue("invalid_reading=$id[$index]:type", "reading $index must be a string")
        val reading = normalizeReading(input)
        val visible = reading.trim()
        if (reading.codePoints().anyMatch(::isNonLatinLetter)) {
            return ReadingIssue("non_latin=$id", "reading $index contains non-Latin letters")
        }
        values += when {
            isStandalonePunctuation(unit.source) -> {
                if (visible != ZERO_WIDTH_SPACE.toString() &&
                    !isStandalonePunctuation(visible) &&
                    !visible.equals("U+200B", ignoreCase = true)
                ) {
                    return ReadingIssue("invalid_reading=$id[$index]:punct", "reading $index is for standalone punctuation")
                }
                ZERO_WIDTH_SPACE.toString()
            }
            visible == ZERO_WIDTH_SPACE.toString() ->
                return ReadingIssue(
                    "blank_reading=$id[$index]",
                    "reading $index is blank; every sung unit needs a visible reading",
                )
            reading.any { it.isISOControl() || it == '\u2028' || it == '\u2029' } ->
                return ReadingIssue("invalid_reading=$id[$index]:ctrl", "reading $index contains a control character")
            !visible.codePoints().anyMatch(Character::isLetterOrDigit) ->
                return ReadingIssue("invalid_reading=$id[$index]:no_alnum", "reading $index has no letters or digits")
            else -> reading
        }
    }
    return null
}

private fun normalizeReading(reading: String): String {
    // Stripping length marks and stray placeholders leaves any surrounding kana for the script check to reject.
    val normalized = foldFullWidth(reading)
        .replace("ー", "")
        .replace(ZERO_WIDTH_SPACE.toString(), "")
    return normalized.ifBlank { ZERO_WIDTH_SPACE.toString() }
}

private fun foldFullWidth(value: String): String = buildString(value.length) {
    for (character in value) {
        append(if (character in '\uFF01'..'\uFF5E') character - 0xFEE0 else character)
    }
}

private fun copiesLatinSource(source: String, reading: String): Boolean {
    fun copyKey(value: String): String = WHITESPACE.replace(
        Normalizer.normalize(foldFullWidth(value.trim()), Normalizer.Form.NFC)
            .replace('’', '\'').replace('‘', '\''),
        " ",
    )

    val expected = copyKey(source)
    return expected.equals(copyKey(reading), ignoreCase = true) && expected.codePoints().allMatch {
        Character.isDigit(it) || Character.isWhitespace(it) || isPunctuation(it) ||
            (Character.isLetter(it) && !isNonLatinLetter(it))
    }
}

private fun isNonLatinLetter(codePoint: Int): Boolean =
    Character.isLetter(codePoint) && Character.UnicodeScript.of(codePoint) != Character.UnicodeScript.LATIN

private fun isStandalonePunctuation(source: String): Boolean {
    val text = source.trim()
    return text.isNotEmpty() && text.codePoints().allMatch {
        Character.isWhitespace(it) || isPunctuation(it) ||
            Character.getType(it) in Character.MATH_SYMBOL.toInt()..Character.OTHER_SYMBOL.toInt()
    }
}

private fun isPunctuation(codePoint: Int): Boolean = when (Character.getType(codePoint)) {
    Character.CONNECTOR_PUNCTUATION.toInt(),
    Character.DASH_PUNCTUATION.toInt(),
    Character.START_PUNCTUATION.toInt(),
    Character.END_PUNCTUATION.toInt(),
    Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
    Character.FINAL_QUOTE_PUNCTUATION.toInt(),
    Character.OTHER_PUNCTUATION.toInt(),
    -> true
    else -> false
}

private fun normalizeLatinLanguageTag(value: String?): String? {
    val tag = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (!LATIN_LANGUAGE.matches(tag)) {
        return when (tag.lowercase(Locale.ROOT)) {
            "jyutping", "yue", "zh-yue" -> JYUTPING_LANGUAGE
            else -> SHORT_LANGUAGE.matchEntire(tag)?.groupValues?.get(1)?.lowercase(Locale.ROOT)?.plus("-Latn")
        }
    }
    val parts = tag.split('-').toMutableList()
    parts[0] = parts[0].lowercase(Locale.ROOT)
    parts[1] = "Latn"
    return parts.joinToString("-")
}

private fun normalizeLineSource(value: String): String =
    WHITESPACE.replace(value.trim(), " ").trim()

private fun timeOrdered(begin: String, end: String): Boolean {
    val start = clockMilliseconds(begin) ?: return false
    val finish = clockMilliseconds(end) ?: return false
    return start <= finish
}

private fun clockMilliseconds(raw: String): Double? {
    val value = raw.trim()
    val suffixed = Regex("([0-9]+(?:\\.[0-9]+)?)(ms|s|m|h)").matchEntire(value)
    if (suffixed != null) {
        val number = suffixed.groupValues[1].toDoubleOrNull() ?: return null
        val scale = when (suffixed.groupValues[2]) {
            "ms" -> 1.0
            "s" -> 1000.0
            "m" -> 60_000.0
            else -> 3_600_000.0
        }
        return (number * scale).takeIf { it.isFinite() && it >= 0.0 }
    }
    val parts = value.split(':')
    if (parts.size !in 1..3) return null
    val seconds = parts.last().toDoubleOrNull() ?: return null
    var total = seconds * 1000.0
    if (parts.size >= 2) {
        val minutes = parts[parts.size - 2].toLongOrNull() ?: return null
        total += minutes * 60_000.0
    }
    if (parts.size == 3) {
        val hours = parts[0].toLongOrNull() ?: return null
        total += hours * 3_600_000.0
    }
    return total.takeIf { it.isFinite() && it >= 0.0 }
}

private fun hasUsablePronunciation(ttml: String): Boolean {
    val root = uniqueElement(ttml, "tt", 0, ttml.length).element ?: return false
    val head = uniqueElement(ttml, "head", root.contentStart, root.contentEnd).element
    val tracks = if (head == null) emptyList() else {
        scanElements(ttml, "transliteration", head.contentStart, head.contentEnd) ?: return true
    }
    val wordTimed = timingOf(root) == TransliterationTiming.WORD
    if (!wordTimed && tracks.any { meaningfulElementText(ttml, it) }) return true
    val body = uniqueElement(ttml, "body", root.contentStart, root.contentEnd).element ?: return false
    val inline = inlineRomanizations(ttml, body) ?: return true
    if (!wordTimed) return inline.any { meaningfulElementText(ttml, it) }
    if (tracks.isEmpty() && inline.isEmpty()) return false
    return hasWordPronunciation(ttml, body, tracks, inline.isNotEmpty())
}

private fun inlineRomanizations(ttml: String, body: TtmlElement): List<TtmlElement>? =
    scanElements(ttml, "span", body.contentStart, body.contentEnd, role = ROLE_ROMAN)

private fun hasWordPronunciation(
    ttml: String,
    body: TtmlElement,
    tracks: List<TtmlElement>,
    hasInline: Boolean,
): Boolean {
    val paragraphs = scanElements(ttml, "p", body.contentStart, body.contentEnd) ?: return false
    fun spans(parent: TtmlElement): List<TtmlElement> =
        scanElements(ttml, "span", parent.contentStart, parent.contentEnd).orEmpty()
    fun backgrounds(parent: TtmlElement): List<TtmlElement> =
        spans(parent).filter { roleOf(it.attributes) == ROLE_BACKGROUND }

    fun hasTimedReadings(voices: Sequence<Pair<TtmlElement, TtmlElement>>): Boolean {
        var singleUnitReading = false
        var lineReading = false
        for ((reading, source) in voices) {
            val children = spans(reading)
            val words = children.filter { roleOf(it.attributes) == null }
            val meaningfulWords = words.filter { meaningfulElementText(ttml, it) }
            val plainText = meaningfulElementText(ttml, reading, children)
            if (!plainText && meaningfulWords.isEmpty()) continue
            if (!plainText) {
                val bounds = words.mapNotNull(::wordSpanBounds)
                if (bounds.size == words.size) {
                    val sourceBounds = spans(source).filter { roleOf(it.attributes) == null }.map(::wordSpanBounds)
                    if (bounds.distinct().size > 1) {
                        // A blank timed placeholder only counts when the track follows the source units.
                        val meaningfulBounds = meaningfulWords.mapNotNull(::wordSpanBounds).distinct()
                        if (bounds == sourceBounds || (meaningfulBounds.size > 1 && sourceBounds.any { it != null })) {
                            return true
                        }
                    }
                    if (bounds.size == 1 && sourceBounds.singleOrNull() == bounds.single()) {
                        singleUnitReading = true
                        continue
                    }
                }
            }
            lineReading = true
        }
        // A short row alone does not make a line-level track word-timed.
        return singleUnitReading && !lineReading
    }

    val paragraphsByKey = paragraphs.mapNotNull { paragraph ->
        val key = attribute(paragraph.attributes, KEY_ATTRIBUTE) ?: attribute(paragraph.attributes, BARE_KEY_ATTRIBUTE)
        key?.let { decodeEntities(it) to paragraph }
    }.toMap()
    if (tracks.any { track ->
            val texts = scanElements(ttml, "text", track.contentStart, track.contentEnd).orEmpty()
            val voices = sequence {
                for (reading in texts) {
                    val key = attribute(reading.attributes, FOR_ATTRIBUTE)?.let(::decodeEntities)
                    val source = paragraphsByKey[key] ?: continue
                    yield(reading to source)
                    yieldAll(backgrounds(reading).zip(backgrounds(source)))
                }
            }
            hasTimedReadings(voices)
        }
    ) return true
    if (!hasInline) return false
    return hasTimedReadings(sequence {
        for (paragraph in paragraphs) {
            for (source in listOf(paragraph) + backgrounds(paragraph)) {
                for (reading in spans(source).filter { roleOf(it.attributes) == ROLE_ROMAN }) {
                    yield(reading to source)
                }
            }
        }
    })
}

private fun wordSpanBounds(span: TtmlElement): Pair<Double, Double>? {
    val begin = attribute(span.attributes, BEGIN_ATTRIBUTE)?.let(::clockMilliseconds) ?: return null
    val end = attribute(span.attributes, END_ATTRIBUTE)?.let(::clockMilliseconds) ?: return null
    return (begin to end).takeIf { begin <= end }
}

private fun meaningfulElementText(
    ttml: String,
    element: TtmlElement,
    ignored: List<TtmlElement> = emptyList(),
): Boolean {
    if (element.selfClosing) return false
    var index = element.contentStart
    var nextIgnored = 0
    while (index < element.contentEnd) {
        val open = ttml.indexOf('<', index)
        if (open < 0 || open >= element.contentEnd) {
            if (meaningfulText(ttml.substring(index, element.contentEnd))) return true
            break
        }
        if (open > index && meaningfulText(ttml.substring(index, open))) return true
        val skipped = ignored.getOrNull(nextIgnored)
        if (skipped?.start == open) {
            index = skipped.end
            nextIgnored++
            continue
        }
        val literal = TtmlScanner.literalEnd(ttml, open)
        if (literal > 0) {
            if (ttml.startsWith(CDATA_OPEN, open)) {
                val close = ttml.indexOf(CDATA_CLOSE, open + CDATA_OPEN.length)
                if (close < 0) return true
                if (meaningfulText(ttml.substring(open + CDATA_OPEN.length, close))) return true
            }
            index = literal
            continue
        }
        val end = TtmlScanner.tagEnd(ttml, open)
        if (end < 0) return true
        index = end + 1
    }
    return false
}

private fun meaningfulText(raw: String): Boolean =
    decodeEntities(raw).any { it != ZERO_WIDTH_SPACE && !it.isWhitespace() }

private fun parseTransliterationTrack(document: TransliterationDocument): ParsedTrack? {
    val head = document.head ?: return null
    val container = uniqueElement(
        document.ttml,
        "transliterations",
        head.contentStart,
        head.contentEnd,
    ).takeIf(ElementLookup::valid)?.element ?: return null
    if (container.selfClosing) return null
    val children = directChildren(document.ttml, container) ?: return null
    val tracks = children.filter {
        localName(it.tag.name).equals("transliteration", ignoreCase = true)
    }
    if (tracks.size != 1 || tracks.size != children.size) return null
    val track = tracks.single()
    if (track.element.selfClosing) return null
    val language = attribute(track.tag.attributes, LANG_ATTRIBUTE)
        ?: attribute(track.tag.attributes, BARE_LANG_ATTRIBUTE)
    if (language.isNullOrBlank()) return null
    val texts = mutableListOf<TrackText>()
    val nested = directChildren(document.ttml, track.element) ?: return null
    for (child in nested) {
        if (!localName(child.tag.name).equals("text", ignoreCase = true)) return null
        val key = attribute(child.tag.attributes, FOR_ATTRIBUTE)
            ?.let(::decodeEntities)?.takeIf(String::isNotBlank) ?: return null
        val spans = parseTrackSpans(document.ttml, child.element) ?: return null
        texts += TrackText(key, spans)
    }
    return ParsedTrack(
        raw = document.ttml.substring(track.element.start, track.element.end),
        texts = texts,
    )
}

private fun parseTrackSpans(ttml: String, text: TtmlElement): List<TrackSpan>? {
    if (text.selfClosing) return emptyList()
    val children = directChildren(ttml, text) ?: return null
    val result = mutableListOf<TrackSpan>()
    for (child in children) {
        if (!localName(child.tag.name).equals("span", ignoreCase = true)) return null
        when (roleOf(child.tag.attributes)) {
            ROLE_BACKGROUND -> {
                if (child.element.selfClosing) return null
                val nested = directChildren(ttml, child.element) ?: return null
                if (nested.isEmpty()) return null
                for (vocal in nested) {
                    if (!localName(vocal.tag.name).equals("span", ignoreCase = true)) return null
                    if (roleOf(vocal.tag.attributes) != null) return null
                    result += trackSpan(ttml, vocal, true) ?: return null
                }
            }
            null -> result += trackSpan(ttml, child, false) ?: return null
            else -> return null
        }
    }
    return result
}

private fun trackSpan(ttml: String, child: RawChild, background: Boolean): TrackSpan? {
    val begin = attribute(child.tag.attributes, BEGIN_ATTRIBUTE)?.trim()
        ?.takeIf(String::isNotEmpty) ?: return null
    val end = attribute(child.tag.attributes, END_ATTRIBUTE)?.trim()
        ?.takeIf(String::isNotEmpty) ?: return null
    if (!isClock(begin) || !isClock(end) || !timeOrdered(begin, end)) return null
    val reading = leafText(ttml, child.element) ?: return null
    if (reading.none { !it.isWhitespace() }) return null
    return TrackSpan(begin, end, background)
}

private fun TransliterationDocument.vocalRange(identities: List<LyricsTextMatch>): IntRange =
    LyricsCreditLines.vocalRange(
        lines.map { line ->
            val units = line.groups.filterNot(TransliterationGroup::background).flatMap(TransliterationGroup::units)
            val firstBegin = units.firstOrNull()?.begin
            LyricsCreditLine(
                text = units.joinToString("") { it.source + decodeEntities(it.afterRaw) },
                hasBackground = line.groups.any(TransliterationGroup::background),
                hasTimedWords = timing == TransliterationTiming.WORD && units.isNotEmpty(),
                hasDistinctWordTimings = timing == TransliterationTiming.WORD && firstBegin != null &&
                    units.any { it.begin != firstBegin },
            )
        },
        identities,
    )

private fun trackMatchesLines(
    track: ParsedTrack,
    expectedLines: List<TransliterationLine>,
): Boolean {
    if (track.texts.size != expectedLines.size) return false
    if (track.texts.map(TrackText::key) != expectedLines.map(TransliterationLine::key)) {
        return false
    }
    expectedLines.forEachIndexed { index, line ->
        val expected = line.groups.flatMap { group ->
            group.units.map { TrackSpan(it.begin, it.end, group.background) }
        }
        if (track.texts[index].spans != expected) return false
    }
    return true
}

private fun trackMatchesDocument(
    track: ParsedTrack,
    document: TransliterationDocument,
    identities: List<LyricsTextMatch> = emptyList(),
): Boolean {
    val expectedLines = document.lines.filter { line ->
        line.groups.any { it.units.isNotEmpty() }
    }
    if (trackMatchesLines(track, expectedLines)) return true
    val vocalRange = document.vocalRange(identities)
    if (vocalRange.first == 0 && vocalRange.last + 1 == document.lines.size) return false
    val vocalLines = vocalRange.map(document.lines::get)
        .filter { line -> line.groups.any { it.units.isNotEmpty() } }
    return trackMatchesLines(track, vocalLines)
}

private fun sameLyrics(
    left: TransliterationDocument,
    right: TransliterationDocument,
): Boolean {
    if (left.timing != right.timing || left.lines.size != right.lines.size) return false
    for (index in left.lines.indices) {
        val a = left.lines[index]
        val b = right.lines[index]
        if (a.key != b.key || a.groups.size != b.groups.size) return false
        for (groupIndex in a.groups.indices) {
            val ga = a.groups[groupIndex]
            val gb = b.groups[groupIndex]
            if (ga.background != gb.background || ga.begin != gb.begin || ga.end != gb.end) {
                return false
            }
            if (ga.units.size != gb.units.size) return false
            for (unitIndex in ga.units.indices) {
                if (ga.units[unitIndex] != gb.units[unitIndex]) return false
            }
        }
    }
    return true
}

private fun injectTrack(
    document: TransliterationDocument,
    track: String,
): String? {
    val ttml = document.ttml
    if (hasUsablePronunciation(ttml)) return null
    val insertion = trackInsertion(document, track) ?: return null
    val edits = mutableListOf(insertion)
    if (document.timing == TransliterationTiming.WORD) {
        val inline = inlineRomanizations(ttml, document.body) ?: return null
        inline.mapTo(edits) { TrackEdit(it.start, it.end) }
        document.head?.let { head ->
            val containers = scanElements(ttml, "transliterations", head.contentStart, head.contentEnd) ?: return null
            val tracks = scanElements(ttml, "transliteration", head.contentStart, head.contentEnd) ?: return null
            // trackInsertion already replaces the canonical container in place.
            containers.filter { it.start != insertion.start }.mapTo(edits) { TrackEdit(it.start, it.end) }
            tracks.filter { oldTrack -> containers.none { oldTrack.start in it.start until it.end } }
                .mapTo(edits) { TrackEdit(it.start, it.end) }
        }
    }
    for (line in document.lines) {
        val offset = line.keyInsertion
        if (offset < 0) continue
        val tagStart = ttml.lastIndexOf('<', offset)
        val namespace = attribute(ttml.substring(tagStart, offset), ITUNES_NAMESPACE_ATTRIBUTE)
        if (namespace != null && namespace != ITUNES_NAMESPACE) return null
        val key = buildString {
            if (namespace == null) {
                append(" xmlns:itunes=\"").append(ITUNES_NAMESPACE).append('"')
            }
            append(" itunes:key=\"").append(escapeAttribute(line.key)).append('"')
        }
        edits += TrackEdit(offset, offset, key)
    }
    val output = buildString {
        var copiedThrough = 0
        for (edit in edits.sortedBy(TrackEdit::start)) {
            if (edit.start < copiedThrough) return null
            append(ttml, copiedThrough, edit.start)
            append(edit.replacement)
            copiedThrough = edit.end
        }
        append(ttml, copiedThrough, ttml.length)
    }
    return output.takeIf(TtmlInputPolicy::isAcceptable)
}

private fun trackInsertion(
    document: TransliterationDocument,
    track: String,
): TrackEdit? {
    val root = document.root
    val head = document.head
    if (head == null) {
        return TrackEdit(
            root.contentStart,
            root.contentStart,
            "<head><metadata>" + itunesOpen + track + itunesClose + "</metadata></head>",
        )
    }
    if (head.selfClosing) {
        return insertAtContentEnd(
            head,
            "head",
            "<metadata>" + itunesOpen + track + itunesClose + "</metadata>",
        )
    }

    val metadataLookup = directUniqueChild(document.ttml, head, "metadata")
    if (!metadataLookup.valid) return null
    val metadata = metadataLookup.element ?: return insertAtContentEnd(
        head,
        "head",
        "<metadata>" + itunesOpen + track + itunesClose + "</metadata>",
    )
    if (metadata.selfClosing) {
        return insertAtContentEnd(metadata, "metadata", itunesOpen + track + itunesClose)
    }

    val itunesLookup = directUniqueChild(document.ttml, metadata, "iTunesMetadata")
    if (!itunesLookup.valid) return null
    val itunes = itunesLookup.element ?: return insertAtContentEnd(
        metadata,
        "metadata",
        itunesOpen + track + itunesClose,
    )
    if (itunes.selfClosing) {
        return insertAtContentEnd(itunes, "iTunesMetadata", transliterationsOpen + track + transliterationsClose)
    }

    val containerLookup = directUniqueChild(
        document.ttml,
        itunes,
        "transliterations",
    )
    if (!containerLookup.valid) return null
    val container = containerLookup.element ?: return insertAtContentEnd(
        itunes,
        "iTunesMetadata",
        transliterationsOpen + track + transliterationsClose,
    )

    val children = directChildren(document.ttml, container) ?: return null
    if (children.any {
            !localName(it.tag.name).equals("transliteration", ignoreCase = true)
        }
    ) {
        return null
    }
    val defaultNamespace = attribute(container.attributes, DEFAULT_NAMESPACE_ATTRIBUTE)
    if (defaultNamespace != null && defaultNamespace != ITUNES_NAMESPACE) return null
    val attributes = if (defaultNamespace == null) {
        container.attributes + " xmlns=\"" + ITUNES_NAMESPACE + "\""
    } else {
        container.attributes
    }
    return TrackEdit(
        container.start,
        container.end,
        "<transliterations" + attributes + ">" + track + transliterationsClose,
    )
}

private fun insertAtContentEnd(
    element: TtmlElement,
    name: String,
    content: String,
): TrackEdit {
    if (!element.selfClosing) {
        return TrackEdit(element.contentEnd, element.contentEnd, content)
    }
    return TrackEdit(
        element.end - 2,
        element.end,
        ">" + content + "</" + name + ">",
    )
}

private const val transliterationsClose = "</transliterations>"
private val transliterationsOpen = "<transliterations xmlns=\"" + ITUNES_NAMESPACE + "\">"
private val itunesOpen =
    "<iTunesMetadata xmlns=\"" + ITUNES_NAMESPACE + "\">" + transliterationsOpen
private val itunesClose = transliterationsClose + "</iTunesMetadata>"

private fun directUniqueChild(
    ttml: String,
    parent: TtmlElement,
    name: String,
): ElementLookup {
    val children = directChildren(ttml, parent) ?: return ElementLookup(valid = false)
    val matches = children.filter {
        localName(it.tag.name).equals(name, ignoreCase = true)
    }
    return when (matches.size) {
        0 -> ElementLookup()
        1 -> ElementLookup(matches.single().element)
        else -> ElementLookup(valid = false)
    }
}

private fun uniqueElement(
    ttml: String,
    name: String,
    from: Int,
    to: Int,
): ElementLookup {
    val found = scanElements(ttml, name, from, to) ?: return ElementLookup(valid = false)
    return when (found.size) {
        0 -> ElementLookup()
        1 -> ElementLookup(found.single())
        else -> ElementLookup(valid = false)
    }
}

private fun scanElements(
    ttml: String,
    name: String,
    from: Int,
    to: Int,
    role: String? = null,
): List<TtmlElement>? {
    val result = mutableListOf<TtmlElement>()
    var index = from.coerceAtLeast(0)
    val endLimit = to.coerceAtMost(ttml.length)
    while (index < endLimit) {
        val open = ttml.indexOf('<', index)
        if (open < 0 || open >= endLimit) break
        val literal = TtmlScanner.literalEnd(ttml, open)
        if (literal > 0) {
            index = literal
            continue
        }
        val end = TtmlScanner.tagEnd(ttml, open)
        if (end < 0 || end >= endLimit) return null
        val tag = TtmlScanner.tag(ttml, open, end)
        if (!tag.closing && localName(tag.name).equals(name, ignoreCase = true) &&
            (role == null || roleOf(tag.attributes) == role)
        ) {
            val element = TtmlScanner.elementAt(ttml, tag) ?: return null
            result += element
            index = element.end
            continue
        }
        index = end + 1
    }
    return result
}

private fun localName(name: String): String = name.substringAfterLast(':')
