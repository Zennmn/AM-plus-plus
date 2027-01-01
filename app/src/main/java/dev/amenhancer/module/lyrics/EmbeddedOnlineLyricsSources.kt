package dev.amenhancer.module.lyrics

import android.content.Context
import android.icu.text.Transliterator
import android.os.Build
import dev.amenhancer.module.config.EmbeddedLyricsSourceStore
import dev.amenhancer.module.lyrics.source.AmLyricsClient
import dev.amenhancer.module.lyrics.source.AmllTtmlClient
import dev.amenhancer.module.lyrics.source.AutoLyricsSourceResolver
import dev.amenhancer.module.lyrics.source.FileLunabeatCatalogCache
import dev.amenhancer.module.lyrics.source.HttpLyricTransport
import dev.amenhancer.module.lyrics.source.LunabeatCatalogCache
import dev.amenhancer.module.lyrics.source.LunabeatCatalogCacheSnapshot
import dev.amenhancer.module.lyrics.source.LunabeatClient
import dev.amenhancer.module.model.LyricsTextMatch
import java.io.File

private val cjkNameGap = Regex(
    """(?<=[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uac00-\ud7af])[\s\p{Z}]+(?=[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uac00-\ud7af])""",
)

// QQ lists some Japanese names in simplified Chinese. Keep the original spelling
// in search requests and saved matches, and keep separate artist credits intact.
internal fun qqArtistKey(name: String): String {
    val compact = name.replace(cjkNameGap, "")
    if (Build.VERSION.SDK_INT < 29 || compact.none { it in '\u3400'..'\u9fff' }) return compact
    return runCatching { Transliterator.getInstance("Traditional-Simplified").transliterate(compact) }
        .getOrDefault(compact)
}

internal fun createEmbeddedOnlineLyricsImporter(
    catalogCache: (String) -> LunabeatCatalogCache,
    names: List<LyricsTextMatch>,
): CustomLyricsOnlineImporter {
    val indexTransport = HttpLyricTransport(maxResponseBytes = LunabeatClient.INDEX_MAX_BYTES)
    val lyrics = HttpLyricTransport()
    val sources = AutoLyricsSourceResolver.catalogSources(
        amll = AmllTtmlClient(lyrics, indexTransport, catalogCache("amll")),
        amLyrics = AmLyricsClient(lyrics, indexTransport, catalogCache("am-lyrics")),
        lunabeat = LunabeatClient(indexTransport, lyrics, catalogCache("lunabeat")),
    )
    return CustomLyricsOnlineImporter(sources, names)
}

/** All catalog consumers share a file per provider and respect the lyric cache clear generation. */
internal fun embeddedCatalogCache(
    source: String,
    context: Context,
    store: EmbeddedLyricsSourceStore,
    writable: Boolean,
): LunabeatCatalogCache {
    val files = FileLunabeatCatalogCache(File(context.filesDir, "ampp-auto-lyrics/$source"))
    val legacyFiles = FileLunabeatCatalogCache(File(context.filesDir, "ampp-lunabeat-cache"))
    val requestGeneration = ThreadLocal<Long>()
    return object : LunabeatCatalogCache {
        override fun read(): LunabeatCatalogCacheSnapshot? {
            requestGeneration.set(store.generation())
            return files.read() ?: if (source == "lunabeat") legacyFiles.read() else null
        }

        override fun write(manifestJson: String, indexJson: String, etag: String?): Boolean {
            if (!writable) return false
            val generation = requestGeneration.get() ?: return false
            requestGeneration.remove()
            return store.writeIfCurrent(generation) { files.write(manifestJson, indexJson, etag) }
        }
    }
}

