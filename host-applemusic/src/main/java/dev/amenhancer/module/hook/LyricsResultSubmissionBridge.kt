package dev.amenhancer.module.hook

import android.os.Handler
import android.os.Looper
import dev.amenhancer.module.model.CustomLyricsSources
import io.github.proify.lyricon.amprovider.xposed.internal.WeakIdentityMap
import java.lang.ref.WeakReference
import java.lang.reflect.Method

internal data class LyricsDocumentSelection(
    val document: Any?,
    val waitingForSource: Boolean,
    val source: String = CustomLyricsSources.AM_NATIVE,
    val automatic: Boolean = false,
)

/** Isolates the independent player's requests on the Activity's shared lyrics ViewModel. */
internal class LyricsResultSubmissionBridge private constructor(
    private val contract: LyricsResultSubmissionContract,
    private val currentSong: CurrentSongIdentityCache,
    private val selectDocument: (Long, Any?) -> LyricsDocumentSelection,
    private val isAlive: (Any?) -> Boolean,
    private val directDocumentOf: (Any) -> OpaqueTtmlParser.Document?,
    private val logger: (String) -> Unit,
    private val mainHandler: Handler,
) {
    @Volatile private var closed = false
    private val reportedFailures = mutableSetOf<String>()

    private fun report(reason: String, error: Throwable) {
        if (synchronized(reportedFailures) { reportedFailures.add(reason) }) logger("$reason: $error")
    }

    private val itemIdMethod: Method? = runCatching {
        contract.loadLyricsMethod.parameterTypes.first().getMethod("getId")
    }.getOrNull()

    private lateinit var standalone: StandaloneLyricsContract
    private class Request(
        val receiver: StandaloneLyricsReceiver, val instance: Any, result: Any,
        val id: Long, val nativeId: Long, val queueId: Long, val language: String,
    ) {
        val token = WeakReference(result)
        var observed = false
        var original: Any? = null
    }
    @Volatile private var request: Request? = null
    private val loading = ThreadLocal<WeakReference<Any>>()
    private val jobs = WeakIdentityMap<Any, WeakReference<Any>>()

    private fun installStandalone(registration: HookRegistrationScope) {
        standalone = contract.standalone()
        // loadLyrics can write synchronously or from a resumed coroutine. Tag its continuation
        // at creation, so even Pair(null, error) and A -> B -> A have a request identity.
        check(ModernXposedRuntime.hookMethod(standalone.createLoad, object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val token = loading.get() ?: return
                param.result?.let { jobs[it] = token }
            }
        }, registration))
        check(ModernXposedRuntime.hookMethod(standalone.resumeLoad, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                loading.get()?.let { param.extras["previousLoad"] = it }
                loading.set(param.thisObject?.let { jobs[it] })
            }
            override fun afterHookedMethod(param: MethodHookParam) {
                @Suppress("UNCHECKED_CAST")
                val previous = param.extras.remove("previousLoad") as? WeakReference<Any>
                if (previous == null) loading.remove() else loading.set(previous)
            }
        }, registration))
        check(ModernXposedRuntime.hookMethod(contract.setValueMethod, standaloneWriteHook, registration))
        check(ModernXposedRuntime.hookMethod(contract.postValueMethod, standaloneWriteHook, registration))
        check(ModernXposedRuntime.hookMethod(contract.clearedMethod, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                request?.takeIf { it.instance === param.thisObject }?.receiver?.reset()
            }
        }, registration))
    }

    fun activityOf(player: Any) = standalone.activityOf(player)
    fun hasStandalone(id: Long) = request?.id == id
    fun awaitingNative(id: Long) = request?.let { it.id == id && !it.observed } == true
    fun lyricsDetails(id: Long) = currentSong.lyricsDetails(id)

    fun detach(receiver: StandaloneLyricsReceiver) {
        if (request?.receiver === receiver) request = null
    }

    fun bind(receiver: StandaloneLyricsReceiver, player: Any, song: TargetCurrentSong, queueId: Long) {
        check(Looper.myLooper() === mainHandler.looper)
        val activity = checkNotNull(activityOf(player))
        check(activity === receiver.activity)
        val id = song.details.appleMusicId
        val nativeId = checkNotNull(readAppleMusicId(song.item))
        val language = standalone.language()
        val previous = request
        if (previous?.receiver === receiver && previous.id == id && previous.nativeId == nativeId &&
            previous.queueId == queueId && previous.language == language) return
        val instance = standalone.model(activity)
        standalone.updateLanguage(instance, language)
        load(receiver, instance, song, nativeId, queueId, language)
    }

    fun load(receiver: StandaloneLyricsReceiver, instance: Any, song: TargetCurrentSong,
             nativeId: Long, queueId: Long, language: String) {
        receiver.reset()
        val next = Request(receiver, instance, checkNotNull(contract.lyricsResultField.get(instance)),
            song.details.appleMusicId, nativeId, queueId, language)
        request = next
        loading.set(next.token)
        try {
            contract.loadLyricsMethod.invoke(instance, song.item)
        } finally {
            loading.remove()
        }
        publishStandalone(next)
    }

    private fun receiveStandalone(param: ModernMethodHook.MethodHookParam) {
        val token = loading.get() ?: return
        val result = token.get() ?: return
        if (param.thisObject !== result) return
        // A retired module request still owns its tagged write. Native loads sharing
        // the Activity model reach the stock LiveData path with no tag.
        param.result = null
        val current = request?.takeIf { it.token === token } ?: return
        val value = param.args.firstOrNull()
        mainHandler.post {
            if (request !== current || verifiedCurrentId() != current.id) return@post
            runCatching {
                val pointer = nativePointerOf(value)
                if (pointer != null && (!isAlive(pointer) || pointerId(pointer) != current.nativeId)) {
                    logger("ignored mismatched standalone lyric result")
                    return@post
                }
                if (pointer == null && current.observed) return@post
                current.original = pointer
                current.observed = true
                if (pointer != null || !current.receiver.hasDocument) publishStandalone(current)
            }.onFailure { report("standalone native lyric result failed", it) }
        }
    }

    private val standaloneWriteHook = object : ModernMethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) = receiveStandalone(param)
    }

    private fun publishStandalone(current: Request) {
        if (request !== current || verifiedCurrentId() != current.id) return
        val selection = selectDocument(current.id, current.original)
        if (request !== current || verifiedCurrentId() != current.id) return
        current.receiver.accept(current.id, selection, selection.document?.let(directDocumentOf),
            current.original, current.observed)
    }

    fun onSongChanged(appleMusicId: Long?) {
        if (appleMusicId != null) onReplacementPublished(appleMusicId)
    }

    /** Re-run selection against the native result retained for the current request. */
    fun onReplacementPublished(
        appleMusicId: Long,
        delayMs: Long = 0L,
        isCurrent: () -> Boolean = { true },
    ) {
        if (appleMusicId <= 0L) return
        mainHandler.postDelayed({
            // This is a wakeup, not a captured document. Re-read the current
            // identity and selector after recovery changes a request generation.
            if (closed || verifiedCurrentId() != appleMusicId || !isCurrent()) return@postDelayed
            request?.let { current ->
                if (current.id == appleMusicId) runCatching { publishStandalone(current) }
                    .onFailure { report("standalone lyric selection failed", it) }
                return@postDelayed
            }
        }, delayMs)
    }

    fun close() {
        closed = true
        request = null
        jobs.clear()
    }

    private fun verifiedCurrentId(): Long? = currentSong.current()?.details?.appleMusicId?.takeIf { it > 0L }

    private fun pointerId(pointer: Any): Long? = runCatching {
        val native = contract.pointerGetMethod.invoke(pointer) ?: return@runCatching null
        (contract.pointerAdamIdMethod.invoke(native) as Number).toLong()
    }.getOrNull()

    private fun readAppleMusicId(item: Any): Long? = itemIdMethod
        ?.let { method -> runCatching { method.invoke(item) as? String }.getOrNull() }
        ?.toLongOrNull()
        ?.takeIf { it > 0L }

    /** Pair members are read by name so no module/host Kotlin type is assumed. */
    private fun nativePointerOf(value: Any?): Any? = value
        ?.let { runCatching { it.javaClass.getMethod("component1").invoke(it) }.getOrNull() }

    companion object {
        fun create(
            symbols: TargetSymbolResolver,
            registration: HookRegistrationScope,
            currentSong: CurrentSongIdentityCache,
            selectDocument: (Long, Any?) -> LyricsDocumentSelection,
            isAlive: (Any?) -> Boolean,
            directDocumentOf: (Any) -> OpaqueTtmlParser.Document?,
            logger: (String) -> Unit,
        ): LyricsResultSubmissionBridge? {
            val contract = LyricsResultSubmissionContract.create(symbols, logger) ?: return null
            val bridge = LyricsResultSubmissionBridge(
                contract = contract,
                currentSong = currentSong,
                selectDocument = selectDocument,
                isAlive = isAlive,
                directDocumentOf = directDocumentOf,
                logger = logger,
                mainHandler = Handler(Looper.getMainLooper()),
            )
            if (bridge.itemIdMethod == null) return null
            registration.onClose(bridge::close)
            bridge.installStandalone(registration)
            return bridge
        }
    }
}
