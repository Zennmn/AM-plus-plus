package io.github.proify.lyricon.amprovider.xposed

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Handler
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Independent persistent cache for original-region song, album, and artist metadata. */
internal class AppleOriginalMetadataCache(
    context: Context,
    private val mainHandler: Handler,
    private val databaseName: String = DEFAULT_DATABASE_NAME,
    private val artistRegionPreferencesName: String = DEFAULT_ARTIST_REGION_PREFERENCES,
) {
    private val helper = DatabaseHelper(context.applicationContext, databaseName)
    private val artistRegionPreferences = context.applicationContext.getSharedPreferences(
        artistRegionPreferencesName,
        Context.MODE_PRIVATE,
    )
    private val artistRegionLock = Any()
    private val evidenceLock = Any()
    private val evidenceCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, String>?,
        ): Boolean = size > MAX_ENTRIES
    }
    private val accountLookupNegativeLock = Any()
    private val accountLookupNegative = object : LinkedHashMap<String, Unit>(64, 0.75f, false) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Unit>?,
        ): Boolean = size > MAX_ENTRIES
    }
    /** Visible-page reads and writes stay responsive while the full startup warm runs. */
    private val interactiveExecutor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "HLE-AppleOriginalMetadataCache-Interactive").apply { isDaemon = true }
    }
    /** The all-entry cache scan must never make visible cache hits wait in its queue. */
    private val warmExecutor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "HLE-AppleOriginalMetadataCache-Warmup").apply { isDaemon = true }
    }
    private val memoryCache = object :
        LinkedHashMap<String, AppleInternalCatalogResolver.Alias>(256, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<
                String,
                AppleInternalCatalogResolver.Alias,
                >?,
        ): Boolean = size > MAX_ENTRIES
    }
    private val warmLock = Any()
    private var warmed = false
    private var warming = false
    private val warmCallbacks = mutableListOf<(Int?) -> Unit>()
    @Volatile
    private var enabled = true

    fun setEnabled(value: Boolean) {
        enabled = value
    }

    fun get(
        key: String,
        onResult: (AppleInternalCatalogResolver.Alias?) -> Unit,
    ) {
        val normalizedKey = key.trim()
        if (!enabled || normalizedKey.isEmpty()) {
            onResult(null)
            return
        }
        synchronized(memoryCache) {
            memoryCache[normalizedKey]
        }?.let { cached ->
            onResult(cached)
            return
        }
        interactiveExecutor.execute {
            val alias = if (enabled) {
                synchronized(memoryCache) {
                    memoryCache[normalizedKey]
                } ?: runCatching { read(normalizedKey) }
                    .onFailure { ProviderLogger.error("Apple 原地区元数据缓存读取失败", it) }
                    .getOrNull()
                    ?.also { remember(normalizedKey, it) }
            } else {
                null
            }
            mainHandler.post { onResult(alias.takeIf { enabled }) }
        }
    }

    /**
     * Reads the first acceptable alias from a bounded set of equivalent cache keys in one
     * executor turn. The caller uses this for direct IDs plus compatibility keys, so a miss does
     * not fan out into one SQLite task per legacy key.
     */
    fun getFirst(
        keys: Collection<String>,
        accept: (AppleInternalCatalogResolver.Alias) -> Boolean = { true },
        onResult: (CacheHit?) -> Unit,
    ) {
        val normalizedKeys = keys.asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .toList()
        if (!enabled || normalizedKeys.isEmpty()) {
            onResult(null)
            return
        }
        synchronized(memoryCache) {
            normalizedKeys.firstNotNullOfOrNull { key ->
                memoryCache[key]
                    ?.takeIf(accept)
                    ?.let { alias -> CacheHit(key, alias) }
            }
        }?.let { hit ->
            onResult(hit)
            return
        }
        interactiveExecutor.execute {
            val hit = if (enabled) {
                runCatching { readFirst(normalizedKeys, accept) }
                    .onFailure { ProviderLogger.error("Apple 原地区元数据兼容缓存读取失败", it) }
                    .getOrNull()
            } else {
                null
            }
            hit?.let { remember(it.key, it.alias) }
            mainHandler.post { onResult(hit.takeIf { enabled }) }
        }
    }

    /**
     * 只读取已预热或已访问的内存项，不在当前线程触发 SQLite I/O。
     */
    fun cached(key: String): AppleInternalCatalogResolver.Alias? {
        val normalizedKey = key.trim()
        if (!enabled || normalizedKey.isEmpty()) return null
        return synchronized(memoryCache) { memoryCache[normalizedKey] }
    }

    fun warmRecentAsync(onResult: (Int?) -> Unit) {
        if (!enabled) {
            onResult(null)
            return
        }
        val startWarm = synchronized(warmLock) {
            when {
                warmed -> {
                    mainHandler.post {
                        onResult(
                            synchronized(memoryCache) { memoryCache.size }
                                .takeIf { enabled }
                        )
                    }
                    false
                }
                warming -> {
                    warmCallbacks += onResult
                    false
                }
                else -> {
                    warming = true
                    warmCallbacks += onResult
                    true
                }
            }
        }
        if (!startWarm) return
        warmExecutor.execute {
            val aliases = if (enabled) {
                runCatching { readRecent() }
                    .onFailure { ProviderLogger.error("Apple 原地区元数据缓存预热失败", it) }
                    .getOrNull()
            } else {
                null
            }
            val evidence = if (enabled) {
                runCatching { readEvidence() }
                    .onFailure { ProviderLogger.error("Apple 原地区证据缓存预热失败", it) }
                    .getOrNull()
            } else {
                null
            }
            val negatives = if (enabled) {
                runCatching { readAccountLookupNegativeIds() }
                    .onFailure { ProviderLogger.error("Apple 原地区账号区负缓存预热失败", it) }
                    .getOrNull()
            } else {
                null
            }
            if (aliases != null) {
                synchronized(memoryCache) { memoryCache.putAll(aliases) }
            }
            if (evidence != null) mergeEvidenceIntoMemory(evidence)
            if (negatives != null) mergeAccountLookupNegativeIntoMemory(negatives)
            val callbacks = synchronized(warmLock) {
                warmed = aliases != null && evidence != null && negatives != null
                warming = false
                warmCallbacks.toList().also { warmCallbacks.clear() }
            }
            mainHandler.post {
                val count = aliases?.takeIf { evidence != null && negatives != null && enabled }?.size
                callbacks.forEach { callback -> callback(count) }
            }
        }
    }

    fun put(key: String, alias: AppleInternalCatalogResolver.Alias) {
        val normalizedKey = key.trim()
        if (!enabled || normalizedKey.isEmpty()) return
        val canonicalAlias = AppleInternalCatalogResolver.canonicalCachedOriginalAlias(alias)
            ?: return
        remember(normalizedKey, canonicalAlias)
        interactiveExecutor.execute {
            if (!enabled) return@execute
            runCatching { write(normalizedKey, canonicalAlias) }
                .onFailure { ProviderLogger.error("Apple 原地区元数据缓存写入失败", it) }
        }
    }

    fun remove(key: String) {
        val normalizedKey = key.trim()
        if (normalizedKey.isEmpty()) return
        synchronized(memoryCache) { memoryCache.remove(normalizedKey) }
        interactiveExecutor.execute {
            runCatching {
                helper.writableDatabase.delete(
                    TABLE_NAME,
                    "$COLUMN_KEY = ?",
                    arrayOf(normalizedKey),
                )
            }.onFailure { ProviderLogger.error("Apple 原地区元数据旧缓存清理失败", it) }
        }
    }

    fun cachedRegionalEvidence(key: String): String? {
        val normalizedKey = key.trim()
        if (!enabled || normalizedKey.isEmpty()) return null
        return synchronized(evidenceLock) { evidenceCache[normalizedKey] }
    }

    fun rememberRegionalEvidence(entries: Map<String, String>) {
        if (!enabled || entries.isEmpty()) return
        val changed = LinkedHashMap<String, String>()
        synchronized(evidenceLock) {
            entries.forEach { (rawKey, rawValue) ->
                val key = rawKey.trim()
                val value = canonicalRegionalEvidence(rawValue) ?: return@forEach
                if (key.isEmpty()) return@forEach
                val merged = OriginalRegionalEvidence.merge(evidenceCache[key], value)
                if (merged != evidenceCache[key]) {
                    evidenceCache[key] = merged
                    changed[key] = merged
                }
            }
            trimEvidenceMemoryLocked()
        }
        if (changed.isEmpty()) return
        interactiveExecutor.execute {
            if (!enabled) return@execute
            runCatching { writeEvidence(changed) }
                .onFailure { ProviderLogger.error("Apple 原地区证据缓存写入失败", it) }
        }
    }

    fun checkAccountLookupNegative(catalogId: String, onResult: (Boolean) -> Unit) {
        val normalizedId = catalogId.trim()
        if (normalizedId.isEmpty()) {
            onResult(false)
            return
        }
        checkAccountLookupNegatives(listOf(normalizedId)) { negatives -> onResult(normalizedId in negatives) }
    }

    fun checkAccountLookupNegatives(catalogIds: Collection<String>, onResult: (Set<String>) -> Unit) {
        val normalizedIds = catalogIds.asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .toList()
        if (!enabled || normalizedIds.isEmpty()) {
            onResult(emptySet())
            return
        }
        val cached = synchronized(accountLookupNegativeLock) {
            normalizedIds.filterTo(linkedSetOf()) { accountLookupNegative.containsKey(it) }
        }
        val remaining = normalizedIds.filterNot(cached::contains)
        if (remaining.isEmpty() || synchronized(warmLock) { warmed }) {
            onResult(cached)
            return
        }
        interactiveExecutor.execute {
            val found = if (enabled) {
                runCatching { readAccountLookupNegatives(remaining) }
                    .onFailure { ProviderLogger.error("Apple 原地区账号区负缓存批量读取失败", it) }
                    .getOrDefault(emptySet())
            } else {
                emptySet()
            }
            if (found.isNotEmpty()) mergeAccountLookupNegativeIntoMemory(found)
            val negatives = if (enabled) cached + found else emptySet()
            mainHandler.post { onResult(negatives) }
        }
    }

    fun rememberAccountLookupNegative(catalogId: String) {
        rememberAccountLookupNegatives(listOf(catalogId))
    }

    fun rememberAccountLookupNegatives(catalogIds: Collection<String>) {
        val normalizedIds = catalogIds.asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .toList()
        if (!enabled || normalizedIds.isEmpty()) return
        mergeAccountLookupNegativeIntoMemory(normalizedIds)
        interactiveExecutor.execute {
            if (!enabled) return@execute
            runCatching { writeAccountLookupNegatives(normalizedIds) }
                .onFailure { ProviderLogger.error("Apple 原地区账号区负缓存批量写入失败", it) }
        }
    }

    fun cachedArtistRegion(keys: Collection<String>): String? =
        synchronized(artistRegionLock) {
            val normalizedKeys = keys.asSequence()
                .map(String::trim)
                .filter(String::isNotEmpty)
                .distinct()
                .toList()
            var resolvedLanguage: String? = null
            var editor: android.content.SharedPreferences.Editor? = null
            normalizedKeys.forEach { key ->
                val storedLanguage = artistRegionPreferences.getString(key, null)
                    ?.substringBefore(ARTIST_REGION_VALUE_SEPARATOR)
                    ?.takeIf(String::isNotBlank)
                    ?: return@forEach
                val supportedLanguage = AppleInternalCatalogResolver
                    .supportedOriginalLanguageOrNull(storedLanguage)
                if (supportedLanguage == null) {
                    editor = (editor ?: artistRegionPreferences.edit()).remove(key)
                } else if (resolvedLanguage == null) {
                    resolvedLanguage = supportedLanguage
                }
            }
            editor?.apply()
            resolvedLanguage
        }

    fun rememberArtistRegion(keys: Collection<String>, language: String) {
        val normalizedLanguage = AppleInternalCatalogResolver
            .supportedOriginalLanguageOrNull(language)
            ?: return
        val normalizedKeys = keys.asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .toList()
        if (normalizedKeys.isEmpty()) return
        synchronized(artistRegionLock) {
            val existing = artistRegionPreferences.all
            val incoming = normalizedKeys.toSet()
            val newKeyCount = normalizedKeys.count { it !in existing }
            val overflow = existing.size + newKeyCount - MAX_ARTIST_REGION_ENTRIES
            val editor = artistRegionPreferences.edit()
            if (overflow > 0) {
                existing.asSequence()
                    .filterNot { (key, _) -> key in incoming }
                    .sortedBy { (_, value) ->
                        value?.toString()
                            ?.substringAfter(ARTIST_REGION_VALUE_SEPARATOR, "0")
                            ?.toLongOrNull() ?: 0L
                    }
                    .take(overflow)
                    .forEach { (key, _) -> editor.remove(key) }
            }
            val value = "$normalizedLanguage$ARTIST_REGION_VALUE_SEPARATOR${System.currentTimeMillis()}"
            normalizedKeys.forEach { key -> editor.putString(key, value) }
            editor.apply()
        }
    }

    private fun remember(
        key: String,
        alias: AppleInternalCatalogResolver.Alias,
    ) {
        synchronized(memoryCache) { memoryCache[key] = alias }
    }

    private fun readRecent(): Map<String, AppleInternalCatalogResolver.Alias> {
        val aliases = linkedMapOf<String, AppleInternalCatalogResolver.Alias>()
        helper.readableDatabase.query(
            TABLE_NAME,
            WARM_COLUMNS,
            null,
            null,
            null,
            null,
            "$COLUMN_UPDATED_AT DESC",
            MAX_ENTRIES.toString(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val key = cursor.stringColumn(COLUMN_KEY)
                val alias = cursor.toAlias()
                AppleInternalCatalogResolver.canonicalCachedOriginalAlias(alias)
                    ?.let { aliases[key] = it }
            }
        }
        return aliases
    }

    private fun read(key: String): AppleInternalCatalogResolver.Alias? {
        val alias = helper.readableDatabase.query(
            TABLE_NAME,
            COLUMNS,
            "$COLUMN_KEY = ?",
            arrayOf(key),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else cursor.toAlias()
        }
        val canonicalAlias = alias?.let(AppleInternalCatalogResolver::canonicalCachedOriginalAlias)
        if (alias != null && canonicalAlias == null) {
            helper.writableDatabase.delete(
                TABLE_NAME,
                "$COLUMN_KEY = ?",
                arrayOf(key),
            )
        } else if (alias != null && canonicalAlias != alias) {
            write(key, requireNotNull(canonicalAlias))
        }
        return canonicalAlias
    }

    private fun readFirst(
        keys: List<String>,
        accept: (AppleInternalCatalogResolver.Alias) -> Boolean,
    ): CacheHit? {
        val placeholders = keys.joinToString(",") { "?" }
        val aliases = linkedMapOf<String, AppleInternalCatalogResolver.Alias>()
        helper.readableDatabase.query(
            TABLE_NAME,
            WARM_COLUMNS,
            "$COLUMN_KEY IN ($placeholders)",
            keys.toTypedArray(),
            null,
            null,
            null,
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val key = cursor.stringColumn(COLUMN_KEY)
                val alias = cursor.toAlias()
                AppleInternalCatalogResolver.canonicalCachedOriginalAlias(alias)
                    ?.let { aliases[key] = it }
            }
        }
        return keys.firstNotNullOfOrNull { key ->
            aliases[key]
                ?.takeIf(accept)
                ?.let { alias -> CacheHit(key, alias) }
        }
    }

    private fun write(key: String, alias: AppleInternalCatalogResolver.Alias) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict(
                TABLE_NAME,
                null,
                ContentValues().apply {
                    put(COLUMN_KEY, key)
                    put(COLUMN_TITLE, alias.title)
                    put(COLUMN_ARTIST, alias.artist)
                    put(COLUMN_ALBUM, alias.album)
                    put(COLUMN_LANGUAGE, alias.language)
                    put(COLUMN_UPDATED_AT, System.currentTimeMillis())
                },
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            val overflow = countRows(db) - MAX_ENTRIES
            if (overflow > 0) {
                db.execSQL(
                    "DELETE FROM $TABLE_NAME WHERE $COLUMN_KEY IN " +
                        "(SELECT $COLUMN_KEY FROM $TABLE_NAME " +
                        "ORDER BY $COLUMN_UPDATED_AT ASC LIMIT $overflow)"
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun canonicalRegionalEvidence(value: String): String? {
        val trimmed = value.trim()
        if (trimmed == ORIGINAL_REGION_CONFLICT) return trimmed
        return AppleMetadataResolutionEngine.ORIGINAL_CACHE_LANGUAGES.firstOrNull { it == trimmed }
    }

    private fun mergeEvidenceIntoMemory(loaded: Map<String, String>) {
        synchronized(evidenceLock) {
            loaded.forEach { (key, value) ->
                evidenceCache[key] = OriginalRegionalEvidence.merge(evidenceCache[key], value)
            }
            trimEvidenceMemoryLocked()
        }
    }

    private fun trimEvidenceMemoryLocked() {
        while (evidenceCache.size > MAX_ENTRIES) {
            val iterator = evidenceCache.entries.iterator()
            iterator.next()
            iterator.remove()
        }
    }

    private fun mergeAccountLookupNegativeIntoMemory(ids: Collection<String>) {
        synchronized(accountLookupNegativeLock) {
            ids.forEach { rawId ->
                val id = rawId.trim()
                if (id.isNotEmpty()) {
                    accountLookupNegative.remove(id)
                    accountLookupNegative[id] = Unit
                }
            }
            while (accountLookupNegative.size > MAX_ENTRIES) {
                val iterator = accountLookupNegative.entries.iterator()
                iterator.next()
                iterator.remove()
            }
        }
    }

    private fun readEvidence(): Map<String, String> {
        val entries = linkedMapOf<String, String>()
        helper.readableDatabase.query(
            EVIDENCE_TABLE_NAME,
            arrayOf(COLUMN_EVIDENCE_KEY, COLUMN_EVIDENCE),
            null,
            null,
            null,
            null,
            "$COLUMN_UPDATED_AT DESC",
            MAX_ENTRIES.toString(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val key = cursor.stringColumn(COLUMN_EVIDENCE_KEY).trim()
                val value = canonicalRegionalEvidence(cursor.stringColumn(COLUMN_EVIDENCE)) ?: continue
                if (key.isNotEmpty()) entries[key] = value
            }
        }
        return entries
    }

    private fun readEvidenceValue(db: SQLiteDatabase, key: String): String? =
        db.query(
            EVIDENCE_TABLE_NAME,
            arrayOf(COLUMN_EVIDENCE),
            "$COLUMN_EVIDENCE_KEY = ?",
            arrayOf(key),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                canonicalRegionalEvidence(cursor.getString(0).orEmpty())
            } else {
                null
            }
        }

    private fun writeEvidence(entries: Map<String, String>) {
        val db = helper.writableDatabase
        val resolved = LinkedHashMap<String, String>()
        db.beginTransaction()
        try {
            entries.forEach { (key, incoming) ->
                val existing = readEvidenceValue(db, key)
                val merged = OriginalRegionalEvidence.merge(existing, incoming)
                if (merged != existing) {
                    db.insertWithOnConflict(
                        EVIDENCE_TABLE_NAME,
                        null,
                        ContentValues().apply {
                            put(COLUMN_EVIDENCE_KEY, key)
                            put(COLUMN_EVIDENCE, merged)
                            put(COLUMN_UPDATED_AT, System.currentTimeMillis())
                        },
                        SQLiteDatabase.CONFLICT_REPLACE,
                    )
                }
                if (merged != incoming) resolved[key] = merged
            }
            trimTable(db, EVIDENCE_TABLE_NAME, COLUMN_EVIDENCE_KEY)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (resolved.isNotEmpty()) {
            synchronized(evidenceLock) {
                resolved.forEach { (key, value) ->
                    evidenceCache[key] = OriginalRegionalEvidence.merge(evidenceCache[key], value)
                }
                trimEvidenceMemoryLocked()
            }
        }
    }

    private fun readAccountLookupNegatives(catalogIds: List<String>): Set<String> {
        val found = linkedSetOf<String>()
        catalogIds.chunked(500).forEach { batch ->
            val placeholders = batch.joinToString(",") { "?" }
            helper.readableDatabase.query(
                ACCOUNT_LOOKUP_NEGATIVE_TABLE_NAME,
                arrayOf(COLUMN_CATALOG_ID),
                "$COLUMN_CATALOG_ID IN ($placeholders)",
                batch.toTypedArray(),
                null,
                null,
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.stringColumn(COLUMN_CATALOG_ID).trim()
                    if (id.isNotEmpty()) found += id
                }
            }
        }
        return found
    }

    private fun readAccountLookupNegativeIds(): List<String> {
        val ids = ArrayList<String>()
        helper.readableDatabase.query(
            ACCOUNT_LOOKUP_NEGATIVE_TABLE_NAME,
            arrayOf(COLUMN_CATALOG_ID),
            null,
            null,
            null,
            null,
            "$COLUMN_UPDATED_AT DESC",
            MAX_ENTRIES.toString(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.stringColumn(COLUMN_CATALOG_ID).trim()
                if (id.isNotEmpty()) ids += id
            }
        }
        return ids
    }

    private fun writeAccountLookupNegatives(catalogIds: List<String>) {
        val db = helper.writableDatabase
        val updatedAt = System.currentTimeMillis()
        db.beginTransaction()
        try {
            catalogIds.forEach { catalogId ->
                db.insertWithOnConflict(
                    ACCOUNT_LOOKUP_NEGATIVE_TABLE_NAME,
                    null,
                    ContentValues().apply {
                        put(COLUMN_CATALOG_ID, catalogId)
                        put(COLUMN_UPDATED_AT, updatedAt)
                    },
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }
            trimTable(db, ACCOUNT_LOOKUP_NEGATIVE_TABLE_NAME, COLUMN_CATALOG_ID)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun trimTable(db: SQLiteDatabase, table: String, keyColumn: String) {
        val overflow = countRows(db, table) - MAX_ENTRIES
        if (overflow > 0) {
            db.execSQL(
                "DELETE FROM $table WHERE $keyColumn IN " +
                    "(SELECT $keyColumn FROM $table ORDER BY $COLUMN_UPDATED_AT ASC LIMIT $overflow)"
            )
        }
    }

    private fun Cursor.toAlias() = AppleInternalCatalogResolver.Alias(
        title = stringColumn(COLUMN_TITLE),
        artist = stringColumn(COLUMN_ARTIST),
        album = stringColumn(COLUMN_ALBUM),
        language = stringColumn(COLUMN_LANGUAGE),
    )

    private fun Cursor.stringColumn(name: String): String =
        getString(getColumnIndexOrThrow(name)).orEmpty()

    private class DatabaseHelper(
        context: Context,
        databaseName: String,
    ) : SQLiteOpenHelper(context, databaseName, null, DATABASE_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            createMetadataTable(db)
            createAuxiliaryTables(db)
        }

        private fun createMetadataTable(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE $TABLE_NAME (
                    $COLUMN_KEY TEXT PRIMARY KEY,
                    $COLUMN_TITLE TEXT NOT NULL,
                    $COLUMN_ARTIST TEXT NOT NULL,
                    $COLUMN_ALBUM TEXT NOT NULL,
                    $COLUMN_LANGUAGE TEXT NOT NULL,
                    $COLUMN_UPDATED_AT INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_hle_apple_original_metadata_updated " +
                    "ON $TABLE_NAME($COLUMN_UPDATED_AT)"
            )
        }

        override fun onOpen(db: SQLiteDatabase) {
            super.onOpen(db)
            createAuxiliaryTables(db)
        }

        private fun createAuxiliaryTables(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $EVIDENCE_TABLE_NAME (
                    $COLUMN_EVIDENCE_KEY TEXT PRIMARY KEY,
                    $COLUMN_EVIDENCE TEXT NOT NULL,
                    $COLUMN_UPDATED_AT INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $ACCOUNT_LOOKUP_NEGATIVE_TABLE_NAME (
                    $COLUMN_CATALOG_ID TEXT PRIMARY KEY,
                    $COLUMN_UPDATED_AT INTEGER NOT NULL
                )
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                // V1 conflated unknown ISRC prefixes and contradictory evidence. Relearn only those rows.
                createAuxiliaryTables(db)
                db.delete(EVIDENCE_TABLE_NAME, "$COLUMN_EVIDENCE = ?", arrayOf(ORIGINAL_REGION_CONFLICT))
            }
        }
    }

    internal companion object {
        const val MAX_ENTRIES = 20_000
        private const val MAX_ARTIST_REGION_ENTRIES = 5_000
        private const val DEFAULT_DATABASE_NAME =
            "hyperlyricsenhanced_apple_original_metadata_original_hyper_v1.db"
        private const val DATABASE_VERSION = 2
        private const val TABLE_NAME = "original_metadata"
        private const val COLUMN_KEY = "cache_key"
        private const val COLUMN_TITLE = "title"
        private const val COLUMN_ARTIST = "artist"
        private const val COLUMN_ALBUM = "album"
        private const val COLUMN_LANGUAGE = "language"
        private const val COLUMN_UPDATED_AT = "updated_at"
        private const val EVIDENCE_TABLE_NAME = "original_region_evidence"
        private const val COLUMN_EVIDENCE_KEY = "evidence_key"
        private const val COLUMN_EVIDENCE = "evidence"
        private const val ACCOUNT_LOOKUP_NEGATIVE_TABLE_NAME = "original_account_lookup_negative"
        private const val COLUMN_CATALOG_ID = "catalog_id"
        private const val DEFAULT_ARTIST_REGION_PREFERENCES =
            "hyperlyricsenhanced_apple_original_artist_regions_original_hyper_v1"
        private const val ARTIST_REGION_VALUE_SEPARATOR = "|"

        internal fun currentDatabaseVersionForTest(): Int = DATABASE_VERSION

        internal fun currentDatabaseNameForTest(): String = DEFAULT_DATABASE_NAME

        internal fun currentArtistRegionPreferencesNameForTest(): String =
            DEFAULT_ARTIST_REGION_PREFERENCES

        private val COLUMNS = arrayOf(
            COLUMN_TITLE,
            COLUMN_ARTIST,
            COLUMN_ALBUM,
            COLUMN_LANGUAGE,
        )
        private val WARM_COLUMNS = arrayOf(COLUMN_KEY, *COLUMNS)

        private fun countRows(db: SQLiteDatabase): Int =
            db.rawQuery("SELECT COUNT(*) FROM $TABLE_NAME", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else 0
            }

        private fun countRows(db: SQLiteDatabase, table: String): Int =
            db.rawQuery("SELECT COUNT(*) FROM $table", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else 0
            }
    }

    data class CacheHit(
        val key: String,
        val alias: AppleInternalCatalogResolver.Alias,
    )
}
