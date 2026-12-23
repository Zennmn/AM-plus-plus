package dev.amenhancer.module.hook

import io.github.zennmn.lyrickt.LyricSong
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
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
