package dev.amenhancer.module.hook

import android.os.Build
import android.os.Trace
import dev.amenhancer.module.lyrics.TtmlInputPolicy
import io.github.kid141252010.fantastic.lyrics.LyricSong
import io.github.kid141252010.fantastic.lyrics.TtmlLyricsParser
import kotlinx.coroutines.runBlocking
import java.util.Locale

/** Only this adapter can turn an opaque lyric payload into an Apple Music pointer. */
internal class OpaqueTtmlParser(
    private val native: TtmlNativeParser,
    private val allowNativeSubmission: Boolean = true,
    private val executor: java.util.concurrent.Executor,
    private val onSubmissionReady: (Long) -> Unit,
    private val logger: (String) -> Unit,
) {
    data class Document(val ttml: String, val song: LyricSong)

    private class Handle(val pointer: Any?, val directDocument: Document? = null) : NativeLyricsHandle {
        var nativeTtml: String? = null
        val ttml: String? get() = directDocument?.ttml ?: nativeTtml
        var logicalAdamId: Long? = null
        var boundNativeId: Long? = null
        var submittedNativeId: Long? = null
        var submissionPointer: Any? = null
        var requestedNativeId: Long? = null
        var failedNativeId: Long? = null
        var submissionPending = false
        val submissionPointers = mutableListOf<java.lang.ref.WeakReference<Any>>()
    }
    private val handles = mutableListOf<java.lang.ref.WeakReference<Handle>>()
    private val moduleParse = ThreadLocal<Boolean>()
    private val nativeParseLock = Any()

    fun parse(ttml: String): NativeLyricsHandle? {
        val pointer = parseNative(ttml)
        return synchronized(this) {
            (wrap(pointer) as? Handle)?.also { it.nativeTtml = ttml }
        }
    }

    /** Runs on the source worker and keeps the parsed song for direct presentation. */
    fun prepareDocument(ttml: String): NativeLyricsHandle? {
        if (!TtmlInputPolicy.isAcceptable(ttml)) return null
        val song = runCatching { runBlocking { TtmlLyricsParser.parse(ttml, Locale.getDefault().toLanguageTag()) } }
            .getOrNull()?.takeIf { it.lines.isNotEmpty() } ?: return null
        return synchronized(this) {
            handles.removeAll { it.get() == null }
            Handle(null, Document(ttml, song)).also { handles += java.lang.ref.WeakReference(it) }
        }
    }

    // Keep the native parser serialized while lyric selection can read handles.
    private fun parseNative(ttml: String): Any? = synchronized(nativeParseLock) {
        val tracing = Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()
        if (tracing) Trace.beginSection("AM++/lyrics/native-replacement-parse")
        moduleParse.set(true)
        try {
            native.parse(ttml)
        } finally {
            moduleParse.remove()
            if (tracing) Trace.endSection()
        }
    }

    /** The parser hook must not treat a module-produced replacement as native input. */
    fun isModuleParse(): Boolean = moduleParse.get() == true

    /** Content identity for submission deduplication; never shares mutable pointers across IDs. */
    @Synchronized fun documentOf(payload: Any): String? =
        handleFor(payload)?.ttml

    @Synchronized fun directDocumentOf(payload: Any): Document? =
        handleFor(payload)?.directDocument

    @Synchronized fun wrap(pointer: Any?, logicalAdamId: Long? = null): NativeLyricsHandle? {
        val incoming = pointer ?: return null
        handles.removeAll { it.get() == null }
        if (incoming is Handle) {
            return incoming.takeIf { markLogicalId(it, logicalAdamId) }
        }
        if (!native.isAlive(incoming)) return null
        handleFor(incoming)?.let { handle ->
            return handle.takeIf { markLogicalId(it, logicalAdamId) }
        }
        val handle = Handle(incoming)
        if (!markLogicalId(handle, logicalAdamId)) return null
        handles += java.lang.ref.WeakReference(handle)
        return handle
    }

    @Synchronized fun unwrap(payload: Any?): Any? =
        if (payload is Handle) currentPointer(payload) else payload

    /** Distinguishes the pointer currently eligible for submission from retired documents. */
    @Synchronized fun isCurrentSubmission(pointer: Any): Boolean =
        handleFor(pointer)?.let { handle -> currentPointer(handle) === pointer } == true

    @Synchronized fun isAlive(payload: Any?): Boolean =
        (payload is Handle && payload.pointer == null) || native.isAlive(handleRawPointer(payload))

    @Synchronized fun isValid(payload: Any?): Boolean =
        (payload is Handle && payload.pointer == null) || native.isValid(handleRawPointer(payload))

    @Synchronized fun adamIdOf(payload: Any): Long? {
        if (!isAlive(payload)) return null
        val handle = handleFor(payload) ?: return native.adamIdOf(payload)
        if (handle.pointer == null) {
            return handle.logicalAdamId.takeIf {
                payload === handle || (payload === handle.submissionPointer &&
                    native.adamIdOf(payload) == handle.submittedNativeId)
            }
        }
        val logical = handle.logicalAdamId ?: return native.adamIdOf(handle.pointer)
        val bound = handle.boundNativeId ?: return null
        val actual = native.adamIdOf(handle.pointer) ?: return null
        if (actual != bound) return null
        if (payload is Handle || payload === handle.pointer) return logical
        return logical.takeIf { payload === handle.submissionPointer &&
            native.adamIdOf(payload) == handle.submittedNativeId }
    }

    @Synchronized fun bindAdamId(payload: Any, id: Long): Boolean {
        if (id <= 0L) return false
        val handle = handleFor(payload)
            ?: (wrap(handleRawPointer(payload)) as? Handle)
            ?: return false
        if (handle.logicalAdamId?.let { it != id } == true) return false
        if (handle.pointer != null) {
            if (!allowNativeSubmission) return adamIdOf(handle) == id
            if (!native.bindAdamId(handle.pointer, id)) return false
        }
        handle.logicalAdamId = id
        if (handle.pointer != null) handle.boundNativeId = id
        return true
    }

    /**
     * Keeps the cached document's logical identity. A different host item ID
     * gets an independently parsed pointer on the existing preparation worker,
     * so the host installer sees a new object without parsing on the UI thread.
     */
    @Synchronized fun forSubmission(
        payload: Any?,
        logicalAdamId: Long,
        nativeAdamId: Long,
    ): Any? {
        if (!allowNativeSubmission || logicalAdamId <= 0L || nativeAdamId <= 0L) return null
        val handle = handleFor(payload) ?: return null
        if (handle.logicalAdamId == null) {
            val pointer = handle.pointer ?: return null
            if (native.adamIdOf(pointer) != logicalAdamId || !markLogicalId(handle, logicalAdamId)) return null
        }
        if (handle.logicalAdamId != logicalAdamId || adamIdOf(handle) != logicalAdamId) return null
        handle.requestedNativeId = nativeAdamId
        val current = currentPointer(handle)
        val bound = if (current === handle.pointer) handle.boundNativeId else handle.submittedNativeId
        if (current != null && bound == nativeAdamId && native.adamIdOf(current) == bound) return current
        if (handle.boundNativeId == nativeAdamId) {
            handle.submissionPointer = null
            handle.submittedNativeId = null
            return handle.pointer
        }
        val document = handle.ttml ?: return null
        if (handle.failedNativeId == nativeAdamId) return null
        requestSubmission(handle, logicalAdamId, nativeAdamId, document)
        return null
    }

    @Synchronized fun isSubmissionPending(payload: Any?): Boolean =
        handleFor(payload)?.submissionPending == true

    /** Called under this adapter's monitor; one worker per handle coalesces ID changes. */
    private fun requestSubmission(handle: Handle, logicalId: Long, nativeId: Long, document: String) {
        if (handle.submissionPending) return
        handle.submissionPending = true
        try {
            executor.execute {
                val replacement = runCatching {
                    val current = synchronized(this) {
                        handle.requestedNativeId == nativeId && adamIdOf(handle) == logicalId
                    }
                    if (!current) return@runCatching null
                    parseNative(document)?.takeIf { native.isValid(it) && native.bindAdamId(it, nativeId) }
                }.onFailure { logger("lyric native ID preparation failed id=$logicalId nativeId=$nativeId: $it") }.getOrNull()
                val changed = synchronized(this) {
                    handle.submissionPending = false
                    val stale = handle.requestedNativeId != nativeId
                    if (replacement != null && !stale && adamIdOf(handle) == logicalId) {
                        handle.submissionPointers.removeAll { it.get() == null }
                        handle.submissionPointers += java.lang.ref.WeakReference(replacement)
                        handle.submissionPointer = replacement
                        handle.submittedNativeId = nativeId
                    }
                    if (handle.pointer == null && !stale) {
                        handle.failedNativeId = nativeId.takeIf { replacement == null }
                    }
                    stale
                }
                // A standalone document has no native pointer to fall back to.
                // After a terminal conversion failure, wake the original result's fallback.
                if (replacement != null || changed || handle.pointer == null) onSubmissionReady(logicalId)
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            handle.submissionPending = false
            if (handle.pointer == null) handle.failedNativeId = nativeId
            logger("lyric native ID preparation rejected id=$logicalId nativeId=$nativeId")
        }
    }

    private fun handleFor(payload: Any?): Handle? {
        val direct = payload as? Handle
        if (direct != null) return direct
        if (payload == null) return null
        return handles.firstNotNullOfOrNull { reference ->
            reference.get()?.takeIf { handle ->
                handle.pointer === payload || handle.submissionPointers.any { it.get() === payload }
            }
        }
    }

    private fun handleRawPointer(payload: Any?): Any? =
        if (payload is Handle) payload.pointer else payload

    private fun currentPointer(handle: Handle): Any? = handle.submissionPointer ?: handle.pointer

    private fun markLogicalId(handle: Handle, logicalAdamId: Long?): Boolean {
        logicalAdamId ?: return true
        if (logicalAdamId <= 0L) return false
        if (handle.logicalAdamId != null) return adamIdOf(handle) == logicalAdamId
        val actual = handle.pointer?.let(native::adamIdOf) ?: return false
        handle.logicalAdamId = logicalAdamId
        handle.boundNativeId = actual
        return true
    }
}
