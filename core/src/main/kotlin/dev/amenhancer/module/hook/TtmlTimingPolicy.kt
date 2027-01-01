package dev.amenhancer.module.hook

import java.util.LinkedHashMap

/**
 * The native SongInfo surface does not expose Apple's root timing attribute.
 * Keep the raw-TTML check small and deterministic so the parser seam can bind
 * the observed mode to the exact pointer later received by I2.
 */
enum class TtmlTimingMode {
    WORD,
    NON_WORD,
}

/**
 * Metadata observed from the raw TTML before Apple's native parser hides it.
 * Language is intentionally nullable: a missing language declaration must not
 * be guessed from lyric text, but non-Word timing remains eligible regardless
 * of language.
 */
data class TtmlDocumentMetadata(
    val timingMode: TtmlTimingMode,
    val language: String?,
    val hasTranslation: Boolean,
) {
    val isForeign: Boolean
        get() = language?.let(::isForeignLanguage) == true

    /** A Word-timed foreign document without a translation track needs a fallback. */
    val needsTranslationFallback: Boolean
        get() = timingMode == TtmlTimingMode.WORD && isForeign && !hasTranslation

    private companion object {
        fun isForeignLanguage(language: String): Boolean {
            val normalized = language.trim().lowercase().replace('_', '-')
            if (normalized.isBlank()) return false
            return normalized != "zh" &&
                !normalized.startsWith("zh-") &&
                normalized != "cmn" &&
                !normalized.startsWith("cmn-") &&
                normalized != "zho" &&
                !normalized.startsWith("zho-") &&
                normalized != "chi" &&
                !normalized.startsWith("chi-") &&
                normalized != "yue" &&
                !normalized.startsWith("yue-") &&
                normalized != "wuu" &&
                !normalized.startsWith("wuu-") &&
                normalized != "nan" &&
                !normalized.startsWith("nan-") &&
                normalized != "hak" &&
                !normalized.startsWith("hak-") &&
                normalized != "lzh" &&
                !normalized.startsWith("lzh-")
        }
    }
}

object TtmlTimingPolicy {
    private val rootTag = Regex("""(?is)<tt\b[^>]*>""")
    private val timingAttribute = Regex(
        """(?is)(?:[A-Za-z_][\w.-]*:)?timing\s*=\s*(?:"([^"]*)"|'([^']*)')""",
    )
    private val languageAttribute = Regex(
        """(?is)(?:xml:lang|lang)\s*=\s*(?:"([^"]*)"|'([^']*)')""",
    )
    private val translationsBlock = Regex(
        """(?is)<translations\b[^>]*>(.*?)</translations\s*>""",
    )
    private val translationElement = Regex(
        """(?is)<translation\b[^>]*>(.*?)</translation\s*>""",
    )
    private val markup = Regex("""(?is)<[^>]+>""")
    private const val TEXT_MATCH_DURATION_TOLERANCE_MS = 5_000L
    private val bodyStartTag = Regex("""(?is)<body\b[^>]*>""")
    private val bodyEndTag = Regex("""(?is)</body\s*>""")
    private val timingValue = Regex("""(?is)\b(?:begin|end|dur)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
    private val offsetTime = Regex("""^(\d+(?:\.\d+)?)(ms|s|m|h)$""")
    private val clockPart = Regex("""^\d+(?:\.\d+)?$""")

    fun metadataOf(ttml: String): TtmlDocumentMetadata = runCatching {
        val root = rootTag.find(ttml)?.value
        val timingMode = timingModeOf(root)
        val language = root?.let { rootTagLanguage(it) }
        val hasTranslation = translationsBlock.find(ttml)?.let { block ->
            translationElement.findAll(block.groupValues[1]).any { translation ->
                markup.replace(translation.groupValues[1], " ").isNotBlank()
            }
        } == true
        TtmlDocumentMetadata(
            timingMode = timingMode,
            language = language,
            hasTranslation = hasTranslation,
        )
    }.getOrElse {
        TtmlDocumentMetadata(
            timingMode = TtmlTimingMode.NON_WORD,
            language = null,
            hasTranslation = false,
        )
    }

    /** Missing, Line, or any value other than Word is intentionally non-word. */
    fun modeOf(ttml: String): TtmlTimingMode = metadataOf(ttml).timingMode

    fun isWord(ttml: String): Boolean = modeOf(ttml) == TtmlTimingMode.WORD

    /** Rejects text-matched lyrics whose timeline runs past the playing track. */
    fun fitsDuration(ttml: String, durationMs: Long?): Boolean {
        val songDuration = durationMs?.takeIf { it > 0L } ?: return true
        val lyricsEnd = maxTimestampMs(ttml) ?: return true
        return lyricsEnd <= songDuration + TEXT_MATCH_DURATION_TOLERANCE_MS
    }

    internal fun maxTimestampMs(ttml: String): Long? {
        val open = bodyStartTag.find(ttml) ?: return null
        val close = bodyEndTag.find(ttml, open.range.last + 1)
        val region = ttml.substring(open.range.first, close?.range?.first ?: ttml.length)
        var maxMs: Long? = null
        for (tag in markup.findAll(region)) {
            for (match in timingValue.findAll(tag.value)) {
                val raw = match.groups[1]?.value ?: match.groups[2]?.value ?: continue
                val ms = parseTimestampMs(raw) ?: continue
                if (maxMs == null || ms > maxMs) maxMs = ms
            }
        }
        return maxMs
    }

    private fun parseTimestampMs(raw: String): Long? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val offset = offsetTime.matchEntire(text)
        if (offset != null) {
            val value = offset.groupValues[1].toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null
            val scale = when (offset.groupValues[2]) {
                "ms" -> 1.0
                "s" -> 1_000.0
                "m" -> 60_000.0
                "h" -> 3_600_000.0
                else -> return null
            }
            return (value * scale).takeIf(Double::isFinite)?.toLong()
        }
        val parts = text.split(':')
        if (parts.size !in 1..3) return null
        var seconds = 0.0
        for (part in parts) {
            if (!clockPart.matches(part)) return null
            val num = part.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null
            seconds = seconds * 60.0 + num
        }
        return (seconds * 1_000.0).takeIf(Double::isFinite)?.toLong()
    }

    private fun timingModeOf(root: String?): TtmlTimingMode {
        if (root == null) return TtmlTimingMode.NON_WORD
        val value = timingAttribute.find(root)?.let { match ->
            match.groups[1]?.value ?: match.groups[2]?.value
        }
        return if (value?.trim().equals("Word", ignoreCase = true)) {
            TtmlTimingMode.WORD
        } else {
            TtmlTimingMode.NON_WORD
        }
    }

    private fun rootTagLanguage(root: String): String? = languageAttribute.find(root)?.let { match ->
        match.groups[1]?.value?.trim()?.takeIf(String::isNotBlank)
            ?: match.groups[2]?.value?.trim()?.takeIf(String::isNotBlank)
    }
}

/**
 * Bounded identity observations from the parser seam. Weak references avoid
 * retaining JavaCPP pointer wrappers (and their native addresses) after Apple
 * releases a lyric document.
 */
class TtmlTimingObservationRegistry(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private data class Observation(
        val pointer: java.lang.ref.WeakReference<Any>,
        val metadata: TtmlDocumentMetadata,
        var nativeTtml: String? = null,
    )

    private val observations = ArrayDeque<Observation>()
    private val idObservations = object : LinkedHashMap<Long, TtmlDocumentMetadata>(
        maxEntries.coerceAtLeast(1),
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Long, TtmlDocumentMetadata>?,
        ): Boolean = size > maxEntries.coerceAtLeast(1)
    }

    fun record(
        pointer: Any?,
        metadata: TtmlDocumentMetadata,
        appleMusicId: Long? = null,
        nativeTtml: String? = null,
    ) {
        if (pointer == null) return
        val document = nativeTtml?.takeIf {
            it.length <= dev.amenhancer.module.lyrics.TtmlInputPolicy.MAX_TTML_BYTES &&
                it.toByteArray(Charsets.UTF_8).size <= dev.amenhancer.module.lyrics.TtmlInputPolicy.MAX_TTML_BYTES
        }
        synchronized(observations) {
            sweepCleared()
            val iterator = observations.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().pointer.get() === pointer) iterator.remove()
            }
            while (observations.size >= maxEntries.coerceAtLeast(1)) observations.removeFirst()
            // Only a handful of raw documents are needed to bridge parse and delivery.
            // Metadata can retain its existing larger bound without retaining lyric bodies.
            if (document != null && observations.count { it.nativeTtml != null } >= MAX_RAW_DOCUMENTS) {
                observations.firstOrNull { it.nativeTtml != null }?.nativeTtml = null
            }
            observations.addLast(Observation(java.lang.ref.WeakReference(pointer), metadata, document))
            appleMusicId?.takeIf { it > 0L }?.let { idObservations[it] = metadata }
        }
    }

    fun record(pointer: Any?, mode: TtmlTimingMode) = record(
        pointer = pointer,
        metadata = TtmlDocumentMetadata(
            timingMode = mode,
            language = null,
            hasTranslation = false,
        ),
    )

    fun metadataOf(pointer: Any?): TtmlDocumentMetadata? {
        if (pointer == null) return null
        synchronized(observations) {
            sweepCleared()
            return observations.firstOrNull { it.pointer.get() === pointer }?.metadata
        }
    }

    /** Exact pointer identity only: never borrow another song's last observed raw text. */
    fun nativeTtmlOf(pointer: Any?): String? {
        if (pointer == null) return null
        synchronized(observations) {
            sweepCleared()
            return observations.firstOrNull { it.pointer.get() === pointer }?.nativeTtml
        }
    }

    /** Returns the latest observed native TTML metadata for a verified song ID. */
    fun metadataOfAppleMusicId(appleMusicId: Long): TtmlDocumentMetadata? {
        if (appleMusicId <= 0L) return null
        synchronized(observations) { return idObservations[appleMusicId] }
    }

    fun modeOf(pointer: Any?): TtmlTimingMode? {
        return metadataOf(pointer)?.timingMode
    }

    private fun sweepCleared() {
        val iterator = observations.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().pointer.get() == null) iterator.remove()
        }
    }

    private companion object {
        const val DEFAULT_MAX_ENTRIES = 256
        const val MAX_RAW_DOCUMENTS = 4
    }
}
