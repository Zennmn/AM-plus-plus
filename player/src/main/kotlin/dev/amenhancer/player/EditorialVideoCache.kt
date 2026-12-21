package dev.amenhancer.player

import android.content.Context
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File

/** Shared across all standalone sessions. Open the index on Media3's first data source request. */
@OptIn(UnstableApi::class)
internal object EditorialVideoCache {
    private var shared: DataSource.Factory? = null

    @Synchronized
    fun factory(context: Context): DataSource.Factory =
        shared ?: open(context.applicationContext).also { shared = it }

    private fun open(app: Context): DataSource.Factory {
        val upstream = DefaultDataSource.Factory(app)
        var cache: SimpleCache? = null
        return try {
            val dir = File(checkNotNull(app.cacheDir), "am_plus_editorial_video")
            cache = SimpleCache(dir, LeastRecentlyUsedCacheEvictor(64L * 1024 * 1024), StandaloneDatabaseProvider(app))
            cache.checkInitialization()
            CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(upstream)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        } catch (error: Exception) {
            runCatching { cache?.release() }.onFailure(error::addSuppressed)
            Log.w("EditorialArtwork", "Editorial video cache unavailable, using upstream", error)
            upstream
        }
    }
}
