package dev.amenhancer.module.hook

import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal const val QueueArtworkPixels = 144
internal const val ArtworkDiskCacheLimitBytes = 48L * 1024L * 1024L

private val artworkDimensions = Regex("(?<=/)[0-9]+x[0-9]+(?=[a-zA-Z.-])")

internal fun sizedArtwork(url: String, pixels: Int): String {
    if (!url.startsWith("https://") && !url.startsWith("http://")) return url
    val path = url.substringBefore('?')
    val size = pixels.toString()
    return artworkDimensions.replace(path, "${size}x$size")
        .replace("{w}", size).replace("{h}", size).replace("{c}", "bb") + url.substring(path.length)
}

internal fun artworkEdge(width: Int, height: Int, isVideo: Boolean = false): Int {
    val short = minOf(width, height)
    return if (isVideo || short <= 2) short else maxOf(width, height)
}

/** Only the local wait belongs to us. Never cancel a host Future or recycle borrowed pixels. */
internal class ArtworkRequest<T : Any>(private val edge: (T) -> Int) {
    private var job: Job? = null
    private var target = 0
    private var retryAt = 0L
    private var best: T? = null
    private var preview: T? = null
    val pending get() = job?.isActive == true && cover == null
    val loading get() = job?.isActive == true
    private val decoded get() = best?.takeIf { edge(it) > 2 }
    val cover get(): T? {
        val native = preview?.takeIf { edge(it) > 2 } ?: return decoded
        return decoded?.takeIf { edge(it) >= minOf(target, edge(native)) } ?: native
    }

    // A native square can already fill the viewport while hiding the album's actual aspect.
    fun offerPreview(image: T) {
        if (edge(image) > (preview?.let(edge) ?: 2)) preview = image
    }

    fun offer(image: T) {
        if (edge(image) > (decoded?.let(edge) ?: 2)) best = image
    }

    fun offerCached(image: T, pixels: Int, clock: () -> Long = SystemClock::uptimeMillis) {
        offer(image)
        if (pixels > target) target = pixels
        retryAt = clock() + 60_000L
    }

    fun detach() { job?.cancel(); job = null }

    fun load(scope: CoroutineScope, pixels: Int, fetch: suspend () -> T?, changed: () -> Unit,
             failed: (Throwable) -> Unit, clock: () -> Long = SystemClock::uptimeMillis) {
        if ((decoded?.let(edge) ?: 0) >= pixels) return
        if (target >= pixels && (job?.isActive == true || clock() < retryAt)) return
        detach()
        target = pixels
        val launched = scope.launch(start = CoroutineStart.LAZY) {
            val image = runCatching { fetch() }.onFailure { ensureActive(); failed(it) }.getOrNull()
            ensureActive()
            if (image != null) offer(image)
            // A successful request may have hit the source's native resolution.
            retryAt = clock() + if (image != null && edge(image) > 2) 60_000L else 5_000L
            if (job === coroutineContext[Job]) job = null
            changed()
        }
        job = launched
        launched.start()
    }
}

/** Bounded HD cache for adjacent tracks (previous / current / next). Never recycles borrowed pixels. */
internal class FullArtworkPrefetch<T : Any>(
    private val scope: CoroutineScope,
    private val edge: (T) -> Int,
    private val maxEntries: Int = 3,
    private val clock: () -> Long = SystemClock::uptimeMillis,
) {
    private data class Key(val uri: String, val pixels: Int)
    private val cache = LinkedHashMap<Key, T>(maxEntries + 1, .75f, true)
    private val failures = LinkedHashMap<Key, Long>()
    private var inFlightKey: Key? = null
    private var inFlight: Deferred<T?>? = null
    private var closed = false

    private fun key(url: String, pixels: Int) = Key(sizedArtwork(url, pixels), pixels)

    fun peek(url: String, pixels: Int): T? = cache[key(url, pixels)]

    fun remember(url: String, pixels: Int, image: T) {
        if (closed || edge(image) <= 2) return
        val k = key(url, pixels)
        val existing = cache[k]
        if (existing != null && edge(existing) >= edge(image)) return
        failures.remove(k)
        cache[k] = image
        while (cache.size > maxEntries) cache.remove(cache.keys.first())
    }

    fun takeInFlight(url: String, pixels: Int): Deferred<T?>? {
        val k = key(url, pixels)
        if (inFlightKey != k) return null
        val job = inFlight?.takeIf { it.isActive } ?: return null
        inFlightKey = null
        inFlight = null
        return job
    }

    fun cancelPrefetch() {
        inFlight?.cancel()
        inFlight = null
        inFlightKey = null
    }

    fun prefetch(url: String, pixels: Int, fetch: suspend () -> T?, failed: (Throwable) -> Unit) {
        if (closed) return
        val k = key(url, pixels)
        if (cache.containsKey(k)) {
            if (inFlightKey != k) cancelPrefetch()
            return
        }
        if (inFlightKey == k && inFlight?.isActive == true) return
        if ((failures[k] ?: 0L) > clock()) {
            cancelPrefetch()
            return
        }
        cancelPrefetch()
        inFlightKey = k
        val deferred = scope.async(start = CoroutineStart.LAZY) {
            val image = runCatching { fetch() }.onFailure { ensureActive(); failed(it) }.getOrNull()
            ensureActive()
            if (image != null && edge(image) > 2) {
                remember(url, pixels, image)
            } else {
                failures[k] = clock() + 5_000L
                if (failures.size > 32) failures.remove(failures.keys.first())
            }
            image
        }
        inFlight = deferred
        deferred.invokeOnCompletion {
            if (inFlight === deferred) {
                inFlight = null
                inFlightKey = null
            }
        }
        deferred.start()
    }

    fun clear() {
        cancelPrefetch()
        cache.clear()
        failures.clear()
    }

    fun close() {
        closed = true
        clear()
    }
}

/** Called on the session dispatcher. Shared decodes outlive individual lazy rows. */
internal class QueueArtworkCache<T : Any>(
    private val scope: CoroutineScope,
    private val bytes: (T) -> Int,
    private val limit: Int = 16 * 1024 * 1024,
    private val clock: () -> Long = SystemClock::uptimeMillis,
) {
    private data class Key(val uri: String, val pixels: Int)
    private val cache = LinkedHashMap<Key, T>(16, .75f, true)
    private val failures = LinkedHashMap<Key, Long>()
    private class Request<T>(val result: Deferred<T?>, var readers: Int = 0)
    private val requests = mutableMapOf<Key, Request<T>>()
    private val permits = Semaphore(3)
    private var used = 0
    private var closed = false
    private var preloading: Job? = null

    fun peek(uri: String, pixels: Int): T? = cache[Key(uri, pixels)]

    fun cancelPreload() {
        preloading?.cancel()
        preloading = null
    }

    fun preload(uris: Collection<String>, pixels: Int, fetch: suspend (String) -> T?) {
        cancelPreload()
        if (closed || uris.isEmpty()) return
        val now = clock()
        val ordered = uris.asSequence().distinct().toList()
        // Keep current queue entries hottest so tail preloading never evicts the top of the list.
        ordered.asReversed().forEach { cache[Key(it, pixels)] }
        val pending = ordered.filter { uri ->
            val key = Key(uri, pixels)
            !cache.containsKey(key) && (failures[key] ?: 0L) <= now
        }
        if (pending.isEmpty()) return
        preloading = scope.launch {
            for (uri in pending) {
                if (cache.isNotEmpty() && used + (used / cache.size) > limit) break
                load(uri, pixels) { fetch(uri) }
            }
        }
    }

    suspend fun load(uri: String, pixels: Int, fetch: suspend () -> T?): T? {
        if (closed) return null
        val key = Key(uri, pixels)
        cache[key]?.let { return it }
        if ((failures[key] ?: 0) > clock()) return null
        val request = requests.getOrPut(key) {
            Request(scope.async(start = CoroutineStart.LAZY) {
                try {
                    val image = permits.withPermit {
                        // A fast fling can dispose every interested row while this key is waiting.
                        if (requests[key]?.readers == 0) return@async null
                        fetch()
                    }
                    ensureActive()
                    if (image == null) {
                        failures[key] = clock() + 5000L
                        if (failures.size > 128) failures.remove(failures.keys.first())
                    } else {
                        failures.remove(key)
                        val size = bytes(image)
                        if (size <= limit) {
                            while (used + size > limit) used -= bytes(cache.remove(cache.keys.first())!!)
                            cache[key] = image
                            used += size
                        }
                    }
                    image
                } finally { requests.remove(key) }
            })
        }
        request.readers++
        return try { request.result.await() } finally { request.readers-- }
    }

    fun close() {
        closed = true
        cancelPreload()
        requests.values.toList().forEach { it.result.cancel() }
        requests.clear()
        cache.clear()
        failures.clear()
        used = 0
    }
}

/** Bounded LRU disk cache in host cacheDir for HTTP(S) covers. Atomic temp-file writes prevent partial reads. */
internal class ArtworkDiskCache<T : Any>(
    private val dir: File,
    private val limit: Long = ArtworkDiskCacheLimitBytes,
    private val read: (File) -> T?,
    private val write: (T, OutputStream, Int) -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val trimLock = Any()
    private val scanned = AtomicBoolean(false)
    private val approxBytes = AtomicLong(0L)

    fun get(url: String, pixels: Int): T? {
        if (!isHttpUrl(url)) return null
        val file = File(dir, "${cacheKey(url, pixels)}.webp")
        if (!file.isFile) return null
        val decoded = try { read(file) } catch (_: Exception) { null }
        if (decoded == null) {
            val size = file.length()
            if (file.delete() && scanned.get()) approxBytes.addAndGet(-size)
            return null
        }
        val now = clock()
        if (now - file.lastModified() >= 60_000L) file.setLastModified(now)
        return decoded
    }

    fun put(url: String, pixels: Int, value: T) {
        if (!isHttpUrl(url) || Thread.currentThread().isInterrupted) return
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) return
        val key = cacheKey(url, pixels)
        val target = File(dir, "$key.webp")
        val temp = File(dir, "$key.${Thread.currentThread().id}.${System.nanoTime()}.tmp")
        val quality = if (pixels <= QueueArtworkPixels) 82 else 90
        var committed = false
        try {
            val ok = FileOutputStream(temp).use { out -> write(value, out, quality) }
            if (!ok) return
            val written = temp.length()
            if (written <= 0L || written > limit) return
            val replaced = if (target.isFile) target.length() else 0L
            committed = temp.renameTo(target) || (target.delete() && temp.renameTo(target))
            if (committed) {
                target.setLastModified(clock())
                if (scanned.get()) {
                    val total = approxBytes.addAndGet(written - replaced)
                    if (total > limit) trim()
                } else {
                    trim()
                }
            }
        } catch (_: Exception) {
            // Disk cache is opportunistic; caller already holds the decoded image.
        } finally {
            if (!committed) temp.delete()
        }
    }

    private fun trim(): Unit = synchronized(trimLock) {
        val now = clock()
        val files = dir.listFiles() ?: return
        val entries = ArrayList<File>(files.size)
        var total = 0L
        for (file in files) {
            if (!file.isFile) continue
            if (file.name.endsWith(".tmp")) {
                if (now - file.lastModified() > 300_000L) file.delete()
                continue
            }
            if (!file.name.endsWith(".webp")) continue
            entries += file
            total += file.length()
        }
        if (total > limit) {
            val targetBytes = limit * 7L / 8L
            entries.sortBy { it.lastModified() }
            for (file in entries) {
                if (total <= targetBytes) break
                val size = file.length()
                if (file.delete()) total -= size
            }
        }
        approxBytes.set(total)
        scanned.set(true)
    }

    private fun isHttpUrl(url: String) = url.startsWith("https://") || url.startsWith("http://")

    private fun cacheKey(url: String, pixels: Int): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$pixels|$url".toByteArray())
        val chars = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            chars[i * 2] = HexChars[v ushr 4]
            chars[i * 2 + 1] = HexChars[v and 0x0F]
        }
        return String(chars)
    }

    private companion object {
        val HexChars = "0123456789abcdef".toCharArray()
    }
}
