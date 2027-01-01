package dev.amenhancer.module.lyrics

import java.lang.Character.UnicodeScript

/** Classifies the source TTML before any display filtering or LLM cache lookup. */
object ChineseLyricsPronunciation {
    enum class TransliterationPolicy {
        STANDARD, HIDDEN, CANTONESE_ONLY, FILTERED, FILTERED_CANTONESE;

        val filtered: Boolean get() = this == FILTERED || this == FILTERED_CANTONESE
    }

    fun shouldHide(ttml: String): Boolean = inspect(ttml) != null

    /** Policy for generating a track while Chinese pronunciation is hidden. */
    fun transliterationPolicy(ttml: String): TransliterationPolicy =
        inspect(ttml, forGeneration = true)?.policy ?: TransliterationPolicy.STANDARD

    /** Remove only pronunciation markup, keeping native timings and translations byte-for-byte. */
    fun strip(ttml: String): String {
        val ranges = inspect(ttml)?.pronunciationRanges ?: return ttml
        if (ranges.isEmpty()) return ttml
        return buildString(ttml.length) {
            var start = 0
            for (range in ranges) {
                append(ttml, start, range.first)
                start = range.last + 1
            }
            append(ttml, start, ttml.length)
        }
    }

    private class HiddenSong(val pronunciationRanges: List<IntRange>, val policy: TransliterationPolicy)

    // Standard tracks live in the head. Some sources instead annotate the original lines.
    private fun inspect(ttml: String, forGeneration: Boolean = false): HiddenSong? {
        val ranges = mutableListOf<IntRange>()
        val lyrics = StringBuilder()
        val readings = StringBuilder()
        var hasRoot = false
        var chineseLanguage = false
        var nonCantoneseLanguage = false
        var inHead = false
        var inBody = false
        var inLine = false
        var tracksEnd = 0
        var readingEnd = 0
        var tracksLanguage = ""
        var explicitPinyin = false
        var rootLanguage = ""
        var foreignReading = false
        var explicitChinese = false
        var explicitForeign = false

        fun beginReading(element: TtmlElement, fallbackLanguage: String = ""): Boolean {
            val language = languageOf(element.attributes)?.let(::normalizeTag) ?: fallbackLanguage
            if (isCantonese(language)) return false
            if (language.isNotEmpty() && language.substringBefore('-') !in chineseLanguages) foreignReading = true
            explicitPinyin = explicitPinyin || language.substringBefore('-') == "cmn" ||
                language.split('-').contains("pinyin")
            readingEnd = element.end
            readings.append(' ')
            return true
        }

        var index = 0
        while (index < ttml.length) {
            val open = ttml.indexOf('<', index)
            if (open < 0) break
            val text = when {
                index < readingEnd -> readings
                inLine -> lyrics
                else -> null
            }
            if (text != null && open > index) text.append(decodeEntities(ttml.substring(index, open)))
            val literal = TtmlScanner.literalEnd(ttml, open)
            if (literal > 0) {
                val cdataEnd = literal - CDATA_CLOSE.length
                if (text != null && ttml.startsWith(CDATA_OPEN, open) && ttml.startsWith(CDATA_CLOSE, cdataEnd)) {
                    text.append(ttml, open + CDATA_OPEN.length, cdataEnd)
                }
                index = literal
                continue
            }
            val end = TtmlScanner.tagEnd(ttml, open)
            if (end < 0) return null
            val tag = TtmlScanner.tag(ttml, open, end)
            index = end + 1
            val name = tag.name.substringAfterLast(':')
            if (!hasRoot) {
                if (name != "tt" || tag.closing || tag.selfClosing) return null
                val language = normalizeTag(languageOf(tag.attributes).orEmpty())
                if (isCantonese(language)) return null
                rootLanguage = language
                val primary = language.substringBefore('-')
                chineseLanguage = primary in chineseLanguages
                nonCantoneseLanguage = isNonCantonese(language)
                if (!forGeneration && !chineseLanguage && language.isNotEmpty() && language != "ko") return null
                hasRoot = true
                continue
            }
            if (open < readingEnd) {
                // Timed syllables can be separated by markup alone.
                readings.append(' ')
                continue
            }
            if (inBody && !tag.closing && (name == "p" || name == "span") &&
                tag.attributes.contains("lang", ignoreCase = true) && roleOf(tag.attributes) !in auxiliaryRoles
            ) {
                languageOf(tag.attributes)?.let { tagLanguage ->
                    val primary = normalizeTag(tagLanguage).substringBefore('-')
                    if (primary in chineseLanguages && !isCantonese(tagLanguage)) explicitChinese = true
                    else if (primary != "en") explicitForeign = true
                }
            }
            when (name) {
                "tt" -> if (tag.closing) break
                "head" -> inHead = !tag.closing && !tag.selfClosing
                "body" -> inBody = !tag.closing && !tag.selfClosing
                "p" -> if (inBody) inLine = !tag.closing && !tag.selfClosing
                "transliterations" -> if (inHead && !tag.closing) {
                    val element = TtmlScanner.elementAt(ttml, tag) ?: return null
                    ranges += element.start until element.end
                    tracksEnd = element.end
                    tracksLanguage = normalizeTag(languageOf(tag.attributes).orEmpty())
                }
                "transliteration" -> if (inHead && !tag.closing) {
                    val element = TtmlScanner.elementAt(ttml, tag) ?: return null
                    val inTracks = open < tracksEnd
                    if (!beginReading(element, if (inTracks) tracksLanguage else "")) return null
                    if (!inTracks) ranges += element.start until element.end
                }
                "span" -> if (inLine && !tag.closing) {
                    val role = attribute(tag.attributes, roleAttribute)
                    val ruby = attribute(tag.attributes, rubyAttribute)
                    if (role == ROLE_ROMAN || role == ROLE_TRANSLATION ||
                        ruby == "text" || ruby == "textContainer" || ruby == "delimiter"
                    ) {
                        val element = TtmlScanner.elementAt(ttml, tag) ?: return null
                        if (role == ROLE_ROMAN) {
                            if (!beginReading(element)) return null
                            ranges += element.start until element.end
                        } else {
                            index = element.end
                        }
                    }
                }
            }
        }

        var han = 0
        var other = 0
        var kanaOrHangul = false
        var foreignScript = false
        val codePoints = lyrics.codePoints().iterator()
        while (codePoints.hasNext()) {
            val codePoint = codePoints.nextInt()
            when (val script = UnicodeScript.of(codePoint)) {
                UnicodeScript.HAN -> han++
                UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HANGUL -> kanaOrHangul = true
                else -> if (Character.isLetter(codePoint)) {
                    other++
                    if (script !in neutralOrLatin) foreignScript = true
                }
            }
        }
        val chinese = chineseLanguage || ((rootLanguage.isEmpty() || rootLanguage == "ko") &&
            !kanaOrHangul && han > 0 && han >= other)
        val hasForeignVocals = kanaOrHangul || foreignScript || explicitForeign
        // A generated foreign reading can remain visible under a Chinese root.
        if (!forGeneration && (!chinese || (hasForeignVocals && foreignReading))) return null
        if (han > 0 && !explicitPinyin && hasJyutping(readings)) return null
        val hasReadings = readings.any { !it.isWhitespace() && it != '\u200B' }
        val policy = when {
            !chinese -> {
                val mixedHan = han > 0 && (hasForeignVocals || other > 0) &&
                    rootLanguage.substringBefore('-') !in hanContexts
                if (!explicitChinese && !mixedHan) return null
                TransliterationPolicy.FILTERED
            }
            forGeneration && hasForeignVocals && !hasReadings ->
                if (nonCantoneseLanguage) TransliterationPolicy.FILTERED else TransliterationPolicy.FILTERED_CANTONESE
            nonCantoneseLanguage || hasReadings -> TransliterationPolicy.HIDDEN
            else -> TransliterationPolicy.CANTONESE_ONLY
        }
        return HiddenSong(ranges, policy)
    }

    private fun normalizeTag(language: String): String = language.trim().lowercase().replace('_', '-')

    internal fun isNonCantonese(language: String): Boolean {
        val tag = normalizeTag(language)
        val primary = tag.substringBefore('-')
        return primary in nonCantoneseLanguages ||
            (primary == "zh" && tag.substringAfter('-', "").substringBefore('-') in simplifiedSubtags)
    }

    /** Only called for groups whose non-Latin text consists entirely of Han characters. */
    internal fun isChineseVocal(language: String?, root: String?): Boolean {
        val tag = normalizeTag(language ?: root.orEmpty())
        if (isCantonese(tag)) return false
        val primary = tag.substringBefore('-')
        return if (language != null) primary in chineseLanguages else primary !in hanContexts
    }

    internal fun isCantonese(language: String): Boolean = normalizeTag(language).let { tag ->
        tag.substringBefore('-') == "yue" || tag == "zh-yue" ||
            tag.startsWith("zh-yue-") || tag.split('-').contains("jyutping")
    }

    private fun hasJyutping(readings: CharSequence): Boolean {
        val unnumbered = mutableSetOf<String>()
        val numbered = mutableSetOf<String>()
        for (match in readingWord.findAll(readings)) {
            val syllable = match.groupValues[1].lowercase()
            val tone = match.groupValues[2]
            if (!jyutpingSyllable.matches(syllable)) continue
            val distinctive = jyutpingSpelling.matches(syllable)
            if (tone.isEmpty()) {
                if (distinctive) return true
                if (ambiguousSpelling.matches(syllable)) unnumbered += syllable
            } else {
                val checked = syllable.last() in "ptk"
                if (checked && tone.single() !in "136") continue
                if (distinctive || ambiguousSpelling.matches(syllable)) return true
                if (checked || tone == "6") numbered += syllable
            }
        }
        // Shared spellings such as "nei" and English words like "sing" are not enough on their own.
        return unnumbered.size >= 2 || numbered.size >= 2
    }

    private val nonCantoneseLanguages = setOf("cmn", "wuu", "nan", "hak", "lzh")
    private val chineseLanguages = nonCantoneseLanguages + setOf("zh", "zho", "chi")
    private val simplifiedSubtags = setOf("hans", "cn", "sg")
    private val auxiliaryRoles = setOf(ROLE_TRANSLATION, ROLE_ROMAN)
    private val neutralOrLatin = setOf(UnicodeScript.LATIN, UnicodeScript.COMMON, UnicodeScript.INHERITED)
    private val hanContexts = setOf("ja", "jpn", "ko", "kor")
    private val roleAttribute = localAttribute("role")
    private val rubyAttribute = localAttribute("ruby")

    private fun localAttribute(name: String): Regex =
        Regex("""(?<![\w:])(?:[\w.-]+:)?$name\s*=\s*(?:"([^"]*)"|'([^']*)')""")

    private val readingWord = Regex("""(?<![\p{L}\p{N}])([a-z]+)([1-6])?(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
    private val jyutpingSyllable = Regex(
        "(?:(?:ng|gw|kw|[bpmfdtnlgkhwzcsj])?" +
            "(?:aa(?:ng|[iumnptk])?|a(?:ng|[iumnptk])|e(?:ng|[imptk])?|i(?:ng|[umnptk])?|" +
            "o(?:ng|[eiumnptk])?|u(?:ng|[intk])?|oe(?:ng|[tk])?|eo[int]|yu[nt]?)|m|ng)",
    )
    private val jyutpingSpelling = Regex("(?:gw|kw)[a-z]+|[bpmfdtnlgkhwzcsj]?(?:oeng|oek|eo[int]|yut)")
    private val ambiguousSpelling = Regex("ng[a-z]+|[bpmfdtnlgkhwzcsj]?(?:aa.*|oi|oet?)")
}
