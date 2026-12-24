package io.github.proify.lyricon.amprovider.xposed

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** One-shot read-only in-memory view of the host library's catalog song genres. */
internal class AppleLibraryGenreIndex(
    private val databasePath: File,
    private val executor: Executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "AM++ MediaLibrary genre index").apply { isDaemon = true }
    },
) {
    @Volatile private var genres: Map<String, String> = emptyMap()
    private val requested = AtomicBoolean(false)

    fun genre(catalogSongId: String): String? = genres[catalogSongId.trim()]

    fun loadAsync(onLoaded: (Map<String, String>) -> Unit = {}) {
        if (!requested.compareAndSet(false, true)) return
        executor.execute {
            val loaded = readGenres()
            genres = loaded
            onLoaded(loaded)
        }
    }

    private fun readGenres(): Map<String, String> {
        if (!databasePath.isFile) {
            ProviderLogger.info("Apple 资料库曲风索引未找到 MediaLibrary.sqlitedb，已降级为空表")
            return emptyMap()
        }
        return try {
            val database = SQLiteDatabase.openDatabase(
                databasePath.path,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            )
            try {
                val result = HashMap<String, String>()
                database.rawQuery(
                    """
                    SELECT s.subscription_store_item_id, g.genre
                    FROM item_store AS s
                    INNER JOIN item AS i ON i.item_pid = s.item_pid
                    INNER JOIN genre AS g ON g.genre_id = i.genre_id
                    WHERE s.subscription_store_item_id > 0
                      AND g.genre IS NOT NULL
                      AND TRIM(g.genre) != ''
                    """.trimIndent(),
                    null,
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(0).takeIf { it > 0L }?.toString() ?: continue
                        val genre = cursor.getString(1)?.trim().orEmpty()
                        if (genre.isNotEmpty()) result[id] = genre
                    }
                }
                result
            } finally {
                database.close()
            }
        } catch (error: Throwable) {
            ProviderLogger.error("Apple 资料库曲风索引读取失败，已降级为空表", error)
            emptyMap()
        }
    }
}
