package dev.amenhancer.module.hook

import android.content.Context
import android.content.res.Resources
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.Trace
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.recyclerview.widget.RecyclerView
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.hook.tabletmedia.LyricsAudioOutput
import dev.amenhancer.module.lyrics.ChineseLyricsPronunciation
import dev.amenhancer.module.lyrics.LyricsPlaybackControls
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.LyricsInlinePronunciationAlignment
import dev.amenhancer.module.model.LyricsTypographyOverrides
import io.github.zennmn.lyrickt.DefaultLyricInkTheme
import io.github.zennmn.lyrickt.InlinePronunciationLayout
import io.github.zennmn.lyrickt.LyricInkTheme
import io.github.zennmn.lyrickt.LyricTypography
import io.github.zennmn.lyrickt.NativeLyricsView
import io.github.zennmn.lyrickt.TtmlLyricsParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Hosts the extracted Fantastic lyric view inside the exact Apple Music
 * Fragment. The native adapter stays installed as the data source and the
 * fallback surface. The replacement takes over layout after it has both a
 * parsed document and an authoritative player sample.
 */
internal class AppleMusicLyricsComponentTarget(
    private val profile: AppleMusicHostProfile,
    private val loader: ClassLoader,
    private val currentSong: CurrentSongIdentityCache,
    private val typefaceSession: LyricsTypefaceSession,
    private val controls: LyricsPlaybackControls?,
    private val installMenu: (HookRegistrationScope, LyricsComponentPresentation) -> TargetCapabilityInstall,
) {
    private data class Delivery(
        val appleMusicId: Long?,
        val ttml: String?,
        val serial: Long,
        val source: String = CustomLyricsSources.AM_NATIVE,
        val direct: OpaqueTtmlParser.Document? = null,
        val onFallback: (() -> Unit)? = null,
    )
    fun standaloneLyrics(root: View, id: Long): PlaybackLyrics? =
        sessions.values.firstNotNullOfOrNull { it.standaloneLyrics(root, id) }

    private data class Prepared(
        val source: io.github.zennmn.lyrickt.LyricSong,
        val song: NativeLyricsView.PreparedSong,
        val annotations: LyricsComponentPresentation.Annotations,
        val chinesePronunciation: Boolean,
        val direct: Boolean,
        val plainText: Boolean,
        val audioOffsetMs: Long,
    )
    private data class Sample(val player: Any, val positionMs: Long, val playing: Boolean)
    private data class PendingSeek(val targetMs: Long, val originMs: Long, val requestedAt: Long)
    private data class LyricViewport(
        val focusCenter: Float?,
        val typography: LyricTypography,
        val handsetScrollOffsetPx: Int? = null,
    )
    private data class TabletTypographyMetrics(
        val playerWidth: Int,
        val playerHeight: Int,
        val lyricWidth: Int,
        val rightClearance: Int,
        val density: Float,
        val fontScale: Float,
    )

    private val main = Handler(Looper.getMainLooper())
    private val parserScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var presentation: LyricsComponentPresentation? = null
    private val nativeTranslationState by lazy { LyricsComponentPresentation.nativeTranslationState(profile, loader) }
    private val sessions = WeakHashMap<Any, Session>()
    private val deliveries = WeakHashMap<Any, Delivery>()
    private val replayTargets = HashMap<View, Session>()
    private var deliverySerial = 0L
    private var installedResult: TargetCapabilityInstall? = null
    private lateinit var lifecycle: FragmentLyricsRuntimeContract
    private lateinit var playback: PlaybackContract
    private var localClock: AppleMusicLyricsLocalClock? = null

    @Synchronized
    fun install(): TargetCapabilityInstall {
        installedResult?.let { return it }
        if (!profile.supportsLyricsComponent) {
            return TargetCapabilityInstall.Unsupported("Lyrics component has no exact host contract for ${profile.id}")
        }
        val lifecycleNames = profile.document.optJSONObject("fragmentLyricsRuntime")
            ?: return TargetCapabilityInstall.Unsupported("fragmentLyricsRuntime is missing")
        val playbackNames = profile.document.optJSONObject("lyricsComponent")
            ?: return TargetCapabilityInstall.Unsupported("lyricsComponent is missing")
        val scope = HookRegistrationScope()
        return try {
            check(playbackNames.getInt("contractVersion") == 4)
            lifecycle = FragmentLyricsRuntimeContract(
                profile,
                FragmentProfileMembers(loader, lifecycleNames, "fragmentLyricsRuntime", FragmentDualPaneInventory.lyrics(profile.usesLegacyLyrics)),
            )
            playback = PlaybackContract(
                FragmentProfileMembers(
                    loader,
                    playbackNames,
                    "lyricsComponent",
                    FragmentMemberRequirements(
                        methods = setOf(
                            "mediaBrowser", "mediaPosition", "isPlaying", "playWhenReady", "seek", "play",
                            "playerEvents", "hasPlayerEvent",
                            "addChromeScrollListener", "removeChromeScrollListener", "chromeScrollState", "chromeScrolled",
                        ),
                        fields = setOf(
                            "listenerFragment", "playerEventFlags", "chromeScrollListeners",
                            "nativeAdapter", "translationSelected", "pronunciationSelected",
                        ),
                    ),
                ),
            )
            localClock = AppleMusicLyricsLocalClock.resolve(profile, loader)
            check(ModernXposedRuntime.hookMethod(lifecycle.createView, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    val fragment = param.thisObject ?: return
                    val root = param.result as? View ?: return
                    onMain { attachFragment(fragment, root) }
                }
            }, scope)) { "PlayerLyricsViewFragment.onCreateView hook was rejected" }
            check(ModernXposedRuntime.hookMethod(lifecycle.resume, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    val fragment = param.thisObject ?: return
                    onMain { sessions[fragment]?.resume() }
                }
            }, scope)) { "PlayerLyricsViewFragment.onResume hook was rejected" }
            check(ModernXposedRuntime.hookMethod(lifecycle.destroyView, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val fragment = param.thisObject ?: return
                    onMain { sessions.remove(fragment)?.close() }
                }
            }, scope)) { "PlayerLyricsViewFragment.onDestroyView hook was rejected" }
            check(ModernXposedRuntime.hookMethod(playback.playerEvents, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (Build.VERSION.SDK_INT < 29 || !Trace.isEnabled()) return
                    param.extras[NATIVE_EVENTS_TRACE] = true
                    Trace.beginSection("AM++/lyrics/native-player-events")
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.extras[NATIVE_EVENTS_TRACE] == true) Trace.endSection()
                    if (param.throwable != null) return
                    onMain { playerEventsChanged(param) }
                }
            }, scope)) { "Native player event hook was rejected" }
            check(ModernXposedRuntime.hookMethod(
                ViewGroup::class.java.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java),
                object : ModernMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        // Forward only gestures that the native overlay sends to its lyric list.
                        val session = replayTargets[param.thisObject as View] ?: return
                        param.result = session.dispatchReplayedTouch(param.args[0] as MotionEvent)
                    }
                },
                scope,
            )) { "Native lyric gesture replay hook was rejected" }

            val songSubscription = currentSong.addListener {
                onMain { onPublishedSong(currentSong.current()?.details?.appleMusicId) }
            }
            scope.onClose(songSubscription::close)
            scope.onClose {
                parserScope.cancel()
                onMain {
                    sessions.values.toList().forEach(Session::close)
                    sessions.clear()
                    deliveries.clear()
                }
            }
            val presentationScope = HookRegistrationScope()
            scope.onClose(presentationScope::close)
            val candidate = LyricsComponentPresentation.create(profile, loader, presentationScope) { fragment ->
                onMain { sessions[fragment]?.pronunciationLayoutChanged() }
            }
            if (candidate != null) {
                val menu = installMenu(presentationScope, candidate)
                if (menu is TargetCapabilityInstall.Active) {
                    presentation = candidate
                    presentationScope.activate()
                } else {
                    ModernXposedRuntime.log("Fantastic lyric menu unavailable: ${menu.message}")
                }
            }
            if (presentation == null) presentationScope.close()
            scope.activate()
            TargetCapabilityInstall.Active(
                "Fantastic lyric view lifecycle and player clock installed; " + profile.id,
            ).also { installedResult = it }
        } catch (error: Throwable) {
            scope.close()
            TargetCapabilityInstall.Degraded(
                "Fantastic lyric view bridge failed; " + profile.id + ": " +
                    (error.message ?: error.javaClass.simpleName),
            ).also { installedResult = it }
        }
    }

    fun translationActive(fragment: Any): Boolean =
        presentation?.translationActive(fragment) ?: (nativeTranslationState?.invoke(fragment) == true)

    /** Called on the main thread with the final selected native or replacement TTML. */
    fun onInstalled(fragment: Any, appleMusicId: Long?, ttml: String?) {
        onMain { deliver(fragment, appleMusicId, ttml) }
    }

    fun holdNative(fragment: Any, appleMusicId: Long) {
        if (currentSong.current()?.details?.appleMusicId == appleMusicId) sessions[fragment]?.holdNative(appleMusicId)
    }

    /** The result bridge offers text after validating the current lyric fragment and item. */
    fun offerDirect(fragment: Any, appleMusicId: Long, source: String, document: OpaqueTtmlParser.Document?, onFallback: () -> Unit): Boolean {
        if (Looper.myLooper() !== main.looper || currentSong.current()?.details?.appleMusicId != appleMusicId) return false
        val session = sessions[fragment] ?: return false
        if (document == null) {
            if (session.hasDirect(appleMusicId)) {
                val native = deliveries[fragment]?.takeIf { it.appleMusicId == appleMusicId }
                if (native != null) {
                    session.releaseNativeHold()
                    session.submit(native)
                } else session.clearDocument()
            }
            return false
        }
        if (!supportsDirect() || session.rejectedDirect(appleMusicId, document.ttml)) return false
        return session.offerDirect(appleMusicId, source, document, onFallback)
    }

    fun hasDirect(fragment: Any, appleMusicId: Long): Boolean =
        sessions[fragment]?.hasDirect(appleMusicId) == true

    fun supportsDirect(): Boolean = presentation != null

    /**
     * The native installer can return early. Only relay a timed document once
     * the native Fragment has accepted it. A null pointer allows embedded fallback.
     */
    fun ownsInstalledPointer(fragment: Any, pointer: Any?): Boolean {
        if (pointer == null) return true
        if (!::lifecycle.isInitialized || !lifecycle.createView.declaringClass.isInstance(fragment)) return false
        val installed = lifecycle.installedPointer ?: return false
        return runCatching { installed.get(fragment) }.getOrNull() === pointer
    }

    private fun deliver(fragment: Any, appleMusicId: Long?, ttml: String?) {
        if (!lifecycle.createView.declaringClass.isInstance(fragment)) return
        val previous = deliveries[fragment]
        val session = sessions[fragment]
        if (appleMusicId != null && session != null && !session.hasDirect(appleMusicId)) session.releaseNativeHold()
        session?.updateNativeVisibility()
        if (previous != null && previous.appleMusicId == appleMusicId && previous.ttml == ttml) {
            session?.refreshPresentation()
            session?.refreshOffset()
            return
        }
        val delivery = Delivery(appleMusicId, ttml?.takeIf(String::isNotBlank), ++deliverySerial)
        deliveries[fragment] = delivery
        session?.acceptNative(delivery)
    }

    private fun attachFragment(fragment: Any, root: View) {
        sessions.remove(fragment)?.close()
        val created = runCatching {
            val binding = checkNotNull(lifecycle.bindingField.get(fragment))
            val recycler = checkNotNull(lifecycle.recycler.get(binding) as? View)
            // The host RecyclerView belongs to the host class loader. Treat it
            // as a framework View and never expose its class across loaders.
            val gradients = checkNotNull(lifecycle.gradients.get(binding) as? FrameLayout)
            check(recycler.parent === gradients)
            Session(fragment, root, recycler, gradients)
        }.onFailure {
            ModernXposedRuntime.log("Fantastic lyric view mount contract failed", it)
        }.getOrNull() ?: return
        sessions[fragment] = created
        created.start()
        deliveries[fragment]?.let(created::submit)
    }

    private fun playerEventsChanged(param: ModernMethodHook.MethodHookParam) {
        val callback = param.thisObject ?: return
        val fragment = runCatching { playback.listenerFragment.get(callback) }.getOrNull() ?: return
        val session = sessions[fragment] ?: return
        val flags = runCatching { playback.playerEventFlags.get(param.args.getOrNull(1)) }.getOrNull() ?: return
        val discontinuity = runCatching {
            playback.hasPlayerEvent.invoke(flags, POSITION_DISCONTINUITY_EVENT) == true
        }.getOrDefault(false)
        val playingChanged = runCatching {
            playback.hasPlayerEvent.invoke(flags, IS_PLAYING_CHANGED_EVENT) == true
        }.getOrDefault(false)
        if (discontinuity || playingChanged) session.onPlayerClockChanged(discontinuity)
        if (playingChanged && Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()) {
            val playing = runCatching {
                val player = playback.mediaBrowser.invoke(fragment)
                playback.isPlaying.invoke(player) as Boolean
            }.getOrNull()
            if (playing != null) Trace.setCounter("AM++/player/isPlaying", if (playing) 1L else 0L)
        }
    }

    private fun onPublishedSong(appleMusicId: Long?) {
        sessions.entries.toList().forEach { (fragment, session) ->
            if (session.belongsToAnotherSong(appleMusicId)) {
                session.releaseNativeHold()
                val native = deliveries[fragment]?.takeIf { appleMusicId != null && it.appleMusicId == appleMusicId }
                if (native != null) session.submit(native) else {
                    deliveries.remove(fragment)
                    session.clearDocument()
                }
            }
        }
    }

    private inline fun onMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() === main.looper) block() else main.post { block() }
    }

    private class PlaybackContract(private val members: FragmentProfileMembers) {
        val mediaBrowser = members.method("mediaBrowser")
        val mediaPosition = members.method("mediaPosition")
        val isPlaying = members.method("isPlaying")
        val playWhenReady = members.method("playWhenReady")
        val seek = members.method("seek")
        val play = members.method("play")
        val playerEvents = members.method("playerEvents")
        val hasPlayerEvent = members.method("hasPlayerEvent")
        val listenerFragment = members.field("listenerFragment")
        val playerEventFlags = members.field("playerEventFlags")
        val addChromeScrollListener = members.method("addChromeScrollListener")
        val removeChromeScrollListener = members.method("removeChromeScrollListener")
        val chromeScrollState = members.method("chromeScrollState")
        val chromeScrolled = members.method("chromeScrolled")
        val chromeScrollListeners = members.field("chromeScrollListeners")
        val nativeAdapter = members.field("nativeAdapter")
        val translationSelected = members.field("translationSelected")
        val pronunciationSelected = members.field("pronunciationSelected")
    }

    private inner class Session(
        fragment: Any,
        private val root: View,
        private val nativeList: View,
        private val hostContainer: FrameLayout,
    ) : AutoCloseable {
        private val fragmentRef = WeakReference(fragment)
        private val component = NativeLyricsView(
            root.context, AppleMusicLyricsTypefaceTheme(root.context, typefaceSession), applyViewportFade = false,
        ).apply { wordLeadMs = 50L }
        private val listLayout = nativeList.layoutParams as FrameLayout.LayoutParams
        private val nativeRowTopPadding = lyricDimension("lyrics_text_padding_top", 2)
        private val nativeStaticTopMargin = lyricDimension("lyrics_static_top_margin", 30)
        private val handler = Handler(Looper.getMainLooper())
        private var typefaceObservation: AutoCloseable? = null
        private var nativeVisibility = View.VISIBLE
        private var closed = false
        private var mounted = false
        private var ownsDisplay = false
        private var nativeHoldSongId: Long? = null
        private var ticking = false
        private var delivery: Delivery? = null
        private var prepared: Prepared? = null
        private var failedDirect: Pair<Long?, String?>? = null
        private var parseJob: Job? = null
        // Delivery can already refer to the next source while its document is being prepared.
        private var displayedDelivery: Delivery? = null
        private val documentId get() = displayedDelivery?.appleMusicId
        private val displayOwner = Any()
        private var playbackObservation: AutoCloseable? = null
        private var outputObservation: AutoCloseable? = null
        private var deviceKey: String? = null
        private var globalOffsetMs = 0
        private var deviceOffsetMs: Int? = null
        private var publishedOffsetMs: Long? = null
        private var userOffsetMs = 0L
        private var localEc3 = false
        private var customEnabled = false
        private var lastPlayer: WeakReference<Any>? = null
        private var lastPosition = NO_POSITION
        private var lastSampleAt = 0L
        private var lastPlaying = false
        private var nativePositionSupplier: Any? = null
        private var forceDiscontinuity = false
        private var pendingSeek: PendingSeek? = null
        private var queuedSeek: Long? = null
        private val dispatchQueuedSeek = Runnable {
            val target = queuedSeek ?: return@Runnable
            queuedSeek = null
            performSeek(target)
        }
        private val dispatchSeekAfterFrame = Runnable { handler.post(dispatchQueuedSeek) }
        private val sourceLocation = IntArray(2)
        private val componentLocation = IntArray(2)
        private var chromeScrollListener: Any? = null
        private var viewport: FragmentTabletDualPaneSession? = null
        private var viewportObservation: AutoCloseable? = null
        private var typographyMetrics: TabletTypographyMetrics? = null
        private var appliedViewport = HANDSET_VIEWPORT
        private var showingPlainText = false
        private var typographyOverrides = LyricsTypographyOverrides()
        private var displayedDocument: Prepared? = null
        private var hideChinesePronunciation = false
        private var waitingForViewport: ViewTreeObserver? = null
        private val viewportLayout = ViewTreeObserver.OnGlobalLayoutListener { scheduleViewportRefresh() }
        private val refreshViewport = Runnable {
            if (closed || !hostContainer.isAttachedToWindow) return@Runnable
            runCatching {
                bindViewport()
                if (mounted) readViewport()?.let(::applyViewport)
                if (prepared != null) schedule()
            }.onFailure { ModernXposedRuntime.log("Fantastic lyric viewport update failed", it) }
        }
        private var userScrolling = false
        private val chromeScrollRelay = object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                val listener = chromeScrollListener ?: return
                when (newState) {
                    RecyclerView.SCROLL_STATE_DRAGGING -> {
                        userScrolling = true
                        playback.chromeScrollState.invoke(listener, nativeList, newState)
                    }
                    RecyclerView.SCROLL_STATE_IDLE -> finishChromeScroll()
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val listener = chromeScrollListener ?: return
                if (userScrolling && dy != 0) playback.chromeScrolled.invoke(listener, nativeList, dx, dy)
            }
        }
        private val tick = object : Runnable {
            override fun run() {
                if (closed) {
                    ticking = false
                    return
                }
                runCatching {
                    syncNativeAnnotations()
                    sampleAndDraw()
                }.onFailure {
                    ModernXposedRuntime.log("Fantastic lyric view clock failed", it)
                    failDocument()
                }
                if (!ticking || !shouldTick()) {
                    ticking = false
                    return
                }
                handler.postDelayed(this, CLOCK_INTERVAL_MS)
            }
        }
        private val layout = View.OnLayoutChangeListener { view, l, t, r, b, oldL, oldT, oldR, oldB ->
            updateNativeVisibility()
            val changed = l != oldL || t != oldT || r != oldR || b != oldB
            if (changed && (viewport != null || view === root || prepared != null)) {
                scheduleViewportRefresh()
            }
        }
        private val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                scheduleViewportRefresh()
                if (shouldTick()) schedule()
            }
            override fun onViewDetachedFromWindow(view: View) {
                handler.removeCallbacks(refreshViewport)
                stopWaitingForViewport()
                stopClock()
            }
        }

        fun start() {
            outputObservation = LyricsAudioOutput.observe(root.context) { route ->
                if (!closed) {
                    deviceKey = route.stableKey
                    refreshOffset()
                }
            }
            playbackObservation = controls?.observe { if (!closed) refreshOffset() }
            typefaceObservation = typefaceSession.observeTypeface {
                if (!closed) component.refreshTypeface()
            }
            hostContainer.addOnLayoutChangeListener(layout)
            hostContainer.addOnAttachStateChangeListener(attachListener)
            root.addOnLayoutChangeListener(layout)
            root.addOnAttachStateChangeListener(attachListener)
            bindViewport()
        }

        fun resume() {
            scheduleViewportRefresh()
            applyConfiguration()
            if (delivery?.ttml != null || prepared != null || pendingSeek != null) schedule()
        }

        fun pronunciationLayoutChanged() {
            if (mounted) applyViewport(appliedViewport)
        }

        fun updateNativeVisibility() {
            if ((!ownsDisplay && nativeHoldSongId == null) || nativeList.visibility == View.GONE) return
            nativeVisibility = nativeList.visibility
            // INVISIBLE still lets the host RecyclerView lay out and bind rows.
            // The constrained gradient frame and the replacement retain the viewport.
            trace("AM++/lyrics/hide-native-list") { nativeList.visibility = View.GONE }
        }

        fun holdNative(id: Long) {
            if (closed) return
            if (!ownsDisplay && nativeHoldSongId == null) nativeVisibility = nativeList.visibility
            nativeHoldSongId = id
            if (belongsToAnotherSong(id)) clearDocument()
            updateNativeVisibility()
        }

        fun releaseNativeHold() {
            if (nativeHoldSongId == null) return
            nativeHoldSongId = null
            if (!ownsDisplay && nativeList.visibility == View.GONE) nativeList.visibility = nativeVisibility
        }

        fun hasDirect(id: Long): Boolean = delivery?.let { it.appleMusicId == id && it.onFallback != null } == true

        fun rejectedDirect(id: Long, ttml: String): Boolean = failedDirect == (id to ttml)

        fun offerDirect(id: Long, source: String, document: OpaqueTtmlParser.Document, onFallback: () -> Unit): Boolean {
            if (closed) return false
            val current = delivery
            if (current?.onFallback != null && current.appleMusicId == id && current.ttml == document.ttml) {
                delivery = current.copy(source = source, onFallback = onFallback)
                if (displayedDelivery?.serial == current.serial) bindDisplayedSource()
                return true
            }
            failedDirect = null
            holdNative(id)
            trace("AM++/lyrics/direct-document") {
                submit(Delivery(id, document.ttml, ++deliverySerial, source, document, onFallback))
            }
            return true
        }

        fun acceptNative(next: Delivery) {
            if (delivery?.onFallback != null && (delivery?.appleMusicId == next.appleMusicId ||
                    currentSong.current()?.details?.appleMusicId != next.appleMusicId)) {
                refreshPresentation()
                return
            }
            if (failedDirect?.let { (id, ttml) -> id == next.appleMusicId && ttml == next.ttml } == true) return
            submit(next)
        }

        fun refreshPresentation() {
            val fragment = fragmentRef.get() ?: return
            presentation?.refresh(fragment)
        }

        private fun setPresentation(document: Prepared) {
            displayedDocument = document
            hideChinesePronunciation = TargetConfigClient.currentSettings().hideChinesePronunciation
            val fragment = fragmentRef.get() ?: return
            val annotations = if (hideChinesePronunciation && document.chinesePronunciation) {
                document.annotations.copy(pronunciation = false)
            } else document.annotations
            presentation?.apply(fragment, annotations, document.direct)
            syncNativeAnnotations()
            if (mounted) applyViewport(appliedViewport, document.plainText)
        }

        fun submit(next: Delivery) {
            if (closed) return
            delivery = next
            parseJob?.cancel()
            parseJob = null
            prepared = null
            if (next.ttml == null || next.appleMusicId == null) {
                clearDocument()
                return
            }
            if (mounted && documentId != next.appleMusicId) restoreNative()
            val xml = next.ttml
            parseJob = parserScope.launch {
                val document = runCatching {
                    val song = next.direct?.song ?: TtmlLyricsParser.parse(xml, Locale.getDefault().toLanguageTag())
                    if (song.lines.isEmpty()) null else {
                        var translation = false
                        var pronunciation = false
                        for (line in song.lines) {
                            translation = translation || line.main.translation.isNotBlank() || line.background.translation.isNotBlank()
                            pronunciation = pronunciation || line.main.pronunciation.isNotBlank() ||
                                line.background.pronunciation.isNotBlank() ||
                                line.main.tokens.any { it.pronunciation.isNotBlank() } ||
                                line.background.tokens.any { it.pronunciation.isNotBlank() }
                            if (translation && pronunciation) break
                        }
                        Prepared(
                            song, NativeLyricsView.prepareSong(song),
                            LyricsComponentPresentation.Annotations(translation, pronunciation),
                            chinesePronunciation = pronunciation && ChineseLyricsPronunciation.shouldHide(xml),
                            direct = next.direct != null,
                            plainText = song.timing == "None",
                            // SongInfoParser stores one lyricOffset, overwritten by each audio element.
                            audioOffsetMs = song.audioOffsets.values.lastOrNull() ?: 0L,
                        )
                    }
                }.getOrElse { error ->
                    if (error is CancellationException) throw error
                    withContext(Dispatchers.Main.immediate) {
                        if (!closed && delivery?.serial == next.serial) {
                            ModernXposedRuntime.log("Fantastic lyric document preparation failed", error)
                            failDocument()
                        }
                    }
                    return@launch
                }
                withContext(Dispatchers.Main.immediate) {
                    if (closed || delivery?.serial != next.serial) return@withContext
                    if (document == null) {
                        failDocument()
                        return@withContext
                    }
                    prepared = document
                    schedule()
                }
            }
        }

        fun clearDocument() {
            if (closed) return
            parseJob?.cancel()
            parseJob = null
            delivery = null
            prepared = null
            restoreNative()
            stopClock()
        }

        private fun failDocument() {
            val failed = delivery
            if (failed?.onFallback != null) failedDirect = failed.appleMusicId to failed.ttml
            clearDocument()
            failed?.onFallback?.invoke()
        }

        fun belongsToAnotherSong(appleMusicId: Long?): Boolean {
            val waitingOrDisplayed = delivery?.appleMusicId ?: nativeHoldSongId ?: return false
            return waitingOrDisplayed != appleMusicId
        }

        fun onPlayerClockChanged(discontinuity: Boolean) {
            if (closed || !hostContainer.isAttachedToWindow) return
            if (delivery?.ttml == null && prepared == null) return
            // A play-state event must not cut short a pending seek's settling window.
            if (!discontinuity && forceDiscontinuity && ticking) return
            if (discontinuity) forceDiscontinuity = true
            handler.removeCallbacks(tick)
            ticking = true
            handler.postDelayed(tick, if (discontinuity) EVENT_SETTLE_MS else 0L)
        }

        override fun close() {
            if (closed) return
            closed = true
            outputObservation?.close()
            playbackObservation?.close()
            typefaceObservation?.close()
            typefaceObservation = null
            ticking = false
            handler.removeCallbacks(tick)
            handler.removeCallbacks(refreshViewport)
            parseJob?.cancel()
            viewportObservation?.close()
            viewportObservation = null
            viewport = null
            hostContainer.removeOnLayoutChangeListener(layout)
            hostContainer.removeOnAttachStateChangeListener(attachListener)
            root.removeOnLayoutChangeListener(layout)
            root.removeOnAttachStateChangeListener(attachListener)
            releaseNativeHold()
            restoreNative()
            fragmentRef.clear()
            lastPlayer = null
        }

        private fun sampleAndDraw() {
            if (closed || queuedSeek != null) return
            val sample = readSample() ?: return
            val pending = pendingSeek
            if (pending != null) {
                val now = SystemClock.uptimeMillis()
                val confirmed = landed(sample, pending, now)
                if (confirmed || now - pending.requestedAt >= SEEK_TIMEOUT_MS) {
                    pendingSeek = null
                    // Confirmation consumes this discontinuity. The following sample can
                    // advance the same visual timeline without rebuilding the seek.
                    forceDiscontinuity = false
                    confirmSeek(sample, pending.targetMs.takeIf { confirmed })
                } else {
                    component.syncPlayback(sample.positionMs, sample.playing)
                }
                remember(sample)
                return
            }

            val document = prepared
            if (document != null) {
                if (!mounted || delivery?.appleMusicId != documentId) {
                    bindViewport()
                    val initialViewport = readViewport()
                    if (initialViewport == null) {
                        // Also observe window layout in case the cover appears before the pane can track it.
                        if (waitingForViewport == null) {
                            waitingForViewport = root.viewTreeObserver.also { it.addOnGlobalLayoutListener(viewportLayout) }
                        }
                        stopClock()
                        return
                    }
                    stopWaitingForViewport()
                    prepared = null
                    setPresentation(document)
                    if (!mounted) LyricsJankProbe.start(hostContainer, "lyrics-mount")
                    trace("AM++/lyrics/first-mount") { mount(document, sample, initialViewport) }
                    return
                }
                prepared = null
                setPresentation(document)
                bindDisplayedSource()
            }
            if (!mounted || !ownsDisplay) {
                remember(sample)
                return
            }
            val discontinuity = forceDiscontinuity || externalJump(sample)
            forceDiscontinuity = false
            if (discontinuity) nativePositionSupplier = null
            val position = updatePositionSource(sample)
            if (document != null) component.replacePreparedSong(document.song)
            component.syncPlayback(if (discontinuity) sample.positionMs else position, sample.playing, discontinuity)
            remember(sample)
        }

        private fun bindDisplayedSource() {
            val current = checkNotNull(delivery)
            displayedDelivery = current
            publishedOffsetMs = null
            if (current.appleMusicId != null) {
                controls?.onDisplayed(displayOwner, current.appleMusicId, current.source, !checkNotNull(displayedDocument).plainText)
            } else {
                controls?.onDisplayCleared(displayOwner)
            }
            refreshOffset()
        }

        fun refreshOffset() {
            val id = documentId
            if (id == null) {
                userOffsetMs = 0L
                applyOffset(false)
                return
            }
            val settings = TargetConfigClient.currentSettings()
            customEnabled = settings.customLyricsEnabled
            globalOffsetMs = settings.globalLyricsOffsetMs
            deviceOffsetMs = settings.deviceLyricsOffsets[deviceKey]?.offsetMs
            val state = controls?.snapshot(id)
            userOffsetMs = state?.takeIf { it.canAdjustTiming && it.activeSource == displayedDelivery?.source }?.offsetMs?.toLong() ?: 0L
            applyOffset(id == currentSong.current()?.details?.appleMusicId)
        }

        private fun applyOffset(matchesSong: Boolean) {
            val total = componentOffsetMs(matchesSong, customEnabled, userOffsetMs, localEc3,
                displayedDocument?.audioOffsetMs ?: 0L, globalOffsetMs, deviceOffsetMs)
            component.lyricOffsetMs = total
            if (publishedOffsetMs != total) {
                publishedOffsetMs = total
                controls?.onEffectiveOffset(displayOwner, total)
            }
        }

        private fun updatePositionSource(sample: Sample): Long {
            val matchesSong = documentId?.let { it == currentSong.current()?.details?.appleMusicId } == true
            val clock = localClock
            val extras = clock?.takeIf { matchesSong }?.localExtras(sample.player)
            localEc3 = extras?.getString(FORMAT_CODECS).equals("ec+3", ignoreCase = true)
            applyOffset(matchesSong)
            if (clock == null) return sample.positionMs
            val supplier = if (extras != null) clock.supplier() else null
            val position = supplier?.let { clock.positionMs(it) }
            // The supplier is process-wide. Check each new supplier against the
            // controller before using it for this document.
            if (supplier !== nativePositionSupplier) {
                nativePositionSupplier = supplier?.takeIf {
                    position != null && abs(position - sample.positionMs) <= MAX_LOCAL_CLOCK_SKEW_MS
                }
            }
            return if (nativePositionSupplier != null && position != null) position else sample.positionMs
        }

        private fun readFramePosition(): Long? {
            if (closed || !ownsDisplay || forceDiscontinuity || queuedSeek != null || pendingSeek != null) return null
            val supplier = nativePositionSupplier
            if (supplier != null) return localClock?.positionMs(supplier)
            val player = lastPlayer?.get() ?: return null
            return readControllerPosition(player)
        }

        private fun mount(document: Prepared, sample: Sample, initialViewport: LyricViewport) {
            if (closed) return
            applyConfiguration()
            applyViewport(initialViewport, document.plainText)
            if (!mounted) {
                val listeners = playback.chromeScrollListeners.get(nativeList) as? List<*>
                val listener = checkNotNull(listeners?.firstOrNull(playback.chromeScrollState.declaringClass::isInstance)) {
                    "Native lyric chrome scroll listener is missing"
                }
                component.visibility = View.INVISIBLE
                hostContainer.addView(component, FrameLayout.LayoutParams(listLayout))
                component.addOnLayoutChangeListener(layout)
                component.onSeek = ::requestSeek
                mounted = true
                playback.removeChromeScrollListener.invoke(nativeList, listener)
                chromeScrollListener = listener
                component.addOnScrollListener(chromeScrollRelay)
            }
            bindDisplayedSource()
            nativePositionSupplier = null
            forceDiscontinuity = false
            component.playbackPositionReader = ::readFramePosition
            component.setPreparedSong(document.song, updatePositionSource(sample), sample.playing)
            component.visibility = View.VISIBLE
            if (nativeHoldSongId == null) nativeVisibility = nativeList.visibility
            ownsDisplay = true
            nativeHoldSongId = null
            updateNativeVisibility()
            replayTargets[nativeList] = this
            remember(sample)
        }

        private fun requestSeek(targetMs: Long) {
            if (closed || !ownsDisplay || !component.isAttachedToWindow) return
            LyricsJankProbe.start(component, "lyric-tap")
            cancelQueuedSeek()
            pendingSeek = null
            queuedSeek = targetMs
            // The component has already queued the preview frame. Dispatch after its
            // traversal so synchronous player callbacks cannot delay that first draw.
            component.postOnAnimation(dispatchSeekAfterFrame)
        }

        private fun performSeek(targetMs: Long) = trace("AM++/lyrics/native-seek") {
            val sample = readSample() ?: return@trace
            nativePositionSupplier = null
            val playWhenReady = runCatching {
                playback.playWhenReady.invoke(sample.player) as Boolean
            }.getOrDefault(false)
            pendingSeek = PendingSeek(targetMs, sample.positionMs, SystemClock.uptimeMillis())
            forceDiscontinuity = false
            runCatching {
                playback.seek.invoke(sample.player, targetMs)
                if (!playWhenReady) playback.play.invoke(sample.player)
            }.onFailure {
                pendingSeek = null
                confirmSeek(sample)
                ModernXposedRuntime.log("Fantastic lyric seek failed", it)
            }
            schedule()
        }

        private fun confirmSeek(sample: Sample, requestedPositionMs: Long? = null) =
            trace("AM++/lyrics/seek-confirmation") {
                updatePositionSource(sample)
                component.confirmSeek(sample.positionMs, sample.playing, requestedPositionMs = requestedPositionMs)
            }

        private fun readSample(): Sample? {
            if (closed) return null
            val fragment = fragmentRef.get() ?: return null
            val player = runCatching { playback.mediaBrowser.invoke(fragment) }.getOrNull() ?: return null
            val position = readControllerPosition(player) ?: return null
            val playing = runCatching { playback.isPlaying.invoke(player) as Boolean }.getOrDefault(false)
            if (lastPlayer?.get() !== player) forceDiscontinuity = true
            lastPlayer = WeakReference(player)
            return Sample(player, position, playing)
        }

        private fun readControllerPosition(player: Any): Long? =
            runCatching { playback.mediaPosition.invoke(player) as Long }.getOrNull()?.takeIf { it >= 0L }

        private fun remember(sample: Sample) {
            lastPosition = sample.positionMs
            lastSampleAt = SystemClock.uptimeMillis()
            lastPlaying = sample.playing
        }

        private fun externalJump(sample: Sample): Boolean {
            if (lastPosition == NO_POSITION) return false
            val elapsed = (SystemClock.uptimeMillis() - lastSampleAt).coerceAtLeast(0L)
            val backward = sample.positionMs < lastPosition - BACKWARD_JUMP_MS
            val forward = sample.playing && lastPlaying &&
                sample.positionMs > lastPosition + elapsed + FORWARD_JUMP_MS
            return backward || forward
        }

        private fun landed(sample: Sample, pending: PendingSeek, now: Long): Boolean {
            val error = sample.positionMs - pending.targetMs
            val positionMoved = abs(sample.positionMs - pending.originMs) > SEEK_TOLERANCE_MS
            val nearTarget = abs(error) <= SEEK_TOLERANCE_MS
            if (nearTarget) return forceDiscontinuity || positionMoved || pending.targetMs == pending.originMs
            val elapsed = now - pending.requestedAt
            return forceDiscontinuity && sample.playing && error in 0L..(elapsed + SEEK_TOLERANCE_MS)
        }

        private fun restoreNative() {
            stopWaitingForViewport()
            cancelQueuedSeek()
            nativePositionSupplier = null
            controls?.onDisplayCleared(displayOwner)
            displayedDelivery = null
            userOffsetMs = 0L
            localEc3 = false
            applyOffset(false)
            displayedDocument = null
            presentation?.let { presentation ->
                fragmentRef.get()?.let(presentation::restore)
            }
            replayTargets.remove(nativeList)
            if (ownsDisplay) {
                ownsDisplay = false
                if (nativeHoldSongId == null) {
                    trace("AM++/lyrics/restore-native-list") { nativeList.visibility = nativeVisibility }
                }
            }
            chromeScrollListener?.let { listener ->
                component.removeOnScrollListener(chromeScrollRelay)
                if (!closed) finishChromeScroll()
                playback.addChromeScrollListener.invoke(nativeList, listener)
                chromeScrollListener = null
                userScrolling = false
            }
            component.visibility = View.INVISIBLE
            component.onSeek = null
            component.playbackPositionReader = null
            if (mounted) {
                component.setSong(null)
                component.removeOnLayoutChangeListener(layout)
                hostContainer.removeView(component)
                mounted = false
            }
            pendingSeek = null
        }

        fun dispatchReplayedTouch(event: MotionEvent): Boolean =
            component.dispatchTouchEvent(event) // Both lists use the same slot in the gradient frame.

        private fun finishChromeScroll() {
            if (!userScrolling) return
            val listener = chromeScrollListener ?: return
            userScrolling = false
            playback.chromeScrollState.invoke(listener, nativeList, RecyclerView.SCROLL_STATE_IDLE)
        }

        private fun applyConfiguration() {
            val settings = TargetConfigClient.currentSettings()
            refreshOffset()
            val changed = hideChinesePronunciation != settings.hideChinesePronunciation
            hideChinesePronunciation = settings.hideChinesePronunciation
            component.setLightweightMode(settings.lyricsLightweightMode)
            component.setDistanceBlur(settings.futureBlurEnabled, settings.lyricBlurRadiusOffsetPx)
            typographyOverrides = settings.lyricsTypography
            component.setFontWeight(typographyOverrides.fontWeight)
            fragmentRef.get()?.let { presentation?.syncPronunciationLayout(it) }
            val document = displayedDocument
            if (changed && document?.chinesePronunciation == true) {
                setPresentation(document)
            } else {
                syncNativeAnnotations()
                pronunciationLayoutChanged()
            }
        }

        fun standaloneLyrics(content: View, id: Long): PlaybackLyrics? {
            if (closed || root.windowToken !== content.windowToken) return null
            val document = if (delivery?.appleMusicId == id && prepared != null) prepared
                else displayedDocument?.takeIf { documentId == id }
            document ?: return null
            val fragment = fragmentRef.get() ?: return null
            val adapter = playback.nativeAdapter.get(fragment)
            val translation = presentation?.translationSelected(fragment)
                ?: (adapter != null && playback.translationSelected.getBoolean(adapter))
            val pronunciation = presentation?.pronunciationSelected(fragment)
                ?: (adapter != null && playback.pronunciationSelected.getBoolean(adapter))
            return PlaybackLyrics(document.source, appliedViewport.typography.copy(
                textSizeOffsetSp = typographyOverrides.textSizeOffsetSp.toFloat(),
                lineSpacingOffsetDp = typographyOverrides.lineSpacingOffsetDp.toFloat(),
                pronunciationAsPrimary = presentation?.pronunciationAsPrimary(fragment) == true,
            ), publishedOffsetMs?.takeIf { documentId == id } ?: 0L, translation,
                pronunciation && !(hideChinesePronunciation && document.chinesePronunciation))
        }

        private fun syncNativeAnnotations() {
            if (closed) return
            val fragment = fragmentRef.get() ?: return
            val currentPresentation = presentation
            val annotations = currentPresentation?.annotations(fragment)
            if (currentPresentation != null && annotations != null) {
                component.showAnnotations(
                    translation = annotations.translation && currentPresentation.translationSelected(fragment) == true,
                    pronunciation = annotations.pronunciation && currentPresentation.pronunciationSelected(fragment) == true,
                )
            } else {
                val adapter = playback.nativeAdapter.get(fragment) ?: return
                component.showAnnotations(
                    translation = playback.translationSelected.getBoolean(adapter),
                    pronunciation = !(hideChinesePronunciation && displayedDocument?.chinesePronunciation == true) &&
                        playback.pronunciationSelected.getBoolean(adapter),
                )
            }
        }

        private fun bindViewport() {
            val next = FragmentTabletDualPaneCoordinator.lyricsPane(root)
            if (next === viewport) return
            viewportObservation?.close()
            viewport = next
            viewportObservation = next?.observeViewport(::scheduleViewportRefresh)
        }

        private fun scheduleViewportRefresh() {
            handler.removeCallbacks(refreshViewport)
            handler.post(refreshViewport)
        }

        private fun stopWaitingForViewport() {
            waitingForViewport?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(viewportLayout)
            waitingForViewport = null
        }

        private fun readViewport(): LyricViewport? {
            val rightPane = (root.parent as? View)?.takeIf { it.id == FragmentDualPanePolicy.RIGHT_HOST_ID }
            val pane = viewport
            if (pane == null) {
                if (rightPane != null || root.height <= 1) return null
                typographyMetrics = null
                // The native offset uses the entire lyrics sheet, including the track header.
                return HANDSET_VIEWPORT.copy(handsetScrollOffsetPx =
                    ((root.height * .08f).roundToInt() - nativeRowTopPadding).coerceAtLeast(0))
            }
            if (rightPane == null || rightPane.width <= 1 || rightPane.width != rightPane.layoutParams.width ||
                root.width <= 1 || root.height <= 1) return null
            val player = pane.player
            if (player.width <= 1 || player.height <= 1) return null
            val artwork = pane.measuredNativeCover() ?: return null
            if (!mounted && (rightPane.isLayoutRequested || root.isLayoutRequested ||
                    hostContainer.isLayoutRequested || player.isLayoutRequested || artwork.isLayoutRequested)) return null

            // Before the first child layout the component will occupy the gradient FrameLayout's padded bounds.
            val laidOut = mounted && component.width > 0 && component.height > 0
            val width = if (laidOut) component.width else hostContainer.width -
                hostContainer.paddingLeft - hostContainer.paddingRight
            val height = if (laidOut) component.height else hostContainer.height -
                hostContainer.paddingTop - hostContainer.paddingBottom
            if (width <= 1 || height <= 1) return null
            artwork.getLocationOnScreen(sourceLocation)
            val top = if (laidOut) {
                component.getLocationOnScreen(componentLocation)
                componentLocation[1]
            } else {
                hostContainer.getLocationOnScreen(componentLocation)
                componentLocation[1] + hostContainer.paddingTop
            }
            val center = sourceLocation[1] - top + artwork.height * artwork.scaleY / 2f
            val focusCenter = Math.round(center).toFloat().coerceIn(0f, height.toFloat())
            val resources = component.resources
            val metrics = TabletTypographyMetrics(
                player.width, player.height, width,
                (pane.lyricRightClearance - hostContainer.paddingRight).coerceAtLeast(0),
                resources.displayMetrics.density, resources.configuration.fontScale,
            )
            val typography = if (typographyMetrics == metrics) appliedViewport.typography else tabletTypography(metrics)
            typographyMetrics = metrics
            return LyricViewport(focusCenter, typography)
        }

        private fun applyViewport(next: LyricViewport, plainText: Boolean = showingPlainText) {
            showingPlainText = plainText
            val base = if (plainText) LyricTypography(
                leftContentInsetDp = next.typography.leftContentInsetDp,
                rightContentInsetDp = next.typography.rightContentInsetDp,
            ) else next.typography
            val overrides = typographyOverrides
            val handsetOffset = next.handsetScrollOffsetPx
            val topInset = handsetOffset?.let { nativeList.paddingTop + if (plainText) nativeStaticTopMargin else it }
            component.setViewport(next.focusCenter, base.copy(
                textSizeOffsetSp = overrides.textSizeOffsetSp.toFloat(),
                lineSpacingOffsetDp = overrides.lineSpacingOffsetDp.toFloat(),
                inheritBackgroundAnnotationSizes = false,
                pronunciationAsPrimary = fragmentRef.get()?.let { presentation?.pronunciationAsPrimary(it) } == true,
                inlinePronunciationLayout = when (overrides.inlinePronunciationAlignment) {
                    LyricsInlinePronunciationAlignment.CENTERED -> InlinePronunciationLayout.CENTERED
                    LyricsInlinePronunciationAlignment.ALIGNED -> InlinePronunciationLayout.AMLL
                },
            ), topInsetPx = topInset)
            appliedViewport = next
        }

        private fun lyricDimension(name: String, defaultDp: Int): Int {
            val resources = root.resources
            val id = resources.getIdentifier(name, "dimen", root.context.packageName)
            return if (id != 0) resources.getDimensionPixelSize(id)
            else (defaultDp * resources.displayMetrics.density).roundToInt()
        }

        private fun tabletTypography(viewport: TabletTypographyMetrics): LyricTypography {
            val metrics = component.resources.displayMetrics
            val density = viewport.density
            val referenceScale = TabletArtworkLayoutPolicy.REFERENCE_PIXEL_SCALE
            val widthPx = viewport.playerWidth.toFloat()
            val heightPx = viewport.playerHeight.toFloat()
            val mainPx = TabletLyricVisualPolicy.textSizePx(widthPx, heightPx, minFontPx = 14f * referenceScale)
            val mainDp = mainPx / density
            val minimumSubline = 10f * referenceScale
            val backgroundPx = maxOf(mainPx * .7f, minimumSubline)
            val rightPadding = if (widthPx <= 1600f * referenceScale || heightPx <= 1000f * referenceScale) .08f else .15f

            @Suppress("DEPRECATION")
            fun sp(px: Float): Float = if (Build.VERSION.SDK_INT >= 34) {
                TypedValue.deriveDimension(TypedValue.COMPLEX_UNIT_SP, px, metrics)
            } else px / metrics.scaledDensity

            return LyricTypography(
                mainTextSizeSp = sp(mainPx),
                backgroundTextSizeSp = sp(backgroundPx),
                translationTextSizeSp = sp(maxOf(mainPx * .5f, minimumSubline)),
                pronunciationTextSizeSp = sp(mainPx * .5f),
                backgroundTranslationTextSizeSp = sp(maxOf(backgroundPx * .5f, minimumSubline)),
                backgroundPronunciationTextSizeSp = sp(backgroundPx * .5f),
                // AMLL's row wrapper adds .4em at each end. The timed native row already includes 12dp.
                lineSpacingDp = (mainDp * .8f - 12f).coerceAtLeast(0f),
                leftContentInsetDp = mainDp,
                rightContentInsetDp = maxOf(mainDp + viewport.lyricWidth / density * rightPadding,
                    viewport.rightClearance / density),
            )
        }

        private fun schedule() {
            if (closed || ticking || !hostContainer.isAttachedToWindow) return
            ticking = true
            handler.post(tick)
        }

        private fun shouldTick(): Boolean =
            pendingSeek != null || prepared != null || (mounted && ownsDisplay)

        private fun stopClock() {
            cancelQueuedSeek()
            ticking = false
            handler.removeCallbacks(tick)
        }

        private fun cancelQueuedSeek() {
            if (queuedSeek == null) return
            queuedSeek = null
            component.removeCallbacks(dispatchSeekAfterFrame)
            handler.removeCallbacks(dispatchQueuedSeek)
        }
    }

    private companion object {
        const val FORMAT_CODECS = "com.apple.android.music.playback.playbackstate.PLAYBACK_STATE_EXTRA_PLAYBACK_FORMAT_CODECS"
        const val CLOCK_INTERVAL_MS = 100L
        const val EVENT_SETTLE_MS = 40L
        const val SEEK_TIMEOUT_MS = 2_500L
        const val SEEK_TOLERANCE_MS = 350L
        const val MAX_LOCAL_CLOCK_SKEW_MS = 500L
        const val BACKWARD_JUMP_MS = 1_500L
        const val FORWARD_JUMP_MS = 1_500L
        const val NO_POSITION = -1L
        const val NATIVE_EVENTS_TRACE = "lyricsComponent.nativeEventsTrace"
        val HANDSET_VIEWPORT = LyricViewport(null, LyricTypography())
        val IS_PLAYING_CHANGED_EVENT = intArrayOf(7)
        val POSITION_DISCONTINUITY_EVENT = intArrayOf(11)

        fun <T> trace(name: String, block: () -> T): T {
            Trace.beginSection(name)
            try {
                return LyricsJankProbe.measure(name, block)
            } finally {
                Trace.endSection()
            }
        }
    }
}

internal class AppleMusicLyricsTypefaceTheme(
    context: Context,
    private val session: LyricsTypefaceSession,
) : LyricInkTheme by DefaultLyricInkTheme {
    private val nativeFonts = listOf("regular", "medium", "semibold", "bold").map { name ->
        val id = context.resources.getIdentifier(name, "font", context.packageName)
        if (id == 0) null else try {
            context.resources.getFont(id)
        } catch (_: Resources.NotFoundException) {
            null
        }
    }
    private val exactFonts = mutableMapOf<Int, Typeface>()

    override fun typeface(
        context: Context,
        sizeSp: Float,
        weight: Int,
        exactWeight: Boolean,
    ): Typeface? {
        session.typeface(weight)?.let { return it }
        val font = nativeFonts[when {
            weight < 450 -> 0
            weight < 550 -> 1
            weight < 650 -> 2
            else -> 3
        }] ?: return null
        if (!exactWeight || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return font
        return exactFonts.getOrPut(weight) { Typeface.create(font, weight.coerceIn(1, 1000), false) }
    }
}

internal fun componentOffsetMs(
    matchesSong: Boolean, customEnabled: Boolean, userOffsetMs: Long, localEc3: Boolean, audioOffsetMs: Long,
    globalOffsetMs: Int = 0, deviceOffsetMs: Int? = null,
): Long {
    if (!matchesSong) return 0L
    val baseOffsetMs = (deviceOffsetMs ?: globalOffsetMs).toLong()
    val formatOffsetMs = if (localEc3) audioOffsetMs else 0L
    return baseOffsetMs + (if (customEnabled) userOffsetMs else 0L) + formatOffsetMs
}
