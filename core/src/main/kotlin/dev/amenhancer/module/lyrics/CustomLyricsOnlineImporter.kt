package dev.amenhancer.module.lyrics

import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.lyrics.source.AutoLyricsSource
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.LyricsTextMatch

sealed interface CustomLyricsOnlineImportResult {
    data class Imported(
        val ttml: String,
        val source: String,
        /** True when the AMLL TTML format was rewritten into the Apple Music format. */
        val reformatted: Boolean = false,
        val platformId: String? = null,
        val textMatch: LyricsTextMatch? = null,
    ) : CustomLyricsOnlineImportResult

    data class Failed(val message: String) : CustomLyricsOnlineImportResult
}

/** User-triggered online imports. Playback hooks never call this class. */
class CustomLyricsOnlineImporter(
    sources: List<AutoLyricsSource>,
    private val names: List<LyricsTextMatch> = emptyList(),
) {
    private val sources = sources.associateBy { it.name }

    constructor(fetchAmll: (Long) -> String?, fetchAmLyrics: (Long) -> String?, fetchLunabeat: (Long) -> String?) :
        this(listOf(
            AutoLyricsSource(CustomLyricsSources.AMLL, fetch = fetchAmll),
            AutoLyricsSource(CustomLyricsSources.AM_LYRICS, fetch = fetchAmLyrics),
            AutoLyricsSource(CustomLyricsSources.LUNABEAT, fetch = fetchLunabeat),
        ))

    fun importAmll(appleMusicId: Long) =
        importSource(appleMusicId, CustomLyricsSources.AMLL, ModuleText.AMLL_TTML_MISSING)

    fun importAmLyrics(appleMusicId: Long) =
        importSource(appleMusicId, CustomLyricsSources.AM_LYRICS, ModuleText.GITHUB_TTML_MISSING)

    fun importLunabeat(appleMusicId: Long) =
        importSource(appleMusicId, CustomLyricsSources.LUNABEAT, ModuleText.LUNABEAT_TTML_MISSING)

    private fun importSource(id: Long, source: String, missing: ModuleText): CustomLyricsOnlineImportResult {
        if (id <= 0L) return CustomLyricsOnlineImportResult.Failed(ModuleText.MUSIC_ID_POSITIVE_REQUIRED.text())
        val client = sources.getValue(source)
        var match: LyricsTextMatch? = null
        val raw = runCatching {
            client.fetch(id) ?: names.firstNotNullOfOrNull { query ->
                client.fetchByText?.invoke(query)?.also { match = query }
            }
        }.getOrNull() ?: return CustomLyricsOnlineImportResult.Failed(missing.text())
        val conversion = if (source == CustomLyricsSources.AMLL) AmllTtmlFormatConverter.toAppleFormat(raw) else null
        val ttml = (conversion?.ttml ?: raw).takeIf(TtmlInputPolicy::isAcceptable)
            ?: return CustomLyricsOnlineImportResult.Failed(missing.text())
        return CustomLyricsOnlineImportResult.Imported(ttml, source, conversion?.converted == true, textMatch = match)
    }
}
