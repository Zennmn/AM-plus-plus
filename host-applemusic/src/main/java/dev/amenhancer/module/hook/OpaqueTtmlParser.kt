package dev.amenhancer.module.hook

import dev.amenhancer.module.lyrics.TtmlInputPolicy
import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.TtmlLyricsParser
import kotlinx.coroutines.runBlocking
import java.util.Locale

/** Keeps prepared lyric documents and native pointer identities behind one payload type. */
internal class OpaqueTtmlParser(private val native: TtmlNativeParser) {
    data class Document(val ttml: String, val song: LyricSong)

    private class Handle(val pointer: Any?, val document: Document? = null) : NativeLyricsHandle {
        var logicalAdamId: Long? = null
        var boundNativeId: Long? = null
    }
    private val handles = mutableListOf<java.lang.ref.WeakReference<Handle>>()

    /** Runs on the source worker and keeps the parsed song for the independent player. */
    fun prepareDocument(ttml: String): NativeLyricsHandle? {
        if (!TtmlInputPolicy.isAcceptable(ttml)) return null
        val song = runCatching { runBlocking { TtmlLyricsParser.parse(ttml, Locale.getDefault().toLanguageTag()) } }
            .getOrNull()?.takeIf { it.lines.isNotEmpty() } ?: return null
        return synchronized(this) {
            handles.removeAll { it.get() == null }
            Handle(null, Document(ttml, song)).also { handles += java.lang.ref.WeakReference(it) }
        }
    }

    fun documentOf(payload: Any): String? = directDocumentOf(payload)?.ttml

    fun directDocumentOf(payload: Any): Document? = (payload as? Handle)?.document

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

    @Synchronized fun isAlive(payload: Any?): Boolean =
        (payload is Handle && payload.pointer == null) || native.isAlive(handleRawPointer(payload))

    @Synchronized fun isValid(payload: Any?): Boolean =
        (payload is Handle && payload.pointer == null) || native.isValid(handleRawPointer(payload))

    @Synchronized fun adamIdOf(payload: Any): Long? {
        if (!isAlive(payload)) return null
        val handle = handleFor(payload) ?: return native.adamIdOf(payload)
        val pointer = handle.pointer ?: return handle.logicalAdamId
        val actual = native.adamIdOf(pointer) ?: return null
        if (handle.logicalAdamId == null) return actual
        return handle.logicalAdamId.takeIf { actual == handle.boundNativeId }
    }

    @Synchronized fun bindAdamId(payload: Any, id: Long): Boolean {
        if (id <= 0L) return false
        val handle = handleFor(payload)
            ?: (wrap(handleRawPointer(payload)) as? Handle)
            ?: return false
        if (handle.logicalAdamId?.let { it != id } == true) return false
        if (handle.pointer != null) return adamIdOf(handle) == id
        handle.logicalAdamId = id
        return true
    }

    private fun handleFor(payload: Any?): Handle? {
        val direct = payload as? Handle
        if (direct != null) return direct
        if (payload == null) return null
        return handles.firstNotNullOfOrNull { reference ->
            reference.get()?.takeIf { handle ->
                handle.pointer === payload
            }
        }
    }

    private fun handleRawPointer(payload: Any?): Any? =
        if (payload is Handle) payload.pointer else payload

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
