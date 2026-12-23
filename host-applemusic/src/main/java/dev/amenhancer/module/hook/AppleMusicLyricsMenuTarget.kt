package dev.amenhancer.module.hook

import android.app.Activity
import android.content.Context
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.hook.TabletTranslationAction.*

internal class AppleMusicLyricsMenuTarget(
    private val profile: AppleMusicHostProfile,
    private val onOpen: (Activity) -> Unit,
    private val showCustomEntry: () -> Boolean = { true },
) {
    private val resourceIds = HashMap<Pair<String, String>, Int>()
    private val endIconName: String = profile.document.optJSONObject("lyricsMenu")?.optJSONObject("resources")?.optString("endIcon").orEmpty()

    fun standaloneGlassMenu(
        context: Context, songId: Long, annotations: LyricsComponentPresentation.Annotations?, selection: LyricSelection?,
    ): TabletTranslationMenu? = buildGlassMenu(
        context, songId, annotations.takeIf { selection != null }, selection?.translation == true,
        selection?.pronunciation == true, annotations?.pronunciationAsPrimary(selection?.layout) == true,
        annotations != null || showCustomEntry(), ModuleText.LYRICS_MENU.text(),
    )

    private fun buildGlassMenu(
        context: Context, songId: Long?, annotations: LyricsComponentPresentation.Annotations?,
        translationSelected: Boolean, pronunciationSelected: Boolean, primary: Boolean,
        customEntry: Boolean, buttonLabel: String,
    ): TabletTranslationMenu? {
        val translation = annotations?.translation == true
        val pronunciation = annotations?.pronunciation == true
        val rows = buildList {
            if (pronunciation) {
                annotationLabel(context, if (primary) "original" else "pronunciation", pronunciationSelected)?.let {
                    val icon = iconId(context, if (pronunciationSelected) "ic_hide_pronunciation" else "ic_pronunciation")
                    add(TabletTranslationMenu.Row(PRONUNCIATION, it, icon))
                }
            }
            if (translation) annotationLabel(context, "translation", translationSelected)?.let {
                val icon = iconId(context, if (translationSelected) "ic_hide_translation" else "ic_translation")
                add(TabletTranslationMenu.Row(TRANSLATION, it, icon))
            }
            if (customEntry) {
                val icon = endIconName.takeIf { it.isNotBlank() }?.let { iconId(context, it) } ?: 0
                add(TabletTranslationMenu.Row(LYRICS_MENU, ModuleText.LYRICS_MENU.text(), icon))
            }
        }
        val active = LyricsComponentPresentation.annotationsActive(translation, translationSelected,
            pronunciation, pronunciationSelected)
        return rows.takeIf { it.isNotEmpty() }?.let {
            TabletTranslationMenu(songId, active, it, iconId(context, "ic_navbar_translate_24x24"), buttonLabel)
        }
    }

    fun openStandalone(activity: Activity) {
        if (!activity.isFinishing && !activity.isDestroyed) dispatchOpen(activity)
    }

    private fun dispatchOpen(activity: Activity) {
        runCatching { onOpen(activity) }.onFailure { ModernXposedRuntime.log("Lyrics menu open callback failed", it) }
    }
    private fun iconId(context: Context, name: String): Int =
        resourceId(context, "drawable", name)

    private fun resourceId(context: Context, type: String, name: String): Int =
        resourceIds.getOrPut(type to name) {
            context.resources.getIdentifier(name, type, profile.packageName).also {
                if (it == 0) ModernXposedRuntime.log("Lyrics menu resource is missing for ${profile.id}: $type/$name")
            }
        }

    private fun annotationLabel(context: Context, track: String, selected: Boolean): String? {
        val action = if (selected) "hide" else "show"
        val label = resourceId(context, "string", "lyrics_" + action + "_" + track)
        return label.takeIf { it != 0 }?.let(context::getString)
    }
}
