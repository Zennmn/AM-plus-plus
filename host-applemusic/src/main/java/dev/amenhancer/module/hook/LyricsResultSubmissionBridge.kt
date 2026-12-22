package dev.amenhancer.module.hook

import android.os.Handler
import android.os.Looper
import android.view.View
import dev.amenhancer.module.model.CustomLyricsSources
import io.github.proify.lyricon.amprovider.xposed.internal.WeakIdentityMap
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Method

internal data class LyricsDocumentSelection(
    val document: Any?,
    val waitingForSource: Boolean,
    val source: String = CustomLyricsSources.AM_NATIVE,
)

/** Selects the current document and submits a host result only for the native presentation. */
internal class LyricsResultSubmissionBridge private constructor(
    private val contract: LyricsResultSubmissionContract,
    private val currentSong: CurrentSongIdentityCache,
    private val fragmentSongId: (Any?) -> Long?,
    private val nativeFragmentSongId: (Any?) -> Long?,
    private val itemSongId: (Any) -> Long?,
    private val selectDocument: (Long, Any?) -> LyricsDocumentSelection,
    private val allowNativeSubmission: Boolean,
    private val forNativeSubmission: (Any?, Long, Long) -> Any?,
    private val isSubmissionPending: (Any?) -> Boolean,
    private val holdNative: (Any, Long) -> Unit,
    private val deliverDirect: (Any, Long, String, OpaqueTtmlParser.Document?) -> Boolean,
    private val hasDirect: (Any, Long) -> Boolean,
    private val refreshDirectEntry: () -> Unit,
    private val automaticLookupCanDeliver: (Long) -> Boolean,
    private val isAlive: (Any?) -> Boolean,
    private val isCurrentSubmission: (Any) -> Boolean,
    private val documentOf: (Any) -> String?,
    private val directDocumentOf: (Any) -> OpaqueTtmlParser.Document?,
    private val logger: (String) -> Unit,
    private val mainHandler: Handler,
) {
    private class OnlineLyricsWait(
        val songId: Long,
        val fragment: WeakReference<Any>,
        val view: WeakReference<View>,
        val model: WeakReference<Any>,
    )

    private val lock = Any()
    private var attachedFragment = java.lang.ref.WeakReference<Any>(null)
    private val pendingFragments = mutableListOf<Pair<WeakReference<Any>, WeakReference<Any>>>()
    private val postedEmptyGenerations = WeakIdentityMap<Any, Long>()
    private val diagnostics = mutableSetOf<String>()

    private fun trace(stage: String) {
        val stamp = synchronized(lock) { "$generation:$stage" }
        if (synchronized(diagnostics) { if (diagnostics.size >= 64) diagnostics.clear(); diagnostics.add(stamp) })
            logger("lyric result bridge: $stage request=${requestIdSnapshot()} current=${currentSong.current()?.details?.appleMusicId}")
    }

    /** Guards against rewriting the container write this bridge itself issues. */
    private val publishing = ThreadLocal<Boolean>()
    private val sourceWaitDuringWrite = ThreadLocal<Boolean>()
    private val preparingIndex = ThreadLocal<Boolean>()
    private val itemUpdate = ThreadLocal<ModernMethodHook.MethodHookParam>()
    private var onlineLyricsWait: OnlineLyricsWait? = null

    @Volatile private var vm: Any? = null
    @Volatile private var container: Any? = null
    private var requestId: Long = 0L
    private var requestNativeId: Long = 0L
    private var requestCaptured = false
    private var observedPlaybackId: Long? = currentSong.current()?.details?.appleMusicId
    private var generation = 0L
    private var deliveryBoundary = 0L
    @Volatile private var closed = false
    private var nativeObserved = false
    private var nativeOriginal: Any? = null
    private var deferredNativeResult: Any? = null
    private var selectedPointer: Any? = null
    private var selectedDocument: String? = null
    private var selectedNativeId: Long? = null
    private var installationPending = false
    private var nativeInstallDeferred = false
    private var indexKnown = false
    private var indexedPointer: Any? = null
    private var skipNativeIndex = false
    private var indexRevision = 0L
    private var indexBuildsInFlight = 0
    private val reportedFailures = mutableSetOf<String>()

    private fun report(reason: String, error: Throwable) {
        if (synchronized(reportedFailures) { reportedFailures.add(reason) }) logger("$reason: $error")
    }

    private val pairConstructor: Constructor<*>? by lazy {
        runCatching { contract.loader.loadClass("kotlin.Pair").getConstructor(Any::class.java, Any::class.java) }.getOrNull()
    }

    private val itemIdMethod: Method? = runCatching {
        contract.loadLyricsMethod.parameterTypes.first().getMethod("getId")
    }.getOrNull()

    /** Public Fragment API; used only to avoid adopting destroyed pending views. */
    private val fragmentViewMethod: Method? by lazy {
        runCatching { contract.fragmentResumeMethod.declaringClass.getMethod("getView") }.getOrNull()
    }

    private val fragmentResumedMethod = contract.unavailableFallbackMethod?.let {
        runCatching { it.declaringClass.getMethod("isResumed") }.getOrNull()
    }

    /** Only an open lyrics panel changing items can start waiting on a cold lookup. */
    fun keepLyricsOpenForLookup(appleMusicId: Long): Boolean {
        if (closed || fragmentResumedMethod == null || Looper.myLooper() != Looper.getMainLooper() ||
            currentSong.current()?.details?.appleMusicId != appleMusicId) return false
        val waiting = synchronized(lock) { onlineLyricsWait?.takeIf { it.songId == appleMusicId } }
        if (waiting != null && isActiveOnlineLyricsPanel(waiting)) return automaticLookupCanDeliver(appleMusicId)

        val update = itemUpdate.get() ?: return false
        val previousId = update.extras["lyricResult.previousItemId"] as? Long ?: return false
        val fragment = update.thisObject ?: return false
        if (previousId == appleMusicId || fragmentSongId(fragment) != appleMusicId) return false
        val view = visibleLyricsView(fragment) ?: return false
        val model = contract.fragmentViewModelField.get(fragment) ?: return false
        if (!automaticLookupCanDeliver(appleMusicId)) return false
        synchronized(lock) {
            if (closed || currentSong.current()?.details?.appleMusicId != appleMusicId) return false
            onlineLyricsWait = OnlineLyricsWait(
                appleMusicId,
                WeakReference(fragment),
                WeakReference(view),
                WeakReference(model),
            )
        }
        return true
    }

    private fun visibleLyricsView(fragment: Any): View? {
        if (fragmentResumedMethod?.invoke(fragment) != true) return null
        return (fragmentViewMethod?.invoke(fragment) as? View)?.takeIf {
            it.isAttachedToWindow && it.isShown && it.windowVisibility == View.VISIBLE
        }
    }

    private fun isActiveOnlineLyricsPanel(wait: OnlineLyricsWait): Boolean {
        val fragment = wait.fragment.get() ?: return false
        val view = wait.view.get() ?: return false
        val model = wait.model.get() ?: return false
        return attachedFragment.get() === fragment && vmSnapshot() === model &&
            contract.fragmentViewModelField.get(fragment) === model &&
            fragmentSongId(fragment) == wait.songId && visibleLyricsView(fragment) === view
    }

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
                    trace("ignored mismatched standalone result")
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

    private val loadLyricsHook = object : ModernMethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val instance = param.thisObject ?: return
            if (request != null) return
            val item = param.args.getOrNull(0) ?: return
            val nativeId = readAppleMusicId(item)
            val appleMusicId = itemSongId(item) ?: nativeId
            if (appleMusicId == null || nativeId == null) {
                synchronized(lock) { advanceRequestLocked(); requestId = 0L; requestNativeId = 0L; requestCaptured = false; clearSelectionLocked() }
                return
            }
            runCatching { onNewRequest(instance, appleMusicId, nativeId) }
                .onFailure { report("lyric request capture failed", it) }
        }
    }

    private val setValueHook = object : ModernMethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val receiver = param.thisObject ?: return
            if (!isResultContainer(receiver)) return
            if (publishing.get() == true) return
            if (closed || Looper.myLooper() != Looper.getMainLooper()) return
            val incoming = param.args.getOrNull(0)
            val emptyStamp = incoming?.let { value ->
                postedEmptyGenerations[value].also { postedEmptyGenerations.remove(value) }
            }
            if (emptyStamp != null && synchronized(lock) { emptyStamp < deliveryBoundary }) {
                param.result = null
                return
            }
            if (currentRequest() && isOurs(incoming)) return
            runCatching {
                // Recover only an unknown binding. A captured load can lead the
                // metadata cache; disagreement must not relabel its native result.
                val native = nativePointerOf(incoming)
                if (!recoverRequestBinding(native)) return@runCatching
                val stamp = synchronized(lock) { generation }
                if (native != null && !matchesRequest(native)) {
                    // A captured request can lead its owner's raw item ID.
                    // Keep its host Pair without submitting to the old item.
                    if (currentRequest() && matchesCapturedNativeRequest(native)) {
                        synchronized(lock) {
                            if (!closed && generation == stamp) deferredNativeResult = incoming
                        }
                        onReplacementPublished(requestIdSnapshot())
                    }
                    param.result = null
                    return@runCatching
                }
                if (native == null && currentDeferredResult() != null) {
                    param.result = null
                    onReplacementPublished(requestIdSnapshot())
                    return@runCatching
                }
                if (native != null && matchesCapturedNativeRequest(native)) synchronized(lock) {
                    if (generation == stamp) deferredNativeResult = null
                }
                if (native == null) {
                    hydrateStoredResult(receiver)
                    val retained = currentDocument()
                    if (retained != null) {
                        // Pair(null, error) has no request identity. Even its
                        // arrival generation cannot prove which load failed.
                        // It must never downgrade a confirmed current document.
                        rememberSelection(retained)
                        param.result = null
                        onReplacementPublished(requestIdSnapshot())
                        trace("retained current document after empty result")
                        return@runCatching
                    }
                }
                recordNativeOriginal(native)
                if (!currentRequest()) {
                    rememberSelection(native)
                    return@runCatching
                }
                val nativeId = nativeIdForRequest() ?: return@runCatching
                val id = requestIdSnapshot()
                val selection = selectDocument(id, native)
                if (!currentRequest() || synchronized(lock) { generation != stamp }) return@runCatching
                val owner = attachedFragment.get()?.takeIf {
                    fragmentSongId(it) == id && contract.fragmentViewModelField.get(it) === vmSnapshot()
                }
                val document = selection.document
                if (selection.waitingForSource) {
                    // Preserve the native result and its error in LiveData for a terminal fallback.
                    // The Fragment's display hook makes the same decision at installation time.
                    rememberSelection(native)
                    shareInstallDecision(param, true)
                    return@runCatching
                }
                val direct = owner != null && deliverDirect(owner, id, selection.source, document?.let(directDocumentOf))
                if (!allowNativeSubmission) {
                    if (direct) synchronized(lock) { nativeInstallDeferred = true }
                    rememberSelection(native)
                    shareInstallDecision(param, false)
                    return@runCatching
                }
                val submission = if (direct) null else forNativeSubmission(document, id, nativeId)
                if (!direct && submission == null && isSubmissionPending(document)) {
                    rememberSelection(native)
                    shareInstallDecision(param, true)
                    return@runCatching
                }
                if (direct) synchronized(lock) { nativeInstallDeferred = true }
                val effective = if (direct) native else canonical(submission ?: native)
                if (effective != null && !isAlive(effective)) return@runCatching
                val instance = vmSnapshot() ?: return@runCatching
                prepareContext(instance, effective)
                publishing.set(true)
                try { ensureIndex(instance, effective) }
                finally { publishing.set(false) }
                val pair = hostPair(effective, if (effective !== native) null else pairSecond(incoming)) ?: return@runCatching
                rememberSelection(effective)
                param.args[0] = pair
                shareInstallDecision(param, false)
            }.onFailure {
                synchronized(lock) { clearSelectionLocked() }
                report("lyric result selection failed", it)
            }

        }

        override fun afterHookedMethod(param: MethodHookParam) {
            if (!param.extras.containsKey("lyricResult.previousSourceWait")) return
            val previous = param.extras.remove("lyricResult.previousSourceWait") as? Boolean
            if (previous == null) sourceWaitDuringWrite.remove() else sourceWaitDuringWrite.set(previous)
        }
    }

    private fun shareInstallDecision(param: ModernMethodHook.MethodHookParam, waiting: Boolean) {
        param.extras["lyricResult.previousSourceWait"] = sourceWaitDuringWrite.get()
        sourceWaitDuringWrite.set(waiting)
    }

    private val buildIndexHook = object : ModernMethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val instance = param.thisObject ?: return
            if (request != null || instance !== vmSnapshot() || closed) return
            runCatching {
                if (allowNativeSubmission && publishing.get() != true) {
                    val original = param.args.firstOrNull()
                    if (recoverRequestBinding(original)) {
                        if (original == null) containerSnapshot()?.let(::hydrateStoredResult)
                        val selected = currentDocument()
                        if (original != null && !matchesRequest(original) && selected == null) {
                            param.result = null
                            return@runCatching
                        }
                        // A retained document must also survive the native failure
                        // path's subsequent null-index call.
                        if (nativeObserved) param.args[0] = selected
                    }
                }
                synchronized(lock) {
                    val pointer = param.args.firstOrNull()
                    if (indexKnown && indexedPointer === pointer &&
                        (preparingIndex.get() == true || skipNativeIndex)) {
                        // Native follow-up reuse is one-shot. Other native calls
                        // still rebuild, even for the same mutable host pointer.
                        skipNativeIndex = false
                        param.result = null
                        return@runCatching
                    }
                    invalidateIndexLocked()
                    param.extras["lyricResult.indexGeneration"] = generation
                    param.extras["lyricResult.indexRevision"] = indexRevision
                    indexBuildsInFlight++
                }
            }.onFailure {
                synchronized(lock) { invalidateIndexLocked() }
                report("lyric result index selection failed", it)
            }
        }

        override fun afterHookedMethod(param: MethodHookParam) {
            val stamp = param.extras["lyricResult.indexGeneration"] as? Long ?: return
            val revision = param.extras["lyricResult.indexRevision"] as? Long ?: return
            synchronized(lock) {
                indexBuildsInFlight--
                if (closed || param.thisObject !== vm) return
                if (generation != stamp || indexRevision != revision || indexBuildsInFlight != 0) {
                    // An overlapping native build can have touched the same map
                    // after another build completed. Do not reuse either result.
                    invalidateIndexLocked()
                    return
                }
                if (param.throwable == null) {
                    indexedPointer = param.args.firstOrNull()
                    indexKnown = true
                    skipNativeIndex = preparingIndex.get() == true
                }
            }
        }
    }

    private val postValueHook = object : ModernMethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val target = param.thisObject ?: return
            if (closed || !isResultContainer(target)) return
            val value = param.args.firstOrNull() ?: return
            // Observe only: LiveData owns its pending slot, coalescing and main
            // thread runnable. A result ID is verified at delivery, never against
            // an enqueue-time playback cache that can still describe the old song.
            val pointer = runCatching { value.javaClass.getMethod("component1").invoke(value) }.getOrElse { return }
            if (pointer == null) synchronized(lock) {
                if (!closed && container === target) postedEmptyGenerations[value] = generation
            }
        }
    }

    fun attach(fragment: Any, publish: Boolean = true) {
        if (closed || request != null) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { if (!closed) attach(fragment, publish) }
            return
        }
        runCatching {
            val instance = contract.fragmentViewModelField.get(fragment) ?: return
            val id = fragmentSongId(fragment) ?: return
            val publishedId = currentSong.current()?.details?.appleMusicId
            val result = contract.lyricsResultField.get(instance) ?: return
            synchronized(lock) {
                // Keep the observed owner while its native item catches up, but
                // do not adopt another VM through an unrelated stale Fragment.
                if (publishedId != null && publishedId != id && vm !== instance) {
                    pendingFragments.removeAll { it.first.get() == null || it.second.get() == null || it.first.get() === fragment }
                    if (pendingFragments.size >= 16) pendingFragments.removeAt(0)
                    pendingFragments += WeakReference(fragment) to WeakReference(instance)
                    return
                }
                pendingFragments.removeAll { it.first.get() == null || it.second.get() == null || it.first.get() === fragment }
                if (attachedFragment.get() !== fragment && selectedPointer != null) installationPending = true
                attachedFragment = java.lang.ref.WeakReference(fragment)
                if (vm !== instance || container !== result) {
                    advanceRequestLocked()
                    vm = instance
                    container = result
                    requestId = 0L
                    requestNativeId = 0L
                    requestCaptured = false
                    clearSelectionLocked()
                }
            }
            if (publishedId != null && publishedId != id) return
            if (!recoverRequestBinding()) return
            // An old stored document must not prevent attaching the new owner.
            // Only hydrate a live result belonging to the verified current item.
            hydrateStoredResult(result)
            trace("attached observed=$nativeObserved")
            // A result write synchronously invokes the installer. Do not queue
            // another replay from inside a bridge-owned write, even on failure.
            if (publish && publishing.get() != true) onReplacementPublished(id)
        }.onFailure { report("lyric result attachment failed", it) }
    }

    /** Keeps both TTML and the host's null-pointer/embedded fallback out of the current panel. */
    fun deferNativeInstall(fragment: Any, pointer: Any?): Boolean {
        if (closed || request != null || Looper.myLooper() != Looper.getMainLooper()) return false
        if (publishing.get() == true || sourceWaitDuringWrite.get() == false) return false
        return runCatching {
            val instance = vmSnapshot() ?: return@runCatching false
            val id = fragmentSongId(fragment) ?: return@runCatching false
            if (attachedFragment.get() !== fragment || contract.fragmentViewModelField.get(fragment) !== instance ||
                !currentRequest() || requestIdSnapshot() != id || (pointer != null && !matchesRequest(pointer))) {
                return@runCatching false
            }
            val stamp = synchronized(lock) { generation }
            val original = synchronized(lock) { nativeOriginal } ?: pointer
            val waiting = sourceWaitDuringWrite.get() ?: run {
                val selection = selectDocument(id, original)
                if (!currentRequest() || synchronized(lock) { generation != stamp }) return@runCatching false
                val direct = selection.document?.let(directDocumentOf)
                if (!selection.waitingForSource && direct != null && deliverDirect(fragment, id, selection.source, direct)) {
                    synchronized(lock) { nativeInstallDeferred = true }
                }
                selection.waitingForSource
            }
            if (!currentRequest() || synchronized(lock) { generation != stamp }) return@runCatching false
            if (!waiting) return@runCatching false
            synchronized(lock) {
                if (closed || generation != stamp) return@runCatching false
                if (!nativeObserved || nativeOriginal == null && original != null) recordNativeOriginal(original)
                nativeInstallDeferred = true
            }
            holdNative(fragment, id)
            true
        }.onFailure { report("lyric pending source installation guard failed", it) }.getOrDefault(false)
    }

    /** Keep an unowned empty result from switching the current panel to embedded text. */
    fun suppressEmptyInstall(fragment: Any): Boolean {
        if (closed || request != null || Looper.myLooper() != Looper.getMainLooper()) return false
        return runCatching {
            val instance = vmSnapshot() ?: return@runCatching false
            val id = fragmentSongId(fragment) ?: return@runCatching false
            if (attachedFragment.get() !== fragment) return@runCatching false
            if (contract.fragmentViewModelField.get(fragment) !== instance) return@runCatching false
            if (verifiedCurrentId() != id) return@runCatching false
            if (!recoverRequestBinding()) return@runCatching false
            if (!currentRequest() || requestIdSnapshot() != id) return@runCatching false
            val stamp = synchronized(lock) { generation }
            val original = synchronized(lock) { nativeOriginal }
            val nativeId = nativeIdForRequest() ?: return@runCatching false
            val retained = currentDocument() ?: run {
                val selection = selectDocument(id, original)
                val document = selection.document
                if (deliverDirect(fragment, id, selection.source, document?.let(directDocumentOf))) {
                    if (!nativeObserved) recordNativeOriginal(null)
                    synchronized(lock) { nativeInstallDeferred = true }
                    // The host can settle its own empty-result state. The component
                    // already owns the selected document and ignores the native echo.
                    return@runCatching false
                }
                (if (allowNativeSubmission) forNativeSubmission(document, id, nativeId) else original)
                    ?: return@runCatching false
            }
            if (!isAlive(retained) || pointerId(retained) != nativeId) return@runCatching false
            synchronized(lock) {
                if (closed || vm !== instance || generation != stamp || requestId != id ||
                    verifiedCurrentId() != id) return@runCatching false
                // The empty install itself proves that the host has produced a result.
                // Keep a previously observed native document for source arbitration.
                if (!nativeObserved) {
                    nativeOriginal = null
                    nativeObserved = true
                }
                rememberSelection(retained)
                installationPending = true
            }
            // Repair the stored result and its index through the shared channel.
            // Never re-enter the Fragment installer or change its pointer argument.
            onReplacementPublished(id)
            true
        }.onFailure { report("lyric empty installation guard failed", it) }.getOrDefault(false)
    }

    /** A completed native install acknowledges delivery, not merely selection. */
    fun onInstalled(
        fragment: Any,
        pointer: Any?,
        onCurrentInstall: ((Long, Any?) -> Unit)? = null,
    ) {
        if (closed || request != null || Looper.myLooper() != Looper.getMainLooper()) return
        if (onCurrentInstall == null) {
            runCatching {
                if (attachedFragment.get() !== fragment ||
                    contract.fragmentViewModelField.get(fragment) !== vmSnapshot() ||
                    fragmentSongId(fragment) != requestIdSnapshot() ||
                    (pointer != null && !matchesRequest(pointer))) return
                synchronized(lock) {
                    if (pointer === selectedPointer) installationPending = false
                    nativeInstallDeferred = false
                }
            }.onFailure { report("lyric result installation acknowledgement failed", it) }
            return
        }
        runCatching {
            if (attachedFragment.get() !== fragment ||
                contract.fragmentViewModelField.get(fragment) !== vmSnapshot() ||
                fragmentSongId(fragment) != requestIdSnapshot() ||
                verifiedCurrentId() != requestIdSnapshot() || !currentRequest()) return
            if (pointer == null) {
                // The current panel installed its genuine null fallback.
                val id = requestIdSnapshot()
                if (!nativeObserved) {
                    recordNativeOriginal(null)
                    onReplacementPublished(id)
                }
                if (!hasDirect(fragment, id)) synchronized(lock) { nativeInstallDeferred = false }
                onCurrentInstall.invoke(id, null)
                return
            }
            // A late non-null pointer from an older request cannot clear the
            // current component view; only the current request can replace it.
            if (!matchesRequest(pointer)) return
            val id = requestIdSnapshot()
            val direct = hasDirect(fragment, id)
            synchronized(lock) {
                if (pointer === selectedPointer) installationPending = false
                if (!direct) nativeInstallDeferred = false
            }
            onCurrentInstall.invoke(id, pointer)
        }.onFailure { report("lyric result installation acknowledgement failed", it) }
    }

    /** The current playback identity changed; a selection for the old request is dropped. */
    fun onSongChanged(appleMusicId: Long?) {
        synchronized(lock) {
            val changed = appleMusicId != observedPlaybackId
            observedPlaybackId = appleMusicId
            if (changed && onlineLyricsWait?.songId != appleMusicId) onlineLyricsWait = null
            if (changed && appleMusicId != requestId) {
                advanceRequestLocked()
                requestId = 0L
                requestNativeId = 0L
                requestCaptured = false
                clearSelectionLocked()
            }
        }
        if (appleMusicId != null) onReplacementPublished(appleMusicId)
        else mainHandler.post {
            if (!closed && currentSong.current() == null) refreshDirectEntry()
        }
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
            if (::standalone.isInitialized) return@postDelayed
            refreshDirectEntry()
            retryPendingAttachment(appleMusicId)
            if (!closed && verifiedCurrentId() == appleMusicId) {
                selectAndPublish(appleMusicId)
                settleOnlineLyricsWait(appleMusicId)
            }
        }, delayMs)
    }

    private fun settleOnlineLyricsWait(appleMusicId: Long) {
        val wait = synchronized(lock) { onlineLyricsWait?.takeIf { it.songId == appleMusicId } } ?: return
        runCatching {
            val active = isActiveOnlineLyricsPanel(wait)
            val hasDocument = active && requestIdSnapshot() == appleMusicId &&
                (currentDocument() != null || wait.fragment.get()?.let { hasDirect(it, appleMusicId) } == true)
            if (active && !hasDocument && automaticLookupCanDeliver(appleMusicId)) return
            synchronized(lock) {
                if (closed || onlineLyricsWait !== wait) return
                onlineLyricsWait = null
            }
            if (active && !hasDocument && currentSong.current()?.details?.appleMusicId == appleMusicId) {
                val fragment = wait.fragment.get() ?: return
                // This host method checks availability again before entering its own fallback.
                contract.unavailableFallbackMethod?.invoke(fragment)
            }
        }.onFailure { report("lyric online lookup fallback failed", it) }
    }

    private fun retryPendingAttachment(appleMusicId: Long) {
        val candidates = synchronized(lock) { pendingFragments.toList().asReversed() }
        for ((fragmentRef, modelRef) in candidates) {
            runCatching {
                val fragment = fragmentRef.get()
                val expectedModel = modelRef.get()
                if (fragment == null || expectedModel == null) {
                    synchronized(lock) { pendingFragments.removeAll { it.first === fragmentRef } }
                    return@runCatching
                }
                val instance = contract.fragmentViewModelField.get(fragment)
                val view = fragmentViewMethod?.invoke(fragment) as? View
                if (instance !== expectedModel || view == null) {
                    synchronized(lock) { pendingFragments.removeAll { it.first === fragmentRef } }
                    return@runCatching
                }
                if (fragmentSongId(fragment) != appleMusicId) return@runCatching
                // A load capture alone may come from a static/share-lyrics VM.
                // Prefer an existing VM only while its observed panel owner is
                // still live and belongs to this song. A detached/destroyed old
                // panel or an ownerless load must not strand a new candidate.
                val activeModel = vmSnapshot()
                val activeOwner = attachedFragment.get()
                val activeView = activeOwner?.let { fragmentViewMethod?.invoke(it) as? View }
                val activeOwnerLives = activeView != null && activeView.isAttachedToWindow &&
                    contract.fragmentViewModelField.get(activeOwner) === activeModel &&
                    fragmentSongId(activeOwner) == appleMusicId
                if (activeOwnerLives && synchronized(lock) {
                        requestId == appleMusicId && vm === activeModel && vm !== instance &&
                            attachedFragment.get() === activeOwner
                    }) return@runCatching
                if (currentSong.current()?.details?.appleMusicId != appleMusicId) return
                attach(fragment)
                return
            }.onFailure { report("lyric pending owner recovery failed", it) }
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            request = null
            jobs.clear()
            onlineLyricsWait = null
            advanceRequestLocked()
            clearSelectionLocked()
            attachedFragment.clear()
            pendingFragments.clear()
            postedEmptyGenerations.clear()
            vm = null
            container = null
        }
    }

    private fun selectAndPublish(appleMusicId: Long) {
        if (closed) return
        if (!runCatching {
                if (!recoverRequestBinding()) return@runCatching false
                if (handleDeferredResult()) return@runCatching false
                containerSnapshot()?.let(::hydrateStoredResult)
                true
            }.onFailure { report("lyric result recovery failed", it) }.getOrDefault(false)) return
        if (!currentRequest() || requestIdSnapshot() != appleMusicId || !nativeObserved) {
            trace("waiting observed=$nativeObserved callback=$appleMusicId")
            return
        }
        val stamp = synchronized(lock) { generation }
        val instance = vmSnapshot() ?: return
        val fragment = attachedFragment.get()
        // The host installer checks its own item, independently of the VM.
        // Wait for the native item-update callback rather than rewriting it.
        if (fragment != null && (fragmentSongId(fragment) != appleMusicId ||
                contract.fragmentViewModelField.get(fragment) !== instance)) return
        val original = synchronized(lock) { nativeOriginal }
        val deferred = fragment != null && synchronized(lock) { nativeInstallDeferred }
        val retryInstallation = deferred || fragment != null && synchronized(lock) { installationPending }
        val nativeId = nativeIdForRequest() ?: return
        val selection = runCatching { selectDocument(appleMusicId, original) }.getOrElse {
            report("lyric document selection failed", it)
            return
        }
        if (!currentRequest() || instance !== vmSnapshot() || synchronized(lock) { generation != stamp }) return
        if (selection.waitingForSource) return
        val document = selection.document
        if (fragment != null && deliverDirect(fragment, appleMusicId, selection.source, document?.let(directDocumentOf))) {
            synchronized(lock) { nativeInstallDeferred = true }
            return
        }
        val submission = runCatching { forNativeSubmission(document, appleMusicId, nativeId) }.getOrNull()
        if (deferred && submission == null && isSubmissionPending(document)) return
        val chosen = if (allowNativeSubmission) {
            submission ?: currentDocument()?.takeIf { retryInstallation }
        } else original.takeIf { retryInstallation }
        if (chosen != null && (!isAlive(chosen) || pointerId(chosen) != nativeId)) return
        if (chosen == null && !deferred) {
            trace("no prepared replacement")
            return
        }
        val effective = if (allowNativeSubmission) canonical(chosen) else chosen
        val target = containerSnapshot() ?: return
        val storedResult = runCatching { contract.resultValueMethod.invoke(target) }
            .getOrElse { report("lyric saved result read failed", it); return }
        val storedPointer = nativePointerOf(storedResult)
        if (effective === selectionSnapshot() && !retryInstallation && storedPointer === effective) {
            return
        }
        val pair = hostPair(effective, if (deferred && storedPointer === effective) pairSecond(storedResult) else null) ?: return
        if (!currentRequest() || instance !== vmSnapshot() ||
            synchronized(lock) { generation != stamp }) return
        publishing.set(true)
        try {
            prepareContext(instance, effective)
            ensureIndex(instance, effective)
            if (closed || instance !== vmSnapshot() || target !== containerSnapshot() ||
                synchronized(lock) { generation != stamp } || !currentRequest()) return
            rememberSelection(effective)
            contract.setValueMethod.invoke(target, pair)
            trace("published replacement")
        } catch (error: Throwable) {
            // setValue stores before notifying observers. An observer failure
            // cannot roll that write back, so reconcile with the actual value.
            runCatching { reconcileStoredResult(instance, target, stamp) }
                .onFailure {
                    synchronized(lock) {
                        if (!closed && vm === instance && container === target && generation == stamp) invalidateIndexLocked()
                    }
                    report("lyric result reconciliation failed", it)
                }
            report("lyric result submission failed", error)
        } finally { publishing.set(false) }
    }

    private fun canonical(pointer: Any?): Any? {
        val previous = selectionSnapshot() ?: return pointer
        if (pointer == null || !isAlive(previous)) return pointer
        if (!isCurrentSubmission(previous)) return pointer
        // A changed host item ID needs its independently prepared pointer installed.
        if (synchronized(lock) { selectedNativeId } != nativeIdForRequest()) return pointer
        val text = documentOf(pointer) ?: return pointer
        return if (text == synchronized(lock) { selectedDocument }) previous else pointer
    }

    private fun currentRequest(): Boolean {
        val id = requestIdSnapshot()
        if (id <= 0) return false
        return verifiedCurrentId() == id
    }

    private fun verifiedCurrentId(): Long? =
        (currentSong.current()?.details?.appleMusicId ?: fragmentSongId(attachedFragment.get()))
            ?.takeIf { it > 0L }

    private fun nativeIdForRequest(): Long? {
        val id = requestIdSnapshot()
        val fragment = attachedFragment.get()
        val currentNativeId = runCatching {
            if (fragment != null && fragmentSongId(fragment) == id &&
                contract.fragmentViewModelField.get(fragment) === vmSnapshot()) nativeFragmentSongId(fragment)
            else null
        }.getOrNull()
        return currentNativeId?.takeIf { it > 0L }
            ?: synchronized(lock) { requestNativeId.takeIf { it > 0L } }
            ?: id.takeIf { it > 0L }
    }

    /** Fill a missed load binding; never overwrite an explicitly captured request. */
    private fun recoverRequestBinding(pointer: Any? = null): Boolean {
        val fragment = attachedFragment.get()
        val fragmentId = fragmentSongId(fragment)
        val publishedId = currentSong.current()?.details?.appleMusicId
        // A pointer alone never identifies current playback. If load capture
        // missed, the exact owner Fragment can independently corroborate it
        // before metadata catches up. Never override an explicit load capture.
        val corroboratedId = fragmentId?.takeIf {
            pointer != null && isAlive(pointer) && pointerId(pointer) == nativeFragmentSongId(fragment) &&
                contract.fragmentViewModelField.get(fragment) === vmSnapshot() &&
                // A recently published old item can be a stale Fragment with a
                // late result. It cannot overrule the newer playback identity.
                (publishedId == null || publishedId == it || !currentSong.canRebind(it, publishedId))
        }
        synchronized(lock) {
            if (closed || vm == null || container == null) return false
            if (requestId <= 0L || (!requestCaptured && corroboratedId != null && requestId != corroboratedId)) {
                val id = corroboratedId ?: verifiedCurrentId() ?: return false
                // Inference alone is not a new native request: keep pending empty
                // results from this request eligible across binding recovery.
                generation++
                requestId = id
                requestNativeId = if (fragmentId == id) nativeFragmentSongId(fragment) ?: id else id
                requestCaptured = false
                clearSelectionLocked()
            }
        }
        return true
    }

    private fun matchesRequest(pointer: Any): Boolean =
        isAlive(pointer) && pointerId(pointer) == nativeIdForRequest()

    private fun matchesCapturedNativeRequest(pointer: Any): Boolean {
        if (!isAlive(pointer)) return false
        val nativeId = pointerId(pointer) ?: return false
        return synchronized(lock) { !closed && requestCaptured && nativeId == requestNativeId }
    }

    private fun currentDeferredResult(): Any? {
        val value = synchronized(lock) { deferredNativeResult } ?: return null
        val pointer = nativePointerOf(value)
        if (pointer != null && matchesCapturedNativeRequest(pointer)) return value
        synchronized(lock) {
            if (deferredNativeResult === value) deferredNativeResult = null
        }
        return null
    }

    /** A retained result owns this wakeup, whether waiting for its owner or replayed. */
    private fun handleDeferredResult(): Boolean {
        val stamp = synchronized(lock) { generation }
        val value = currentDeferredResult() ?: return false
        val pointer = nativePointerOf(value) ?: return true
        val fragment = attachedFragment.get() ?: return true
        if (fragmentSongId(fragment) != requestIdSnapshot() ||
            contract.fragmentViewModelField.get(fragment) !== vmSnapshot()) return true
        if (!currentRequest() || !matchesRequest(pointer)) return true
        val target = containerSnapshot() ?: return true
        synchronized(lock) {
            if (closed || generation != stamp || container !== target || deferredNativeResult !== value) return true
            deferredNativeResult = null
        }
        // Let setValueHook observe the original result and arbitrate it as usual.
        contract.setValueMethod.invoke(target, value)
        return true
    }

    /** A result without an ID can fill an empty state, but cannot disprove a usable document. */
    private fun hydrateStoredResult(result: Any) {
        if (!currentRequest()) return
        val value = contract.resultValueMethod.invoke(result) ?: return
        val pointer = nativePointerOf(value)
        if (pointer != null && !matchesRequest(pointer)) return
        // Re-read even after an observed empty result: a later native write may
        // have bypassed interception. Never mistake our selected replacement
        // for the native original used in automatic quality arbitration.
        if (nativeObserved && (pointer == null || pointer === selectionSnapshot())) return
        recordNativeOriginal(pointer)
        rememberSelection(pointer)
    }

    private fun currentDocument(): Any? = selectionSnapshot()?.takeIf(::matchesRequest)
        ?: synchronized(lock) { nativeOriginal }?.takeIf(::matchesRequest)

    private fun pointerId(pointer: Any): Long? = runCatching {
        val native = contract.pointerGetMethod.invoke(pointer) ?: return@runCatching null
        (contract.pointerAdamIdMethod.invoke(native) as Number).toLong()
    }.getOrNull()

    private fun prepareContext(instance: Any, pointer: Any?) {
        if (!allowNativeSubmission || pointer == null || documentOf(pointer) == null) return
        val native = contract.pointerGetMethod.invoke(pointer) ?: return
        synchronized(lock) { invalidateIndexLocked() }
        contract.pointerScriptMethod.invoke(native, contract.systemLyricsLanguageMethod.invoke(instance))
    }

    private fun ensureIndex(instance: Any, pointer: Any?) {
        val previous = preparingIndex.get()
        preparingIndex.set(true)
        try { contract.buildIndexMethod.invoke(instance, pointer) }
        finally { if (previous == null) preparingIndex.remove() else preparingIndex.set(previous) }
    }

    private fun reconcileStoredResult(instance: Any, target: Any, stamp: Long) {
        fun ownsSession(): Boolean = synchronized(lock) {
            !closed && vm === instance && container === target && generation == stamp
        }
        if (!ownsSession()) return
        val value = contract.resultValueMethod.invoke(target)
        // Recovery must distinguish a real empty result from a failed read.
        val pointer = value?.javaClass?.getMethod("component1")?.invoke(value)
        if (!ownsSession()) return
        if (pointer != null && !isAlive(pointer)) {
            synchronized(lock) { if (ownsSession()) invalidateIndexLocked() }
            return
        }
        if (!ownsSession()) return
        rememberSelection(pointer)
        ensureIndex(instance, pointer)
    }

    private fun invalidateIndexLocked() {
        indexKnown = false
        indexedPointer = null
        skipNativeIndex = false
        indexRevision++
    }

    /** Binding recovery may change generation without starting a different request. */
    private fun advanceRequestLocked() {
        generation++
        deliveryBoundary = generation
    }

    private fun isResultContainer(receiver: Any): Boolean = receiver === containerSnapshot()

    private fun isOurs(value: Any?): Boolean {
        val chosen = selectionSnapshot() ?: return false
        return nativePointerOf(value) === chosen
    }

    private fun onNewRequest(instance: Any, appleMusicId: Long, nativeId: Long) {
        synchronized(lock) {
            if (closed) return
            if (vm !== instance) {
                vm = instance
                attachedFragment.clear()
                advanceRequestLocked()
                clearSelectionLocked()
            }
            container = containerOf(instance)
            advanceRequestLocked()
            requestId = appleMusicId
            requestNativeId = nativeId
            requestCaptured = true
            clearSelectionLocked()
        }
    }

    private fun recordNativeOriginal(native: Any?) {
        synchronized(lock) { nativeOriginal = native; nativeObserved = true }
    }

    private fun rememberSelection(pointer: Any?) {
        val document = pointer?.let { runCatching { documentOf(it) }.getOrNull() }
        val nativeId = pointer?.let(::pointerId)
        synchronized(lock) {
            if (selectedPointer !== pointer) installationPending = pointer != null
            selectedPointer = pointer
            selectedDocument = document
            selectedNativeId = nativeId
        }
    }

    private fun clearSelectionLocked() {
        nativeOriginal = null
        nativeObserved = false
        deferredNativeResult = null
        selectedPointer = null
        selectedDocument = null
        selectedNativeId = null
        installationPending = false
        nativeInstallDeferred = false
        invalidateIndexLocked()
    }

    private fun vmSnapshot(): Any? = synchronized(lock) { vm }
    private fun containerSnapshot(): Any? = synchronized(lock) { container }
    private fun selectionSnapshot(): Any? = synchronized(lock) { selectedPointer }
    private fun requestIdSnapshot(): Long = synchronized(lock) { requestId }

    private fun containerOf(instance: Any): Any? =
        runCatching { contract.lyricsResultField.get(instance) }.getOrNull()

    private fun readAppleMusicId(item: Any): Long? = itemIdMethod
        ?.let { method -> runCatching { method.invoke(item) as? String }.getOrNull() }
        ?.toLongOrNull()
        ?.takeIf { it > 0L }

    /** Pair members are read by name so no module/host Kotlin type is assumed. */
    private fun nativePointerOf(value: Any?): Any? = value
        ?.let { runCatching { it.javaClass.getMethod("component1").invoke(it) }.getOrNull() }

    private fun pairSecond(value: Any?): Any? = value
        ?.let { runCatching { it.javaClass.getMethod("component2").invoke(it) }.getOrNull() }

    /** Builds the host Pair the native observer expects, through the host loader. */
    private fun hostPair(pointer: Any?, error: Any? = null): Any? =
        pairConstructor?.let { runCatching { it.newInstance(pointer, error) }.getOrNull() }

    private fun install(registration: HookRegistrationScope, itemUpdateMethod: Method): Boolean {
        val hooks = listOf(
            itemUpdateMethod to object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.extras["lyricResult.previousItemId"] = fragmentSongId(param.thisObject)
                    if (fragmentResumedMethod != null) {
                        param.extras["lyricResult.outerItemUpdate"] = itemUpdate.get()
                        itemUpdate.set(param)
                    }
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (itemUpdate.get() === param) {
                        val outer = param.extras.remove("lyricResult.outerItemUpdate") as? ModernMethodHook.MethodHookParam
                        if (outer == null) itemUpdate.remove() else itemUpdate.set(outer)
                    }
                    if (param.throwable != null) return
                    val fragment = param.thisObject ?: return
                    runCatching {
                        val previousId = param.extras["lyricResult.previousItemId"] as? Long
                        val id = fragmentSongId(fragment)
                        if (previousId != null && id != null && id != previousId &&
                            contract.fragmentViewModelField.get(fragment) === vmSnapshot()) {
                            synchronized(lock) {
                                // Retire only the request for the item the host
                                // replaced. A leading capture for the new (or a
                                // later) item must survive this callback.
                                if (requestId == previousId) {
                                    advanceRequestLocked()
                                    requestId = 0L
                                    requestNativeId = 0L
                                    requestCaptured = false
                                    clearSelectionLocked()
                                }
                            }
                        }
                        attach(fragment)
                    }.onFailure { report("lyric result item-update recovery failed", it) }
                }
            },
            contract.fragmentResumeMethod to object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable == null) param.thisObject?.let {
                        attach(it)
                    }
                }
            },
            contract.loadLyricsMethod to loadLyricsHook,
            contract.setValueMethod to setValueHook,
            contract.postValueMethod to postValueHook,
            contract.buildIndexMethod to buildIndexHook,
            contract.clearedMethod to object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val instance = param.thisObject ?: return
                    synchronized(lock) {
                        pendingFragments.removeAll { reference ->
                            reference.first.get() == null || reference.second.get() == null || reference.second.get() === instance
                        }
                    }
                    request?.takeIf { it.instance === instance }?.receiver?.reset()
                    if (param.thisObject !== vmSnapshot()) return
                    synchronized(lock) {
                        advanceRequestLocked()
                        requestId = 0L
                        requestNativeId = 0L
                        requestCaptured = false
                        clearSelectionLocked()
                        vm = null
                        container = null
                        attachedFragment.clear()
                        onlineLyricsWait = null
                    }
                    currentSong.current()?.details?.appleMusicId?.let(::onReplacementPublished)
                }
            },
        )
        for ((method, callback) in hooks) {
            val hooked = runCatching {
                method.isAccessible = true
                ModernXposedRuntime.hookMethod(method, callback, registration)
            }.getOrDefault(false)
            if (!hooked) {
                logger("lyric result submission hook failed: $method")
                return false
            }
        }
        registration.onClose { close() }
        return true
    }

    companion object {
        fun create(
            symbols: TargetSymbolResolver,
            registration: HookRegistrationScope,
            currentSong: CurrentSongIdentityCache,
            fragmentSongId: (Any?) -> Long?,
            nativeFragmentSongId: (Any?) -> Long?,
            itemSongId: (Any) -> Long?,
            selectDocument: (Long, Any?) -> LyricsDocumentSelection,
            allowNativeSubmission: Boolean,
            forNativeSubmission: (Any?, Long, Long) -> Any?,
            isSubmissionPending: (Any?) -> Boolean,
            holdNative: (Any, Long) -> Unit,
            deliverDirect: (Any, Long, String, OpaqueTtmlParser.Document?) -> Boolean,
            hasDirect: (Any, Long) -> Boolean,
            refreshDirectEntry: () -> Unit,
            automaticLookupCanDeliver: (Long) -> Boolean,
            isAlive: (Any?) -> Boolean,
            isCurrentSubmission: (Any) -> Boolean,
            documentOf: (Any) -> String?,
            directDocumentOf: (Any) -> OpaqueTtmlParser.Document?,
            logger: (String) -> Unit,
            standalone: Boolean = false,
        ): LyricsResultSubmissionBridge? {
            val contract = LyricsResultSubmissionContract.create(symbols, logger, standalone) ?: return null
            val bridge = LyricsResultSubmissionBridge(
                contract = contract,
                currentSong = currentSong,
                fragmentSongId = fragmentSongId,
                nativeFragmentSongId = nativeFragmentSongId,
                itemSongId = itemSongId,
                selectDocument = selectDocument,
                allowNativeSubmission = allowNativeSubmission,
                forNativeSubmission = forNativeSubmission,
                isSubmissionPending = isSubmissionPending,
                holdNative = holdNative,
                deliverDirect = deliverDirect,
                hasDirect = hasDirect,
                refreshDirectEntry = refreshDirectEntry,
                automaticLookupCanDeliver = automaticLookupCanDeliver,
                isAlive = isAlive,
                isCurrentSubmission = isCurrentSubmission,
                documentOf = documentOf,
                directDocumentOf = directDocumentOf,
                logger = logger,
                mainHandler = Handler(Looper.getMainLooper()),
            )
            if (standalone) {
                if (bridge.itemIdMethod == null) return null
                registration.onClose(bridge::close)
                bridge.installStandalone(registration)
                return bridge
            }
            val itemUpdate = symbols.resolve(AppleMusicSymbols.LyricsItemUpdateMethod)
            if (itemUpdate !is TargetResolution.Found || itemUpdate.match != SymbolMatch.VERSION_PROFILE ||
                itemUpdate.profileId != contract.profileId) {
                logger("lyric result submission requires the exact item-update entry: ${itemUpdate.summary}")
                return null
            }
            if (bridge.pairConstructor == null || bridge.itemIdMethod == null || bridge.fragmentViewMethod == null) {
                logger("lyric result submission public Pair, item ID or Fragment view API unavailable")
                return null
            }
            return bridge.takeIf { it.install(registration, itemUpdate.value) }
        }
    }
}

