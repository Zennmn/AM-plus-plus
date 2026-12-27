package dev.amenhancer.module.hook

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.OverScroller
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.hook.ModernMethodHook.MethodHookParam
import dev.amenhancer.module.hook.tabletmedia.PlatformAudioOutputSwitcher
import dev.amenhancer.module.hook.tabletmedia.TabletPlaybackModes
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.PlaybackManager
import io.github.proify.lyricon.amprovider.xposed.catalogNumericId
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.WeakHashMap
import kotlinx.coroutines.*
import java.util.concurrent.Future
import org.json.JSONObject

internal fun continuousPlaybackEnabled(mode: Int, canSet: Boolean): Boolean? =
    if (canSet && mode in 1..2) mode == 2 else null

// Matches MediaQueueItemsFactory.isVideo(PlayerMediaItem) against MediaItemType (1614/1635):
// MUSIC_VIDEO=2, MOVIE=3, TV_EPISODE=4, UPLOADED_VIDEO=6, TRAILER=7. Editorial artwork videos stay SONG=1.
internal fun isVideoMediaType(type: Int): Boolean =
    type == 2 || type == 3 || type == 4 || type == 6 || type == 7

// StoreMediaItem/LibraryMediaItem.isMediaKindVideo() are stubbed false; RadioMediaItem uses it for video stations.
internal fun isVideoMediaItem(type: Int, mediaKindVideo: Boolean): Boolean =
    isVideoMediaType(type) || mediaKindVideo

internal inline fun MethodHookParam.interceptStandaloneLyrics(open: () -> Boolean) {
    if ((args.firstOrNull() as? Enum<*>)?.name == "LYRICS" && open()) result = null
}

internal fun isExplicitContent(method: Method?, media: Any): Boolean = method?.let {
    runCatching { it.invoke(media) == true }
        .onFailure { error -> ModernXposedRuntime.log("Standalone Explicit content read failed", error) }
        .getOrDefault(false)
} ?: false

internal fun PlaybackTrack.catalogMetadataId(persistentId: Long, currentLibrarySong: TargetCurrentSong?): String? =
    catalogId ?: currentLibrarySong?.takeIf { persistentId != 0L && it.persistentId == persistentId }
        ?.details?.appleMusicId?.toString()

internal fun PlaybackTrack.withAlias(alias: Alias?): PlaybackTrack {
    val title = alias?.title?.takeIf(String::isNotBlank) ?: title
    val artist = alias?.artist?.takeIf(String::isNotBlank) ?: artist
    return if (title == this.title && artist == this.artist) this else copy(title = title, artist = artist)
}

internal fun Alias?.albumOr(accountAlbum: String): String = this?.album?.takeIf(String::isNotBlank) ?: accountAlbum

internal fun PlaybackQueue.withAliases(current: PlaybackTrack, aliases: Map<String, Alias?>): PlaybackQueue = copy(
    current = current,
    tracks = tracks.map { it.withAlias(aliases[it.catalogId]) },
    history = history.map { it.withAlias(aliases[it.catalogId]) },
    previous = previous?.let { it.withAlias(aliases[it.catalogId]) },
    next = next?.let { it.withAlias(aliases[it.catalogId]) },
)

internal fun List<PlaybackTrack>.upcomingAfter(currentId: Long): List<PlaybackTrack> {
    val start = indexOfFirst { it.queueId == currentId } + 1
    val seen = take(start).mapTo(HashSet()) { it.queueId }
    return subList(start, size).filter { seen.add(it.queueId) }
}

internal inline fun <T : Any> adjacentQueueItem(
    currentIndex: Int, candidate: Int, count: Int, repeatAll: Boolean, forward: Boolean,
    currentId: Long, itemAt: (Int) -> T?, queueId: (T) -> Long,
): T? {
    if (currentIndex !in 0 until count || candidate !in 0 until count || candidate == currentIndex) return null
    if (!repeatAll && (candidate > currentIndex) != forward) return null
    return itemAt(candidate)?.takeUnless { queueId(it) == currentId }
}

private const val LocalController = "com.apple.android.music.playback.controller.LocalMediaPlayerController"

internal fun resolveQueueRemoval(loader: ClassLoader, names: JSONObject, failure: (Throwable) -> Unit) =
    names.optJSONObject("queueRemoval")?.let { section ->
        runCatching {
            FragmentProfileMembers(loader, section, "standalonePlayer.queueRemoval",
                FragmentMemberRequirements(methods = setOf("removeQueueItemWithId", "getSharePlayConnected")))
        }.onFailure(failure).getOrNull()
    }

internal fun PlaybackQueue.canRemoveUpcoming(id: Long, mix: AutoMixVisualSample?): Boolean =
    canRemove && currentId != null && currentId != id && tracks.any { it.queueId == id } &&
        mix?.appliesTo(id) != true

internal fun FragmentProfileMembers?.allowsRemoval(extras: Bundle?, routeModel: Any?): Boolean =
    this != null && routeModel != null && AppleMusicLyricsLocalClock.isLocalRoute(extras) &&
        runCatching { method("getSharePlayConnected").invoke(routeModel) == false }.getOrDefault(false)

/** These named playback interfaces are shared across the standalone player profiles. */
private class StandaloneSwipeQueue(loader: ClassLoader, itemType: Class<*>) {
    private val player = loader.loadClass(LocalController)
        .getDeclaredField("player").apply { isAccessible = true }
    private val previous = player.type.getMethod("getPreviousItemIndex").apply { check(returnType == Int::class.javaPrimitiveType) }
    private val next = player.type.getMethod("getNextItemIndex").apply { check(returnType == Int::class.javaPrimitiveType) }
    private val repeat = player.type.getMethod("getRepeatMode").apply { check(returnType == Int::class.javaPrimitiveType) }
    private val itemAt = player.type.getMethod("getQueueItemAtIndex", Int::class.javaPrimitiveType)
        .apply { check(returnType == itemType) }

    fun adjacent(
        controller: Any, index: Int, count: Int, currentId: Long, forward: Boolean, queueId: (Any) -> Long,
    ): Any? {
        if (!player.declaringClass.isInstance(controller) || index !in 0 until count) return null
        val native = player.get(controller) ?: return null
        val current = itemAt.invoke(native, index) ?: return null
        if (queueId(current) != currentId) return null
        val candidate = (if (forward) next else previous).invoke(native) as Int
        // Manual previous/next ignores Repeat One at the edges, as in MeiloX.
        return adjacentQueueItem(index, candidate, count, repeat.invoke(native) == 2,
            forward, currentId, { itemAt.invoke(native, it) }, queueId)
    }
}

internal fun playbackVariant(value: Int, dolbyAudio: Boolean) = when (value) {
    2 -> PlaybackVariant.LOSSLESS
    3 -> PlaybackVariant.HI_RES
    4 -> PlaybackVariant.ATMOS
    5 -> PlaybackVariant.DOLBY_AUDIO.takeIf { dolbyAudio }
    else -> null
}

internal fun truncatedQueue(index: Int, count: Int, upcoming: Int) =
    if (index >= 0 && count > index) count - index - 1 > upcoming else upcoming >= 100

internal fun safeArtworkColor(color: Int): Int? {
    if (color ushr 24 != 255) return null
    val red = color ushr 16 and 255
    val green = color ushr 8 and 255
    val blue = color and 255
    // Conservative luminance bound for white text, including saturated backgrounds.
    return color.takeIf { 2126 * red * red + 7152 * green * green + 722 * blue * blue <= 10000 * 108 * 108 }
}

internal class FavoriteState(private val main: Handler, refresh: () -> Unit) {
    var confirmed: Boolean? = null
        private set
    private var pendingUntil = 0L
    private val timeout = Runnable {
        pendingUntil = 0L
        refresh()
    }

    fun observe(value: Int) {
        val liked = when (value) {
            2 -> true
            1, 3 -> false
            0 -> confirmed ?: false
            else -> return
        }
        if (liked != confirmed) clearPending()
        confirmed = liked
    }

    // The host treats UNKNOWN as a request to add a favorite, so it cannot remove a known favorite.
    fun available(value: Int, now: Long) = now >= pendingUntil &&
        (value in 1..3 || (value == 0 && confirmed != true))

    fun submit(value: Int, now: Long, send: () -> Unit): Boolean {
        if (!available(value, now)) return false
        observe(value)
        pendingUntil = now + 10_000L
        scheduleTimeout()
        try { send() } catch (error: Throwable) {
            clearPending()
            throw error
        }
        return true
    }

    fun scheduleTimeout() {
        cancelTimeout()
        if (pendingUntil > SystemClock.uptimeMillis()) main.postAtTime(timeout, pendingUntil)
    }

    fun cancelTimeout() = main.removeCallbacks(timeout)

    fun reset() {
        confirmed = null
        clearPending()
    }

    private fun clearPending() {
        pendingUntil = 0L
        cancelTimeout()
    }
}

internal fun matchesEditorialPublication(
    epoch: Long, expectedEpoch: Long, queueId: Long, publishedQueueId: Long, id: String?, publishedId: String?,
): Boolean = epoch == expectedEpoch && queueId == publishedQueueId &&
    (id == null || publishedId == null || id == publishedId)

/** Main-thread requests arriving during a queue read share one immediate follow-up. */
internal class PlaybackRefresh {
    var pending = false
        private set
    private var queued = false
    private var metadataSince: Long? = null
    private var emptySince: Long? = null
    val waiting get() = metadataSince != null || emptySince != null

    // Repeated callbacks from either looper must not restart the grace period.
    fun retryDelayMs(
        nowMs: Long, connected: Boolean, hasCurrent: Boolean, queueEmpty: Boolean, awaitingToggle: Boolean,
    ): Long? {
        if (!connected || !hasCurrent) return null
        val remaining = if (queueEmpty) {
            val start = emptySince ?: nowMs.also { emptySince = it }
            600L - (nowMs - start)
        } else {
            val start = metadataSince ?: nowMs.also { metadataSince = it }
            if (awaitingToggle) return 120L
            1_200L - (nowMs - start)
        }
        return remaining.takeIf { it > 0L }?.coerceAtMost(120L)
    }

    fun resetGrace() {
        metadataSince = null
        emptySince = null
    }

    fun request(): Boolean {
        if (pending) {
            queued = true
            return false
        }
        pending = true
        return true
    }

    fun finish(): Boolean {
        pending = false
        val again = queued
        queued = false
        return again
    }
}

internal fun previousRestarts(positionMs: Long, canSkip: Boolean, canSeek: Boolean) =
    canSeek && (!canSkip || positionMs > 3_000L)

internal inline fun skipAndResume(previous: Boolean, resume: Boolean, allowed: Boolean, command: (String) -> Unit) {
    if (!allowed) return
    command(if (previous) "skipToPreviousItem" else "skipToNextItem")
    if (resume) command("play")
}

// A second press can precede both the browser's seek acknowledgement and the first clock tick.
internal fun PendingLyricSeek.restartPosition(reportedMs: Long, now: Long): Long =
    if (expired(now) || reportedMs <= 3_000L) reportedMs else now - requestedAt

// Midpoint of the same 300 ms metadata transition used by the progress rail.
internal fun AutoMixVisualSample.blocksRestart(queueId: Long): Boolean =
    appliesTo(queueId) && (queueId == followId || handoffMs != null ||
        durationMs > 0 && (progress - .5f) * durationMs >= minOf(150f, durationMs * .25f))

internal const val PlaybackConfirmDelayMs = 120L

/** Keeps an optimistic play/pause flip until the async host browser confirms or times out. */
internal class PendingPlaybackToggle {
    private var target: Boolean? = null
    private var expiresAtMs = 0L
    val pausing get() = target == false

    fun submit(
        actual: Boolean, buffering: Boolean, nowMs: Long, snapshot: PlaybackSnapshot?, dispatch: (Boolean) -> Unit,
    ): PlaybackSnapshot? {
        val desired = !resolve(actual, buffering, nowMs)
        dispatch(desired)
        return expect(desired, nowMs, snapshot)
    }

    fun expect(desired: Boolean, nowMs: Long, snapshot: PlaybackSnapshot?): PlaybackSnapshot? {
        target = desired
        expiresAtMs = nowMs + 1_200L
        return snapshot?.copy(playing = desired, buffering = false)
    }

    fun resolve(actual: Boolean, buffering: Boolean, nowMs: Long): Boolean {
        val desired = target ?: return actual
        // Buffering can confirm a resume, while isPlaying can transiently be false before a pause takes effect.
        val confirmed = if (buffering) desired else actual == desired
        if (confirmed || !awaitingConfirmation(nowMs)) {
            target = null
            return actual
        }
        return desired
    }

    fun awaitingConfirmation(nowMs: Long) = target != null && nowMs < expiresAtMs

    fun clear() {
        target = null
    }
}

internal fun resolveAudioQualitySettings(
    loader: ClassLoader,
    contract: JSONObject?,
    activity: Activity,
): (() -> Unit)? {
    contract ?: return null
    return runCatching {
        val members = FragmentProfileMembers(loader, contract, "standalonePlayer.audioQualitySettings",
            FragmentMemberRequirements(methods = setOf("open")))
        if (!members.type(contract.getString("activity")).isInstance(activity)) return null
        val resource = contract.getJSONObject("resources").getString("destination")
        val destination = activity.resources.getIdentifier(resource, "id", activity.packageName)
        check(destination != 0) { "Missing audio quality navigation destination $resource" }
        val open = members.method("open")
        val navigate: () -> Unit = { open.invoke(null, activity, destination) }
        navigate
    }.onFailure { ModernXposedRuntime.log("Standalone audio quality settings contract unavailable", it) }.getOrNull()
}

/** Installed before the service starts. No Activity or Fragment is retained between view sessions. */
internal class StandalonePlayback(
    private val loader: ClassLoader,
    private val profile: AppleMusicHostProfile,
    private val cache: CurrentSongIdentityCache,
    private val lyrics: AppleMusicCustomLyricsTarget,
    private val typefaceSession: LyricsTypefaceSession,
    private val autoMix: AppleMusicAutoMixTarget,
    private val saveAutoMix: ((Boolean) -> Boolean)?,
    private val lyricsMenu: AppleMusicLyricsMenuTarget,
    private val metadataRuntime: () -> HleMetadataRuntime?,
) {
    private val names = profile.document.getJSONObject("standalonePlayer")
    val resources: JSONObject = names.getJSONObject("resources")
    private val members = FragmentProfileMembers(loader, names, "standalonePlayer", inventory)
    private val removal = resolveQueueRemoval(loader, names) {
        ModernXposedRuntime.log("Standalone queue removal unavailable", it)
    }
    private val swipeQueue = runCatching { StandaloneSwipeQueue(loader, members.method("getCurrentItem").returnType) }
        .onFailure { ModernXposedRuntime.log("Standalone track swipe queue unavailable", it) }.getOrNull()
    private val vocalAttenuation = StandaloneVocalAttenuation.resolve(loader, names, members.method("extras").declaringClass)
    private val titleNavigation = names.optJSONObject("titleNavigation")?.let {
        runCatching { StandaloneTitleNavigation(loader, it, members.method("itemQueueId")) }
            .onFailure { error -> ModernXposedRuntime.log("Standalone title navigation contract unavailable", error) }
            .getOrNull()
    }
    private val explicitContent = names.optJSONObject("explicitContent")?.let {
        runCatching {
            FragmentProfileMembers(loader, it, "standalonePlayer.explicitContent",
                FragmentMemberRequirements(methods = setOf("isExplicitContent"))).method("isExplicitContent")
        }.onFailure { error -> ModernXposedRuntime.log("Standalone Explicit content contract unavailable", error) }
            .getOrNull()
    }
    private val audioQualitySettingsProfile = names.optJSONObject("audioQualitySettings")
    private val lyricPreferences = LyricsComponentPresentation.preferenceMembers(profile, loader)
    private val lyricsClock by lazy(LazyThreadSafetyMode.NONE) { AppleMusicLyricsLocalClock.resolve(profile, loader) }
    private var musicVideo: StandaloneMusicVideo? = null
    private var actionSheet: StandaloneActionSheet? = null
    private var editorialVideo = names.optJSONObject("editorialVideo")?.let { editorial ->
        runCatching { StandaloneEditorialVideo(loader, editorial) }
            .onFailure { ModernXposedRuntime.log("Standalone Editorial Video contract unavailable", it) }
            .getOrNull()
    }
    private val dolbyAudio = names.getBoolean("dolbyAudio")
    private val hiRes = members.method("capability").let { method ->
        method.invoke(checkNotNull(method.declaringClass.enumConstants).single { (it as Enum<*>).name == "HiResLossless" }) as Int
    }
    private val main = Handler(Looper.getMainLooper())
    private val sessions = mutableSetOf<Session>()
    private fun motionSession(behavior: Any): Session? = sessions.firstOrNull { it.managesMotion(behavior) }
    fun ownsMotion(behavior: Any): Boolean = motionSession(behavior) != null
    fun ownsPlayerMotion(player: Any): Boolean = sessions.any { it.managesMotionPlayer(player) }
    // submitBitmap can precede the first queue snapshot or even the content view.
    private data class NativeCover(val id: Long, val queueId: Long, val image: WeakReference<Bitmap>)
    private val nativeCovers = WeakHashMap<Any, NativeCover>()
    private fun intercept(player: Any): Session? = sessions.firstOrNull { it.isPlayer(player) }
    @Volatile private var service: Any? = null
    @Volatile private var serviceGeneration = 0L
    private val scope = HookRegistrationScope()

    private fun hasVideoItem(item: Any): Boolean {
        val method = members.method("hasVideo")
        return method.declaringClass.isInstance(item) && method.invoke(item) == true
    }

    private fun isVideoPlayer(owner: Any): Boolean =
        sessions.firstOrNull { it.isPlayer(owner) }?.isVideo == true ||
            field("song", owner)?.let(::hasVideoItem) == true

    private fun isVideoItem(media: Any): Boolean = isVideoMediaItem(
        call("getMediaType", media) as Int,
        call("isMediaKindVideo", media) == true,
    )

    private fun call(role: String, receiver: Any?, vararg args: Any?) =
        members.method(role).invoke(receiver, *args)
    private fun field(role: String, receiver: Any) = members.field(role).get(receiver)

    fun install() {
        fun after(role: String, action: (Any, Array<Any?>) -> Unit) {
            check(ModernXposedRuntime.hookMethod(members.method(role), object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    runCatching { action(checkNotNull(param.thisObject), param.args) }
                        .onFailure { ModernXposedRuntime.log("Standalone callback $role", it) }
                }
            }, scope))
        }
        fun before(role: String, action: (MethodHookParam) -> Unit) {
            check(ModernXposedRuntime.hookMethod(members.method(role), object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching { action(param) }
                        .onFailure { ModernXposedRuntime.log("Standalone hook $role", it) }
                }
            }, scope))
        }
        val backOwnerField = members.field("backOwner")
        fun callbackSession(param: MethodHookParam): Session? {
            val callback = param.thisObject ?: return null
            if (!backOwnerField.declaringClass.isInstance(callback)) return null
            val owner = backOwnerField.get(callback)
            return sessions.firstOrNull { it.owner === owner }
        }
        try {
            after("onCreate") { owner, _ ->
                serviceGeneration++
                service = owner
                sessions.toList().forEach(Session::serviceChanged)
            }
            after("onDestroy") { owner, _ ->
                if (owner === service) {
                    service = null
                    sessions.toList().forEach(Session::serviceChanged)
                }
            }
            after("event") { _, args ->
                val audioChanged = field("eventName", checkNotNull(args[0])) == AUDIO_EVENT
                val notify = Runnable {
                    sessions.toList().forEach { if (audioChanged) it.refresh() else it.validateClock() }
                }
                if (Looper.myLooper() === main.looper) notify.run() else main.post(notify)
            }
            after("setLikeState") { item, _ ->
                main.post { sessions.toList().forEach { it.likeChanged(item) } }
            }
            after("submitBitmap") { model, args ->
                val bitmap = args[0] as? Bitmap ?: return@after
                val song = cache.current() ?: return@after
                val id = song.details.appleMusicId
                val queueId = call("itemQueueId", song.item) as Long
                main.post {
                    if (scope.isActive && bitmap.edge() > 2 && cache.current()?.details?.appleMusicId == id) {
                        val old = nativeCovers[model]
                        if (old?.id == id && old.queueId == queueId) {
                            val video = hasVideoItem(song.item)
                            if ((old.image.get()?.edge(video) ?: 0) >= bitmap.edge(video)) return@post
                        }
                        nativeCovers[model] = NativeCover(id, queueId, WeakReference(bitmap))
                        sessions.toList().forEach(Session::refresh)
                    }
                }
            }
            before("selectPane") { param ->
                val owner = param.thisObject ?: return@before
                val session = intercept(owner) ?: return@before
                if (!session.supportsMusicVideo && isVideoPlayer(owner)) return@before
                param.interceptStandaloneLyrics {
                    if (!session.expand(true)) false else {
                        val args = param.args.copyOf()
                        session.replayNativeLyrics = { if (session.isPlayer(owner)) call("selectPane", owner, *args) }
                        true
                    }
                }
            }
            before("back") { param ->
                val session = callbackSession(param) ?: return@before
                if (session.commitPredictiveBack() || session.back()) param.result = null
            }
            before("backStart") { param -> callbackSession(param)?.beginPredictiveBack() }
            before("backProgress") { param ->
                val session = callbackSession(param) ?: return@before
                val progress = field("backProgressValue", checkNotNull(param.args[0])) as Float
                session.progressPredictiveBack(progress)
            }
            before("backCancel") { param -> callbackSession(param)?.cancelPredictiveBack() }
            before("requestState") { param ->
                val behavior = param.thisObject ?: return@before
                val state = param.args[0] as Int
                val session = motionSession(behavior)
                if (session != null) {
                    if (session.requestMotionTarget(state)) param.result = null
                } else if (state == 3) {
                    val target = sessions.firstOrNull { it.isBehavior(behavior) }
                    if (target != null && (!target.isVideo || target.supportsMusicVideo) && target.expand(false))
                        param.result = null
                }
            }
            before("settleSheet") { param ->
                val behavior = param.thisObject ?: return@before
                if (motionSession(behavior) != null) param.result = null
            }
            before("motionSyncState") { param ->
                val behavior = param.thisObject ?: return@before
                val session = motionSession(behavior) ?: return@before
                if (!session.motionWriteback) param.result = null
            }
            for (role in listOf("touchIntercept", "touchEvent", "nestedStart")) before(role) { param ->
                val behavior = param.thisObject ?: return@before
                if (motionSession(behavior) != null) param.result = false
            }
            for (role in listOf("nestedPreScroll", "nestedStop")) before(role) { param ->
                val behavior = param.thisObject ?: return@before
                if (motionSession(behavior) != null) param.result = null
            }
            editorialVideo?.let { editorial ->
                runCatching {
                    check(editorial.install(scope) { registry -> sessions.any { it.ownsEditorialCover(editorial, registry) } })
                }.onFailure {
                    editorialVideo = null
                    ModernXposedRuntime.log("Standalone Editorial Video attach hook unavailable", it)
                }
            }
            musicVideo = names.optJSONObject("musicVideo")?.let { video ->
                runCatching { StandaloneMusicVideo(loader, video).also { it.install(scope) } }
                    .onFailure { ModernXposedRuntime.log("Standalone music video contract unavailable", it) }
                    .getOrNull()
            }
            actionSheet = names.optJSONObject("actionSheet")?.let { sheet ->
                runCatching { StandaloneActionSheet(loader, sheet, main, members.field("pane").type).also { it.install() } }
                    .onFailure { ModernXposedRuntime.log("Standalone ActionSheet contract unavailable", it) }
                    .getOrNull()
            }
            scope.activate()
        } catch (error: Throwable) {
            scope.close()
            throw error
        }
    }

    fun close() {
        sessions.toList().forEach(Session::close)
        actionSheet?.close()
        actionSheet = null
        scope.close()
        nativeCovers.clear()
        service = null
    }

    private data class QueueState(
        val queue: PlaybackQueue, val track: PlaybackTrack, val persistent: Long, val album: String,
        val url: String?, val color: Int?, val previous: Boolean, val next: Boolean, val autoplay: Boolean?,
        val isVideo: Boolean, val editorialArtwork: PlaybackEditorialArtwork?, val videoAspectRatio: Float?,
    )

    private fun artworkUrl(media: Any, pixels: Int): String? = runCatching {
        (call("getArtworkUrl", media, pixels, pixels) as? String)?.takeIf(String::isNotBlank)
    }.onFailure { ModernXposedRuntime.log("Standalone artwork URL unavailable", it) }.getOrNull()

    private fun autoplay(controller: Any) = continuousPlaybackEnabled(
        call("getContinuousPlaybackState", controller) as Int,
        call("canSetContinuousPlaybackMode", controller) as Boolean,
    )

    private fun readQueue(controller: Any, pixels: Int, includeUpcoming: Boolean, previousQueue: PlaybackQueue?, includeHistory: Boolean): QueueState? {
        val current = call("getCurrentItem", controller) ?: return null
        val item = checkNotNull(call("getItem", current))
        fun track(entry: Any, media: Any = checkNotNull(call("getItem", entry))): PlaybackTrack {
            val subscriptionId = catalogNumericId(call("getSubscriptionStoreId", media))
            val catalogId = subscriptionId?.takeIf { call("getMediaType", media) == 1 }
            val id = subscriptionId ?: (call("getReportingAdamId", media) as Long).takeIf { it > 0 }?.toString()
            return PlaybackTrack(queueId(entry), id,
                (call("getTitle", media) as? String).orEmpty(), (call("getArtistName", media) as? String).orEmpty(),
                call("isInQueueSection", entry) as Boolean, call("isFromContinuousPlayback", media) as Boolean,
                artworkUrl(media, QueueArtworkPixels), explicit = isExplicitContent(explicitContent, media), catalogId = catalogId)
        }
        val now = track(current, item)
        val index = call("getPlaybackQueueIndex", controller) as Int
        val count = call("getPlaybackQueueItemCount", controller) as Int
        val canSkip = call("canSkipToQueueItem", controller) == true
        val queue = previousQueue?.takeIf { !includeUpcoming && it.index == index && it.count == count && it.currentId == now.queueId }
            ?: run {
                // The full queue can materialize an entire library. Only ask while the page owns the sheet.
                val all = if (includeHistory) (call("getAllQueueItems", controller) as? List<*>).orEmpty() else emptyList()
                val cursor = all.indexOfFirst { it != null && queueId(it) == now.queueId }
                val history = if (cursor > 0) all.subList(0, cursor).filterNotNull().map { track(it) } else emptyList()
                val remaining = if (cursor >= 0) all.subList(cursor, all.size) else call("getQueueItems", controller) as List<*>
                val upcoming = remaining.filterNotNull().map { track(it) }.upcomingAfter(now.queueId)
                PlaybackQueue(index, count, now.queueId, upcoming,
                    canSkip, truncatedQueue(index, count, upcoming.size), history,
                    call("canEditPlaybackQueue", controller) == true)
            }
        fun adjacent(forward: Boolean) = if (canSkip) {
            swipeQueue?.adjacent(controller, index, count, now.queueId, forward, ::queueId)?.let { track(it) }
        } else null
        val refreshed = queue.copy(current = now, previous = adjacent(false), next = adjacent(true), canSkip = canSkip,
            canRemove = removal != null && queue.canMove && controller.javaClass.name == LocalController)
        val isVideo = isVideoItem(item)
        val video = musicVideo.takeIf { isVideo }
        return QueueState(refreshed, now, call("getPersistentId", item) as Long,
            (call("getAlbumTitle", item) as? String).orEmpty(), if (!isVideo || video != null) artworkUrl(item, pixels) else null,
            safeArtworkColor(call("getArtworkBackgroundColor", item) as Int),
            call("canSkipToPreviousItem", controller) as Boolean, call("canSkipToNextItem", controller) as Boolean,
            autoplay(controller), isVideo, if (isVideo) null else editorialVideo?.fromMedia(item),
            video?.localController(controller)?.let(video::videoAspectRatio))
    }

    private fun queueId(entry: Any) = call("getPlaybackQueueId", entry) as Long

    inner class Session(
        val owner: Any, private val activity: Activity, override val coordinator: View,
        private val sheet: View, private val chrome: FragmentContentContract,
        private val handleBack: () -> Boolean,
        private val predictiveBack: () -> FragmentPlayerPredictiveBack?,
        private val miniRoot: () -> View?,
        onMotionState: (Int) -> Unit,
        private val restoreMini: (Float, Int?) -> Unit,
    ) : StandalonePlaybackPort {
        private val player get() = chrome.playerOf.invoke(owner)
        private var sing = vocalAttenuation
        private var rememberedVocalLevel: Float? = null
        private val behavior get() = player?.let(chrome.playerBehavior::get)
        private var requestExpand: ((Boolean) -> Boolean)? = null
        override fun onExpand(request: (Boolean) -> Boolean) { requestExpand = request }
        var replayNativeLyrics: (() -> Unit)? = null
        private var audioQualitySettings = resolveAudioQualitySettings(loader, audioQualitySettingsProfile, activity)
        override val canOpenAudioQualitySettings get() = audioQualitySettings != null
        fun expand(lyrics: Boolean) = active && requestExpand?.invoke(lyrics) == true
        fun isPlayer(candidate: Any) = player === candidate
        fun isBehavior(candidate: Any) = behavior === candidate
        private val artworkId = activity.resources.getIdentifier(resources.getString("artwork"), "id", activity.packageName)
            .also { check(it != 0) { "Missing mini artwork container" } }
        private val radiusId = activity.resources.getIdentifier(resources.getString("artworkRadius"), "dimen", activity.packageName)
            .also { check(it != 0) { "Missing mini artwork radius" } }
        override val miniArtworkRadius get() = activity.resources.getDimension(radiusId)
        override fun miniArtworkSlot(content: View): View? = content.findViewById(artworkId)
        override fun miniArtwork(content: View): View? =
            if (isVideo && supportsMusicVideo) miniArtworkSlot(content)
            else miniArtworkChild(content, members.method("artworkView"))

        private fun miniArtworkChild(content: View, method: Method): View? {
            val container = content.findViewById<ViewGroup>(artworkId) ?: return null
            for (index in 0 until container.childCount) {
                val child = container.getChildAt(index)
                if (method.declaringClass.isInstance(child)) return method.invoke(child) as? View
            }
            return null
        }

        private val videoBridge = musicVideo
        private val videoSurface = videoBridge?.newSurface()
        override val supportsMusicVideo get() = videoSurface != null
        override val musicVideoFullScreen get() = videoSurface?.owner == MusicVideoSurface.Owner.FullScreen

        override fun ownMusicVideoCard(resuming: Boolean) {
            val video = videoSurface ?: return
            checkNotNull(videoBridge).showCard(video, resuming)
        }

        override fun releaseMusicVideoCard(restoreMini: Boolean) {
            val video = videoSurface ?: return
            // The host window stops underneath its full-screen Activity. That Activity owns its output.
            if (video.owner == MusicVideoSurface.Owner.FullScreen && !video.launchPending && !restoreMini) return
            val bridge = checkNotNull(videoBridge)
            bridge.release(video, restoreNative = !restoreMini && expanded && sheet.isAttachedToWindow)
            if (restoreMini && isVideo) bridge.restoreMini(video) {
                miniRoot()?.let { miniArtworkChild(it, bridge.miniVideoDisplay) }
            }
        }

        override fun musicVideoTextureChanged(texture: SurfaceTexture, available: Boolean) {
            videoSurface?.textureChanged(texture, available)
        }

        override fun launchMusicVideoFullScreen() {
            val video = videoSurface ?: return
            checkNotNull(videoBridge).launch(video, activity)
        }

        fun closeMusicVideo() {
            val video = videoSurface ?: return
            checkNotNull(videoBridge).release(video)
            video.controllerChanged(null)
        }

        override val serviceGeneration get() = this@StandalonePlayback.serviceGeneration.takeIf { service != null }
        override val expanded get() = behavior?.let { chrome.behaviorState.getInt(it) == 3 } == true
        override val collapsedOrHidden get() = behavior?.let { chrome.behaviorState.getInt(it) in 4..5 } == true
        override val nativeLyricsSelected get() = (player?.let { field("pane", it) } as? Enum<*>)?.name == "LYRICS"

        override fun restoreNativeOpen() {
            if (!sheet.isAttachedToWindow) return
            val replay = replayNativeLyrics
            replayNativeLyrics = null
            try {
                if (!expanded) behavior?.let { call("requestState", it, 3) }
            } finally {
                replay?.invoke()
            }
        }
        private var motionBehavior: Any? = null
        private var motionPlayer: Any? = null
        private var motionTarget: ((Boolean) -> Unit)? = null
        private var requestingTitleNavigation: (() -> Runnable?)? = null
        private var pendingTitleNavigation: Runnable? = null
        private fun topFor(state: Int): Int {
            val current = motionBehavior ?: behavior ?: return 0
            return call("motionStateToTop", current, state) as Int
        }
        private val motionSync = PlayerMotionSync(
            readTop = ::topFor,
            readSheetTop = { sheet.top },
            offsetSheet = sheet::offsetTopAndBottom,
            notifyProgress = { top -> call("motionSyncProgress", motionBehavior, top) },
            notifyState = { state ->
                call("motionSyncState", motionBehavior, state)
                onMotionState(state)
            },
        )
        private val predictive = PlayerPredictiveBackControl({ predictiveBack() }, { failure(it) })
        override val collapsedTop get() = motionSync.collapsedTop
        override val expandedTop get() = motionSync.expandedTop
        val motionWriteback get() = motionSync.writeback
        fun managesMotion(candidate: Any): Boolean = motionBehavior === candidate
        fun managesMotionPlayer(candidate: Any): Boolean = motionPlayer === candidate

        private var editorialClaimed = false
        private var editorialOwner: Any? = null
        private val coverLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (editorialClaimed) syncEditorialOwner(treeChanged = true)
        }

        private fun editorialRegistry(editorial: StandaloneEditorialVideo): Any? =
            player?.let { editorial.registry(field("coverModel", it)) }

        fun ownsEditorialCover(editorial: StandaloneEditorialVideo, candidate: Any): Boolean =
            editorialClaimed && ownsEditorialRegistry(editorialRegistry(editorial), candidate)

        override fun ownEditorialArtwork(owned: Boolean) {
            if (editorialVideo == null || !owned && !editorialClaimed) return
            if (owned != editorialClaimed) {
                editorialClaimed = owned
                if (owned) sheet.addOnLayoutChangeListener(coverLayout)
                else sheet.removeOnLayoutChangeListener(coverLayout)
            }
            syncEditorialOwner()
        }

        private fun syncEditorialOwner(treeChanged: Boolean = false) {
            val editorial = editorialVideo ?: return
            val previous = editorialOwner
            runCatching {
                val current = editorialRegistry(editorial)
                val next = current.takeIf { editorialClaimed }
                if (editorialClaimed && !treeChanged && previous === next) return
                editorialOwner = null
                if (previous != null && previous !== current) editorial.detachNativeCover(sheet, previous)
                if (next != null) {
                    editorial.detachNativeCover(sheet, next)
                    editorialOwner = next
                } else if (!editorialClaimed && current != null) {
                    editorial.restoreNativeCover(sheet, current)
                }
            }.onFailure { ModernXposedRuntime.log("Standalone Editorial Video ownership change failed", it) }
        }

        override fun prepareEditorialArtwork(): Boolean {
            val editorial = editorialVideo ?: return false
            if (!editorial.allowed(activity)) return false
            if (!editorialClaimed) return false
            syncEditorialOwner()
            return editorialOwner != null
        }

        override fun ownMotion(onMix: (AutoMixVisualSample) -> Unit, onTarget: (Boolean) -> Unit) {
            val nativePlayer = checkNotNull(player)
            val current = checkNotNull(chrome.playerBehavior.get(nativePlayer)) { "Player behavior unavailable" }
            motionBehavior = current
            motionPlayer = nativePlayer
            motionTarget = onTarget
            replayNativeLyrics = null
            autoMix.observeVisual(coordinator) { sample ->
                val lead = sample.leadId.takeIf { sample.handoffMs != null }
                if (localPosition?.handoff(lead) == true) refresh()
                onMix(sample)
            }
            receiver.refreshSelection()
            queueTicks = 0
            motionSync.reset()
            cancelNativeSettle(current)
        }

        override fun syncMotion(progress: Float, state: Int) {
            if (motionBehavior == null) return
            if (state == 3) pendingTitleNavigation = null
            motionSync.sync(progress, state)
        }

        override fun releaseMotion() {
            val nativePlayer = motionPlayer ?: return
            val pending = pendingTitleNavigation
            pendingTitleNavigation = null
            autoMix.observeVisual(coordinator, null)
            localPosition?.handoff(null)
            val endpoint: Float
            try {
                if (!sheet.isAttachedToWindow || nativePlayer !== player) return
                // Syncing the nearest endpoint would overwrite STATE_HIDDEN with COLLAPSED.
                if (behavior?.let(chrome.behaviorState::getInt) == 5) return
                val expanded = motionSync.restoreExpanded()
                endpoint = if (expanded) 1f else 0f
                motionSync.sync(endpoint, if (expanded) 3 else 4)
            } finally {
                predictive.reset()
                motionBehavior = null
                motionPlayer = null
                motionTarget = null
                motionSync.reset()
            }
            try {
                // d(float) was suppressed during ownership. Repaint even when N kept the same state.
                chrome.playerSlide.get(nativePlayer)?.let { chrome.progress.invoke(it, endpoint) }
            } finally {
                reconcileMini(endpoint)
                if (endpoint == 0f && pending != null) {
                    val expected = epoch
                    // Let the app release the Compose layer and restore the native player first.
                    main.post {
                        if (!active || epoch != expected || !scope.isActive || !sheet.isAttachedToWindow) return@post
                        runCatching {
                            if (motionPlayer == null && nativePlayer === player &&
                                behavior?.let(chrome.behaviorState::getInt) == 4) pending.run()
                        }.onFailure { ModernXposedRuntime.log("Standalone title navigation failed after collapse", it) }
                    }
                }
            }
        }

        private fun reconcileMini(endpoint: Float) {
            if (motionPlayer != null || state == null || isVideo && !supportsMusicVideo) return
            restoreMini(endpoint, behavior?.let(chrome.behaviorState::getInt))
        }

        fun requestMotionTarget(state: Int): Boolean {
            val target = motionTarget ?: return false
            return runCatching {
                motionSync.request(state) { expanded ->
                    if (expanded) pendingTitleNavigation = null
                    else requestingTitleNavigation?.let { take ->
                        runCatching(take)
                            .onSuccess { if (it != null) pendingTitleNavigation = it }
                            .onFailure { ModernXposedRuntime.log("Standalone title navigation handoff failed", it) }
                    }
                    target(expanded)
                }
            }.onFailure(failure).isSuccess
        }

        private fun cancelNativeSettle(current: Any) {
            val dragHelper = members.field("dragHelper").get(current)
            if (dragHelper != null) {
                (members.field("dragScroller").get(dragHelper) as OverScroller).abortAnimation()
                members.method("dragState").invoke(dragHelper, 0)
            }
            val settleHelper = members.field("settleHelper").get(current)
            if (settleHelper != null) {
                members.field("settleRunning").setBoolean(settleHelper, false)
                sheet.removeCallbacks(members.field("settleRunnable").get(settleHelper) as Runnable)
            }
        }

        private val modes = TabletPlaybackModes(loader, profile) { player }
        private val routeModel by lazy {
            runCatching {
                val vm = checkNotNull(removal).method("getSharePlayConnected").declaringClass
                FragmentProfileMembers(loader, names.getJSONObject("lyrics"), "standalonePlayer.lyrics",
                    FragmentMemberRequirements()).activityModel(vm)(activity)
            }.onFailure { ModernXposedRuntime.log("Queue route unavailable", it) }.getOrNull()
        }

        private fun removableRoute(extras: Bundle?) = queueVisible && removal.allowsRemoval(extras, routeModel)

        private var state: QueueState? = null
        val isVideo: Boolean get() = state?.isVideo == true
        private val artScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val thumbnails = QueueArtworkCache<Bitmap>(artScope, Bitmap::getAllocationByteCount)
        private val fullCovers = FullArtworkPrefetch<Bitmap>(artScope, { it.edge(isVideo) })
        private var preloadedQueue: PlaybackQueue? = null
        private val favorite = FavoriteState(main, ::refresh)
        private val playToggle = PendingPlaybackToggle()
        private var restart: PendingLyricSeek? = null
        private val pixels get() = minOf(coordinator.width, coordinator.height).coerceAtLeast(1024)
        private fun decoder(limit: Int? = null): Any {
            val builder = members.constructor("artworkBuilder").newInstance(activity.applicationContext)
            if (limit != null) members.field("artworkLimit").setInt(builder, limit)
            return members.constructor("artworkDecoder").newInstance(builder)
        }
        private val fullDecoder by lazy { decoder() }
        private val queueDecoder by lazy { decoder(QueueArtworkPixels) }
        private val diskCache by lazy {
            @Suppress("DEPRECATION")
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY
                else Bitmap.CompressFormat.WEBP
            ArtworkDiskCache(
                dir = File(activity.applicationContext.cacheDir, "am_plus_standalone_artwork"),
                read = { file -> BitmapFactory.decodeFile(file.path)?.takeIf { it.edge() > 2 } },
                write = { bitmap, out, quality -> !bitmap.isRecycled && bitmap.compress(format, quality, out) },
            )
        }
        private var artwork = ArtworkRequest<Bitmap> { it.edge() }
        private var generation = 0L
        private var queueTicks = 0
        @Volatile private var queueVisible = false
        private var prefetchCatalog = false
        private var catalogIds = emptySet<String>()
        override fun showQueue(visible: Boolean) {
            if (visible && !queueVisible) prefetchCatalog = true
            queueVisible = visible
            if (visible) {
                queueTicks = 0
                refresh()
            } else receiver.refreshSelection()
        }

        private val metadataLag get() = refreshes.waiting
        private var moreRequest: StandaloneActionSheet.Request? = null
        private val refreshes = PlaybackRefresh()
        @Volatile private var epoch = 0L
        @Volatile private var active = false
        private var lastSnapshot: PlaybackSnapshot? = null
        private var unavailablePublished = false
        private lateinit var update: (PlaybackSnapshot) -> Unit
        private lateinit var failure: (Throwable) -> Unit
        private val tick = Runnable { refresh() }
        override val lyricsTheme by lazy { AppleMusicLyricsTypefaceTheme(activity, typefaceSession) }
        override fun observeTypeface(refresh: () -> Unit) = typefaceSession.observeTypeface(refresh)
        override val canSetAutoMix get() = autoMix.installed && saveAutoMix != null
        override fun setAutoMix(enabled: Boolean) = saveAutoMix?.invoke(enabled) == true

        private val receiver = lyrics.newStandaloneReceiver(activity, { main.post(tick) }) {
            val store = call("lyricPreferences", null)
            readLyricSelection(members.field("lyricDisplayDefault").get(null) as Enum<*>) { key, default ->
                call("readLyricPreference", store, members.field(key).get(null), default)
            }
        }
        private var identity: HostSubscription? = null
        private var publishedItem: Any? = null
        private var publishedArtwork: PlaybackEditorialArtwork? = null

        private fun readPublishedArtwork(now: QueueState, item: Any, expected: Long): PlaybackEditorialArtwork? {
            val editorial = editorialVideo ?: return null
            if (now.isVideo || !members.method("storeId").declaringClass.isInstance(item)) return null
            val queueId = call("itemQueueId", item) as Long
            val id = (call("storeId", item) as? String)?.takeUnless { it.isBlank() || it == "0" }
                ?: cache.current()?.takeIf { it.item === item }?.details?.appleMusicId?.toString()
            if (!matchesEditorialPublication(epoch, expected, now.track.queueId, queueId, now.track.mediaId, id))
                return null
            return editorial.fromSong(item)
        }

        private fun editorialFor(now: QueueState): PlaybackEditorialArtwork? {
            val editorial = editorialVideo ?: return null
            if (now.isVideo || !editorial.allowed(activity)) return null
            return mergeEditorialArtwork(now.editorialArtwork, publishedArtwork)
        }

        private fun onPlaybackItem(item: Any?) {
            val expected = epoch
            localPosition?.invalidateSupplier()
            main.post {
                if (!active || expected != epoch) return@post
                publishedItem = item
                val now = state
                val snapshot = lastSnapshot
                if (now != null && snapshot != null && item != null) runCatching {
                    publishedArtwork = readPublishedArtwork(now, item, expected) ?: return@runCatching
                    val art = editorialFor(now)
                    if (art != snapshot.editorialArtwork) {
                        val next = snapshot.copy(editorialArtwork = art)
                        lastSnapshot = next
                        update(next)
                    }
                }.onFailure { ModernXposedRuntime.log("Editorial metadata unavailable", it) }
                refresh()
            }
        }

        private var catalogMetadata: HostSubscription? = null
        private val localPosition = lyricsClock?.let { StandaloneLyricsClock(it, autoMix::handoffPositionMs) }

        private fun connectedBrowser() = modes.connectedBrowser().also { localPosition?.observeBrowser(it) }

        fun serviceChanged() {
            restart = null
            localPosition?.reset()
            if (active) main.post(tick)
        }

        fun validateClock() {
            if (!active || localPosition == null) return
            runCatching {
                connectedBrowser()
                validateCurrentTrack()
            }.onFailure { localPosition.invalidateSupplier() }
        }

        private fun validateCurrentTrack() {
            localPosition?.validate { browser, id ->
                !metadataLag && state?.track?.queueId == id && metadataForQueue(browser, id) != null
            }
        }

        override fun start(update: (PlaybackSnapshot) -> Unit, failure: (Throwable) -> Unit) {
            this.update = update
            this.failure = failure
            sessions += this
            catalogMetadata = PlaybackManager.observeCatalogMetadata(
                post = { callback -> main.post { callback() } },
                matches = { active && it in catalogIds },
                refresh = ::refresh,
            )
            foreground(true)
        }

        fun closeCatalogMetadata() {
            catalogMetadata?.close()
            catalogMetadata = null
            catalogIds = emptySet()
        }

        override fun foreground(active: Boolean) {
            if (!active) {
                favorite.cancelTimeout()
                identity?.close()
                identity = null
                publishedItem = null
                publishedArtwork = null
                restart = null
                localPosition?.reset()
                closeMoreActions()
                if (videoSurface?.launchPending == true) releaseMusicVideoCard()
                epoch++
                refreshes.finish()
                refreshes.resetGrace()
                playToggle.clear()
                pendingTitleNavigation = null
                artwork.detach()
                preloadedQueue = null
                thumbnails.cancelPreload()
                fullCovers.cancelPrefetch()
            }
            this.active = active
            main.removeCallbacks(tick)
            if (active) {
                favorite.scheduleTimeout()
                if (identity == null) identity = cache.observePlaybackItem(::onPlaybackItem)
                receiver.refreshSelection()
                refresh()
            }
        }

        override fun close() {
            requestExpand = null
            closeCatalogMetadata()
            closeMusicVideo()
            ownEditorialArtwork(false)
            foreground(false)
            thumbnails.close()
            fullCovers.close()
            artScope.cancel()
            try { releaseMotion() } finally {
                sessions -= this
                receiver.close()
            }
        }

        fun back() = active && runCatching(handleBack).onFailure(failure).getOrDefault(false)
        fun beginPredictiveBack() = active && predictive.start()
        fun progressPredictiveBack(progress: Float) { if (active) predictive.update(progress) }
        fun cancelPredictiveBack() { if (active) predictive.cancel() }
        fun commitPredictiveBack() = active && predictive.commit()

        private fun clock(role: String): Long? {
            if (!active) return null
            return runCatching {
                val browser = connectedBrowser() ?: return null
                (call(role, browser) as Long).takeIf { it >= 0 }
            }.onFailure(failure).getOrNull()
        }
        private fun browserPosition(browser: Any): Long? =
            (call("getCurrentPosition", browser) as Long).takeIf { it >= 0L }

        override fun positionMs(): Long {
            if (!active) return 0L
            val local = if (metadataLag) null else localPosition?.positionMs()
            val reported = local ?: clock("getCurrentPosition") ?: 0L
            return restart?.restartPosition(reported, SystemClock.uptimeMillis()) ?: reported
        }
        override fun durationMs() = clock("getDuration")?.takeIf { it > 0 }

        // MediaPlaybackService creates the manager on its own HandlerThread.
        private fun controller(onError: (Throwable) -> Unit = failure, block: (Any) -> Unit): Boolean {
            val current = service ?: return false
            val handler = field("handler", current) as Handler
            val expected = epoch
            return handler.post {
                if (!active || expected != epoch) return@post
                if (current !== service) {
                    main.post { if (active && expected == epoch) unavailable() }
                    return@post
                }
                runCatching {
                    check(Looper.myLooper() === handler.looper)
                    val manager = checkNotNull(field("manager", current))
                    block(checkNotNull(field("controller", manager)))
                }.onFailure { error -> main.post { if (active && expected == epoch) onError(error) } }
            }
        }

        private fun scheduleTick(delayMs: Long) {
            main.removeCallbacks(tick)
            main.postDelayed(tick, delayMs)
        }

        override fun refresh() {
            if (!active) return
            scheduleTick(500)
            runCatching {
                val browser = connectedBrowser()
                if (service == null || browser == null) return unavailable()
                validateCurrentTrack()
                if (!refreshes.request()) return
                val expected = epoch
                val source = service
                val old = state?.queue
                val full = queueTicks++ % 4 == 0
                val size = pixels
                val includeHistory = queueVisible && motionPlayer != null
                val posted = controller(onError = { refreshes.finish(); failure(it) }) { controller ->
                    val next = readQueue(controller, size, full, old, includeHistory && queueVisible)
                    main.post {
                        if (!active || epoch != expected) return@post
                        val again = refreshes.finish()
                        runCatching {
                            if (source !== service) unavailable() else accept(next, controller)
                        }.onFailure(failure)
                        if (again && active && epoch == expected) refresh()
                    }
                }
                if (!posted) unavailable()
            }.onFailure { refreshes.finish(); failure(it) }
        }

        private fun unavailable() {
            pendingTitleNavigation = null
            restart = null
            favorite.reset()
            localPosition?.reset()
            if (refreshes.pending) {
                epoch++
                refreshes.finish()
            }
            publishedItem = null
            publishedArtwork = null
            playToggle.clear()
            if (active && refreshes.waiting) scheduleTick(500)
            refreshes.resetGrace()
            lastSnapshot = null
            catalogIds = emptySet()
            if (state != null) {
                generation++
                artwork.detach()
                artwork = ArtworkRequest { it.edge() }
                preloadedQueue = null
                thumbnails.cancelPreload()
                fullCovers.clear()
                receiver.reset()
                state = null
                closeMusicVideo()
            }
            if (unavailablePublished) return
            unavailablePublished = true
            update(PlaybackSnapshot(
                queue = PlaybackQueue(-1, 0, null, emptyList(), false, false),
                title = "", artist = "", album = "", mediaId = null,
                playing = false, buffering = false, shuffle = null, repeat = null, favorite = null,
                more = false, canToggle = false, canSeek = false, previous = false, next = false,
                variant = null, bitDepth = null, sampleRate = null, codec = null, hiResAvailable = false,
                artworkKey = null, generation = generation, bitmap = null, color = null, lyrics = PlaybackLyrics.Pending,
            ))
        }

        private fun accept(next: QueueState?, controller: Any) {
            val browser = connectedBrowser()
            val metadata = if (next != null && browser != null) metadataForQueue(browser, next.track.queueId) else null
            if (next == null || browser == null || metadata == null) {
                val now = SystemClock.uptimeMillis()
                val delay = refreshes.retryDelayMs(now, connected = browser != null, hasCurrent = state != null,
                    queueEmpty = next == null, awaitingToggle = playToggle.awaitingConfirmation(now)) ?: return unavailable()
                localPosition?.invalidateSupplier()
                return scheduleTick(delay)
            }
            refreshes.resetGrace()
            unavailablePublished = false
            val changed = state?.track?.queueId != next.track.queueId || state?.track?.mediaId != next.track.mediaId ||
                state?.persistent != next.persistent
            if (changed) {
                pendingTitleNavigation = null
                restart = null
                localPosition?.reset()
                favorite.reset()
            }
            val wasVideo = state?.isVideo == true
            if (changed || state?.url != next.url || wasVideo != next.isVideo) {
                generation++
                artwork.detach()
                val video = next.isVideo
                artwork = ArtworkRequest { it.edge(video) }
                if (!next.isVideo || supportsMusicVideo) {
                    val size = pixels
                    next.url?.let { fullCovers.peek(it, size) }?.takeUnless { it.isRecycled }
                        ?.let { artwork.offerCached(it, size) }
                }
            }
            if (changed || next.isVideo != wasVideo) {
                publishedArtwork = publishedItem?.let { readPublishedArtwork(next, it, epoch) }
            }
            state = next
            if (editorialClaimed && !next.isVideo) syncEditorialOwner()
            if (next.isVideo) {
                videoSurface?.controllerChanged(videoBridge?.localController(controller))
                preloadedQueue = null
                thumbnails.cancelPreload()
                fullCovers.cancelPrefetch()
            } else if (wasVideo) closeMusicVideo()
            publish(next, browser, metadata)
        }

        private fun matchesSong(now: QueueState, item: Any): Boolean =
            members.method("storeId").declaringClass.isInstance(item) && call("itemQueueId", item) == now.track.queueId &&
                ((now.track.mediaId != null && call("storeId", item) == now.track.mediaId) ||
                    (now.persistent != 0L && call("persistentId", item) == now.persistent))

        private fun song(now: QueueState) = player?.let { field("song", it) }?.takeIf { matchesSong(now, it) }

        private fun metadataForQueue(browser: Any, queueId: Long): Bundle? =
            (call("metadata", browser)?.let { field("metadataExtras", it) } as? Bundle)?.takeIf {
                it.containsKey(QUEUE_ID) && it.getLong(QUEUE_ID) == queueId
            }

        private fun currentLyricsSong(now: QueueState): TargetCurrentSong? = cache.current()?.takeIf {
            call("itemQueueId", it.item) == now.track.queueId &&
                (it.details.appleMusicId.toString() == now.track.mediaId ||
                    now.persistent != 0L && it.persistentId == now.persistent ||
                    now.track.mediaId == null && now.persistent == 0L)
        }

        private fun lyricsMenuFor(song: TargetCurrentSong): TabletTranslationMenu? = lyricsMenu.standaloneGlassMenu(
            activity, song.details.appleMusicId,
            receiver.availableAnnotations(TargetConfigClient.currentSettings().hideChinesePronunciation)
                .takeIf { receiver.hasDocument },
            receiver.selection,
        )

        override fun performLyricsMenuAction(queueId: Long, songId: Long?, action: TabletTranslationAction) {
            if (!active || metadataLag || motionPlayer == null) return
            runCatching {
                val now = state?.takeIf { it.track.queueId == queueId && !it.isVideo } ?: return
                val browser = connectedBrowser() ?: return
                val metadata = metadataForQueue(browser, queueId) ?: return
                val current = currentLyricsSong(now) ?: return
                val menu = lyricsMenuFor(current) ?: return
                if (menu.songId != songId || menu.rows.none { it.action == action }) return
                if (action == TabletTranslationAction.LYRICS_MENU) {
                    lyricsMenu.openStandalone(activity)
                } else {
                    receiver.toggleAnnotation(action) {
                        LyricsComponentPresentation.setAnnotationPreference(lyricPreferences, action, it)
                    }
                    publish(now, browser, metadata)
                }
            }.onFailure { ModernXposedRuntime.log("Standalone lyrics menu action failed: $action", it) }
        }

        private fun libraryArtwork(uri: Uri): String? {
            if (uri.authority != "com.apple.android.music.provider.ArtworkProvider") return null
            val path = uri.pathSegments
            if (path.firstOrNull() != "library") return null
            val type = path.getOrNull(1)?.toIntOrNull() ?: return null
            val id = path.getOrNull(2)?.toLongOrNull() ?: return null
            val track = uri.getQueryParameter("trackPid")?.toLongOrNull() ?: 0L
            return call("libraryArtwork", null, type, id, track, uri.getQueryParameter("token")) as? String
        }

        private suspend fun decode(url: String, size: Int, decoder: Any, resize: Boolean = true): Bitmap? = runInterruptible(Dispatchers.IO) {
            val uri = Uri.parse(url)
            fun read(source: Uri): Bitmap? {
                val future = call("load", decoder, source) as Future<*>
                return (future.get() as? Bitmap)?.takeIf { it.edge() > 2 }
            }
            fun readHttp(rawUrl: String): Bitmap? {
                val sized = if (resize) sizedArtwork(rawUrl, size) else rawUrl
                diskCache.get(sized, size)?.let { return it }
                val decoded = read(Uri.parse(sized)) ?: return null
                diskCache.put(sized, size, decoded)
                return decoded
            }
            if (uri.scheme != "content") return@runInterruptible readHttp(url)
            val direct = try {
                libraryArtwork(uri)?.takeIf { it.isNotBlank() }?.let(::readHttp)
            } catch (error: InterruptedException) {
                throw error
            } catch (error: Exception) {
                ModernXposedRuntime.log("Standalone library artwork unavailable", error)
                null
            }
            direct ?: read(uri)
        }

        override fun cachedQueueArtwork(uri: String): Bitmap? =
            thumbnails.peek(uri, QueueArtworkPixels)?.takeUnless { it.isRecycled }

        private suspend fun decodeQueueArtwork(uri: String): Bitmap? = try {
            decode(uri, QueueArtworkPixels, queueDecoder)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ModernXposedRuntime.log("Standalone queue artwork unavailable", error)
            null
        }

        private fun preloadQueue(queue: PlaybackQueue) {
            val uris = buildList {
                queue.next?.artworkUri?.let(::add)
                queue.previous?.artworkUri?.let(::add)
                queue.tracks.asSequence()
                    .mapNotNull { it.artworkUri }
                    .forEach(::add)
                queue.history.asReversed().asSequence()
                    .mapNotNull { it.artworkUri }
                    .forEach(::add)
            }
            thumbnails.preload(uris, QueueArtworkPixels, ::decodeQueueArtwork)
        }

        override suspend fun queueArtwork(uri: String): Bitmap? =
            thumbnails.load(uri, QueueArtworkPixels) { decodeQueueArtwork(uri) }

        override suspend fun editorialPreviewArtwork(uri: String): Bitmap? = try {
            decode(uri, pixels, fullDecoder, resize = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ModernXposedRuntime.log("Standalone Editorial Video preview unavailable", error)
            null
        }

        private fun artwork(now: QueueState): Bitmap? {
            if (now.isVideo && !supportsMusicVideo) return null
            val size = pixels
            val url = now.url
            if (url != null) {
                artwork.load(artScope, size, {
                    val inFlight = fullCovers.takeInFlight(url, size)
                    val image = if (inFlight != null) {
                        try { inFlight.await() } catch (cancelled: CancellationException) {
                            inFlight.cancel()
                            throw cancelled
                        }
                    } else decode(url, size, fullDecoder)
                    if (image != null && !image.isRecycled) fullCovers.remember(url, size, image)
                    image
                }, ::refresh, { ModernXposedRuntime.log("Standalone artwork unavailable", it) })
            }
            if (now.isVideo) return artwork.cover
            if (artwork.loading) {
                preloadedQueue = null
                thumbnails.cancelPreload()
            } else {
                prefetchNextArtwork(now, size)
                if (preloadedQueue != now.queue) {
                    preloadedQueue = now.queue
                    preloadQueue(now.queue)
                }
            }
            return artwork.cover
        }

        private fun prefetchNextArtwork(now: QueueState, size: Int) {
            val nextUrl = (now.queue.next ?: now.queue.tracks.firstOrNull())?.artworkUri
            if (nextUrl == null) {
                fullCovers.cancelPrefetch()
                return
            }
            fullCovers.prefetch(nextUrl, size, { decode(nextUrl, size, fullDecoder) },
                { ModernXposedRuntime.log("Standalone next artwork unavailable", it) })
        }

        private fun canFavorite(item: Any) = members.method("canFavorite").parameterTypes[0].isInstance(item) &&
            call("canFavorite", null, item) == true && call("library", null)?.let { call("libraryReady", it) } == true

        fun likeChanged(item: Any) {
            val now = state ?: return
            if (!active) return
            runCatching {
                if (!matchesSong(now, item)) return
                favorite.observe(call("getLikeState", item) as Int)
                val browser = connectedBrowser() ?: return refresh()
                refreshFavorite(now, browser)
            }.onFailure(failure)
        }

        private fun refreshFavorite(now: QueueState, browser: Any) {
            if (metadataLag) return refresh()
            val metadata = metadataForQueue(browser, now.track.queueId) ?: return refresh()
            publish(now, browser, metadata)
        }

        private fun catalogAliases(now: QueueState, currentId: String?): Map<String, Alias?> {
            val runtime = metadataRuntime() ?: return emptyMap()
            val tracks = (sequenceOf(now.track, now.queue.previous, now.queue.next).filterNotNull() +
                now.queue.tracks.asSequence() + now.queue.history.asReversed().asSequence()).distinctBy { it.queueId }
            fun mediaId(track: PlaybackTrack) = if (track.queueId == now.track.queueId) currentId else track.catalogId
            val ids = tracks.mapNotNull(::mediaId).toSet()
            val request = prefetchCatalog || ids != catalogIds
            catalogIds = ids
            prefetchCatalog = false
            if (request) runtime.prefetchStandaloneQueue(tracks.mapNotNull { track -> mediaId(track)?.let { it to track } })
            return ids.associateWith(runtime::effectiveAlias)
        }

        private fun publish(now: QueueState, browser: Any, metadata: Bundle) {
            // A restored sheet may already be collapsed without ever passing through releaseMotion.
            if (!now.isVideo) reconcileMini(0f)
            val cached = currentLyricsSong(now)
            val editorialArtwork = editorialFor(now)
            val item = song(now)
            val native = if (now.isVideo && !supportsMusicVideo) null
                else player?.let { field("coverModel", it) }?.let(nativeCovers::get)
            if (item != null && native != null && native.id == cached?.details?.appleMusicId &&
                native.queueId == now.track.queueId) {
                native.image.get()?.let {
                    if (!now.isVideo && now.url != null) artwork.offerPreview(it) else artwork.offer(it)
                }
            }
            val mode = modes.state(browser)
            val extras = call("extras", browser) as? Bundle
            val time = SystemClock.uptimeMillis()
            if (restart?.expired(time) == true) restart = null
            val variant = playbackVariant(extras?.getInt(VARIANT) ?: 0, dolbyAudio)
            val format = extras?.let { call("readPlaybackFormat", null, it) }
            val actions = item != null && player?.let { field("actions", it) } != null
            val canLike = item != null && actions && canFavorite(item)
            val canToggleFavorite = item?.let {
                val like = call("getLikeState", it) as Int
                favorite.observe(like)
                canLike && favorite.available(like, SystemClock.uptimeMillis())
            } == true
            val buffering = call("getPlaybackState", browser) == 2 && call("playWhenReady", browser) == true
            val playing = playToggle.resolve(call("isPlaying", browser) == true, buffering, time)
            if (!buffering && !playToggle.awaitingConfirmation(time)) {
                localPosition?.sync(browser, now.track.queueId, extras, time) { browserPosition(browser) }
            } else localPosition?.invalidateSupplier()
            val nativePlayer = player
            val lyrics = receiver.snapshot(nativePlayer, cached, now.track.queueId, extras)
            val vocalState = sing?.let { bridge ->
                runCatching { bridge.state(extras, lyrics, now.isVideo) }
                    .onFailure(::vocalAttenuationFailed).getOrNull()
            }
            val catalogId = now.track.catalogMetadataId(now.persistent, cached)
            val aliases = catalogAliases(now, catalogId)
            val currentAlias = aliases[catalogId]
            val current = now.track.copy(
                title = item?.let { call("title", it) as? String } ?: cached?.details?.title ?: now.track.title,
                artist = item?.let { call("artist", it) as? String } ?: cached?.details?.artist ?: now.track.artist,
            ).withAlias(currentAlias)
            val canNavigateTitle = titleNavigation != null && nativePlayer != null && runCatching {
                titleNavigation.canOpen(now.track.queueId, field("actions", nativePlayer), field("song", nativePlayer),
                    field("container", nativePlayer))
            }.onFailure { ModernXposedRuntime.log("Standalone title navigation target unavailable", it) }.getOrDefault(false)
            val canSeek = modes.command(browser, 5)
            val queue = now.queue.withAliases(current, aliases).copy(canRemove = now.queue.canRemove && removableRoute(extras))
            val snapshot = PlaybackSnapshot(queue, current.title, current.artist,
                currentAlias.albumOr(item?.let { call("album", it) as? String } ?: now.album), now.track.mediaId,
                playing, buffering && !playToggle.pausing,
                mode.shuffle.takeIf { mode.canShuffle }, mode.repeat.takeIf { mode.canRepeat },
                favorite.confirmed, actions,
                modes.command(browser, 1), canSeek, now.previous || canSeek, now.next,
                variant, format?.let { call("getBitDepth", it) as Int }?.takeIf { it > 0 },
                format?.let { call("getSampleRate", it) as Int }?.takeIf { it > 0 },
                format?.let { call("getCodecMimeType", it) as? String },
                (metadata.getInt(FLAVOR) and hiRes) != 0, now.url, generation, artwork(now), now.color,
                lyrics, artwork.pending,
                canLike, now.autoplay, now.isVideo, editorialArtwork, now.videoAspectRatio,
                lyricsMenu = cached?.takeIf { nativePlayer != null && !now.isVideo }?.let(::lyricsMenuFor),
                explicit = current.explicit, canNavigateTitle = canNavigateTitle, vocalAttenuation = vocalState,
                serviceGeneration = serviceGeneration, canToggleFavorite = canToggleFavorite)
            lastSnapshot = snapshot
            update(snapshot)
        }

        private fun clearVocalAttenuation() {
            val snapshot = lastSnapshot ?: return
            if (snapshot.vocalAttenuation == null) return
            val next = snapshot.copy(vocalAttenuation = null)
            lastSnapshot = next
            update(next)
        }

        private fun vocalAttenuationFailed(error: Throwable) {
            ModernXposedRuntime.log("Standalone Sing bridge failed", error)
            sing = null
            clearVocalAttenuation()
        }

        private fun withVocalAttenuation(
            queueId: Long, action: (StandaloneVocalAttenuation, Any, PlaybackVocalAttenuation) -> Unit,
        ) {
            val bridge = sing ?: return
            val snapshot = lastSnapshot ?: return
            if (!active || metadataLag || snapshot.queue.currentId != queueId || snapshot.vocalAttenuation == null) return
            runCatching {
                val browser = connectedBrowser()
                if (browser == null || metadataForQueue(browser, queueId) == null) return clearVocalAttenuation()
                val extras = call("extras", browser) as? Bundle
                val current = bridge.state(extras, snapshot.lyrics, snapshot.isVideo) ?: return clearVocalAttenuation()
                action(bridge, browser, current)
            }.onFailure(::vocalAttenuationFailed)
        }

        override fun setVocalAttenuationEnabled(queueId: Long, enabled: Boolean) =
            withVocalAttenuation(queueId) { bridge, browser, current ->
                if (enabled != current.enabled) {
                    if (!enabled && rememberedVocalLevel == null) rememberedVocalLevel = current.level
                    bridge.setEnabled(browser, enabled, rememberedVocalLevel)
                }
            }

        override fun setVocalAttenuationLevel(queueId: Long, level: Float) {
            if (!level.isFinite()) return
            withVocalAttenuation(queueId) { bridge, browser, current ->
                if (current.enabled) rememberedVocalLevel = bridge.setLevel(browser, level)
            }
        }

        override fun moveQueueItem(id: Long, target: Long) {
            val queue = state?.queue ?: return
            if (!active || metadataLag || !queue.canMove || id == target) return
            fun upcoming(value: Long) = value != queue.currentId && queue.tracks.any { it.queueId == value }
            if (!upcoming(id) || !upcoming(target)) return
            controller { native ->
                if (call("canEditPlaybackQueue", native) == true) {
                    // Mode 1 uses the target index after removal, including downward moves.
                    call("moveQueueItemWithId", native, id, target, 1)
                    main.post { queueTicks = 0; refresh() }
                }
            }
        }

        override fun removeQueueItem(queueId: Long) {
            val contract = removal ?: return
            val snapshot = lastSnapshot ?: return
            val queue = snapshot.queue
            if (!active || metadataLag || snapshot.serviceGeneration != serviceGeneration ||
                !queue.canRemoveUpcoming(queueId, autoMix.currentVisual)) return
            val browser = connectedBrowser() ?: return
            if (!removableRoute(call("extras", browser) as? Bundle)) return
            controller(onError = { ModernXposedRuntime.log("Queue removal failed", it) }) { native ->
                if (!queueVisible || native.javaClass.name != LocalController || call("canEditPlaybackQueue", native) != true)
                    return@controller
                val current = call("getCurrentItem", native) ?: return@controller
                if (queueId(current) != queue.currentId) return@controller
                // Recheck the actual section after any intervening playback or external queue edit.
                val items = call("getAllQueueItems", native) as? List<*> ?: return@controller
                val cursor = items.indexOfFirst { it != null && queueId(it) == queue.currentId }
                if (cursor < 0 || items.subList(cursor + 1, items.size).none { it != null && queueId(it) == queueId } ||
                    autoMix.currentVisual?.appliesTo(queueId) == true) return@controller
                contract.method("removeQueueItemWithId").invoke(native, queueId)
                main.post { queueTicks = 0; refresh() }
            }
        }

        override fun swipeTrack(currentId: Long, targetId: Long, forward: Boolean) {
            val queue = state?.queue ?: return
            if (!active || metadataLag || !queue.canSkip || queue.currentId != currentId ||
                (if (forward) queue.next else queue.previous)?.queueId != targetId) return
            val reader = swipeQueue ?: return
            val expected = epoch
            controller { native ->
                val index = call("getPlaybackQueueIndex", native) as Int
                val count = call("getPlaybackQueueItemCount", native) as Int
                val current = call("getCurrentItem", native) ?: return@controller
                if (queueId(current) != currentId) return@controller
                val target = reader.adjacent(native, index, count, currentId, forward, ::queueId) ?: return@controller
                if (queueId(target) != targetId || call("canSkipToQueueItem", native) != true) return@controller
                call("skipToQueueItemWithId", native, targetId)
                call("play", native)
                main.post {
                    if (!active || epoch != expected) return@post
                    localPosition?.invalidateSupplier()
                    playToggle.clear()
                    queueTicks = 0
                    refresh()
                }
            }
        }

        override fun openTitleNavigation(queueId: Long): List<PlaybackTitleAction> = runCatching<List<PlaybackTitleAction>> {
            val navigation = titleNavigation ?: return emptyList()
            if (!active || metadataLag || requestingTitleNavigation != null || pendingTitleNavigation != null)
                return emptyList()
            val now = state?.takeIf { it.track.queueId == queueId } ?: return emptyList()
            val nativePlayer = motionPlayer?.takeIf { it === player && expanded } ?: return emptyList()
            val window = coordinator.windowToken?.takeIf { coordinator.isAttachedToWindow } ?: return emptyList()
            val service = serviceGeneration ?: return emptyList()
            val browser = connectedBrowser() ?: return emptyList()
            val metadata = metadataForQueue(browser, queueId) ?: return emptyList()
            val actions = field("actions", nativePlayer) ?: return emptyList()
            val item = field("song", nativePlayer) ?: return emptyList()
            val container = field("container", nativePlayer) ?: return emptyList()
            if (!navigation.canOpen(queueId, actions, item, container)) return emptyList()

            fun stillCurrent(): Boolean {
                val current = state ?: return false
                if (!active || metadataLag || serviceGeneration != service || nativePlayer !== player ||
                    !coordinator.isAttachedToWindow || coordinator.windowToken != window ||
                    current.track.queueId != queueId || current.track.mediaId != now.track.mediaId ||
                    current.persistent != now.persistent) return false
                val liveBrowser = connectedBrowser() ?: return false
                return metadataForQueue(liveBrowser, queueId) != null && field("actions", nativePlayer) === actions &&
                    navigation.canOpen(queueId, actions, field("song", nativePlayer), field("container", nativePlayer))
            }

            val artistId = metadata.getString(ARTIST_ID)
            val rows = navigation.menu(actions, item, container, artistId, coordinator) { route ->
                runCatching {
                    if (motionPlayer === nativePlayer && expanded && !motionSync.writeback &&
                        pendingTitleNavigation == null && stillCurrent()) {
                        pendingTitleNavigation = titleNavigationAfterCollapse(::stillCurrent, route)
                        if (!requestMotionTarget(4)) pendingTitleNavigation = null
                    }
                }.onFailure { ModernXposedRuntime.log("Standalone title navigation selection failed", it) }
            }
            if (rows != null) return rows

            requestingTitleNavigation = {
                navigation.takePending(actions)?.let { titleNavigationAfterCollapse(::stillCurrent, it) }
            }
            try {
                navigation.open(queueId, actions, item, container, artistId, activity, coordinator)
            } finally {
                requestingTitleNavigation = null
            }
            emptyList()
        }.onFailure { ModernXposedRuntime.log("Standalone title navigation failed", it) }.getOrDefault(emptyList())

        override fun openMoreActions(onReady: (List<PlaybackMoreAction>?) -> Unit) {
            closeMoreActions()
            if (!active || metadataLag) return onReady(null)
            if (connectedBrowser() == null) {
                onReady(null)
                return unavailable()
            }
            val item = state?.let(::song) ?: return onReady(null)
            val player = checkNotNull(player)
            runCatching {
                val actions = checkNotNull(field("actions", player))
                val container = field("container", player)
                val open: () -> Unit = { call("more", actions, activity, item, container) }
                val bridge = actionSheet
                if (bridge == null) {
                    ModernXposedRuntime.log("Standalone ActionSheet unavailable. Opening the native menu")
                    onReady(null)
                    open()
                } else {
                    val request = bridge.Request(activity, actions, onReady)
                    moreRequest = request
                    request.start(open)
                }
            }.onFailure {
                ModernXposedRuntime.log("Standalone ActionSheet request failed", it)
                closeMoreActions()
                onReady(null)
            }
        }

        override fun selectMoreAction(position: Int) {
            val request = moreRequest ?: return
            moreRequest = null
            runCatching {
                try {
                    if (active && !metadataLag) request.select(position, coordinator)
                } finally {
                    request.close()
                }
            }.onFailure { ModernXposedRuntime.log("Standalone ActionSheet click failed at position $position", it) }
        }

        override fun closeMoreActions() {
            val request = moreRequest ?: return
            moreRequest = null
            runCatching(request::close).onFailure { ModernXposedRuntime.log("Standalone ActionSheet cleanup failed", it) }
        }

        private fun seek(browser: Any, target: Long, restarting: Boolean = false) {
            val origin = browserPosition(browser)
            val time = SystemClock.uptimeMillis()
            localPosition?.seekTo(target, origin, time)
            call("seekTo", browser, target)
            restart = if (restarting) PendingLyricSeek(0, origin ?: 0, time) else null
        }

        private fun transport(browser: Any, now: QueueState, previous: Boolean) {
            val id = now.track.queueId
            val resume = playToggle.pausing || call("playWhenReady", browser) != true
            if (previous && previousRestarts(positionMs(), now.previous, modes.command(browser, 5)) &&
                autoMix.currentVisual?.blocksRestart(id) != true) {
                if (metadataForQueue(browser, id) == null) return refresh()
                seek(browser, 0, restarting = true)
                if (resume) {
                    if (!modes.command(browser, 1)) return refresh()
                    call("resume", browser)
                }
            } else {
                val canSkip = if (previous) now.previous else now.next
                if (!canSkip) return
                localPosition?.invalidateSupplier()
                val posted = controller { native ->
                    val allowed = call(if (previous) "canSkipToPreviousItem" else "canSkipToNextItem", native) == true
                    skipAndResume(previous, resume, allowed) { call(it, native) }
                    main.post(tick)
                }
                if (!posted) return unavailable()
                queueTicks = 0
            }
            if (resume) {
                val time = SystemClock.uptimeMillis()
                localPosition?.playbackChanging(time)
                playToggle.expect(true, time, lastSnapshot)?.let {
                    lastSnapshot = it
                    update(it)
                }
            }
            scheduleTick(PlaybackConfirmDelayMs)
        }

        override fun perform(action: PlaybackAction, value: Long) {
            if (!active) return
            if (action == PlaybackAction.AUDIO_QUALITY_SETTINGS) {
                val open = audioQualitySettings ?: return
                runCatching(open).onFailure {
                    audioQualitySettings = null
                    ModernXposedRuntime.log("Standalone audio quality settings navigation failed", it)
                }
                return
            }
            runCatching {
                val browser = connectedBrowser() ?: return unavailable()
                if (action == PlaybackAction.TOGGLE) {
                    if (!modes.command(browser, 1)) return refresh()
                    val buffering = call("getPlaybackState", browser) == 2
                    val actual = call(if (buffering) "playWhenReady" else "isPlaying", browser) == true
                    val time = SystemClock.uptimeMillis()
                    val optimistic = playToggle.submit(actual, buffering && actual, time, lastSnapshot) { play ->
                        val command = if (play) "resume" else "pause"
                        if (LyricsJankProbe.enabled) runCatching { LyricsJankProbe.start(coordinator, command) }
                            .onFailure { ModernXposedRuntime.log("Playback frame probe unavailable", it) }
                        localPosition?.playbackChanging(time)
                        LyricsJankProbe.measure("browser-$command") { call(command, browser) }
                    }
                    scheduleTick(PlaybackConfirmDelayMs)
                    if (optimistic != null) {
                        lastSnapshot = optimistic
                        LyricsJankProbe.measure("player-toggle") { update(optimistic) }
                    }
                    return
                }
                val now = state ?: return
                if (metadataLag) return
                when (action) {
                    PlaybackAction.PREVIOUS, PlaybackAction.NEXT ->
                        return transport(browser, now, action == PlaybackAction.PREVIOUS)
                    PlaybackAction.SEEK -> if (modes.command(browser, 5)) seek(browser, value.coerceAtLeast(0))
                    PlaybackAction.SHUFFLE -> modes.toggleShuffle()
                    PlaybackAction.REPEAT -> modes.cycleRepeat()
                    PlaybackAction.OUTPUT -> {
                        localPosition?.invalidateSupplier()
                        PlatformAudioOutputSwitcher.open(activity)
                    }
                    PlaybackAction.FAVORITE -> {
                        val item = song(now) ?: return
                        val player = checkNotNull(player)
                        val actions = checkNotNull(field("actions", player))
                        if (canFavorite(item)) {
                            val submitted = favorite.submit(call("getLikeState", item) as Int, SystemClock.uptimeMillis()) {
                                call("favorite", actions, activity, item)
                            }
                            if (submitted) refreshFavorite(now, browser)
                        }
                    }
                    else -> {
                        if (action != PlaybackAction.AUTOPLAY) {
                            localPosition?.invalidateSupplier()
                            playToggle.clear()
                        }
                        val posted = controller { target ->
                            when (action) {
                                PlaybackAction.AUTOPLAY -> autoplay(target)?.let { call("setContinuousPlaybackState", target, !it) }
                                PlaybackAction.PLAY_QUEUE -> if (call("canSkipToQueueItem", target) == true &&
                                    (now.queue.tracks.any { it.queueId == value } || now.queue.history.any { it.queueId == value })) {
                                    call("skipToQueueItemWithId", target, value)
                                    call("play", target)
                                }
                            }
                            main.post(tick)
                        }
                        if (!posted) return unavailable()
                    }
                }
                if (action != PlaybackAction.SEEK && action != PlaybackAction.OUTPUT &&
                    action != PlaybackAction.FAVORITE) {
                    queueTicks = 0
                }
                if (action != PlaybackAction.PLAY_QUEUE) refresh()
            }.onFailure(failure)
        }
    }

    companion object {
        private const val VARIANT = "com.apple.android.music.playback.playbackstate.PLAYBACK_STATE_EXTRA_AUDIO_VARIANT"
        private const val FLAVOR = "com.apple.android.music.playback.metadata.METADATA_KEY_AUDIO_FLAVOR"
        private const val AUDIO_EVENT = "com.apple.android.music.playback.event.EVENT_AUDIO_VARIANT_CHANGED"

        private const val QUEUE_ID = "com.apple.android.music.playback.metadata.ITEM_QUEUE_ID"
        private const val ARTIST_ID = "com.apple.android.music.playback.metadata.ARTIST_ID"
        private fun Bitmap.edge(isVideo: Boolean = false) =
            if (isRecycled) 0 else artworkEdge(width, height, isVideo)

        val inventory = FragmentMemberRequirements(
            methods = setOf(
                "canEditPlaybackQueue", "moveQueueItemWithId", "getAllQueueItems", "getContinuousPlaybackState", "canSetContinuousPlaybackMode", "setContinuousPlaybackState",
                "lyricPreferences", "readLyricPreference",
                "getCurrentItem", "getQueueItems", "getPlaybackQueueIndex", "getPlaybackQueueItemCount",
                "canSkipToQueueItem", "skipToQueueItemWithId", "canSkipToNextItem", "canSkipToPreviousItem",
                "skipToNextItem", "skipToPreviousItem", "play", "getItem", "getPlaybackQueueId", "isInQueueSection",
                "getTitle", "getAlbumTitle", "getArtistName", "getArtworkUrl", "getArtworkBackgroundColor",
                "getReportingAdamId", "getSubscriptionStoreId", "getPersistentId", "isFromContinuousPlayback",
                "getMediaType", "isMediaKindVideo", "hasVideo",
                "getDuration", "getCurrentPosition", "isPlaying", "playWhenReady", "getPlaybackState", "seekTo", "pause", "resume",
                "extras", "metadata", "readPlaybackFormat", "getBitDepth", "getSampleRate", "getCodecMimeType",
                "capability", "event", "onCreate", "onDestroy", "favorite", "more", "getLikeState", "title",
                "artist", "album", "storeId", "persistentId", "submitBitmap", "load", "libraryArtwork", "back",
                "backStart", "backProgress", "backCancel", "itemQueueId", "library", "libraryReady",
                "selectPane", "requestState", "motionStateToTop", "motionSyncProgress", "motionSyncState",
                "settleSheet", "touchIntercept", "touchEvent", "nestedStart", "nestedPreScroll", "nestedStop",
                "dragState", "artworkView", "canFavorite", "setLikeState",
            ),
            constructors = setOf("artworkBuilder", "artworkDecoder"),
            fields = setOf("translationKey", "pronunciationKey", "lyricDisplayKey", "lyricDisplayDefault",
                "metadataExtras", "eventName", "manager", "handler", "controller", "song", "container",
                "actions", "coverModel", "artworkLimit", "backOwner", "backProgressValue", "pane", "dragHelper",
                "dragScroller", "settleHelper", "settleRunning", "settleRunnable"),
        )
    }
}
