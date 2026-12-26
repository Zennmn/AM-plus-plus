package dev.amenhancer.module.hook

import dev.amautomix.automix.bridge.AppleAudioAnalysis
import dev.amautomix.automix.bridge.AppleFlexEvent
import dev.amautomix.automix.bridge.AppleVocalRegion
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import org.json.JSONArray
import org.json.JSONObject

internal data class AmpApiHttpResponse(
    val statusCode: Int,
    val body: String?,
)

internal fun interface AmpApiHttpClient {
    fun get(url: String, headers: Map<String, String>): AmpApiHttpResponse?
}

/**
 * Fetches Apple Music's public catalog `audio-analysis?extend=loudnessCurve` and optional
 * `flexml-analysis` endpoints from `amp-api.music.apple.com` and parses them into
 * [AppleAudioAnalysis].
 */
internal class AppleMusicAutoMixAnalysisClient(
    private val tokenProvider: AppleMusicDeveloperTokenProvider,
    private val storefrontProvider: AppleMusicStorefrontProvider,
    private val httpClient: AmpApiHttpClient = AmpApiHttpClient(::defaultAmpApiGet),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val missBackoffMs: Long = DEFAULT_MISS_BACKOFF_MS,
    private val logger: (String) -> Unit = ::safeLog,
) {
    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, AppleAudioAnalysis>(maxCacheEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AppleAudioAnalysis>?): Boolean =
            size > maxCacheEntries
    }
    private val missBackoffUntilMs = object : LinkedHashMap<String, Long>(maxCacheEntries, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > maxCacheEntries
    }

    fun cached(catalogId: String): AppleAudioAnalysis? {
        val id = catalogId.trim()
        if (!isCatalogSongId(id)) return null
        return synchronized(cacheLock) { cache[id] }
    }

    /**
     * Resolves cloud analysis for [catalogId]:
     * 1. Returns cached online analysis immediately when present.
     * 2. During short miss backoff, skips network calls and delegates to [hostFallback].
     * 3. Fetches `audio-analysis` (with one 401 token refresh retry) and optional `flexml-analysis`.
     * 4. On failure, records short miss backoff and returns [hostFallback] without polluting the online cache.
     */
    fun fetch(
        catalogId: String,
        hostFallback: (() -> AppleAudioAnalysis?)? = null,
    ): AppleAudioAnalysis? {
        val id = catalogId.trim()
        if (!isCatalogSongId(id)) return null

        val inBackoff = synchronized(cacheLock) {
            cache[id]?.let { return it }
            val until = missBackoffUntilMs[id]
            if (until != null) {
                if (clockMs() < until) true
                else {
                    missBackoffUntilMs.remove(id)
                    false
                }
            } else {
                false
            }
        }
        if (inBackoff) return hostFallback?.invoke()

        val online = fetchOnline(id)
        if (online != null) {
            synchronized(cacheLock) {
                missBackoffUntilMs.remove(id)
                cache[id] = online
            }
            return online
        }

        synchronized(cacheLock) {
            missBackoffUntilMs[id] = clockMs() + missBackoffMs
        }
        return hostFallback?.invoke()
    }

    private fun fetchOnline(catalogId: String): AppleAudioAnalysis? {
        val storefront = storefrontProvider.storefront()
        var token = tokenProvider.token()
        if (token == null) {
            logger("$LOG_PREFIX Developer token unavailable for catalogId=$catalogId")
            return null
        }

        val audioUrl = "$AMP_API_ORIGIN/v1/catalog/$storefront/songs/$catalogId/audio-analysis?extend=loudnessCurve"
        var audioResponse = request(audioUrl, token)
        if (audioResponse?.statusCode == HttpURLConnection.HTTP_UNAUTHORIZED) {
            logger("$LOG_PREFIX amp-api audio-analysis returned 401 for catalogId=$catalogId; refreshing token")
            tokenProvider.invalidate(token)
            val refreshed = tokenProvider.token()
            if (refreshed != null) {
                token = refreshed
                audioResponse = request(audioUrl, token)
            }
        }

        if (audioResponse == null) {
            logger("$LOG_PREFIX amp-api audio-analysis network failure for catalogId=$catalogId")
            return null
        }
        if (audioResponse.statusCode !in 200..299 || audioResponse.body.isNullOrBlank()) {
            logger("$LOG_PREFIX amp-api audio-analysis failed for catalogId=$catalogId status=${audioResponse.statusCode}")
            return null
        }

        val audioJson = parseJsonObject(audioResponse.body) ?: run {
            logger("$LOG_PREFIX amp-api audio-analysis returned malformed JSON for catalogId=$catalogId")
            return null
        }
        val base = parseAudioAnalysis(audioJson) ?: run {
            logger("$LOG_PREFIX amp-api audio-analysis missing required beats/bpm for catalogId=$catalogId")
            return null
        }

        val flexUrl = "$AMP_API_ORIGIN/v1/catalog/$storefront/songs/$catalogId/flexml-analysis"
        val flexResponse = request(flexUrl, token)
        if (flexResponse == null || flexResponse.statusCode !in 200..299 || flexResponse.body.isNullOrBlank()) {
            logger(
                "$LOG_PREFIX amp-api flexml-analysis unavailable for catalogId=$catalogId " +
                    "status=${flexResponse?.statusCode ?: -1}; falling back to bar grid",
            )
            return base
        }

        val flexJson = parseJsonObject(flexResponse.body)
        if (flexJson == null) {
            logger("$LOG_PREFIX amp-api flexml-analysis returned malformed JSON for catalogId=$catalogId; falling back to bar grid")
            return base
        }
        val flexEvents = parseFlexEvents(flexJson)
        return if (flexEvents.isNotEmpty()) base.copy(flexEvents = flexEvents) else base
    }

    private fun request(url: String, token: String): AmpApiHttpResponse? =
        runCatching { httpClient.get(url, requestHeaders(token)) }
            .onFailure { error ->
                logger("$LOG_PREFIX amp-api request threw ${error.javaClass.simpleName}")
            }
            .getOrNull()

    private fun requestHeaders(token: String): Map<String, String> = mapOf(
        "Authorization" to "Bearer $token",
        "Origin" to AppleMusicDeveloperTokenProvider.APPLE_MUSIC_ORIGIN,
        "Referer" to "${AppleMusicDeveloperTokenProvider.APPLE_MUSIC_ORIGIN}/",
        "Accept" to "application/json",
        "User-Agent" to AppleMusicDeveloperTokenProvider.APPLE_MUSIC_USER_AGENT,
    )

    companion object {
        private const val LOG_PREFIX = "[AutoMix]"
        private const val AMP_API_HOST = "amp-api.music.apple.com"
        private const val AMP_API_ORIGIN = "https://amp-api.music.apple.com"
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 6_000
        private const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024
        private const val MAX_CATALOG_ID_LENGTH = 32
        internal const val DEFAULT_MAX_CACHE_ENTRIES = 64
        internal const val DEFAULT_MISS_BACKOFF_MS = 15_000L

        internal fun isCatalogSongId(value: String): Boolean =
            value.isNotEmpty() && value.length <= MAX_CATALOG_ID_LENGTH && value.all { it in '0'..'9' }

        internal fun parseAudioAnalysis(body: JSONObject): AppleAudioAnalysis? {
            val data = body.optJSONArray("data") ?: return null
            var attributes: JSONObject? = null
            for (index in 0 until data.length()) {
                val entry = data.optJSONObject(index) ?: continue
                attributes = entry.optJSONObject("attributes")
                if (attributes != null) break
            }
            if (attributes == null) return null

            val beats = attributes.optJSONObject("beats") ?: return null
            val beatTimes = beats.longArray("beatsInMilliseconds")
            if (beatTimes.isEmpty()) return null
            val bpm = attributes.optJSONObject("bpm") ?: return null
            val mainBpm = bpm.doubleNumber("main")?.takeIf { it > 0.0 } ?: return null

            val keyObject = attributes.optJSONObject("key")
            fun keyOf(section: String): String? = keyObject?.optJSONObject(section)
                ?.let { part -> listOfNotNull(part.text("tonic"), part.text("mode")).joinToString(" ") }
                ?.takeIf(String::isNotBlank)

            val loudnessObject = attributes.optJSONObject("loudness")
            val vocalRegions = ArrayList<AppleVocalRegion>()
            appendVocalRegions(attributes.optJSONArray("vocalActivity"), vocalRegions)
            appendVocalRegions(attributes.optJSONArray("vocalActivities"), vocalRegions)
            vocalRegions.sortBy(AppleVocalRegion::startMs)

            return AppleAudioAnalysis(
                bpm = mainBpm,
                bpmBeginning = bpm.doubleNumber("beginning"),
                bpmEnding = bpm.doubleNumber("ending"),
                percentDeviation = bpm.doubleNumber("percentDeviation"),
                beatsMs = beatTimes,
                barsMs = beats.longArray("barsInMilliseconds"),
                key = keyOf("main"),
                loudness = loudnessObject?.optJSONObject("main")?.doubleNumber("value"),
                energy = attributes.optJSONObject("energy")?.doubleNumber("main"),
                danceability = attributes.optJSONObject("danceability")?.doubleNumber("main"),
                acousticness = attributes.optJSONObject("acousticness")?.doubleNumber("main"),
                melodicness = attributes.optJSONObject("melodicness")?.doubleNumber("main"),
                valence = attributes.optJSONObject("valence")?.doubleNumber("main"),
                keyBeginning = keyOf("beginning"),
                keyEnding = keyOf("ending"),
                loudnessBeginning = loudnessObject?.optJSONObject("beginning")?.doubleNumber("value"),
                loudnessEnding = loudnessObject?.optJSONObject("ending")?.doubleNumber("value"),
                vocalActivity = vocalRegions,
                loudnessCurve = attributes.optJSONObject("loudnessCurve")?.doubleList("value").orEmpty(),
            )
        }

        internal fun parseFlexEvents(body: JSONObject): List<AppleFlexEvent> {
            val data = body.optJSONArray("data") ?: return emptyList()
            var resource: JSONObject? = null
            for (index in 0 until data.length()) {
                val entry = data.optJSONObject(index) ?: continue
                if (entry.text("type") == "flexml-analysis") {
                    resource = entry
                    break
                }
            }
            val video = resource?.optJSONObject("attributes")?.optJSONObject("videoEvents") ?: return emptyList()
            val times = video.optJSONArray("timeInSeconds") ?: return emptyList()
            val scores = video.optJSONArray("score") ?: return emptyList()
            val count = minOf(times.length(), scores.length())
            val result = ArrayList<AppleFlexEvent>(count)
            for (index in 0 until count) {
                val timeRaw = times.opt(index) as? Number ?: continue
                val scoreRaw = scores.opt(index) as? Number ?: continue
                val time = timeRaw.toDouble()
                val score = scoreRaw.toLong()
                if (!time.isFinite() || score < 200L || score >= 900L || (score / 100L) % 2L != 0L) continue
                val scale = ((score / 100L - 2L) / 2L).toInt()
                val amplitude = (score % 100L) / 100.0
                result.add(AppleFlexEvent(time, scale, amplitude))
            }
            return result
        }

        private fun appendVocalRegions(array: JSONArray?, destination: MutableList<AppleVocalRegion>) {
            if (array == null) return
            for (index in 0 until array.length()) {
                val row = array.optJSONObject(index) ?: continue
                val start = row.wholeNumber("startInMilliseconds") ?: continue
                val end = row.wholeNumber("endInMilliseconds") ?: continue
                destination.add(AppleVocalRegion(start, end, row.text("strength")))
            }
        }

        private fun parseJsonObject(text: String): JSONObject? =
            runCatching { JSONObject(text) }.getOrNull()

        private fun JSONObject.text(name: String): String? =
            (opt(name) as? String)?.takeIf(String::isNotEmpty)

        private fun JSONObject.doubleNumber(name: String): Double? {
            val value = (opt(name) as? Number)?.toDouble() ?: return null
            return value.takeIf(Double::isFinite)
        }

        private fun JSONObject.wholeNumber(name: String): Long? {
            val raw = opt(name) as? Number ?: return null
            if (!raw.toDouble().isFinite()) return null
            return raw.toLong()
        }

        private fun JSONObject.longArray(name: String): LongArray {
            val array = optJSONArray(name) ?: return LongArray(0)
            val result = ArrayList<Long>(array.length())
            for (index in 0 until array.length()) {
                val raw = array.opt(index) as? Number ?: continue
                if (raw.toDouble().isFinite()) result.add(raw.toLong())
            }
            return result.toLongArray()
        }

        private fun JSONObject.doubleList(name: String): List<Double> {
            val array = optJSONArray(name) ?: return emptyList()
            val result = ArrayList<Double>(array.length())
            for (index in 0 until array.length()) {
                val raw = array.opt(index) as? Number ?: continue
                val value = raw.toDouble()
                if (value.isFinite()) result.add(value)
            }
            return result
        }

        private fun safeLog(message: String) {
            try {
                ModernXposedRuntime.log(message)
            } catch (_: Throwable) {
            }
        }

        private fun defaultAmpApiGet(url: String, headers: Map<String, String>): AmpApiHttpResponse? {
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            if (uri.scheme != "https" || uri.host != AMP_API_HOST) {
                safeLog("$LOG_PREFIX Rejected non-amp-api URL")
                return null
            }
            val connection = (uri.toURL().openConnection() as HttpURLConnection)
            return try {
                connection.requestMethod = "GET"
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                connection.instanceFollowRedirects = false
                headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
                val status = connection.responseCode
                if (status !in 200..299) {
                    AmpApiHttpResponse(status, body = null)
                } else {
                    val length = connection.contentLengthLong
                    if (length > MAX_RESPONSE_BYTES) {
                        safeLog("$LOG_PREFIX amp-api response exceeded size limit")
                        return null
                    }
                    val bytes = readBounded(connection, MAX_RESPONSE_BYTES) ?: run {
                        safeLog("$LOG_PREFIX amp-api response exceeded size limit")
                        return null
                    }
                    AmpApiHttpResponse(status, bytes.toString(Charsets.UTF_8))
                }
            } finally {
                connection.disconnect()
            }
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
