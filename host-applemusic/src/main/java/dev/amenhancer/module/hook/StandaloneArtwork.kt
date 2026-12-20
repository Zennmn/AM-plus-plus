package dev.amenhancer.module.hook

import android.os.SystemClock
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

private val artworkDimensions = Regex("(?<=/)[0-9]+x[0-9]+(?=[a-zA-Z.-])")

internal fun sizedArtwork(url: String, pixels: Int): String {
    if (!url.startsWith("https://") && !url.startsWith("http://")) return url
    val path = url.substringBefore('?')
    val size = pixels.toString()
    return artworkDimensions.replace(path, "${size}x$size")
        .replace("{w}", size).replace("{h}", size).replace("{c}", "bb") + url.substring(path.length)
}

/** Only the local wait belongs to us. Never cancel a host Future or recycle borrowed pixels. */
internal class ArtworkRequest<T : Any>(private val edge: (T) -> Int) {
    private var job: Job? = null
    private var target = 0
    private var retryAt = 0L
    private var best: T? = null
    val pending get() = job?.isActive == true && cover == null
    val cover get() = best?.takeIf { edge(it) > 2 }

    fun offer(image: T) {
        if (edge(image) > (cover?.let(edge) ?: 2)) best = image
    }

    fun detach() { job?.cancel(); job = null }

    fun load(scope: CoroutineScope, pixels: Int, fetch: suspend () -> T?, changed: () -> Unit,
             failed: (Throwable) -> Unit, clock: () -> Long = SystemClock::uptimeMillis) {
        if ((cover?.let(edge) ?: 0) >= pixels) return
        if (target >= pixels && (job?.isActive == true || clock() < retryAt)) return
        detach()
        target = pixels
        job = scope.launch {
            val image = runCatching { fetch() }.onFailure { ensureActive(); failed(it) }.getOrNull()
            ensureActive()
            if (image != null) offer(image)
            // A successful request may have hit the source's native resolution.
            retryAt = clock() + if (image != null && edge(image) > 2) 60_000L else 5_000L
            changed()
        }
    }
}

/** Called on the session dispatcher. Shared decodes outlive individual lazy rows. */
internal class QueueArtworkCache<T : Any>(
    private val scope: CoroutineScope,
    private val bytes: (T) -> Int,
    private val limit: Int = 8 * 1024 * 1024,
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
        val pending = uris.asSequence().distinct().filter { uri ->
            val key = Key(uri, pixels)
            !cache.containsKey(key) && (failures[key] ?: 0L) <= now
        }.toList()
        if (pending.isEmpty()) return
        preloading = scope.launch {
            for (uri in pending) launch { load(uri, pixels) { fetch(uri) } }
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
