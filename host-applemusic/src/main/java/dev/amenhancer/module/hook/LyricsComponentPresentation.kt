package dev.amenhancer.module.hook

import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.lyrics.source.PlatformSong
import dev.amenhancer.module.lyrics.source.lyricsQueries
import dev.amenhancer.module.model.LyricsTextMatch
import io.github.zennmn.lyrickt.LyricSong
import java.text.Normalizer
import org.json.JSONObject

/** Annotation availability and host preference setters for the independent player. */
internal object LyricsComponentPresentation {
    data class Annotations(val translation: Boolean, val pronunciation: Boolean) {
        fun withPronunciationPolicy(hideChinese: Boolean, chinese: Boolean): Annotations =
            if (hideChinese && chinese) copy(pronunciation = false) else this

        fun pronunciationAsPrimary(option: Enum<*>?): Boolean = pronunciation && when (option?.name) {
            "TRANSLITERATION", "PRONUNCIATION" -> true
            else -> false
        }
    }

    private const val SECTION = "lyricsComponentPresentation"
    private val preferenceSetters = mapOf(
        TabletTranslationAction.TRANSLATION to "setTranslationPreference",
        TabletTranslationAction.PRONUNCIATION to "setPronunciationPreference",
    )

    fun preferenceMembers(profile: AppleMusicHostProfile, loader: ClassLoader): FragmentProfileMembers {
        val declared = profile.document.getJSONObject(SECTION).getJSONObject("methods")
        val roles = preferenceSetters.values.toSet()
        val setters = JSONObject().apply { roles.forEach { put(it, declared.getJSONObject(it)) } }
        return FragmentProfileMembers(loader, JSONObject().put("methods", setters), SECTION,
            FragmentMemberRequirements(methods = roles))
    }

    fun setAnnotationPreference(members: FragmentProfileMembers, action: TabletTranslationAction, selected: Boolean) {
        members.method(preferenceSetters.getValue(action)).invoke(null, selected)
    }

    fun annotationsActive(
        translationAvailable: Boolean,
        translationSelected: Boolean?,
        pronunciationAvailable: Boolean,
        pronunciationSelected: Boolean?,
    ): Boolean = (translationAvailable && translationSelected == true) ||
        (pronunciationAvailable && pronunciationSelected == true)

}

private val creditLabel = Regex(
    """^(?:作?[词詞](?:[/、&]?作?曲)?|填[词詞]|作?曲|[编編]曲|[制製]作人?|[监監][制製]|""" +
        """[录錄]音|混音|母[带帶]|和[声聲]|演唱|原唱|歌手|歌名|歌曲名|OP|SP|""" +
        """lyrics?(?:by)?|music(?:by)?|lyricist|composer|arranger|producer|writtenby|producedby):\S""",
    RegexOption.IGNORE_CASE,
)
private val creditSpace = Regex("""[\s\p{Z}]+""")
private val headerPunctuation = Regex("""[\p{P}\p{Z}\s]+""")
private val titleAndArtist = Regex("""\S\s+[-–—－]\s+\S""")

private fun String.headerKey() = Normalizer.normalize(this, Normalizer.Form.NFKC)
    .replace(headerPunctuation, "").lowercase()

internal fun introCreditNames(details: CurrentSongDetails?, match: PlatformSong?): List<LyricsTextMatch> {
    val names = details?.lyricsQueries().orEmpty()
    if (match == null || match.title.isBlank() || match.artist.isBlank()) return names
    return (names + LyricsTextMatch(match.title, match.artist)).distinct()
}

/** Filter the first display copy only. Never mutate the selected TTML, its cache or the original clocks. */
internal fun LyricSong.withoutIntroCredits(identities: List<LyricsTextMatch>): LyricSong {
    if (lines.size < 2) return this
    val names = identities.flatMap { query ->
        val title = query.title.headerKey()
        val artist = query.artist.headerKey()
        listOf(title, artist, title + artist, artist + title)
    }
    var first = 0
    var headers = 0
    var labels = 0
    var requiredLabels = 1
    for (line in lines) {
        if (line.background.text.isNotBlank()) break
        val text = line.main.text.trim()
        val compact = text.replace(creditSpace, "").replace('：', ':')
        when {
            text.isEmpty() -> Unit
            creditLabel.containsMatchIn(compact) -> labels++
            labels == 0 && headers < 2 && text.headerKey() in names -> headers++
            // A cached title can arrive before the localized identity. Require two labels in that case.
            labels == 0 && headers == 0 && titleAndArtist.containsMatchIn(text) -> {
                requiredLabels = 2
                headers = 2
            }
            else -> break
        }
        first++
    }
    // A title alone can be a sung refrain. Only a labelled credit confirms a header.
    if (labels < requiredLabels || first == lines.size) return this
    return copy(lines = lines.drop(first))
}

internal fun LyricSong.annotations(): LyricsComponentPresentation.Annotations {
    var translation = false
    var pronunciation = false
    for (line in lines) {
        translation = translation || line.main.translation.isNotBlank() || line.background.translation.isNotBlank()
        pronunciation = pronunciation || line.main.pronunciation.isNotBlank() ||
            line.background.pronunciation.isNotBlank() ||
            line.main.tokens.any { it.pronunciation.isNotBlank() } ||
            line.background.tokens.any { it.pronunciation.isNotBlank() }
        if (translation && pronunciation) break
    }
    return LyricsComponentPresentation.Annotations(translation, pronunciation)
}
