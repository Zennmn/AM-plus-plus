package dev.amenhancer.module.hook

import android.animation.Animator
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Pair
import android.util.SparseArray
import android.view.View
import androidx.core.view.OneShotPreDrawListener
import java.lang.reflect.Method
import java.lang.ref.WeakReference
import java.util.TreeSet
import java.util.WeakHashMap
import org.json.JSONObject

internal class AppleMusicAmllGroupFollow(loader: ClassLoader, names: JSONObject) {
    private class Session(document: Any, val timeline: AmllLyricGroupTimeline) {
        val reader = WeakReference(document)
        val duetWords = HashMap<Int, List<WordCue>>()
        var pronunciationWords = false
        var nativeCue: NativeCue? = null
        var seek: LyricSeek? = null
        var landing: LyricSeek? = null
        var resumeLanding = false
        val exitingRows = HashMap<Int, WeakReference<Any>>()
        var replaying = false
        var refreshingSeek = false
        var focusedIdleSeek = false
    }

    private class LyricSeek(adapter: Any, val target: Long, val origin: Long, val requestedAt: Long,
        val lyricTap: Boolean, val repeat: Boolean = false) {
        val adapter = WeakReference(adapter)

        fun hasLanded(position: Long, now: Long, paused: Boolean = false): Boolean {
            if (repeat) return position in 0..SEEK_TIMEOUT_MS && position < origin - SEEK_CLOCK_SLOP_MS
            if (position < 0L || target < origin && position >= origin || target > origin && position <= origin) return false
            val undershoot = if (paused) SEEK_CLOCK_SLOP_MS else 0L
            val overshoot = SEEK_CLOCK_SLOP_MS + if (paused) 0L else now - requestedAt
            return position in (target - undershoot)..(target + overshoot)
        }
    }

    private class WordPaint(val adapter: Any, val position: Long, val paused: Boolean) {
        var sweeps = 0
    }

    private data class WordCue(val id: Int, val begin: Long, val end: Long, val background: Boolean)
    private data class NativeCue(val ids: List<Int>, val delay: Int, val position: Long)
    private class Commit(val adapter: Any, val before: Set<Int>, val highlight: AmllLyricGroupTimeline.Highlight,
        val refreshingSeek: Boolean) {
        val wanted = highlight.lines
        var focusSubmitted = false
    }

    private val members = FragmentProfileMembers(loader, names, "lyricBackgroundHighlight", FragmentMemberRequirements(
        methods = setOf("commit", "lineCommit", "lineSubset", "notifyRow", "mapPosition", "lineMap", "focus", "payloadKind",
            "document", "lineDocument", "detach", "destroyView", "lineCount", "lineAt", "lineGet", "lineId",
            "mainWords", "backgroundWords", "pronunciationBackgroundWords", "vectorSize", "vectorGet", "wordGet",
            "timingBegin", "timingEnd", "wordText", "mediaBrowser", "mediaPosition", "seek", "seekPosition",
            "processFrame", "lyricTap", "allowBackwardRows", "wordId", "pronunciationWords",
            "findLyricHolder", "startWordSweep", "buildWordSweep", "refreshWordRow", "playerEvents", "hasPlayerEvent",
            "repeatMode", "isPlaying", "playbackState", "cancelLyricUpdate", "runLyricUpdate", "bindWordRow",
            "usesOriginalWords", "lineAgent"),
        fields = setOf("reader", "lineReader", "currentLines", "lineCurrentRows", "previousLines", "linePreviousRows",
            "wordHighlightIds", "backgroundHighlightIds", "adapterCallback", "lineCallback", "callbackFragment",
            "focusStart", "focusEnd", "forceFollow", "fragmentAdapter", "frameFragment",
            "lyricsBinding", "lyricsList", "holderView", "holderWords", "holderBackgroundWords",
            "boundWordBegin", "boundWordDuration", "listenerFragment", "playerEventFlags", "boundWordLine",
            "holderMainEntering", "holderBackgroundEntering", "boundWordSweep", "boundWordEffects"),
    ))
    private val wordCommit = members.method("commit")
    private val lineCommit = members.method("lineCommit")
    private val subset = members.method("lineSubset")
    private val notify = members.method("notifyRow")
    private val focus = members.method("focus")
    private val browser = members.method("mediaBrowser")
    private val mediaPosition = members.method("mediaPosition")
    private val repeatMode = members.method("repeatMode")
    private val lineAt = members.method("lineAt")
    private val lineCount = members.method("lineCount")
    private val lineGet = members.method("lineGet")
    private val lineId = members.method("lineId")
    private val lineAgent = members.method("lineAgent")
    private val begin = members.method("timingBegin")
    private val end = members.method("timingEnd")
    private val mainWords = members.method("mainWords")
    private val prWords = members.method("pronunciationWords")
    private val bgWords = members.method("backgroundWords")
    private val prBgWords = members.method("pronunciationBackgroundWords")
    private val vectorSize = members.method("vectorSize")
    private val vectorGet = members.method("vectorGet")
    private val wordGet = members.method("wordGet")
    private val wordId = members.method("wordId")
    private val wordText = members.method("wordText")
    private val playPosition = kind("PLAYBACK_POSITION")
    private val pauseRequested = kind("PAUSE_REQUESTED")
    private val wordIds = kind("WORD_HIGHLIGHT_IDS")
    private val backgroundIds = kind("BG_WORD_HIGHLIGHT_IDS")
    private val wordHost = Adapter(wordCommit, "reader", "currentLines", "previousLines", "adapterCallback", "mapPosition")
    private val lineHost = Adapter(lineCommit, "lineReader", "lineCurrentRows", "linePreviousRows", "lineCallback", "lineMap")
    private val fragmentAdapter = members.field("fragmentAdapter")
    private val frameFragment = members.field("frameFragment")
    private val callbackFragment = members.field("callbackFragment")
    private val lyricsBinding = members.field("lyricsBinding")
    private val lyricsList = members.field("lyricsList")
    private val findLyricHolder = members.method("findLyricHolder")
    private val holderView = members.field("holderView")
    private val holderWords = members.field("holderWords")
    private val holderBackgroundWords = members.field("holderBackgroundWords")
    private val holderMainEntering = members.field("holderMainEntering")
    private val holderBackgroundEntering = members.field("holderBackgroundEntering")
    private val boundWordLine = members.field("boundWordLine")
    private val boundWordBegin = members.field("boundWordBegin")
    private val boundWordDuration = members.field("boundWordDuration")
    private val boundWordSweep = members.field("boundWordSweep")
    private val boundWordEffects = members.field("boundWordEffects")
    private val foregroundHighlights = members.field("wordHighlightIds")
    private val backgroundHighlights = members.field("backgroundHighlightIds")
    private val refreshWordRow = members.method("refreshWordRow")
    private val startWordSweep = members.method("startWordSweep")
    private val focusStart = members.field("focusStart")
    private val focusEnd = members.field("focusEnd")
    private val forceFollow = members.field("forceFollow")
    private val listenerFragment = members.field("listenerFragment")
    private val playerEventFlags = members.field("playerEventFlags")
    private val hasPlayerEvent = members.method("hasPlayerEvent")
    private val sessions = WeakHashMap<Any, Session>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tappedFragment: WeakReference<Any>? = null
    private var wordPaint: WordPaint? = null
    private var seekProbe: LyricSeek? = null
    private var probeLines: Set<Int> = emptySet()
    private var probedNativeFrame = false
    private var probedNativeWord = false
    private var probedRowRefresh = false
    private var probeMessages = 0
    private var committing: Commit? = null
    private var reportedFailure = false

    fun install(scope: HookRegistrationScope) {
        fun hook(method: Method, callback: ModernMethodHook) {
            check(ModernXposedRuntime.hookMethod(method, callback, scope)) { "Cannot hook ${method.name}" }
        }
        for (commit in listOf(wordCommit, lineCommit)) {
            ModernXposedRuntime.activeModule()?.deoptimize(commit)
            hook(commit, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (Looper.myLooper() === Looper.getMainLooper()) guarded { prepareCommit(param) }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val call = param.extras["amllCommit"] as? Commit ?: return
                    try {
                        if (param.throwable == null) guarded { finishCommit(call) }
                    } finally {
                        committing = param.extras["previousAmllCommit"] as? Commit
                    }
                }
            })
        }
        hook(subset, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val call = committing ?: return
                val current = host(call.adapter)?.rows(call.adapter) ?: return
                if (param.args[0] !== current) return
                @Suppress("UNCHECKED_CAST")
                val rows = param.args[1] as? MutableCollection<Int> ?: return
                if (rows.toSet() != call.wanted) {
                    rows.clear()
                    rows.addAll(call.wanted)
                }
                param.result = !call.refreshingSeek && current == call.wanted
            }
        })
        hook(focus, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val call = committing
                if (call == null) {
                    if (param.args[0] as Int >= 0) return
                    val fragment = callbackFragment.get(param.thisObject) ?: return
                    val adapter = fragmentAdapter.get(fragment) ?: return
                    if (sessions[adapter]?.focusedIdleSeek == true) param.result = null
                    return
                }
                val adapter = host(call.adapter) ?: return
                if (param.thisObject == null || adapter.callback.get(call.adapter) !== param.thisObject) return
                val row = adapter.position(call.adapter, call.highlight.focus)
                if (call.refreshingSeek && row >= 0) {
                    forceFollow.setBoolean(callbackFragment.get(param.thisObject), true)
                }
                param.args[0] = row
                param.args[1] = call.wanted.maxOf { adapter.position(call.adapter, it) }.coerceAtLeast(row)
                call.focusSubmitted = true
            }
        })
        hook(members.method("processFrame"), object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable == null && Looper.myLooper() === Looper.getMainLooper()) guarded { finishFrame(param) }
            }
        })
        hook(members.method("playerEvents"), object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable == null && Looper.myLooper() === Looper.getMainLooper()) guarded { positionChanged(param) }
            }
        })
        hook(members.method("lyricTap"), object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (Looper.myLooper() !== Looper.getMainLooper()) return
                val callback = param.thisObject ?: return
                val fragment = callbackFragment.get(callback) ?: return
                val tap = WeakReference(fragment)
                tappedFragment = tap
                probe("tap line=${param.args[0]} main=true")
                // Both native adapters call K.a and seekTo in the same click dispatch.
                mainHandler.post { if (tappedFragment === tap) tappedFragment = null }
            }
        })
        val bindWordRow = members.method("bindWordRow")
        for (method in listOf(bindWordRow, refreshWordRow)) {
            hook(method, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (Looper.myLooper() === Looper.getMainLooper()) guarded { preserveExitMasks(param, method === bindWordRow) }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val holder = param.args[0] ?: return
                    val exitLine = param.extras.remove("exitingLine") as? Int
                    if (exitLine != null) {
                        if (param.extras.remove("exitMainFlag") == true) holderMainEntering.setBoolean(holder, false)
                        if (param.extras.remove("exitBackgroundFlag") == true) holderBackgroundEntering.setBoolean(holder, false)
                        val adapter = checkNotNull(param.thisObject)
                        if (param.extras.remove("exitPreviousRow") == true) wordHost.previousRows(adapter).remove(exitLine)
                        if (method === refreshWordRow && param.throwable == null) {
                            sessions[adapter]?.exitingRows?.let { exits ->
                                if (exits[exitLine]?.get() === holder) exits.remove(exitLine)
                            }
                        }
                    }
                    if (method === bindWordRow && param.throwable == null && Looper.myLooper() === Looper.getMainLooper()) {
                        guarded { recoverBoundWordRow(param, holder) }
                    }
                }
            })
        }
        if (Log.isLoggable(LyricHighlightProbe.TAG, Log.DEBUG)) {
            hook(startWordSweep, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (probedNativeWord || wordPaint != null) return
                    val seek = currentProbe(param.thisObject) ?: return
                    val line = param.args[1] as Int
                    if (probeLines.isNotEmpty() && line !in probeLines) return
                    probedNativeWord = true
                    probe("native-word line=$line word=${param.args[2]} bg=${param.args[4]}", seek)
                }
            })
            hook(refreshWordRow, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (probedRowRefresh) return
                    val seek = currentProbe(param.thisObject) ?: return
                    val line = param.args[1] as Int
                    if (line !in probeLines) return
                    probedRowRefresh = true
                    probe("row-refresh line=$line", seek)
                }
            })
            probe("installed")
        }
        hook(members.method("buildWordSweep"), object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (Looper.myLooper() !== Looper.getMainLooper() || param.throwable != null) return
                val paint = wordPaint?.takeIf { it.adapter === param.thisObject } ?: return
                guarded { seedSweep(param, paint) }
            }
        })
        for (role in listOf("document", "lineDocument", "detach", "destroyView", "seek", "seekPosition")) {
            hook(members.method(role), object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (Looper.myLooper() !== Looper.getMainLooper()) return
                    val owner = param.thisObject ?: return
                    guarded {
                        when (role) {
                            "destroyView" -> fragmentAdapter.get(owner)?.let(::forget)
                            "seek", "seekPosition" -> beginSeek(owner, param.args.last() as Long, role == "seekPosition")
                            else -> forget(owner)
                        }
                    }
                }
            })
        }
        scope.onClose {
            sessions.clear()
            tappedFragment = null
            seekProbe = null
        }
    }

    private fun forget(adapter: Any) {
        sessions.remove(adapter)
        if (seekProbe?.adapter?.get() === adapter) seekProbe = null
    }

    private fun beginSeek(owner: Any, target: Long, sameItem: Boolean) {
        val fragment = tappedFragment?.get()
        val tappedAdapter = fragment?.takeIf { browser.invoke(it) === owner }?.let(fragmentAdapter::get)
        probe("seek-call target=$target tapSeen=${fragment != null} adapterMatched=${tappedAdapter != null}")
        if (tappedAdapter != null && target >= 0L) {
            tappedFragment = null
            host(tappedAdapter)?.let { sessionFor(tappedAdapter, it) }
        }
        val origin by lazy { mediaPosition.invoke(owner) as Long }
        val requestedAt = SystemClock.uptimeMillis()
        var probeSeek: LyricSeek? = null
        sessions.forEach { (adapter, state) ->
            val current = host(adapter)?.callback?.get(adapter)?.let(callbackFragment::get) ?: return@forEach
            if (browser.invoke(current) !== owner) return@forEach
            state.timeline.restart()
            state.nativeCue = null
            state.exitingRows.clear()
            state.focusedIdleSeek = false
            state.landing = null
            state.resumeLanding = false
            state.seek = null
            val lyricTap = adapter === tappedAdapter
            if (target >= 0L && (sameItem || lyricTap)) {
                val seek = LyricSeek(adapter, target, origin, requestedAt, lyricTap)
                state.seek = seek
                if (lyricTap || probeSeek == null) probeSeek = seek
            }
        }
        val seek = probeSeek ?: return
        if (Log.isLoggable(LyricHighlightProbe.TAG, Log.DEBUG)) {
            seekProbe = seek
            probeLines = emptySet()
            probedNativeFrame = false
            probedNativeWord = false
            probedRowRefresh = false
            probe("started target=$target origin=${seek.origin} lyric-tap=${seek.lyricTap}", seek)
        }
    }

    private fun positionChanged(param: ModernMethodHook.MethodHookParam) {
        val fragment = listenerFragment.get(param.thisObject) ?: return
        if (!frameFragment.type.isInstance(fragment)) return
        val flags = playerEventFlags.get(param.args[1])
        if (hasPlayerEvent.invoke(flags, POSITION_DISCONTINUITY_EVENT) != true) return
        val adapter = fragmentAdapter.get(fragment) ?: return
        val clock = sessions[adapter] ?: return
        val player = param.args[0] ?: return
        if (browser.invoke(fragment) !== player) return
        val pending = clock.seek
        if (pending?.lyricTap == true) return
        val position = mediaPosition.invoke(player) as Long
        val seek = pending ?: repeatSeek(adapter, clock, fragment, position) ?: return
        clock.seek = seek
        mainHandler.post { guarded { settlePositionChange(seek, fragment, adapter, clock, player) } }
    }

    private fun settlePositionChange(seek: LyricSeek, fragment: Any, adapter: Any, clock: Session, player: Any) {
        if (sessions[adapter] !== clock || clock.seek !== seek) return
        if (members.method("isPlaying").invoke(player) == true) {
            members.method("cancelLyricUpdate").invoke(fragment)
            members.method("runLyricUpdate").invoke(fragment, members.method("playbackState").invoke(player))
            return
        }
        val position = mediaPosition.invoke(player) as Long
        val now = SystemClock.uptimeMillis()
        if (seek.hasLanded(position, now, paused = true)) {
            clock.seek = null
            val host = host(adapter) ?: return
            applyLanding(seek, fragment, adapter, host, clock, position, paused = true)
        } else if (now - seek.requestedAt < SEEK_TIMEOUT_MS) {
            mainHandler.postDelayed({ guarded { settlePositionChange(seek, fragment, adapter, clock, player) } }, SEEK_RETRY_DELAY_MS)
        } else {
            clock.seek = null
            probe("timeout audio=$position paused=true", seek)
        }
    }

    private fun repeatSeek(adapter: Any, clock: Session, fragment: Any, position: Long): LyricSeek? {
        val origin = clock.timeline.lastTime
        if (position !in 0..SEEK_TIMEOUT_MS || position >= origin - SEEK_CLOCK_SLOP_MS) return null
        val player = browser.invoke(fragment) ?: return null
        if (repeatMode.invoke(player) != REPEAT_MODE_ONE) return null
        return LyricSeek(adapter, 0L, origin, SystemClock.uptimeMillis(), lyricTap = false, repeat = true)
    }

    private fun sessionFor(adapter: Any, host: Adapter): Session? {
        val document = host.reader.get(adapter) ?: return null
        return sessions[adapter]?.takeIf { it.reader.get() === document }
            ?: Session(document, readTimeline(document, pairDuets = host === wordHost)).also { sessions[adapter] = it }
    }

    private fun applyLanding(seek: LyricSeek, fragment: Any, adapter: Any, host: Adapter, clock: Session,
        position: Long, paused: Boolean = false): Boolean {
        clock.exitingRows.clear()
        clock.resumeLanding = false
        clock.timeline.seek(position, retainLingering = seek.lyricTap)
        val highlight = clock.timeline.highlight
        if (highlight == null) {
            if (seek.lyricTap) return false
            val line = clock.timeline.nextOrLastLine() ?: return false
            val row = host.position(adapter, line)
            val callback = host.callback.get(adapter) ?: return false
            if (row < 0) return false
            clock.focusedIdleSeek = true
            val delay = clock.timeline.untilNextChange(position)?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt() ?: 0
            withSeekFocus(fragment) {
                publish(adapter, host, clock, emptyList(), delay, position, refreshingSeek = true)
                forceFollow.setBoolean(fragment, true)
                focus.invoke(callback, row, row)
            }
            probe("accepted idle audio=$position focus=$row repeat=${seek.repeat}", seek)
            return true
        }
        clock.focusedIdleSeek = false
        val firstNativeLine = host.rows(adapter).minOrNull()
        if (host === wordHost && firstNativeLine != null && firstNativeLine > highlight.lines.min()) {
            members.method("allowBackwardRows").invoke(adapter)
        }
        if (seekProbe === seek) probeLines = highlight.lines
        probe("accepted audio=$position focus=${highlight.focus} rows=${highlight.lines} repeat=${seek.repeat}", seek)
        withSeekFocus(fragment) {
            publish(adapter, host, clock, highlight.lines.toList(), 0, position, refreshingSeek = true)
        }
        if (seekProbe === seek) probe("committed rows=${host.rows(adapter)} focus=${focusStart.getInt(fragment)}", seek)
        if (host !== wordHost) return true
        clock.resumeLanding = paused
        val list = lyricsBinding.get(fragment)?.let(lyricsList::get) as? View ?: return true
        if (!list.isAttachedToWindow) return true
        clock.landing = seek
        OneShotPreDrawListener.add(list) { guarded { paintLanding(seek, clock, list, highlight.lines, position, paused) } }
        return true
    }

    private inline fun withSeekFocus(fragment: Any, action: () -> Unit) {
        val previous = confirmedLyricSeekFocus.get()
        confirmedLyricSeekFocus.set(fragment)
        try {
            action()
        } finally {
            if (previous == null) confirmedLyricSeekFocus.remove() else confirmedLyricSeekFocus.set(previous)
        }
    }

    private fun paintLanding(seek: LyricSeek, clock: Session, list: View, lines: Set<Int>, position: Long, paused: Boolean) {
        val adapter = seek.adapter.get() ?: return
        if (sessions[adapter] !== clock || clock.landing !== seek) return
        clock.landing = null
        var visible = 0
        var sweeps = 0
        for (line in lines) {
            if (line !in wordHost.rows(adapter)) continue
            val holder = visibleWordHolder(list, adapter, line) ?: continue
            visible++
            // The empty-to-active native commit can update focus without refreshing this attached holder.
            refreshWordRow.invoke(adapter, holder, line)
            wordHost.previousRows(adapter).add(line)
            sweeps += paintCurrentWord(adapter, holder, line, position, background = false, paused = paused)
            sweeps += paintCurrentWord(adapter, holder, line, position, background = true, paused = paused)
        }
        probe("pre-draw audio=$position visible=$visible seeded-sweeps=$sweeps", seek)
    }

    private fun paintCurrentWord(adapter: Any, holder: Any, line: Int, position: Long, background: Boolean,
        paused: Boolean = false, onlyMissing: Boolean = false): Int {
        val bank = (if (background) holderBackgroundWords else holderWords).get(holder) as? Map<*, *> ?: return 0
        val painted = if (onlyMissing) paintedWords(adapter, line, background).orEmpty() else emptyList<Any>()
        var selected: Int? = null
        var latestBegin = -1L
        var remaining = 0L
        for ((id, word) in bank) {
            if (id in painted || boundWordLine.getInt(word) != line) continue
            val begin = boundWordBegin.getInt(word).toLong()
            val end = begin + boundWordDuration.getInt(word)
            if (begin >= 0L && begin >= latestBegin && position in begin until end) {
                selected = id as Int
                latestBegin = begin
                remaining = end - position
            }
        }
        val id = selected ?: return 0
        return paintWord(adapter, holder, line, id, position, remaining.toInt(), background, paused)
    }

    private fun visibleWordHolder(list: View, adapter: Any, line: Int): Any? {
        val holder = findLyricHolder.invoke(list, wordHost.position(adapter, line)) ?: return null
        if (!holderWords.declaringClass.isInstance(holder)) return null
        val row = holderView.get(holder) as View
        return holder.takeIf { row.isAttachedToWindow && row.isLaidOut }
    }

    private fun paintWord(adapter: Any, holder: Any, line: Int, id: Int, position: Long,
        remaining: Int, background: Boolean, paused: Boolean = false): Int {
        val paint = WordPaint(adapter, position, paused)
        val alreadyPainted = paused && id in paintedWords(adapter, line, background).orEmpty()
        wordPaint = paint
        try {
            startWordSweep.invoke(adapter, holder, line, id, if (paused) 1 else remaining, background)
            if (paused) {
                // End the native sets at once. The gradient samples the frozen interpolation at either endpoint.
                val bank = (if (background) holderBackgroundWords else holderWords).get(holder) as? Map<*, *>
                val word = bank?.get(id) ?: return paint.sweeps
                (boundWordSweep.get(word) as? Animator)?.end()
                (boundWordEffects.get(word) as? Collection<*>)?.filterIsInstance<Animator>()?.forEach(Animator::end)
                if (!alreadyPainted) paintedWords(adapter, line, background)?.remove(id)
            }
        } finally {
            wordPaint = null
        }
        return paint.sweeps
    }

    private fun seedSweep(param: ModernMethodHook.MethodHookParam, paint: WordPaint) {
        val word = param.args[2] ?: return
        val begin = boundWordBegin.getInt(word)
        val duration = boundWordDuration.getInt(word)
        if (duration <= 0 || paint.position < begin) return
        val progress = ((paint.position - begin).toFloat() / duration).coerceIn(0f, 1f)
        val animations = param.result as? List<*> ?: return
        val sweep = animations.filterIsInstance<ValueAnimator>().singleOrNull { it.javaClass == ValueAnimator::class.java }
            ?: return
        sweep.interpolator = LyricSeekSweepInterpolator(progress, paint.paused)
        if (paint.paused) {
            // A native delayed rush would overwrite the paused word with its bright endpoint.
            animations.filterIsInstance<ValueAnimator>().filter { it !== sweep }.forEach {
                it.removeAllUpdateListeners()
                it.startDelay = 0L
                it.duration = 0L
            }
        }
        paint.sweeps++
    }

    private fun finishFrame(param: ModernMethodHook.MethodHookParam) {
        val fragment = frameFragment.get(param.args[2]) ?: return
        val adapter = fragmentAdapter.get(fragment) ?: return
        val host = host(adapter) ?: return
        val clock = sessionFor(adapter, host) ?: return
        if (!probedNativeFrame && seekProbe != null) {
            currentProbe(adapter)?.let { seek ->
                probedNativeFrame = true
                probe("native-frame audio=${param.args[1]} next=${param.result}", seek)
            }
        }
        val position = param.args[1] as Long
        val resume = if (clock.resumeLanding && position >= 0L) {
            LyricSeek(adapter, position, position, SystemClock.uptimeMillis(), lyricTap = false)
        } else null
        val seek = clock.seek ?: repeatSeek(adapter, clock, fragment, position) ?: resume
        val landed = if (seek != null) {
            val now = SystemClock.uptimeMillis()
            val accepted = seek.hasLanded(position, now)
            if (!accepted && now - seek.requestedAt < SEEK_TIMEOUT_MS) {
                // K.a restarts the native lyric update. Only shorten its delay if it still has the old position.
                shortenDelay(param, SEEK_RETRY_DELAY_MS)
                return
            }
            if (clock.seek === seek) clock.seek = null
            if (!accepted) probe("timeout audio=$position", seek)
            accepted
        } else false
        if (position < 0L) return
        val previous = clock.timeline.highlight
        val previousTime = clock.timeline.lastTime
        if (seek == null || !landed || !applyLanding(seek, fragment, adapter, host, clock, position)) {
            clock.timeline.advance(position)
            val showing = clock.timeline.highlight
            val snapshot = clock.nativeCue
            if (showing != null) {
                clock.focusedIdleSeek = false
                if (host.rows(adapter) != showing.lines) {
                    publish(adapter, host, clock, showing.lines.toList(), snapshot?.delay ?: 0, position)
                }
            } else if (previous != null && host === wordHost && host.rows(adapter).size > 1) {
                publish(adapter, host, clock, emptyList(), snapshot?.delay ?: 0, position)
            } else if (snapshot != null &&
                (seek != null && snapshot.position == position || previous != null && snapshot.ids.isEmpty())) {
                publish(adapter, host, clock, snapshot.ids, snapshot.delay, snapshot.position)
            }
        }
        if (host === wordHost) {
            updateDuetWords(param, fragment, adapter, clock, if (seek == null) previousTime else position, position)
        }
        val delay = clock.timeline.untilNextChange(position)?.coerceAtLeast(1L) ?: return
        shortenDelay(param, delay)
    }

    private fun shortenDelay(param: ModernMethodHook.MethodHookParam, delay: Long) {
        val nativeDelay = param.result as Long
        if (nativeDelay <= 0L || delay < nativeDelay) param.result = delay
    }

    private fun updateDuetWords(param: ModernMethodHook.MethodHookParam, fragment: Any, adapter: Any,
        clock: Session, previousTime: Long, position: Long) {
        val lines = clock.timeline.highlight?.lines ?: return
        if (lines.size < 2) return
        val document = clock.reader.get() ?: return
        val pronunciation = members.method("usesOriginalWords").invoke(adapter) == false
        if (pronunciation != clock.pronunciationWords) {
            clock.duetWords.clear()
            clock.pronunciationWords = pronunciation
        }
        var nextWord = Long.MAX_VALUE
        for (line in lines) {
            val cues = clock.duetWords.getOrPut(line) { readWordCues(document, line, pronunciation) }
            if (cues.isEmpty()) continue
            val next = firstWordAfter(cues, position)
            val main = paintedWords(adapter, line, false).orEmpty()
            val backing = paintedWords(adapter, line, true).orEmpty()
            for (index in next until cues.size) {
                val word = cues[index]
                if (word.begin >= nextWord) break
                // The native processor can start a sweep shortly before its TTML timestamp.
                if (word.id in (if (word.background) backing else main)) continue
                nextWord = word.begin
                break
            }
            if (previousTime !in 0 until position || line !in wordHost.rows(adapter)) continue
            val crossed = firstWordAfter(cues, previousTime)
            if (crossed == next) continue
            val list = lyricsBinding.get(fragment)?.let(lyricsList::get) as? View ?: continue
            val holder = visibleWordHolder(list, adapter, line) ?: continue
            for (index in crossed until next) {
                val word = cues[index]
                if (word.end <= position || word.id in (if (word.background) backing else main)) continue
                val bank = (if (word.background) holderBackgroundWords else holderWords).get(holder) as? Map<*, *>
                val bound = bank?.get(word.id) ?: continue
                if (boundWordLine.getInt(bound) != line || boundWordBegin.getInt(bound).toLong() != word.begin) continue
                paintWord(adapter, holder, line, word.id, position, (word.end - position).toInt(), word.background)
            }
        }
        if (nextWord != Long.MAX_VALUE) shortenDelay(param, nextWord - position)
    }

    private fun recoverBoundWordRow(param: ModernMethodHook.MethodHookParam, holder: Any) {
        val adapter = param.thisObject ?: return
        val clock = sessions[adapter] ?: return
        val highlight = clock.timeline.highlight ?: return
        if (clock.seek != null || clock.landing != null || highlight.lines.size < 2 && !clock.resumeLanding) return
        if (!holderWords.declaringClass.isInstance(holder)) return
        val line = members.method("mapPosition").invoke(adapter, param.args[1], true) as Int
        if (line !in highlight.lines || line !in wordHost.rows(adapter)) return
        val fragment = wordHost.callback.get(adapter)?.let(callbackFragment::get) ?: return
        val player = browser.invoke(fragment) ?: return
        val row = holderView.get(holder) as View
        OneShotPreDrawListener.add(row) {
            guarded {
                if (sessions[adapter] !== clock || clock.seek != null || clock.landing != null ||
                    line !in wordHost.rows(adapter)) return@guarded
                val paused = clock.resumeLanding
                if (paused == (members.method("isPlaying").invoke(player) == true) ||
                    !paused && (clock.timeline.highlight?.lines?.size ?: 0) < 2) return@guarded
                val position = mediaPosition.invoke(player) as Long
                paintCurrentWord(adapter, holder, line, position, background = false, paused, onlyMissing = true)
                paintCurrentWord(adapter, holder, line, position, background = true, paused, onlyMissing = true)
            }
        }
    }

    private fun firstWordAfter(cues: List<WordCue>, position: Long): Int {
        var low = 0
        var high = cues.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (cues[middle].begin <= position) low = middle + 1 else high = middle
        }
        return low
    }

    private fun readWordCues(document: Any, id: Int, pronunciation: Boolean): List<WordCue> {
        val line = lineAt.invoke(document, id)?.let { lineGet.invoke(it) } ?: return emptyList()
        val cues = ArrayList<WordCue>()
        fun read(vector: Any?, background: Boolean) {
            if (vector == null) return
            val count = vectorSize.invoke(vector) as Long
            for (i in 0L until count) {
                val word = vectorGet.invoke(vector, i)?.let { wordGet.invoke(it) } ?: continue
                val start = time(begin, word)
                val finish = time(end, word)
                if (start >= 0L && finish > start && !(wordText.invoke(word) as? String).isNullOrBlank()) {
                    cues.add(WordCue(wordId.invoke(word) as Int, start, finish, background))
                }
            }
        }
        read((if (pronunciation) prWords else mainWords).invoke(line), false)
        read((if (pronunciation) prBgWords else bgWords).invoke(line, false), true)
        cues.sortBy(WordCue::begin)
        return cues
    }

    @Suppress("UNCHECKED_CAST")
    private fun paintedWords(adapter: Any, line: Int, background: Boolean): MutableSet<Int>? {
        val field = if (background) backgroundHighlights else foregroundHighlights
        return (field.get(adapter) as SparseArray<*>).get(line) as? MutableSet<Int>
    }

    private fun preserveExitMasks(param: ModernMethodHook.MethodHookParam, adapterPosition: Boolean) {
        val adapter = param.thisObject ?: return
        val exits = sessions[adapter]?.exitingRows ?: return
        if (exits.isEmpty()) return
        val holder = param.args[0] ?: return
        if (!holderWords.declaringClass.isInstance(holder) || !(holderView.get(holder) as View).isAttachedToWindow) return
        val index = param.args[1] as Int
        val line = if (adapterPosition) members.method("mapPosition").invoke(adapter, index, true) as Int else index
        if (exits[line]?.get() !== holder || line in wordHost.rows(adapter)) return
        val main = hasPaintedBank(adapter, holder, line, background = false)
        val backing = hasPaintedBank(adapter, holder, line, background = true)
        if (!main && !backing) return
        param.extras["exitingLine"] = line
        // A.l and A.j0 can run after a newer commit has replaced the native previous rows.
        if (wordHost.previousRows(adapter).add(line)) param.extras["exitPreviousRow"] = true
        if (main && !holderMainEntering.getBoolean(holder)) {
            holderMainEntering.setBoolean(holder, true)
            param.extras["exitMainFlag"] = true
        }
        if (backing && !holderBackgroundEntering.getBoolean(holder)) {
            holderBackgroundEntering.setBoolean(holder, true)
            param.extras["exitBackgroundFlag"] = true
        }
    }

    private fun hasPaintedBank(adapter: Any, holder: Any, line: Int, background: Boolean): Boolean {
        if (paintedWords(adapter, line, background).isNullOrEmpty()) return false
        val bank = (if (background) holderBackgroundWords else holderWords).get(holder) as? Map<*, *>
        val word = bank?.values?.firstOrNull() ?: return false
        return boundWordLine.getInt(word) == line
    }

    private fun recordExitingRows(adapter: Any, session: Session, current: Set<Int>, wanted: Set<Int>) {
        val exits = session.exitingRows
        exits.entries.removeAll { (line, reference) ->
            val holder = reference.get()
            line in wanted || holder == null || !(holderView.get(holder) as View).isAttachedToWindow ||
                !hasPaintedBank(adapter, holder, line, false) && !hasPaintedBank(adapter, holder, line, true)
        }
        if (current.all(wanted::contains)) return
        val fragment = wordHost.callback.get(adapter)?.let(callbackFragment::get) ?: return
        val list = lyricsBinding.get(fragment)?.let(lyricsList::get) as? View ?: return
        for (line in current) {
            if (line in wanted) continue
            val holder = visibleWordHolder(list, adapter, line) ?: continue
            if (hasPaintedBank(adapter, holder, line, false) || hasPaintedBank(adapter, holder, line, true)) {
                exits[line] = WeakReference(holder)
            }
        }
    }

    private fun prepareCommit(param: ModernMethodHook.MethodHookParam) {
        val adapter = param.thisObject ?: return
        val session = sessions[adapter] ?: return
        val incoming = param.args[0] as? List<*> ?: return
        val payload = (param.args[2] as? Array<*>)?.filterIsInstance<Pair<*, *>>().orEmpty()
        if (payload.any { it.first === pauseRequested }) return
        if (!session.replaying) {
            val position = payload.firstOrNull { it.first === playPosition }?.second as? Long ?: return
            session.nativeCue = NativeCue(incoming.filterIsInstance<Int>(), param.args[1] as Int, position)
            if (session.seek != null) {
                param.result = null
                return
            }
        }
        val host = host(adapter) ?: return
        val highlight = session.timeline.highlight
        if (highlight == null) {
            if (host === wordHost && incoming.isEmpty() && !session.refreshingSeek) {
                recordExitingRows(adapter, session, host.rows(adapter), emptySet())
                if (session.exitingRows.isNotEmpty()) {
                    param.args[2] = keepPaintedWords(adapter, session.exitingRows.keys, payload)
                }
            }
            return
        }
        val call = Commit(adapter, TreeSet(host.rows(adapter)), highlight, session.refreshingSeek)
        param.args[0] = ArrayList(highlight.lines)
        if (host === wordHost && !call.refreshingSeek) {
            recordExitingRows(adapter, session, call.before, call.wanted)
            val retained = if (session.exitingRows.isEmpty()) call.wanted else call.wanted + session.exitingRows.keys
            param.args[2] = keepPaintedWords(adapter, retained, payload)
        }
        param.extras["previousAmllCommit"] = committing
        param.extras["amllCommit"] = call
        committing = call
    }

    private fun finishCommit(call: Commit) {
        val host = host(call.adapter) ?: return
        val rows = host.rows(call.adapter)
        if (rows != call.wanted || call.refreshingSeek) {
            val previous = host.previousRows(call.adapter)
            val rebind = LinkedHashSet<Int>()
            if (rows != call.wanted) {
                previous.apply { clear(); addAll(call.before) }
                rows.filterNotTo(rebind, call.wanted::contains)
                call.wanted.filterNotTo(rebind, rows::contains)
                rows.apply { clear(); addAll(call.wanted) }
            }
            if (call.refreshingSeek) {
                // A row with reset masks may still be in both native sets.
                previous.removeAll(call.wanted)
                rebind.addAll(call.wanted)
            }
            rebind.forEach { notify.invoke(call.adapter, host.position(call.adapter, it)) }
        }
        val callback = host.callback.get(call.adapter) ?: return
        val fragment = callbackFragment.get(callback) ?: return
        val target = host.position(call.adapter, call.highlight.focus)
        val tail = call.wanted.maxOf { host.position(call.adapter, it) }
        if (call.refreshingSeek && !call.focusSubmitted ||
            focusStart.getInt(fragment) != target || focusEnd.getInt(fragment) != tail
        ) {
            focus.invoke(callback, target, tail)
        }
    }

    private fun publish(adapter: Any, host: Adapter, clock: Session, ids: List<Int>, delay: Int, position: Long,
        refreshingSeek: Boolean = false) {
        val payload = mutableListOf<Pair<*, *>>(Pair(playPosition, position))
        if (refreshingSeek && host === wordHost) {
            val reader = host.reader.get(adapter) ?: return
            val words = SparseArray<TreeSet<Int>>()
            val background = SparseArray<TreeSet<Int>>()
            for (id in ids) {
                val line = lineAt.invoke(reader, id)?.let { lineGet.invoke(it) } ?: continue
                val main = TreeSet<Int>()
                val backing = TreeSet<Int>()
                collectCompletedWords(mainWords.invoke(line), position, main)
                collectCompletedWords(prWords.invoke(line), position, main)
                collectCompletedWords(bgWords.invoke(line, false), position, backing)
                collectCompletedWords(prBgWords.invoke(line, false), position, backing)
                if (main.isNotEmpty()) words.put(id, main)
                if (backing.isNotEmpty()) background.put(id, backing)
            }
            payload += Pair(wordIds, words)
            payload += Pair(backgroundIds, background)
        }
        clock.replaying = true
        clock.refreshingSeek = refreshingSeek
        try {
            host.commit.invoke(adapter, ids, delay, payload.toTypedArray())
        } finally {
            clock.refreshingSeek = false
            clock.replaying = false
        }
    }

    private fun collectCompletedWords(vector: Any?, position: Long, ids: MutableSet<Int>) {
        if (vector == null) return
        val size = vectorSize.invoke(vector) as Long
        for (index in 0 until size) {
            val word = vectorGet.invoke(vector, index)?.let { wordGet.invoke(it) } ?: continue
            if (time(end, word) in 1..position) ids.add(wordId.invoke(word) as Int)
        }
    }

    private fun keepPaintedWords(adapter: Any, retained: Set<Int>, payload: List<Pair<*, *>>): Array<Pair<*, *>> {
        val result = payload.filter { it.first !== wordIds && it.first !== backgroundIds }.toMutableList()
        for ((tag, field) in listOf(wordIds to foregroundHighlights, backgroundIds to backgroundHighlights)) {
            val source = field.get(adapter) as SparseArray<*>
            val supplied = payload.lastOrNull { it.first === tag }?.second as? SparseArray<*>
            val merged = SparseArray<TreeSet<Int>>()
            for (line in retained) {
                val ids = TreeSet<Int>()
                (source.get(line) as? Collection<*>)?.filterIsInstanceTo(ids)
                (supplied?.get(line) as? Collection<*>)?.filterIsInstanceTo(ids)
                if (ids.isNotEmpty()) merged.put(line, ids)
            }
            result += Pair(tag, merged)
        }
        return result.toTypedArray()
    }

    private fun readTimeline(reader: Any, pairDuets: Boolean): AmllLyricGroupTimeline {
        val rows = ArrayList<AmllLyricGroupTimeline.Group>()
        val count = lineCount.invoke(reader) as Int
        for (i in 0 until count) {
            val pointer = lineAt.invoke(reader, i) ?: continue
            val line = lineGet.invoke(pointer) ?: continue
            val backing = wordBounds(bgWords.invoke(line, false)) ?: wordBounds(prBgWords.invoke(line, false))
            val words = mainWords.invoke(line)
            val endpoints = wordEndpoints(words) ?: (time(begin, line)..time(end, line))
            val main = if (backing == null) endpoints else wordBounds(words)?.let {
                minOf(endpoints.first, it.first)..maxOf(endpoints.last, it.last)
            } ?: endpoints
            val from = if (main.first < 0L) backing?.first ?: continue else minOf(main.first, backing?.first ?: main.first)
            val until = maxOf(main.last, backing?.last ?: main.last)
            if (until <= from) continue
            // An earlier, leading XBG has its own entry even when the lead voices start together.
            val agent = if (pairDuets && from == main.first) (lineAgent.invoke(line) as? String)?.takeIf { it.isNotBlank() }
                else null
            rows.add(AmllLyricGroupTimeline.Group(lineId.invoke(line) as Int, from, until, agent, main.last))
        }
        return AmllLyricGroupTimeline(rows)
    }

    private fun wordEndpoints(vector: Any?): LongRange? {
        if (vector == null) return null
        val count = vectorSize.invoke(vector) as Long
        if (count <= 0L) return null
        val first = vectorGet.invoke(vector, 0L)?.let { wordGet.invoke(it) } ?: return null
        val last = if (count == 1L) first else vectorGet.invoke(vector, count - 1L)?.let { wordGet.invoke(it) } ?: return null
        val start = time(begin, first)
        val finish = time(end, last)
        return if (start >= 0L && finish > start) start..finish else null
    }

    private fun wordBounds(vector: Any?): LongRange? {
        if (vector == null) return null
        var first = Long.MAX_VALUE
        var last = -1L
        val size = vectorSize.invoke(vector) as Long
        for (i in 0L until size) {
            val pointer = vectorGet.invoke(vector, i) ?: continue
            val word = wordGet.invoke(pointer) ?: continue
            val start = time(begin, word)
            val finish = time(end, word)
            if (start < 0L || finish <= start || (wordText.invoke(word) as? String).isNullOrBlank()) continue
            first = minOf(first, start)
            last = maxOf(last, finish)
        }
        return if (last > first) first..last else null
    }

    private fun time(method: Method, owner: Any): Long = (method.invoke(owner) as Number).toLong()
    private fun kind(name: String): Any = checkNotNull(members.method("payloadKind").invoke(null, name))

    private fun currentProbe(adapter: Any?): LyricSeek? = seekProbe?.takeIf {
        it.adapter.get() === adapter && SystemClock.uptimeMillis() - it.requestedAt < 6_000L
    }

    private fun probe(message: String, seek: LyricSeek? = null) {
        if (probeMessages >= 128 || !Log.isLoggable(LyricHighlightProbe.TAG, Log.DEBUG)) return
        probeMessages++
        val elapsed = seek?.let { SystemClock.uptimeMillis() - it.requestedAt }
        Log.d(LyricHighlightProbe.TAG, "seek ${elapsed?.let { "+${it}ms " }.orEmpty()}$message")
    }

    private fun host(adapter: Any): Adapter? = when {
        wordCommit.declaringClass.isInstance(adapter) -> wordHost
        lineCommit.declaringClass.isInstance(adapter) -> lineHost
        else -> null
    }

    private inline fun guarded(action: () -> Unit) {
        runCatching(action).onFailure {
            if (!reportedFailure) ModernXposedRuntime.log("AMLL lyric group follow kept native playback", it)
            reportedFailure = true
        }
    }

    private inner class Adapter(val commit: Method, readerRole: String, rowsRole: String, previousRole: String,
        callbackRole: String, positionRole: String) {
        val reader = members.field(readerRole)
        private val current = members.field(rowsRole)
        private val previous = members.field(previousRole)
        val callback = members.field(callbackRole)
        private val position = members.method(positionRole)

        @Suppress("UNCHECKED_CAST")
        fun rows(adapter: Any): MutableSet<Int> = current.get(adapter) as MutableSet<Int>
        @Suppress("UNCHECKED_CAST")
        fun previousRows(adapter: Any): MutableSet<Int> = previous.get(adapter) as MutableSet<Int>
        fun position(adapter: Any, id: Int): Int = position.invoke(adapter, id, false) as Int
    }

    private companion object {
        val POSITION_DISCONTINUITY_EVENT = intArrayOf(11)
        const val REPEAT_MODE_ONE = 1
        const val SEEK_RETRY_DELAY_MS = 40L
        const val SEEK_CLOCK_SLOP_MS = 100L
        const val SEEK_TIMEOUT_MS = 1_500L
    }
}

internal class LyricSeekSweepInterpolator(private val progress: Float, private val paused: Boolean) : TimeInterpolator {
    override fun getInterpolation(input: Float): Float = if (paused) progress else progress + (1f - progress) * input
}
