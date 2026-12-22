package dev.amenhancer.module.hook

import android.app.Activity
import android.os.Bundle
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.hook.tabletmedia.LyricsAudioOutput
import dev.amenhancer.module.lyrics.ChineseLyricsPronunciation
import dev.amenhancer.module.lyrics.LyricsPlaybackControls
import dev.amenhancer.module.model.CustomLyricsSources
import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.TtmlLyricsParser
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class LyricSelection(val translation: Boolean, val pronunciation: Boolean, val layout: Enum<*>?)

// The host's cached getter stays stale without a collector of lyricsLargerTextOptionFlow.
internal fun readLyricSelection(defaultLayout: Enum<*>, read: (String, Any) -> Any?): LyricSelection {
    val ordinal = read("lyricDisplayKey", defaultLayout.ordinal) as Int
    val layout = defaultLayout.declaringJavaClass.enumConstants?.getOrNull(ordinal) ?: defaultLayout
    return LyricSelection(read("translationKey", true) == true, read("pronunciationKey", false) == true, layout)
}

internal fun LyricsDocumentSelection.emptyState(nativeObserved: Boolean): PlaybackLyrics =
    if (waitingForSource || !nativeObserved) PlaybackLyrics.Pending else PlaybackLyrics.Missing

/** One display owner per player surface. No Fragment, native adapter or shared VM writes. */
internal class StandaloneLyricsReceiver(
    val activity: Activity,
    private val bridge: LyricsResultSubmissionBridge,
    private val controls: LyricsPlaybackControls?,
    private val observations: TtmlTimingObservationRegistry,
    private val manualPending: (Long) -> Boolean,
    private val changed: () -> Unit,
    private val readSelection: () -> LyricSelection = { LyricSelection(false, false, null) },
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var parse: Job? = null
    private var source: String? = null
    private var xml: String? = null
    private var song: LyricSong? = null
    val hasDocument get() = song != null
    private var chinese = false
    private var annotations = LyricsComponentPresentation.Annotations(false, false)
    var selection: LyricSelection? = null
        private set
    private var selectionJob: Job? = null

    fun refreshSelection(): Job {
        selectionJob?.cancel()
        val job = scope.launch {
            val next = try {
                withContext(Dispatchers.IO) { readSelection() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                ModernXposedRuntime.log("Standalone lyric preference read failed", error)
                return@launch
            }
            if (next != selection) {
                selection = next
                changed()
            }
        }
        selectionJob = job
        return job
    }

    fun availableAnnotations(hideChinese: Boolean): LyricsComponentPresentation.Annotations =
        annotations.withPronunciationPolicy(hideChinese, chinese)

    fun toggleAnnotation(action: TabletTranslationAction, write: (Boolean) -> Unit) {
        val current = checkNotNull(selection)
        // The read runs on IO. Cancel its main-thread delivery before changing the host preference.
        selectionJob?.cancel()
        selection = when (action) {
            TabletTranslationAction.PRONUNCIATION -> {
                val show = !current.pronunciation
                write(show)
                current.copy(pronunciation = show)
            }
            TabletTranslationAction.TRANSLATION -> {
                val show = !current.translation
                write(show)
                current.copy(translation = show)
            }
            TabletTranslationAction.LYRICS_MENU -> error("Lyrics menu does not change an annotation preference")
        }
    }

    private var empty: PlaybackLyrics = PlaybackLyrics.Pending
    private var deviceKey: String? = null
    private val output = LyricsAudioOutput.observe(activity) { deviceKey = it.stableKey; changed() }
    private val observer = controls?.observe(changed)

    fun snapshot(player: Any?, current: TargetCurrentSong?, queueId: Long, extras: Bundle?): PlaybackLyrics {
        if (current == null || player == null) {
            reset()
            return PlaybackLyrics.Pending
        }
        bridge.bind(this, player, current, queueId)
        return state(current.details.appleMusicId, extras)
    }

    fun state(id: Long, extras: Bundle?): PlaybackLyrics {
        val document = song ?: return empty
        val settings = TargetConfigClient.currentSettings()
        val user = controls?.snapshot(id)?.takeIf { it.canAdjustTiming && it.activeSource == source }?.offsetMs ?: 0
        val ec3 = extras != null && !extras.containsKey("com.apple.android.music.IS_REMOTE_PLAYBACK") &&
            extras.getString("com.apple.android.music.playback.playbackstate.PLAYBACK_STATE_EXTRA_PLAYBACK_FORMAT_CODECS")
                .equals("ec+3", ignoreCase = true)
        val offset = componentOffsetMs(true, settings.customLyricsEnabled, user.toLong(), ec3,
            document.audioOffsets.values.lastOrNull() ?: 0L, settings.globalLyricsOffsetMs,
            settings.deviceLyricsOffsets[deviceKey]?.offsetMs)
        controls?.onEffectiveOffset(this, offset)
        val available = availableAnnotations(settings.hideChinesePronunciation)
        return PlaybackLyrics.Available(document, offset, available.translation && selection?.translation == true,
            available.pronunciation && selection?.pronunciation == true, available.pronunciationAsPrimary(selection?.layout))
    }

    fun accept(id: Long, selection: LyricsDocumentSelection, direct: OpaqueTtmlParser.Document?,
               original: Any?, observed: Boolean) {
        val text = when {
            direct != null -> direct.ttml
            selection.document == null || selection.source != CustomLyricsSources.AM_NATIVE -> null
            else -> observations.nativeTtmlOf(original).also {
                if (it == null) ModernXposedRuntime.log("Standalone native TTML unavailable for the selected pointer")
            }
        }
        if (text == null || selection.waitingForSource) {
            val next = selection.emptyState(observed && !manualPending(id))
            if (next == empty && xml == null) return
            clear()
            empty = next
            changed()
            return
        }
        if (text == xml && selection.source == source) return
        clear()
        xml = text
        source = selection.source
        parse = scope.launch {
            val prepared = try {
                withContext(Dispatchers.Default) {
                    val lyrics = direct?.song ?: TtmlLyricsParser.parse(text, Locale.getDefault().toLanguageTag())
                    Triple(lyrics.takeIf { it.lines.isNotEmpty() }, ChineseLyricsPronunciation.shouldHide(text), lyrics.annotations())
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                ModernXposedRuntime.log("Standalone TTML preparation failed", error)
                null
            }
            song = prepared?.first
            chinese = prepared?.second == true
            if (prepared != null) annotations = prepared.third
            val ready = song
            if (ready == null) empty = selection.emptyState(observed)
            else controls?.onDisplayed(this@StandaloneLyricsReceiver, id, selection.source, ready.timing != "None")
            changed()
        }
    }

    private fun clear() {
        parse?.cancel()
        parse = null
        if (song != null) controls?.onDisplayCleared(this)
        song = null
        source = null
        xml = null
        empty = PlaybackLyrics.Pending
    }

    fun reset() {
        bridge.detach(this)
        clear()
    }

    override fun close() {
        observer?.close()
        output.close()
        reset()
        scope.cancel()
    }
}
