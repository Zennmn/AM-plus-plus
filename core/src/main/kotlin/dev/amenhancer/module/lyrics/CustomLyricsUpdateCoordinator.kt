package dev.amenhancer.module.lyrics

import dev.amenhancer.module.i18n.ModuleText

import dev.amenhancer.module.lyrics.source.AmLyricsClient
import dev.amenhancer.module.lyrics.source.AmLyricsIndex
import dev.amenhancer.module.lyrics.source.AmLyricsIndexEntry
import dev.amenhancer.module.lyrics.source.LunabeatCatalog
import dev.amenhancer.module.lyrics.source.LunabeatClient
import dev.amenhancer.module.lyrics.source.LunabeatSong
import dev.amenhancer.module.model.CustomLyricsEntry
import dev.amenhancer.module.model.LyricsTextMatch
import dev.amenhancer.module.model.CustomLyricsManifest
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.hook.AutoLyricsCandidate
import dev.amenhancer.module.hook.TtmlTimingPolicy
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Network seams used by [CustomLyricsUpdateCoordinator]. */
data class CustomLyricsUpdateSources(
    val fetchAmll: (Long) -> String?,
    val loadAmLyricsIndex: () -> AmLyricsIndex?,
    val fetchAmLyricsTtml: (AmLyricsIndexEntry) -> String?,
    val loadLunabeatCatalog: () -> LunabeatCatalog?,
    val fetchLunabeatTtml: (LunabeatSong) -> String?,
    val amllTextFetcher: (() -> (LyricsTextMatch) -> String?)? = null,
    val fetchAutoCache: ((Long) -> AutoLyricsCandidate?)? = null,
    val fetchPlatform: ((CustomLyricsEntry) -> String?)? = null,
    val lookupNames: (Long) -> List<LyricsTextMatch> = { emptyList() },
)

/**
 * Resolves authoritative source metadata and prepares a source-independent
 * batch for [CustomLyricsUpdateTransaction]. No Android APIs are used here;
 * callers provide all network and storage seams explicitly.
 */
class CustomLyricsUpdateCoordinator(
    private val sources: CustomLyricsUpdateSources,
    private val maxConcurrency: Int = DEFAULT_CONCURRENCY,
) {
    init {
        require(maxConcurrency in MIN_CONCURRENCY..MAX_CONCURRENCY)
    }

    fun update(
        oldManifest: CustomLyricsManifest,
        fileIdFactory: () -> String,
        writeRemoteFile: (String, ByteArray) -> Boolean,
        publishManifest: (CustomLyricsManifest) -> Boolean,
        deleteRemoteFile: (String) -> Unit,
        isBaselineCurrent: () -> Boolean = { true },
        isCancelled: () -> Boolean = { false },
        onProgress: (CustomLyricsUpdateProgress) -> Unit = {},
        targetIds: Set<Long>? = null,
        requireWordTiming: Boolean = false,
    ): CustomLyricsUpdateResult {
        val safeOld = dev.amenhancer.module.config.CustomLyricsManifestPolicy.sanitize(oldManifest)
        if (safeOld.entries.size != oldManifest.entries.size) {
            return CustomLyricsUpdateResult.Failed(ModuleText.LOCAL_LYRICS_INDEX_INVALID.text())
        }
        val selected = CustomLyricsManifest(oldManifest.entries.filter {
            targetIds == null || it.appleMusicId in targetIds
        })
        if (targetIds != null && selected.entries.map { it.appleMusicId }.toSet() != targetIds) {
            return CustomLyricsUpdateResult.Failed(ModuleText.LYRICS_MAPPING_MISSING.text())
        }
        if (selected.entries.isEmpty()) {
            return CustomLyricsUpdateResult.Updated(
                manifest = oldManifest,
                summary = CustomLyricsUpdateSummary(),
            )
        }

        val decisions = linkedMapOf<Long, CustomLyricsUpdateItem>()
        fun report() {
            val summary = summarize(decisions.values, selected.entries.size)
            runCatching {
                onProgress(
                    CustomLyricsUpdateProgress(
                        checkedEntries = decisions.size,
                        totalEntries = selected.entries.size,
                        updatedEntries = summary.updated,
                        unchangedEntries = summary.unchanged,
                        skippedEntries = summary.skipped,
                        failedEntries = summary.failed,
                    ),
                )
            }
        }
        fun record(entry: CustomLyricsEntry, item: CustomLyricsUpdateItem) {
            decisions[entry.appleMusicId] = if (requireWordTiming &&
                item is CustomLyricsUpdateItem.Changed &&
                !TtmlTimingPolicy.isWord(item.bytes.toString(Charsets.UTF_8))
            ) {
                CustomLyricsUpdateItem.Failed(entry.appleMusicId, entry.source,
                    CustomLyricsUpdateFailureKind.INVALID_TTML, ModuleText.REMOTE_TTML_NOT_WORD.text())
            } else item
            report()
        }
        fun cancelled(): Boolean = runCatching { isCancelled() }.getOrDefault(false)

        selected.entries.forEach { entry ->
            if (cancelled()) return CustomLyricsUpdateResult.Cancelled
            if (requireWordTiming && !entry.enabled || entry.source == CustomLyricsSources.MANUAL ||
                entry.source == CustomLyricsSources.AUTO_CACHE && sources.fetchAutoCache == null ||
                entry.source in CustomLyricsSources.FALLBACKS && (sources.fetchPlatform == null || entry.platformId == null)
            ) {
                record(
                    entry,
                    CustomLyricsUpdateItem.Skipped(
                        appleMusicId = entry.appleMusicId,
                        source = entry.source,
                        message = ModuleText.REMOTE_SOURCE_UNVERIFIABLE.text(),
                    ),
                )
            }
            else if (entry.source in CustomLyricsSources.FALLBACKS) {
                val ttml = runCatching { sources.fetchPlatform?.invoke(entry) }.getOrNull()
                record(entry, if (ttml != null) compareTtml(entry, ttml) else CustomLyricsUpdateItem.Failed(
                    entry.appleMusicId, entry.source, CustomLyricsUpdateFailureKind.NETWORK,
                    ModuleText.LYRICS_SOURCE_REQUEST_FAILED.text(),
                ))
            } else if (entry.source == CustomLyricsSources.AUTO_CACHE) {
                val candidate = runCatching { sources.fetchAutoCache?.invoke(entry.appleMusicId) }.getOrNull()
                val validSource = candidate?.source in setOf(CustomLyricsSources.AMLL,
                    CustomLyricsSources.LUNABEAT, CustomLyricsSources.AM_LYRICS)
                val item = if (candidate == null || !validSource) {
                    CustomLyricsUpdateItem.Failed(entry.appleMusicId, entry.source,
                        CustomLyricsUpdateFailureKind.NETWORK, ModuleText.AUTO_CACHE_SOURCE_LOOKUP_FAILED.text())
                } else if (requireWordTiming && !TtmlTimingPolicy.isWord(candidate.ttml)) {
                    CustomLyricsUpdateItem.Failed(entry.appleMusicId, entry.source,
                        CustomLyricsUpdateFailureKind.INVALID_TTML, ModuleText.REMOTE_TTML_NOT_WORD.text())
                } else when (val compared = compareTtml(entry, candidate.ttml)) {
                    is CustomLyricsUpdateItem.Changed -> compared.copy(replacementSource = candidate.source)
                    is CustomLyricsUpdateItem.Unchanged -> CustomLyricsUpdateItem.SourceRecovered(
                        entry.appleMusicId, entry.source, candidate.source)
                    else -> compared
                }
                record(entry, item)
            }
        }
        if (cancelled()) return CustomLyricsUpdateResult.Cancelled

        val remote = CustomLyricsManifest(selected.entries.filter { it.appleMusicId !in decisions })
        updateAmll(remote, decisions, ::record, ::cancelled)
            ?.let { return it }
        if (cancelled()) return CustomLyricsUpdateResult.Cancelled

        updateAmLyrics(remote, decisions, ::record, ::cancelled)
            ?.let { return it }
        if (cancelled()) return CustomLyricsUpdateResult.Cancelled

        updateLunabeat(remote, decisions, ::record, ::cancelled)
            ?.let { return it }
        if (cancelled()) return CustomLyricsUpdateResult.Cancelled

        // A sanitized manifest normally contains only known sources. Keep an
        // unexpected source fail-open, just as a removed provider is treated
        // as manually managed by the manifest policy.
        selected.entries.forEach { entry ->
            if (entry.appleMusicId !in decisions) {
                record(
                    entry,
                    CustomLyricsUpdateItem.Skipped(
                        appleMusicId = entry.appleMusicId,
                        source = entry.source,
                        message = ModuleText.SOURCE_UPDATE_UNSUPPORTED.text(),
                    ),
                )
            }
        }
        if (decisions.size != selected.entries.size) {
            return CustomLyricsUpdateResult.Failed(ModuleText.LYRICS_UPDATE_INCOMPLETE.text())
        }

        return CustomLyricsUpdateTransaction(
            fileIdFactory = fileIdFactory,
            writeRemoteFile = writeRemoteFile,
            publishManifest = publishManifest,
            deleteRemoteFile = deleteRemoteFile,
            isBaselineCurrent = isBaselineCurrent,
        ).apply(
            oldManifest = oldManifest,
            items = selected.entries.map { decisions.getValue(it.appleMusicId) },
            targetIds = selected.entries.mapTo(mutableSetOf()) { it.appleMusicId },
            isCancelled = isCancelled,
            onProgress = onProgress,
        )
    }

    private fun names(entry: CustomLyricsEntry): List<LyricsTextMatch> =
        sources.lookupNames(entry.appleMusicId).ifEmpty { listOfNotNull(entry.textMatch) }

    private fun updateAmll(
        manifest: CustomLyricsManifest,
        decisions: MutableMap<Long, CustomLyricsUpdateItem>,
        record: (CustomLyricsEntry, CustomLyricsUpdateItem) -> Unit,
        cancelled: () -> Boolean,
    ): CustomLyricsUpdateResult? {
        val entries = manifest.entries.filter { it.source == CustomLyricsSources.AMLL }
        if (entries.isEmpty()) return null
        val entriesById = entries.associateBy(CustomLyricsEntry::appleMusicId)
        val fetchByText = sources.amllTextFetcher?.invoke()
        val completed = parallelForEach(
            keys = entries.map(CustomLyricsEntry::appleMusicId),
            fetch = { id ->
                sources.fetchAmll(id) ?: names(entriesById.getValue(id)).firstNotNullOfOrNull { fetchByText?.invoke(it) }
            },
            cancelled = cancelled,
        ) { id, raw ->
            val entry = entriesById.getValue(id)
            val ttml = raw?.let {
                runCatching { AmllTtmlFormatConverter.toAppleFormat(it).ttml }.getOrNull()
            }
            if (ttml == null) {
                record(
                    entry,
                    CustomLyricsUpdateItem.Failed(
                        entry.appleMusicId,
                        entry.source,
                        CustomLyricsUpdateFailureKind.NETWORK,
                        ModuleText.AMLL_LYRICS_UNAVAILABLE.text(),
                    ),
                )
            } else {
                record(entry, compareTtml(entry, ttml))
            }
        }
        if (!completed) return CustomLyricsUpdateResult.Cancelled
        return null
    }

    private fun updateAmLyrics(
        manifest: CustomLyricsManifest,
        decisions: MutableMap<Long, CustomLyricsUpdateItem>,
        record: (CustomLyricsEntry, CustomLyricsUpdateItem) -> Unit,
        cancelled: () -> Boolean,
    ): CustomLyricsUpdateResult? {
        val entries = manifest.entries.filter { it.source == CustomLyricsSources.AM_LYRICS }
        if (entries.isEmpty()) return null
        val index = runCatching { sources.loadAmLyricsIndex() }.getOrNull()
        if (index == null) {
            entries.forEach { entry ->
                record(
                    entry,
                    CustomLyricsUpdateItem.Failed(
                        entry.appleMusicId,
                        entry.source,
                        CustomLyricsUpdateFailureKind.NETWORK,
                        ModuleText.AM_LYRICS_INDEX_FAILED.text(),
                    ),
                )
            }
            return null
        }
        val changed = linkedMapOf<String, MutableList<Pair<CustomLyricsEntry, AmLyricsIndexEntry>>>()
        entries.forEach { entry ->
            if (cancelled()) return CustomLyricsUpdateResult.Cancelled
            val remote = index.entryFor(entry.appleMusicId) ?: names(entry).firstNotNullOfOrNull { index.entryFor(it) }
            if (remote == null) {
                record(
                    entry,
                    CustomLyricsUpdateItem.Failed(
                        entry.appleMusicId,
                        entry.source,
                        CustomLyricsUpdateFailureKind.SOURCE_MISSING,
                        ModuleText.AM_LYRICS_SONG_MISSING.text(),
                    ),
                )
            } else if (!remote.enabled) {
                record(
                    entry,
                    CustomLyricsUpdateItem.Failed(
                        entry.appleMusicId,
                        entry.source,
                        CustomLyricsUpdateFailureKind.SOURCE_MISSING,
                        ModuleText.AM_LYRICS_ENTRY_DISABLED.text(),
                    ),
                )
            } else if (
                remote.sizeBytes == entry.sizeBytes &&
                remote.sha256.equals(entry.sha256, ignoreCase = true)
            ) {
                // The remote index is authoritative for this source; avoid
                // opening the local or remote TTML on the fast path.
                record(entry, CustomLyricsUpdateItem.Unchanged(entry.appleMusicId, entry.source))
            } else {
                changed.getOrPut(remote.path) { mutableListOf() } += entry to remote
            }
        }
        val completed = parallelForEach(
            keys = changed.keys.toList(),
            fetch = { path ->
                val remote = changed.getValue(path).first().second
                sources.fetchAmLyricsTtml(remote)
            },
            cancelled = cancelled,
        ) { path, ttml ->
            val localEntries = changed.getValue(path)
            localEntries.forEach { (entry, _) ->
                if (ttml == null) {
                    record(
                        entry,
                        CustomLyricsUpdateItem.Failed(
                            entry.appleMusicId,
                            entry.source,
                            CustomLyricsUpdateFailureKind.NETWORK,
                            ModuleText.AM_LYRICS_DOWNLOAD_FAILED.text(),
                        ),
                    )
                } else {
                    record(entry, compareTtml(entry, ttml))
                }
            }
        }
        if (!completed) return CustomLyricsUpdateResult.Cancelled
        return null
    }

    private fun updateLunabeat(
        manifest: CustomLyricsManifest,
        decisions: MutableMap<Long, CustomLyricsUpdateItem>,
        record: (CustomLyricsEntry, CustomLyricsUpdateItem) -> Unit,
        cancelled: () -> Boolean,
    ): CustomLyricsUpdateResult? {
        val entries = manifest.entries.filter { it.source == CustomLyricsSources.LUNABEAT }
        if (entries.isEmpty()) return null
        val catalog = runCatching { sources.loadLunabeatCatalog() }.getOrNull()
        if (catalog == null) {
            entries.forEach { entry ->
                record(
                    entry,
                    CustomLyricsUpdateItem.Failed(
                        entry.appleMusicId,
                        entry.source,
                        CustomLyricsUpdateFailureKind.NETWORK,
                        ModuleText.LUNABEAT_CATALOG_FAILED.text(),
                    ),
                )
            }
            return null
        }
        val changed = linkedMapOf<String, MutableList<Pair<CustomLyricsEntry, LunabeatSong>>>()
        entries.forEach { entry ->
            if (cancelled()) return CustomLyricsUpdateResult.Cancelled
            val song = catalog.entryFor(entry.appleMusicId) ?: names(entry).firstNotNullOfOrNull { catalog.entryFor(it) }
            if (song == null) {
                record(
                    entry,
                    CustomLyricsUpdateItem.Failed(
                        entry.appleMusicId,
                        entry.source,
                        CustomLyricsUpdateFailureKind.SOURCE_MISSING,
                        ModuleText.LUNABEAT_SONG_MISSING.text(),
                    ),
                )
            } else if (song.sha256.equals(entry.sha256, ignoreCase = true)) {
                record(entry, CustomLyricsUpdateItem.Unchanged(entry.appleMusicId, entry.source))
            } else {
                // A path can be shared by alternate IDs in a catalog. Fetch it
                // once and fan the result out to each local mapping.
                changed.getOrPut(song.path) { mutableListOf() } += entry to song
            }
        }
        val completed = parallelForEach(
            keys = changed.keys.toList(),
            fetch = { path -> sources.fetchLunabeatTtml(changed.getValue(path).first().second) },
            cancelled = cancelled,
        ) { path, ttml ->
            val localEntries = changed.getValue(path)
            localEntries.forEach { (entry, _) ->
                if (ttml == null) {
                    record(
                        entry,
                        CustomLyricsUpdateItem.Failed(
                            entry.appleMusicId,
                            entry.source,
                            CustomLyricsUpdateFailureKind.NETWORK,
                            ModuleText.LUNABEAT_DOWNLOAD_FAILED.text(),
                        ),
                    )
                } else {
                    record(entry, compareTtml(entry, ttml))
                }
            }
        }
        if (!completed) return CustomLyricsUpdateResult.Cancelled
        return null
    }

    private fun compareTtml(entry: CustomLyricsEntry, ttml: String): CustomLyricsUpdateItem {
        val inspected = CustomLyricsFilePolicy.inspect(ttml)
        if (inspected is CustomLyricsInspection.Rejected) {
            return CustomLyricsUpdateItem.Failed(
                entry.appleMusicId,
                entry.source,
                CustomLyricsUpdateFailureKind.INVALID_TTML,
                ModuleText.REMOTE_TTML_INVALID.text(),
            )
        }
        inspected as CustomLyricsInspection.Accepted
        return if (
            inspected.bytes.size.toLong() == entry.sizeBytes &&
            inspected.sha256.equals(entry.sha256, ignoreCase = true)
        ) {
            CustomLyricsUpdateItem.Unchanged(entry.appleMusicId, entry.source)
        } else {
            CustomLyricsUpdateItem.Changed(entry.appleMusicId, entry.source, inspected.bytes)
        }
    }

    /** Returns false only when cancellation interrupted the batch. */
    private fun <K> parallelForEach(
        keys: List<K>,
        fetch: (K) -> String?,
        cancelled: () -> Boolean,
        onResult: (K, String?) -> Unit,
    ): Boolean {
        if (keys.isEmpty()) return true
        val executor = newExecutor()
        val futures = linkedMapOf<K, Future<String?>>()
        try {
            var offset = 0
            while (offset < keys.size) {
                if (cancelled()) return false
                futures.clear()
                val end = minOf(offset + MAX_FETCH_BATCH, keys.size)
                for (index in offset until end) {
                    val key = keys[index]
                    futures[key] = executor.submit<String?> {
                        if (cancelled()) null else runCatching { fetch(key) }.getOrNull()
                    }
                }
                futures.forEach { (key, future) ->
                    while (true) {
                        if (cancelled()) return false
                        try {
                            onResult(key, future.get(FUTURE_POLL_MS, TimeUnit.MILLISECONDS))
                            break
                        } catch (_: java.util.concurrent.TimeoutException) {
                            // Poll cancellation while a bounded HTTP read is in flight.
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return false
                        } catch (_: ExecutionException) {
                            onResult(key, null)
                            break
                        }
                    }
                }
                offset = end
            }
            return true
        } finally {
            if (cancelled()) futures.values.forEach { it.cancel(true) }
            executor.shutdownNow()
        }
    }

    private fun newExecutor(): ExecutorService = Executors.newFixedThreadPool(maxConcurrency) { runnable ->
        Thread(runnable, "ampp-lyrics-update").apply { isDaemon = true }
    }

    private fun summarize(
        items: Collection<CustomLyricsUpdateItem>,
        total: Int,
    ): CustomLyricsUpdateSummary = CustomLyricsUpdateSummary(
        checked = items.size.coerceAtMost(total),
        updated = items.count { it is CustomLyricsUpdateItem.Changed },
        unchanged = items.count { it is CustomLyricsUpdateItem.Unchanged || it is CustomLyricsUpdateItem.SourceRecovered },
        skipped = items.count { it is CustomLyricsUpdateItem.Skipped },
        failed = items.count { it is CustomLyricsUpdateItem.Failed },
    )

    companion object {
        const val MIN_CONCURRENCY = 4
        const val MAX_CONCURRENCY = 6
        const val DEFAULT_CONCURRENCY = 4
        private const val MAX_FETCH_BATCH = 32
        private const val FUTURE_POLL_MS = 100L

        fun fromClients(
            amll: dev.amenhancer.module.lyrics.source.AmllTtmlClient,
            amLyrics: AmLyricsClient,
            lunabeat: LunabeatClient,
            maxConcurrency: Int = DEFAULT_CONCURRENCY,
        ): CustomLyricsUpdateCoordinator = CustomLyricsUpdateCoordinator(
            sources = CustomLyricsUpdateSources(
                fetchAmll = amll::fetch,
                amllTextFetcher = amll::textFetcher,
                loadAmLyricsIndex = amLyrics::fetchIndex,
                fetchAmLyricsTtml = amLyrics::fetchTtml,
                loadLunabeatCatalog = lunabeat::loadCatalog,
                fetchLunabeatTtml = lunabeat::fetch,
            ),
            maxConcurrency = maxConcurrency,
        )
    }
}
