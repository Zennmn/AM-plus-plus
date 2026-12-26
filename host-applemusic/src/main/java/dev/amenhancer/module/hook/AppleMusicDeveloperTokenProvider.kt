package dev.amenhancer.module.hook

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.util.Base64
import org.json.JSONObject

internal data class StoredDeveloperToken(
    val token: String,
    val expiresAtMs: Long,
)

/**
 * Fetches and caches Apple Music's public web developer JWT from music.apple.com.
 *
 * All lookups synchronize on one lock so concurrent callers share a single page/bundle download.
 */
internal class AppleMusicDeveloperTokenProvider(
    private val httpGet: (url: String, maxBytes: Int) -> String? = ::defaultHttpGet,
    private val readStored: () -> StoredDeveloperToken? = { null },
    private val writeStored: (StoredDeveloperToken?) -> Unit = {},
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val logger: (String) -> Unit = ::safeLog,
) {
    private data class CachedToken(
        val value: String,
        val expiresAtMs: Long,
        val fetchedAtMs: Long,
    )

    private val lock = Any()
    private var cached: CachedToken? = null
    private var restored = false

    fun token(): String? = synchronized(lock) {
        val now = clockMs()
        usable(now)?.let { return@synchronized it }
        if (!restored) {
            restored = true
            restoreFromStore()
            usable(now)?.let { return@synchronized it }
        }
        fetch(now)
    }

    /** Clears the cached token when amp-api rejects [failedToken] with HTTP 401. */
    fun invalidate(failedToken: String?) = synchronized(lock) {
        if (failedToken == null || cached?.value == failedToken) {
            cached = null
            restored = true
            runCatching { writeStored(null) }.onFailure { error ->
                logger("$LOG_PREFIX Failed to clear stored developer token: ${error.javaClass.simpleName}")
            }.let {}
        }
    }

    private fun restoreFromStore() {
        val stored = runCatching { readStored() }.getOrNull() ?: return
        if (stored.token.length < MIN_TOKEN_LENGTH || !TOKEN_SHAPE.matches(stored.token)) return
        if (jwtIssuer(stored.token) == PLAYER_TOKEN_ISSUER) return
        cached = CachedToken(stored.token, stored.expiresAtMs, fetchedAtMs = 0L)
    }

    private fun usable(nowMs: Long): String? {
        val entry = cached ?: return null
        if (entry.expiresAtMs <= nowMs) return null
        if (entry.expiresAtMs - nowMs > REFRESH_SKEW_MS) return entry.value
        if (entry.fetchedAtMs > 0L && nowMs - entry.fetchedAtMs < MIN_REFRESH_INTERVAL_MS) return entry.value
        return null
    }

    private fun fetch(nowMs: Long): String? {
        val previous = cached
        val downloaded = runCatching { download() }
            .onFailure { error ->
                logger("$LOG_PREFIX Developer token download failed: ${error.javaClass.simpleName}")
            }
            .getOrNull()
        if (downloaded != null) {
            val fetchedAt = clockMs()
            val expiresAt = jwtExpiryMs(downloaded, fetchedAt) ?: (fetchedAt + FALLBACK_TTL_MS)
            val fresh = CachedToken(downloaded, expiresAt, fetchedAt)
            cached = fresh
            runCatching { writeStored(StoredDeveloperToken(downloaded, expiresAt)) }.onFailure { error ->
                logger("$LOG_PREFIX Failed to persist developer token: ${error.javaClass.simpleName}")
            }.let {}
            return downloaded
        }
        if (previous != null && previous.expiresAtMs > nowMs) {
            logger("$LOG_PREFIX Developer token refresh failed; reusing unexpired cached token")
            return previous.value
        }
        return null
    }

    private fun download(): String? {
        val page = httpGet("$APPLE_MUSIC_ORIGIN/", HTML_BYTE_LIMIT) ?: return null
        firstDeveloperToken(page)?.let { return it }
        val script = scriptUrl(page) ?: run {
            logger("$LOG_PREFIX Apple Music home page exposed no script bundle")
            return null
        }
        val javascript = httpGet(script, SCRIPT_BYTE_LIMIT) ?: return null
        return firstDeveloperToken(javascript) ?: run {
            logger("$LOG_PREFIX Apple Music script bundle exposed no developer token")
            null
        }
    }

    companion object {
        internal const val APPLE_MUSIC_HOST = "music.apple.com"
        internal const val APPLE_MUSIC_ORIGIN = "https://music.apple.com"
        internal const val APPLE_MUSIC_USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) " +
            "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.4 Safari/605.1.15"

        private const val LOG_PREFIX = "[AutoMix]"
        private const val STORE_FILE_NAME = "amplusplus_automix_dev_token.json"
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val MAX_REDIRECTS = 3
        private const val HTML_BYTE_LIMIT = 8 * 1024 * 1024
        private const val SCRIPT_BYTE_LIMIT = 16 * 1024 * 1024
        private const val MIN_TOKEN_LENGTH = 100
        private const val PLAYER_TOKEN_ISSUER = "AMPWebPlay"
        internal const val REFRESH_SKEW_MS = 60L * 60L * 1000L
        internal const val FALLBACK_TTL_MS = 6L * 60L * 60L * 1000L
        internal const val MAX_TTL_MS = 366L * 24L * 60L * 60L * 1000L
        internal const val MIN_REFRESH_INTERVAL_MS = 5L * 60L * 1000L

        private val SCRIPT_PATHS = listOf(
            Regex("(?:https://music\\.apple\\.com)?/assets/index-legacy[^/\"'\\s<>]*\\.js"),
            Regex("(?:https://music\\.apple\\.com)?/assets/index[^/\"'\\s<>]*\\.js"),
        )
        private val JWT = Regex("eyJ[A-Za-z0-9_-]{20,}\\.[A-Za-z0-9_-]{20,}\\.[A-Za-z0-9_-]{20,}")
        private val TOKEN_SHAPE = Regex("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")

        fun forContext(context: Context): AppleMusicDeveloperTokenProvider {
            val directory = runCatching { context.noBackupFilesDir }.getOrNull() ?: context.filesDir
            val (read, write) = fileStore(File(directory, STORE_FILE_NAME))
            return AppleMusicDeveloperTokenProvider(readStored = read, writeStored = write)
        }

        internal fun fileStore(file: File): Pair<() -> StoredDeveloperToken?, (StoredDeveloperToken?) -> Unit> {
            val read: () -> StoredDeveloperToken? = {
                if (!file.isFile) null
                else runCatching {
                    val json = JSONObject(file.readText(Charsets.UTF_8))
                    val token = (json.opt("token") as? String)?.takeIf(String::isNotEmpty) ?: return@runCatching null
                    val expiresAt = (json.opt("expiresAtMs") as? Number)?.toLong() ?: return@runCatching null
                    StoredDeveloperToken(token, expiresAt)
                }.getOrNull()
            }
            val write: (StoredDeveloperToken?) -> Unit = { stored ->
                if (stored == null) {
                    if (file.exists()) file.delete()
                } else {
                    file.parentFile?.mkdirs()
                    val payload = JSONObject()
                        .put("token", stored.token)
                        .put("expiresAtMs", stored.expiresAtMs)
                        .toString()
                    val temp = File(file.parentFile, "${file.name}.tmp")
                    temp.writeText(payload, Charsets.UTF_8)
                    if (!temp.renameTo(file)) {
                        file.writeText(payload, Charsets.UTF_8)
                        temp.delete()
                    }
                }
            }
            return read to write
        }

        internal fun firstDeveloperToken(source: String): String? =
            JWT.findAll(source)
                .map { it.value }
                .filter { it.length >= MIN_TOKEN_LENGTH && TOKEN_SHAPE.matches(it) }
                .firstOrNull { jwtIssuer(it) != PLAYER_TOKEN_ISSUER }

        internal fun scriptUrl(page: String): String? {
            val path = SCRIPT_PATHS.firstNotNullOfOrNull { it.find(page)?.value } ?: return null
            val candidate = when {
                path.startsWith("https://") -> path
                path.startsWith("/") -> APPLE_MUSIC_ORIGIN + path
                else -> "$APPLE_MUSIC_ORIGIN/$path"
            }
            return candidate.takeIf(::isAllowedAppleWebUrl)
        }

        internal fun jwtIssuer(token: String): String? =
            (jwtClaims(token)?.opt("iss") as? String)?.takeIf(String::isNotEmpty)

        internal fun jwtExpiryMs(token: String, nowMs: Long): Long? {
            val exp = (jwtClaims(token)?.opt("exp") as? Number)?.toLong() ?: return null
            val expiresAtMs = exp * 1000L
            return expiresAtMs.takeIf { it > nowMs && it < nowMs + MAX_TTL_MS }
        }

        private fun jwtClaims(token: String): JSONObject? {
            val payload = token.split('.').getOrNull(1) ?: return null
            val decoded = try {
                String(Base64.getUrlDecoder().decode(payload), Charsets.UTF_8)
            } catch (_: IllegalArgumentException) {
                return null
            }
            return runCatching { JSONObject(decoded) }.getOrNull()
        }

        private fun isAllowedAppleWebUrl(url: String): Boolean {
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            return uri.scheme == "https" && uri.host == APPLE_MUSIC_HOST
        }

        private fun safeLog(message: String) {
            try {
                ModernXposedRuntime.log(message)
            } catch (_: Throwable) {
            }
        }

        private fun defaultHttpGet(url: String, maxBytes: Int): String? {
            var current = url
            repeat(MAX_REDIRECTS + 1) {
                if (!isAllowedAppleWebUrl(current)) {
                    safeLog("$LOG_PREFIX Rejected non-Apple Music web URL")
                    return null
                }
                val connection = (URI(current).toURL().openConnection() as HttpURLConnection)
                try {
                    connection.requestMethod = "GET"
                    connection.connectTimeout = CONNECT_TIMEOUT_MS
                    connection.readTimeout = READ_TIMEOUT_MS
                    connection.instanceFollowRedirects = false
                    connection.setRequestProperty("User-Agent", APPLE_MUSIC_USER_AGENT)
                    connection.setRequestProperty(
                        "Accept",
                        "text/html,application/xhtml+xml,application/javascript;q=0.9,*/*;q=0.8",
                    )
                    connection.setRequestProperty("Accept-Language", "en-US")
                    val status = connection.responseCode
                    if (status in 300..399) {
                        val location = connection.getHeaderField("Location") ?: return null
                        current = URI(current).resolve(location).toString()
                        return@repeat
                    }
                    if (status !in 200..299) {
                        safeLog("$LOG_PREFIX Apple Music web request failed ($status)")
                        return null
                    }
                    val length = connection.contentLengthLong
                    if (length > maxBytes) {
                        safeLog("$LOG_PREFIX Apple Music web response exceeded size limit")
                        return null
                    }
                    val bytes = readBounded(connection, maxBytes) ?: run {
                        safeLog("$LOG_PREFIX Apple Music web response exceeded size limit")
                        return null
                    }
                    return bytes.toString(Charsets.UTF_8)
                } finally {
                    connection.disconnect()
                }
            }
            safeLog("$LOG_PREFIX Apple Music web request exceeded redirect limit")
            return null
        }

        private fun readBounded(connection: HttpURLConnection, maxBytes: Int): ByteArray? {
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val chunk = ByteArray(8192)
                while (true) {
                    val count = input.read(chunk)
                    if (count < 0) break
                    if (count > maxBytes - out.size()) return null
                    out.write(chunk, 0, count)
                }
            }
            return out.toByteArray()
        }
    }
}
