package dev.amenhancer.player

import android.content.Context
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File
import kotlin.concurrent.thread

/** Never wait for the disk index on the playback or UI thread. */
@OptIn(UnstableApi::class)
internal object EditorialVideoCache {
    @Volatile private var shared: DataSource.Factory? = null
    private var opening = false

    @Synchronized
    fun factory(context: Context): DataSource.Factory {
        val app = context.applicationContext
        if (!opening && shared == null) {
            opening = true
            thread(name = "EditorialCache", isDaemon = true) {
                val result = open(app)
                synchronized(this) {
                    shared = result
                    opening = false
                }
            }
        }
        val upstream = DefaultDataSource.Factory(app)
        return DataSource.Factory { SegmentSource(upstream) }
    }

    // Select per request, including master/variant playlist refreshes on a reused data source.
    private class SegmentSource(private val upstream: DataSource.Factory) : DataSource {
        private val listeners = mutableListOf<TransferListener>()
        private var source: DataSource? = null

        override fun addTransferListener(listener: TransferListener) {
            listeners += listener
            source?.addTransferListener(listener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val path = dataSpec.uri.lastPathSegment.orEmpty()
            val factory = shared?.takeIf { cacheEditorialSegment(path) } ?: upstream
            val next = factory.createDataSource()
            source = next
            listeners.forEach(next::addTransferListener)
            return next.open(dataSpec)
        }

        override fun getUri() = source?.uri
        override fun getResponseHeaders() = source?.responseHeaders.orEmpty()
        override fun read(buffer: ByteArray, offset: Int, length: Int) = checkNotNull(source).read(buffer, offset, length)
        override fun close() {
            val current = source
            source = null
            current?.close()
        }
    }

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

internal fun cacheEditorialSegment(path: String): Boolean = when (path.substringAfterLast('.', "").lowercase()) {
    "ts", "m4s", "cmfv", "m4v", "mp4" -> true
    else -> false
}
