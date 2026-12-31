package dev.amenhancer.module.lyrics.source

import dev.amenhancer.module.lyrics.TtmlInputPolicy
import java.net.HttpURLConnection
import java.net.URL

/** Network surface used by the lyric clients; faked in unit tests. */
data class LyricHttpResponse(
    val statusCode: Int,
    val body: ByteArray?,
    val etag: String? = null,
)

enum class LyricFetchFailure { NOT_FOUND, REQUEST, INVALID }

interface LyricHttpTransport {
    fun get(url: String): String?

    fun get(url: String, referer: String): String? = get(url)

    /** Raw response bytes for callers that must verify remote size and hash. */
    fun getBytes(url: String): ByteArray? = get(url)?.toByteArray(Charsets.UTF_8)

    /** Optional response metadata used by catalog clients for conditional GET. */
    fun getResponse(url: String, ifNoneMatch: String? = null): LyricHttpResponse? =
        getBytes(url)?.let { bytes -> LyricHttpResponse(HttpURLConnection.HTTP_OK, bytes) }
}

/**
 * Minimal HTTP transport for lyric sources. Strict timeouts, a hard response
 * size cap and fail-open semantics: any network problem returns `null` and
 * the caller keeps the original lyrics. Runs on the background executor only,
 * never on the parser/I2 hook or the main thread.
 */
class HttpLyricTransport(
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES,
    private val onFailure: ((LyricFetchFailure) -> Unit)? = null,
) : LyricHttpTransport {

    override fun get(url: String): String? =
        getResponse(url)?.takeIf { it.statusCode == HttpURLConnection.HTTP_OK }
            ?.body?.toString(Charsets.UTF_8)

    override fun get(url: String, referer: String): String? =
        requestResponse(url, null, referer)?.body?.toString(Charsets.UTF_8)

    override fun getBytes(url: String): ByteArray? =
        getResponse(url)?.takeIf { it.statusCode == HttpURLConnection.HTTP_OK }?.body

    override fun getResponse(url: String, ifNoneMatch: String?): LyricHttpResponse? =
        requestResponse(url, ifNoneMatch)

    private fun requestResponse(url: String, ifNoneMatch: String?, referer: String? = null): LyricHttpResponse? = runCatching {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", "text/plain, application/json;q=0.9, */*;q=0.5")
            if (referer != null) connection.setRequestProperty("Referer", referer)
            if (!ifNoneMatch.isNullOrBlank()) {
                connection.setRequestProperty("If-None-Match", ifNoneMatch)
            }
            val status = connection.responseCode
            if (status == HttpURLConnection.HTTP_NOT_MODIFIED) {
                return@runCatching LyricHttpResponse(status, body = null, etag = connection.etag())
            }
            if (status != HttpURLConnection.HTTP_OK) {
                onFailure?.invoke(if (status == HttpURLConnection.HTTP_NOT_FOUND) LyricFetchFailure.NOT_FOUND else LyricFetchFailure.REQUEST)
                return@runCatching null
            }
            val bytes = readBounded(connection) ?: run {
                onFailure?.invoke(LyricFetchFailure.INVALID)
                return@runCatching null
            }
            LyricHttpResponse(status, bytes, connection.etag())
        } finally {
            connection.disconnect()
        }
    }.onFailure { onFailure?.invoke(LyricFetchFailure.REQUEST) }.getOrNull()

    private fun HttpURLConnection.etag(): String? = getHeaderField("ETag")?.trim()

    private fun readBounded(connection: HttpURLConnection): ByteArray? {
        val buffer = java.io.ByteArrayOutputStream()
        connection.inputStream.use { input ->
            val chunk = ByteArray(8192)
            while (true) {
                val read = input.read(chunk)
                if (read < 0) break
                if (read > maxResponseBytes - buffer.size()) return null
                buffer.write(chunk, 0, read)
            }
        }
        return buffer.toByteArray()
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
        const val DEFAULT_READ_TIMEOUT_MS = 15_000
        const val DEFAULT_MAX_RESPONSE_BYTES = TtmlInputPolicy.MAX_TTML_BYTES
        private const val USER_AGENT = "AMPlusPlus/1.2.1"
    }
}
