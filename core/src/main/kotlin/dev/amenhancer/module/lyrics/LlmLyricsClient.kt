package dev.amenhancer.module.lyrics

import dev.amenhancer.module.model.LlmLyricsApiFormat
import dev.amenhancer.module.model.LlmLyricsThinkingEffort
import dev.amenhancer.module.model.LlmLyricsThinkingFormat
import dev.amenhancer.module.model.ModuleSettings
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * User-provided API endpoint. The key is optional because local
 * gateways usually run without one, and it is never handed to the cache.
 */
data class LlmLyricsConfig(
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val thinkingEnabled: Boolean = false,
    val thinkingEffort: LlmLyricsThinkingEffort = LlmLyricsThinkingEffort.DEFAULT,
    val thinkingFormat: LlmLyricsThinkingFormat = LlmLyricsThinkingFormat.NONE,
    val customHeaders: String = "",
    val apiFormat: LlmLyricsApiFormat = LlmLyricsApiFormat.OPENAI_COMPATIBLE,
) {
    /** Normalized POST target, or null when the address or Gemini model is unusable. */
    val endpoint: String? get() = when (apiFormat) {
        LlmLyricsApiFormat.OPENAI_COMPATIBLE -> LlmLyricsEndpoint.normalize(baseUrl)
        LlmLyricsApiFormat.GEMINI -> LlmLyricsEndpoint.normalizeGemini(baseUrl, model)
    }

    val normalizedModel: String get() = when (apiFormat) {
        LlmLyricsApiFormat.OPENAI_COMPATIBLE -> model.trim()
        LlmLyricsApiFormat.GEMINI -> LlmLyricsEndpoint.normalizeGeminiModel(model).orEmpty()
    }

    internal val effectiveThinkingFormat: LlmLyricsThinkingFormat
        get() = if (apiFormat == LlmLyricsApiFormat.GEMINI) LlmLyricsThinkingFormat.NONE else thinkingFormat

    /** Only the format that sends `thinking.type` uses the switch. */
    val effectiveThinkingEnabled: Boolean
        get() = effectiveThinkingFormat == LlmLyricsThinkingFormat.THINKING_TYPE && thinkingEnabled

    /** The strength sent on the wire; unsupported or inactive saved choices stay in settings. */
    val effectiveThinkingEffort: LlmLyricsThinkingEffort
        get() = thinkingEffort.takeIf {
            if (apiFormat == LlmLyricsApiFormat.GEMINI) {
                it.supportsApiFormat(apiFormat)
            } else {
                thinkingFormat.supportsEffort(it) &&
                    (thinkingFormat != LlmLyricsThinkingFormat.THINKING_TYPE || effectiveThinkingEnabled)
            }
        } ?: LlmLyricsThinkingEffort.DEFAULT

    /** Parsed once per request snapshot; invalid saved input never reaches the transport. */
    val requestHeaders: Map<String, String>? = parseCustomHeaders(customHeaders)

    val isConfigured: Boolean
        get() = endpoint != null && normalizedModel.isNotEmpty() && requestHeaders != null

    companion object {
        /** Keep request snapshots equal when only an inactive thinking setting changes. */
        fun fromSettings(settings: ModuleSettings): LlmLyricsConfig {
            val apiFormat = settings.llmLyricsApiFormat
            val config = LlmLyricsConfig(
                baseUrl = settings.llmLyricsBaseUrl,
                apiKey = settings.llmLyricsApiKey,
                model = settings.llmLyricsModel,
                thinkingEnabled = settings.llmLyricsThinkingEnabled,
                thinkingEffort = if (apiFormat == LlmLyricsApiFormat.GEMINI) {
                    settings.llmLyricsGeminiThinkingEffort
                } else {
                    settings.llmLyricsThinkingEffort
                },
                thinkingFormat = settings.llmLyricsThinkingFormat,
                customHeaders = ModuleSettings.normalizeLlmLyricsCustomHeaders(settings.llmLyricsCustomHeaders),
                apiFormat = apiFormat,
            )
            return config.copy(
                thinkingEnabled = config.effectiveThinkingEnabled,
                thinkingEffort = config.effectiveThinkingEffort,
                thinkingFormat = config.effectiveThinkingFormat,
            )
        }

        /** Header names are case-insensitive; the last custom value overrides earlier values. */
        fun parseCustomHeaders(value: String): Map<String, String>? {
            if (value.length > ModuleSettings.MAX_LLM_LYRICS_CUSTOM_HEADERS_LENGTH) return null
            val headers = linkedMapOf<String, String>()
            for (raw in value.replace("\r\n", "\n").split('\n')) {
                val line = raw.trim(' ', '\t')
                if (line.isEmpty()) continue
                val colon = line.indexOf(':')
                if (colon <= 0) return null
                val name = line.substring(0, colon).trim(' ', '\t')
                if (!HEADER_NAME.matches(name)) return null
                val normalizedName = name.lowercase(Locale.ROOT)
                if (normalizedName in TRANSPORT_HEADERS) return null
                val content = line.substring(colon + 1).trim(' ', '\t')
                if (content.any { it != '\t' && (it.code < 32 || it.code == 127 || it.code > 255) }) return null
                headers[normalizedName] = content
            }
            return headers.toMap()
        }

        private val HEADER_NAME = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
        private val TRANSPORT_HEADERS = setOf("host", "content-length", "transfer-encoding", "connection", "trailer", "upgrade", "te")
    }
}

/** Source or translated vocals for one request ID. Null main means only backing vocals are targeted. */
data class LlmLyricsLine(
    val main: String?,
    val background: Map<String, String> = emptyMap(),
)

/** Validates API addresses and fills in the selected protocol's POST path. */
object LlmLyricsEndpoint {
    private const val CHAT_COMPLETIONS_PATH = "/chat/completions"
    private const val DEFAULT_API_PATH = "/v1"
    private const val GEMINI_ACTION = ":generateContent"
    private val GEMINI_API_VERSIONS = setOf("v1", "v1beta", "v1alpha")
    private val GEMINI_MODEL_SEGMENT = Regex("[A-Za-z0-9._~-]+")

    /**
     * Accepts a bare host, a `/v1` base or a full `/chat/completions` URL and
     * returns the canonical POST target. Embedded credentials, query strings and
     * fragments are rejected. The input is parsed as a URI instead of relying on
     * lenient URL parsing, so the returned string is always the request target.
     */
    fun normalize(value: String): String? = normalize(value, geminiModel = null)

    fun normalizeGemini(value: String, model: String): String? {
        val modelSegment = normalizeGeminiModel(model) ?: return null
        return normalize(value, geminiModel = modelSegment)
    }

    internal fun normalizeGeminiModel(model: String): String? =
        model.removePrefix("models/").takeIf(::isGeminiModelSegment)

    private fun isGeminiModelSegment(segment: String): Boolean =
        GEMINI_MODEL_SEGMENT.matches(segment) && segment != "." && ".." !in segment

    private fun normalize(value: String, geminiModel: String?): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return@runCatching null
            val restrictedParts = listOf(uri.rawUserInfo, uri.rawQuery, uri.rawFragment)
            if (restrictedParts.any { if (geminiModel == null) !it.isNullOrEmpty() else it != null }) {
                return@runCatching null
            }
            val host = uri.host
            if (host.isNullOrBlank()) return@runCatching null
            val port = if (uri.port >= 0) ":${uri.port}" else ""
            val path = uri.rawPath.orEmpty().trimEnd('/')
            val endpointPath = when {
                geminiModel != null -> geminiPath(path, geminiModel) ?: return@runCatching null
                path.endsWith(CHAT_COMPLETIONS_PATH) -> path
                else -> path.ifEmpty { DEFAULT_API_PATH } + CHAT_COMPLETIONS_PATH
            }
            "$scheme://$host$port$endpointPath"
        }.getOrNull()
    }

    private fun geminiPath(path: String, modelSegment: String): String? {
        val lastSegment = path.substringAfterLast('/')
        val complete = path.endsWith(GEMINI_ACTION)
        return when {
            path.substringBeforeLast('/').endsWith("/models") -> {
                val embeddedModel = lastSegment.removeSuffix(GEMINI_ACTION)
                if (!isGeminiModelSegment(embeddedModel)) return null
                if (complete) path else "$path$GEMINI_ACTION"
            }
            complete -> path
            lastSegment == "models" -> "$path/$modelSegment$GEMINI_ACTION"
            lastSegment in GEMINI_API_VERSIONS -> "$path/models/$modelSegment$GEMINI_ACTION"
            else -> "$path/v1beta/models/$modelSegment$GEMINI_ACTION"
        }
    }
}

/**
 * REST client shared by lyric translation, transliteration and connection checks.
 *
 * Each request is one non-streaming POST with a system instruction and a
 * single user prompt. Authentication follows the configured API format. Lyrics use
 * a JSON-only answer whose line count must match the input. What the hook
 * context adds is a hard total timeout, cooperative cancellation that actually
 * drops the in-flight connection, bounded request and response bodies, and
 * fail-open semantics: any problem returns null and the caller keeps the
 * original lyrics. There is no retry, no alternate provider and no logging, so
 * the API key can never reach a cache entry or an error message.
 *
 * No cookie header is added by this client and redirects are never followed.
 * Instances are stateless and safe to share across threads.
 */
class LlmLyricsClient(
    private val userAgent: String = USER_AGENT,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
    private val maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES,
    private val onInvalidResponse: (String) -> Unit = {},
) {
    // The key is the normalized POST target and model, independent of request credentials.
    private val endpointsWithoutJsonMode = LinkedHashSet<Pair<String, String>>()

    /**
     * Translates [texts] line by line into [TARGET_LANGUAGE]. Returns one
     * translated string per input line, or null when the configuration is
     * unusable, the call failed, ran out of time, was cancelled, or the answer
     * did not cover the requested main and background IDs.
     */
    fun translate(
        config: LlmLyricsConfig,
        lines: Map<String, LlmLyricsLine>,
        title: String? = null,
        artist: String? = null,
        sourceLanguage: String? = null,
        onFailure: (String, Int?) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): Map<String, LlmLyricsLine>? {
        if (lines.isEmpty()) return emptyMap()
        val endpoint = config.endpoint ?: return null
        val model = config.normalizedModel
        if (model.isEmpty()) return null
        if (isCancelled()) return null
        if (!isWithinInputBounds(lines)) return null
        val deadline = System.nanoTime() + totalTimeoutMs * NANOS_PER_MILLI
        val response = request(
            endpoint, config, SYSTEM_PROMPT, translationPrompt(lines, title, artist, sourceLanguage),
            jsonMode = true, deadline, isCancelled, onFailure,
        ) ?: return null
        val answer = messageContent(response, config.apiFormat)?.let(::parseAnswer)
        val translations = answer?.let { parseTranslation(it, lines) }
        if (!canContinue(deadline, isCancelled, onFailure)) return null
        if (translations == null) invalidResponse(if (answer == null) "bad_json" else "invalid_translation_items", onFailure)
        return translations
    }

    /**
     * Adds one context-aware Apple transliteration track to [document].
     *
     * The supplied document holds the original body naming and word timing.
     * The whole song and any targeted repair share one transport deadline.
     * An incomplete track leaves the selected lyrics in place.
     */
    fun transliterate(
        config: LlmLyricsConfig,
        document: LlmTransliterationDocument,
        title: String? = null,
        artist: String? = null,
        cantoneseOnly: Boolean = false,
        onSkipped: () -> Unit = {},
        onFailure: (String, Int?) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): String? {
        val endpoint = config.endpoint ?: return null
        val model = config.normalizedModel
        if (model.isEmpty()) return null
        if (isCancelled()) return null
        if (!document.isWithinInputBounds(MAX_LINES, MAX_LINE_CHARS, MAX_TOTAL_CHARS)) {
            return null
        }
        val deadline = System.nanoTime() + totalTimeoutMs * NANOS_PER_MILLI
        fun reportInvalid(detail: String) {
            if (canContinue(deadline, isCancelled, onFailure)) invalidResponse(detail, onFailure)
        }
        fun requestAnswer(systemPrompt: String, userPrompt: String): JSONObject? {
            val response = request(
                endpoint, config, systemPrompt, userPrompt, jsonMode = true, deadline, isCancelled, onFailure,
            ) ?: return null
            val answer = messageContent(response, config.apiFormat)?.let(::parseAnswer)
            if (!canContinue(deadline, isCancelled, onFailure)) return null
            if (answer == null) invalidResponse("bad_json", onFailure)
            return answer
        }

        val systemPrompt = if (cantoneseOnly) CANTONESE_ONLY_SYSTEM_PROMPT else TRANSLITERATION_SYSTEM_PROMPT
        val answer = requestAnswer(systemPrompt, document.prompt(title, artist, cantoneseOnly)) ?: return null
        if (cantoneseOnly && answer.opt("skip") == true) {
            if (!isCancelled()) onSkipped()
            return null
        }
        val result = document.withResponse(answer, onInvalid = ::reportInvalid) { prompt ->
            requestAnswer(TRANSLITERATION_SYSTEM_PROMPT, prompt)
        } ?: return null
        if (!canContinue(deadline, isCancelled, onFailure)) return null
        if (cantoneseOnly && ChineseLyricsPronunciation.shouldHide(result)) {
            onSkipped()
            return null
        }
        return result
    }

    /** Only fixed reason codes/statuses may cross into the settings UI. */
    data class ConnectionResult(val failureReason: String? = null, val httpStatus: Int? = null) {
        val isSuccess: Boolean get() = failureReason == null
    }

    /**
     * Explicit settings action: exercises the configured model and request headers
     * through the same transport as translation, without lyrics or cache access.
     * The caller owns the background thread and page-lifecycle cancellation.
     */
    fun testConnection(
        config: LlmLyricsConfig,
        isCancelled: () -> Boolean = { false },
    ): ConnectionResult {
        if (config.apiFormat == LlmLyricsApiFormat.GEMINI && config.normalizedModel.isEmpty()) {
            return ConnectionResult(if (config.model.isBlank()) "missing_model" else "invalid_model")
        }
        val endpoint = config.endpoint ?: return ConnectionResult("invalid_endpoint")
        val model = config.normalizedModel
        if (model.isEmpty()) return ConnectionResult("missing_model")
        if (config.requestHeaders == null) return ConnectionResult("invalid_headers")
        if (isCancelled()) return ConnectionResult("cancelled")
        val deadline = System.nanoTime() + totalTimeoutMs * NANOS_PER_MILLI
        var failure = ConnectionResult("transport")
        val response = request(
            endpoint, config, "Reply briefly.", "Reply with OK only.", jsonMode = false, deadline, isCancelled,
        ) { reason, status ->
            failure = ConnectionResult(reason, status)
        } ?: return failure
        val ok = !messageContent(response, config.apiFormat).isNullOrBlank()
        if (!canContinue(deadline, isCancelled) { reason, status -> failure = ConnectionResult(reason, status) }) {
            return failure
        }
        return if (ok) ConnectionResult() else ConnectionResult("invalid_response")
    }

    private fun invalidResponse(detail: String, onFailure: (String, Int?) -> Unit) {
        // Details come from local validators and never carry request or reply text.
        onInvalidResponse(detail)
        onFailure("invalid_response", null)
    }

    private fun canContinue(deadline: Long, isCancelled: () -> Boolean, onFailure: (String, Int?) -> Unit): Boolean {
        val reason = when {
            isCancelled() -> "cancelled"
            deadline - System.nanoTime() <= 0 -> "timeout"
            else -> return true
        }
        onFailure(reason, null)
        return false
    }

    private fun request(
        endpoint: String,
        config: LlmLyricsConfig,
        systemPrompt: String,
        userPrompt: String,
        jsonMode: Boolean,
        deadline: Long,
        isCancelled: () -> Boolean,
        onFailure: (String, Int?) -> Unit,
    ): String? {
        fun send(structured: Boolean): HttpReply? {
            if (!canContinue(deadline, isCancelled, onFailure)) return null
            val body = encodeRequest(config, systemPrompt, userPrompt, structured) ?: run {
                onFailure("request_encoding_or_limit", null)
                return null
            }
            return post(endpoint, config, body, deadline, isCancelled, onFailure)
        }

        val openAi = config.apiFormat == LlmLyricsApiFormat.OPENAI_COMPATIBLE
        val key = endpoint to config.normalizedModel
        val structured = jsonMode && (!openAi || synchronized(endpointsWithoutJsonMode) {
            key !in endpointsWithoutJsonMode
        })
        val first = send(structured) ?: return null
        val reply = if (openAi && structured && (first.status == 400 || first.status == 422)) {
            val retry = send(false) ?: return null
            if (retry.status in 200..299) synchronized(endpointsWithoutJsonMode) {
                if (endpointsWithoutJsonMode.add(key) && endpointsWithoutJsonMode.size > MAX_JSON_MODE_EXCEPTIONS) {
                    endpointsWithoutJsonMode.remove(endpointsWithoutJsonMode.first())
                }
            }
            retry
        } else {
            first
        }
        if (reply.status !in 200..299) onFailure("http_status", reply.status)
        else if (reply.body == null) onFailure("response_limit", null)
        return reply.body
    }

    private fun messageContent(response: String, apiFormat: LlmLyricsApiFormat): String? = runCatching {
        val payload = JSONObject(response)
        when (apiFormat) {
            LlmLyricsApiFormat.OPENAI_COMPATIBLE -> payload.optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")?.opt("content") as? String
            LlmLyricsApiFormat.GEMINI -> {
                val parts = payload.optJSONArray("candidates")?.optJSONObject(0)
                    ?.optJSONObject("content")?.optJSONArray("parts") ?: return@runCatching null
                buildString {
                    for (index in 0 until parts.length()) {
                        val part = parts.optJSONObject(index) ?: continue
                        if (part.opt("thought") == true) continue
                        (part.opt("text") as? String)?.let { append(it) }
                    }
                }.takeIf { it.isNotBlank() }
            }
        }
    }.getOrNull()

    /**
     * Runs one request with a watchdog that enforces the total deadline and
     * cancellation even while the socket is blocked: it disconnects the live
     * connection, which fails the blocked read instead of leaking it until the
     * platform timeout expires.
     */
    private fun post(
        endpoint: String,
        config: LlmLyricsConfig,
        body: ByteArray,
        deadline: Long,
        isCancelled: () -> Boolean,
        onFailure: (String, Int?) -> Unit,
    ): HttpReply? {
        if (!canContinue(deadline, isCancelled, onFailure)) return null
        val headers = config.requestHeaders ?: run {
            onFailure("invalid_headers", null)
            return null
        }
        val connection = runCatching {
            URI(endpoint).toURL().openConnection() as HttpURLConnection
        }.getOrNull() ?: run {
            onFailure("connection_unavailable", null)
            return null
        }
        val finished = CountDownLatch(1)
        val aborted = AtomicBoolean(false)
        val watchdog = Thread(
            Runnable {
                try {
                    while (true) {
                        val waitNanos = minOf(WATCHDOG_POLL_MS * NANOS_PER_MILLI, deadline - System.nanoTime())
                        if (finished.await(waitNanos, TimeUnit.NANOSECONDS)) break
                        val cancelled = runCatching(isCancelled).getOrDefault(false)
                        if (cancelled || deadline - System.nanoTime() <= 0) {
                            aborted.set(true)
                            runCatching { connection.disconnect() }
                            break
                        }
                    }
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            },
            WATCHDOG_THREAD_NAME,
        ).apply { isDaemon = true }
        watchdog.start()
        try {
            if (!canContinue(deadline, isCancelled, onFailure)) return null
            val remainingMs = ((deadline - System.nanoTime()) / NANOS_PER_MILLI)
                .coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
            val result = runCatching { exchange(connection, config, headers, body, remainingMs) }
            if (!canContinue(deadline, isCancelled, onFailure)) return null
            if (aborted.get()) {
                onFailure("cancelled", null)
                return null
            }
            result.exceptionOrNull()?.let { error ->
                val reason = when (error) {
                    is java.net.SocketTimeoutException -> "timeout"
                    is java.net.UnknownHostException -> "dns"
                    is javax.net.ssl.SSLException -> "tls"
                    is java.net.ConnectException -> "connect"
                    is java.io.IOException -> "network"
                    else -> "transport"
                }
                onFailure(reason, null)
            }
            return result.getOrNull()
        } finally {
            finished.countDown()
            runCatching { connection.disconnect() }
            runCatching { watchdog.join(WATCHDOG_JOIN_MS) }
        }
    }

    private data class HttpReply(val status: Int, val body: String? = null)

    private fun exchange(
        connection: HttpURLConnection,
        config: LlmLyricsConfig,
        customHeaders: Map<String, String>,
        body: ByteArray,
        remainingMs: Int,
    ): HttpReply {
        val key = config.apiKey.trim()
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.useCaches = false
        connection.instanceFollowRedirects = false
        connection.connectTimeout = if (connectTimeoutMs == 0) remainingMs else minOf(connectTimeoutMs, remainingMs)
        connection.readTimeout = if (readTimeoutMs == 0) remainingMs else minOf(readTimeoutMs, remainingMs)
        connection.setRequestProperty("User-Agent", userAgent)
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        if (key.isNotEmpty()) {
            when (config.apiFormat) {
                LlmLyricsApiFormat.OPENAI_COMPATIBLE -> connection.setRequestProperty("Authorization", "Bearer $key")
                LlmLyricsApiFormat.GEMINI -> connection.setRequestProperty("x-goog-api-key", key)
            }
        }
        customHeaders.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        connection.setFixedLengthStreamingMode(body.size)
        connection.outputStream.use { output -> output.write(body) }
        val status = connection.responseCode
        if (status !in 200..299) return HttpReply(status)
        return HttpReply(status, readBounded(connection)?.toString(Charsets.UTF_8))
    }

    /** Reads at most [maxResponseBytes]; anything larger fails the request. */
    private fun readBounded(connection: HttpURLConnection): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        connection.inputStream.use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > maxResponseBytes) return null
                output.write(buffer, 0, count)
            }
        }
        return output.toByteArray()
    }

    private fun encodeRequest(
        config: LlmLyricsConfig,
        systemPrompt: String,
        userPrompt: String,
        jsonMode: Boolean,
    ): ByteArray? = runCatching {
        val payload = when (config.apiFormat) {
            LlmLyricsApiFormat.OPENAI_COMPATIBLE -> openAiRequest(config, systemPrompt, userPrompt, jsonMode)
            LlmLyricsApiFormat.GEMINI -> geminiRequest(config, systemPrompt, userPrompt, jsonMode)
        }
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        bytes.takeIf { it.size <= MAX_REQUEST_BYTES }
    }.getOrNull()

    private fun openAiRequest(
        config: LlmLyricsConfig,
        systemPrompt: String,
        userPrompt: String,
        jsonMode: Boolean,
    ): JSONObject =
        JSONObject()
            .put("model", config.normalizedModel)
            .put("stream", false)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", systemPrompt))
                    .put(JSONObject().put("role", "user").put("content", userPrompt)),
            )
            .apply {
                if (jsonMode) put("response_format", JSONObject().put("type", "json_object"))
                if (config.thinkingFormat == LlmLyricsThinkingFormat.THINKING_TYPE) {
                    val type = if (config.effectiveThinkingEnabled) "enabled" else "disabled"
                    put("thinking", JSONObject().put("type", type))
                }
                val effort = config.effectiveThinkingEffort
                if (effort != LlmLyricsThinkingEffort.DEFAULT) {
                    put("reasoning_effort", effort.storageValue)
                }
            }

    private fun geminiRequest(
        config: LlmLyricsConfig,
        systemPrompt: String,
        userPrompt: String,
        jsonMode: Boolean,
    ): JSONObject {
        fun textContent(text: String): JSONObject =
            JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))

        val generation = JSONObject()
        if (jsonMode) generation.put("responseMimeType", "application/json")
        val level = config.effectiveThinkingEffort
        if (level != LlmLyricsThinkingEffort.DEFAULT) {
            generation.put("thinkingConfig", JSONObject().put("thinkingLevel", level.name))
        }
        return JSONObject()
            .put("systemInstruction", textContent(systemPrompt))
            .put("contents", JSONArray().put(textContent(userPrompt).put("role", "user")))
            .apply {
                if (generation.length() > 0) put("generationConfig", generation)
            }
    }

    /** Fixed Simplified Chinese style and an ID-based main/background contract. */
    private fun translationPrompt(
        lines: Map<String, LlmLyricsLine>,
        title: String?,
        artist: String?,
        sourceLanguage: String?,
    ): String {
        val songContext = if (!title.isNullOrBlank() && !artist.isNullOrBlank()) {
            "Song Metadata: Title=${JSONObject.quote(title)}, Artist=${JSONObject.quote(artist)}"
        } else {
            "Song Metadata: None"
        }
        val sourceLangHint = sourceLanguage?.takeIf(String::isNotBlank)
            ?.let { "Source Languages Present: $it" }
            ?: "Source Languages: Mixed/Unknown"
        val input = JSONObject().put("lines", JSONArray().apply {
            lines.forEach { (id, line) ->
                val row = JSONObject()
                    .put("id", id)
                    .put("text", line.main ?: JSONObject.NULL)
                if (line.background.isNotEmpty()) {
                    val background = JSONArray()
                    line.background.forEach { (backgroundId, text) ->
                        background.put(JSONObject().put("id", backgroundId).put("text", text))
                    }
                    row.put("background", background)
                }
                put(row)
            }
        })
        return """### ROLE
你是一位专业的歌词译者，请将提供的歌词翻译成简体中文。

### CONTEXT
${songContext}
${sourceLangHint}

### 翻译要求
- 翻成简体中文，外语、方言、俚语都要处理，不能因为用了拉丁字母就原样保留。
- 已经是目标语言的句子保持原样。
- 保留重复表达，比如“ma-ma”“la-la-la”。
- 要联系歌词上下文、语气和意象理解原文，再翻译成中文，但简单句不要复杂化。
- 逐句检查并润色全篇，译文要信达雅，尤其注重“雅”，避免生硬直译。
- 同一句歌词在不同语境下可能要用不同译法，不要固定套用同一句。
- 重复歌词要按中文语感处理，不要机械重复译文。
- 和声也要翻译完整，不能遗漏；不要直接重复主唱译文充数。
- 中文译文不要使用逗号和句号。

### 输出格式
只返回一个 JSON 对象，不要加 Markdown 或解释。逐字复制每个主句和和声的 ID，每个 ID 恰好出现一次。
主唱和每条和声分别翻译。和声留在所属主句的 background 数组里，译文只写文字，不加外层括号。
没有待译和声时省略 background 字段。主句的 text 为 null 时，表示只翻译它的和声，主句省略 translation 或返回 null。
格式示例：
{
  "lines": [
    {"id":"L1","translation":"留在我身边","background":[{"id":"L1.bg1","translation":"别走"}]}
  ]
}

### 原文
$input"""
    }

    private fun parseAnswer(content: String): JSONObject? {
        val cleaned = THINK_BLOCK.replace(content, "").trim()
        val fence = JSON_FENCE_START.find(cleaned)
        val json = if (fence != null) {
            cleaned.substring(fence.range.last + 1)
        } else {
            val first = cleaned.indexOf('{')
            val last = cleaned.lastIndexOf('}')
            if (first < 0 || last < first || cleaned.startsWith('[')) return null
            cleaned.substring(first, last + 1)
        }
        return runCatching {
            val tokens = JSONTokener(json)
            val answer = JSONObject(tokens)
            when (tokens.nextClean()) {
                '\u0000' -> answer
                '`' -> answer.takeIf { fence != null && tokens.next(2) == "``" }
                else -> null
            }
        }.getOrNull()
    }

    /** Accepts a reordered reply only when every requested vocal is covered under the right main ID. */
    private fun parseTranslation(
        answer: JSONObject,
        lines: Map<String, LlmLyricsLine>,
    ): Map<String, LlmLyricsLine>? {
        val rows = answer.optJSONArray("lines") ?: return null
        return parseById(rows, lines.keys) { id, row ->
            val source = lines.getValue(id)
            val mainValue = row.opt("translation")
            val main = if (source.main == null) {
                if (mainValue != null && mainValue !== JSONObject.NULL) return null
                null
            } else {
                (mainValue as? String)?.takeIf(String::isNotBlank) ?: return null
            }
            val backgroundRows = row.optJSONArray("background")
            val background = if (source.background.isEmpty() && backgroundRows == null) {
                if (row.has("background") && !row.isNull("background")) return null
                emptyMap()
            } else {
                parseById(backgroundRows, source.background.keys) { _, vocal ->
                    (vocal.opt("translation") as? String)?.takeIf(String::isNotBlank)
                } ?: return null
            }
            LlmLyricsLine(main, background)
        }
    }

    private inline fun <T : Any> parseById(
        rows: JSONArray?,
        expected: Set<String>,
        valueOf: (String, JSONObject) -> T?,
    ): Map<String, T>? {
        if (rows == null || rows.length() != expected.size) return null
        val values = HashMap<String, T>(expected.size)
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: return null
            val id = row.opt("id") as? String ?: return null
            if (id !in expected || id in values) return null
            values[id] = valueOf(id, row) ?: return null
        }
        return values
    }

    private fun isWithinInputBounds(lines: Map<String, LlmLyricsLine>): Boolean {
        if (lines.size > MAX_LINES) return false
        var vocals = 0
        var totalChars = 0
        fun addText(text: String): Boolean {
            vocals++
            if (vocals > MAX_LINES || text.length > MAX_LINE_CHARS || text.isBlank()) return false
            totalChars += text.length
            return totalChars <= MAX_TOTAL_CHARS
        }
        return lines.all { (id, line) ->
            id.isNotBlank() && (line.main != null || line.background.isNotEmpty()) &&
                (line.main == null || addText(line.main)) &&
                line.background.all { (backgroundId, text) -> backgroundId.isNotBlank() && addText(text) }
        }
    }

    companion object {
        /** Fixed target for the ported prompt and the translation cache. */
        const val TARGET_LANGUAGE = "zh-Hans"

        /** Bump when prompt or answer changes require invalidating cached translations. */
        const val PROMPT_VERSION = 3

        /** Identity of the regular transliteration prompt and its cached TTML. */
        const val TRANSLITERATION_PROMPT_VERSION = 5
        internal const val CANTONESE_ONLY_PROMPT_VERSION = 3

        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
        const val DEFAULT_READ_TIMEOUT_MS = 300_000
        const val DEFAULT_TOTAL_TIMEOUT_MS = 300_000L
        const val DEFAULT_MAX_RESPONSE_BYTES = 1 shl 20
        const val MAX_LINES = 4096
        const val MAX_LINE_CHARS = 4096
        const val MAX_TOTAL_CHARS = 256 * 1024
        const val MAX_REQUEST_BYTES = 512 * 1024
        private const val MAX_JSON_MODE_EXCEPTIONS = 64

        /** Mirrors the user agent used by the existing lyric transport. */
        private const val USER_AGENT = "AMPlusPlus/1.2.1"
        private const val WATCHDOG_THREAD_NAME = "llmLyricsWatchdog"
        private const val WATCHDOG_POLL_MS = 250L
        private const val WATCHDOG_JOIN_MS = 1_000L
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val SYSTEM_PROMPT =
            "Translate song lyrics. Return only the requested JSON and copy every vocal ID exactly."
        private const val TRANSLITERATION_SYSTEM_PROMPT =
            "Transliterate the supplied vocal groups. Return only the requested JSON and keep each requested ID unchanged."
        private const val CANTONESE_ONLY_SYSTEM_PROMPT =
            "Identify Cantonese lyrics and return the requested Jyutping or skip JSON."
        private val THINK_BLOCK = Regex("<think>.*?</think>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val JSON_FENCE_START = Regex(
            "^[ \\t]*```(?:json)?\\s*(?=[\\[{])",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
        )
    }
}
