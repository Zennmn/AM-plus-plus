package dev.amenhancer.module.lyrics

import android.content.Context
import dev.amenhancer.module.config.EmbeddedLyricsSourceStore
import dev.amenhancer.module.lyrics.source.AmLyricsClient
import dev.amenhancer.module.lyrics.source.AmllTtmlClient
import dev.amenhancer.module.lyrics.source.FileLunabeatCatalogCache
import dev.amenhancer.module.lyrics.source.HttpLyricTransport
import dev.amenhancer.module.lyrics.source.LunabeatCatalogCache
import dev.amenhancer.module.lyrics.source.LunabeatCatalogCacheSnapshot
import dev.amenhancer.module.lyrics.source.LunabeatClient
import java.io.File

internal fun createEmbeddedOnlineLyricsImporter(
    catalogCache: (String) -> LunabeatCatalogCache,
): CustomLyricsOnlineImporter {
    val indexTransport = HttpLyricTransport(maxResponseBytes = LunabeatClient.INDEX_MAX_BYTES)
    return CustomLyricsOnlineImporter(
        fetchAmll = AmllTtmlClient(HttpLyricTransport())::fetch,
        fetchAmLyrics = AmLyricsClient(HttpLyricTransport(), indexTransport, catalogCache("am-lyrics"))::fetch,
        fetchLunabeat = LunabeatClient(
            indexTransport = indexTransport,
            lyricsTransport = HttpLyricTransport(),
            cache = catalogCache("lunabeat"),
        )::fetch,
    )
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

