package dev.amenhancer.player.background

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import dev.amenhancer.module.automix.AutoMixProgressMorph.Phase
import dev.amenhancer.player.backgroundProgress
import dev.amenhancer.player.artworkContent
import dev.amenhancer.player.contract.PlayerArtworkState
import dev.amenhancer.player.contract.PlayerAutoMix
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.random.Random

internal enum class BackgroundTier { Mesh, Blur, Bitmap }

internal val PlayerBackgroundBase = Color(0xFF606060)

/** Alpha of the opaque lower image after accounting for the incoming image composited over it. */
internal fun meshUnderlayOpacity(opacity: Float, incomingOpacity: Float): Float =
    if (incomingOpacity == 1f) 0f else (opacity - incomingOpacity) / (1f - incomingOpacity)

internal fun backgroundTier(sdk: Int) = when {
    sdk >= 33 -> BackgroundTier.Mesh
    sdk >= 31 -> BackgroundTier.Blur
    else -> BackgroundTier.Bitmap
}

// Pausing opens the folds and fades into the softer of the two existing
// 32px textures. Both renderers and the lyric light probe use the same pose.
internal fun backgroundZoom(relax: Float) = 1f + .22f * relax
internal fun backgroundDetail(pinch: Float, relax: Float) = pinch * (1f - relax)
internal fun backgroundContrast(relax: Float) = 1f - .08f * relax

internal interface BackgroundRenderer {
    val textures: BackgroundTextures? get() = null
    fun draw(canvas: Canvas, size: IntSize, nanos: Long, pinch: Float, opacity: Float,
        retainFrame: Boolean = false, relax: Float = 0f)
    fun snapshotFade(
        current: BackgroundRenderer, currentWeight: Float, incoming: BackgroundRenderer?, incomingWeight: Float,
    ): BackgroundRenderer
    fun setAutoMix(next: BackgroundRenderer?, progress: Float) = Unit
    fun discardLayer() = Unit
}

internal fun shouldPromoteAutoMix(pair: PlayerAutoMix?, currentQueueId: Long?): Boolean =
    pair != null && (currentQueueId == pair.followId || pair.sample.stamp.phase == Phase.Complete)

/** Keep one outgoing surface through a crossfade, even when several fades are interrupted. */
internal class BackgroundFrames {
    private data class PresentedFade(
        val currentWeight: Float, val incoming: BackgroundRenderer?, val incomingWeight: Float,
    )

    private var presented: PresentedFade? = null
    var outgoingIncludesMix = false
        private set

    var current by mutableStateOf<BackgroundRenderer?>(null)
        private set
    var outgoing by mutableStateOf<BackgroundRenderer?>(null)
        private set

    var incoming by mutableStateOf<BackgroundRenderer?>(null)
        private set

    var promotedQueueId: Long? = null
        private set

    fun stage(next: BackgroundRenderer?) {
        if (incoming === next) return
        current?.setAutoMix(null, 0f)
        incoming?.discardLayer()
        incoming = next
    }

    fun finishMix(promote: Boolean, followId: Long? = null) {
        val next = incoming ?: return
        current?.setAutoMix(null, 0f)
        incoming = null
        if (promote) {
            install(next, false)
            promotedQueueId = followId
        } else {
            next.discardLayer()
        }
    }

    fun applyArtwork(
        prepared: BackgroundRenderer,
        queueId: Long?,
        hasSource: Boolean,
        activeMixFollowId: Long?,
        visible: Boolean,
    ) {
        if (activeMixFollowId != null && activeMixFollowId == queueId && current != null) {
            // Upgrade the queue thumbnail in place. Keep the promoted texture without a second normal fade.
            if (hasSource || incoming == null) stage(prepared) else prepared.discardLayer()
        } else if (queueId != null && promotedQueueId == queueId && current != null) {
            if (hasSource) install(prepared, false) else prepared.discardLayer()
        } else {
            install(prepared, visible)
        }
    }

    fun install(next: BackgroundRenderer, visible: Boolean) {
        if (next === current) return
        promotedQueueId = null
        val previous = current
        val old = outgoing
        val frame = presented
        var includesMix = false
        val start = when {
            !visible || previous == null -> null
            old == null || frame?.currentWeight == 1f -> previous
            frame == null || (frame.currentWeight == 0f && frame.incomingWeight == 0f) ->
                old.also { includesMix = outgoingIncludesMix }
            else -> old.snapshotFade(previous, frame.currentWeight, frame.incoming, frame.incomingWeight).also {
                includesMix = outgoingIncludesMix || frame.incomingWeight > 0f
            }
        }
        if (incoming != null) previous?.setAutoMix(null, 0f)
        if (old !== start) old?.discardLayer()
        if (previous !== start) previous?.discardLayer()
        presented = null
        outgoing = start
        outgoingIncludesMix = includesMix
        current = next
    }

    internal fun incomingWeight(tier: BackgroundTier, fade: Float, mix: Float) =
        if (tier == BackgroundTier.Mesh || outgoingIncludesMix) fade * mix else mix

    internal fun recordFade(tier: BackgroundTier, fade: Float, mixWeight: Float) {
        if (outgoing == null) return
        val follow = incoming.takeIf { mixWeight > 0f }
        val weight = if (follow == null) 0f else mixWeight
        presented = PresentedFade(fade * (1f - weight), follow, incomingWeight(tier, fade, weight))
    }

    fun finishFade() {
        outgoing?.discardLayer()
        outgoing = null
        outgoingIncludesMix = false
        presented = null
    }

    fun clear() {
        finishMix(false)
        finishFade()
        current?.discardLayer()
        current = null
        promotedQueueId = null
    }
}

internal fun drawBackgroundFrame(
    frames: BackgroundFrames,
    tier: BackgroundTier,
    canvas: Canvas,
    viewport: IntSize,
    nanos: Long,
    pinchMix: Float,
    fadeMix: Float,
    sheetOpacity: Float,
    retainFrame: Boolean,
    mixWeight: Float,
    relax: Float = 0f,
    drawBase: (Float) -> Unit,
) {
    val current = frames.current
    val next = frames.incoming
    val outgoing = frames.outgoing
    val currentAlpha = if (current == null) 0f else (if (outgoing == null) 1f else fadeMix) * sheetOpacity
    val underlayAlpha = if (retainFrame) meshUnderlayOpacity(sheetOpacity, currentAlpha) else 1f
    if (underlayAlpha > 0f) {
        outgoing?.draw(canvas, viewport, nanos, pinchMix, underlayAlpha, retainFrame, relax)
        if (retainFrame && outgoing == null) drawBase(underlayAlpha)
    }
    val weight = if (next == null) 0f else mixWeight
    if (tier == BackgroundTier.Mesh && next != null) current?.setAutoMix(next, weight)
    // A snapshot already contains the prior follow deck. Blend the live follow into the new side only.
    val liveMixOnCurrent = tier != BackgroundTier.Mesh && frames.outgoingIncludesMix
    val followAlpha = if (liveMixOnCurrent) currentAlpha * weight else weight
    val albumAlpha = if (liveMixOnCurrent) meshUnderlayOpacity(currentAlpha, followAlpha) else currentAlpha
    if (albumAlpha > 0f) current?.draw(canvas, viewport, nanos, pinchMix, albumAlpha, retainFrame, relax)
    if (tier != BackgroundTier.Mesh && followAlpha > 0f) {
        next?.draw(canvas, viewport, nanos, pinchMix, followAlpha, relax = relax)
    }
    frames.recordFade(tier, fadeMix, weight)
}

internal suspend fun PlayerArtworkState.readBitmap(size: Int): Bitmap? = try {
    bitmap?.takeUnless { it.isRecycled } ?: load?.invoke(size)?.takeUnless { it.isRecycled }
} catch (e: CancellationException) {
    throw e
} catch (error: Exception) {
    android.util.Log.w("PlayerBackground", "Artwork read failed", error)
    null
}

internal class PlayerBackgroundMotion {
    val geometry by lazy {
        PlayerMeshGeometry(subdivision = 50,
            compactVariant = compactMeshVariantForDraw(Random.nextInt(CompactMeshDrawCount)),
            wideVariant = Random.nextInt(WideMeshVariantCount))
    }
    var elapsedNanos by mutableLongStateOf(0L)
        private set
    private var previous: Long? = null
    private var velocity by mutableDoubleStateOf(1.0)
    val relaxation: Float get() {
        // Ease both ends, with a gentler first half on the faster resume.
        // Squaring the remaining energy also hides the 1% velocity cutoff.
        val rest = 1.0 - velocity * velocity
        return (rest * rest).toFloat()
    }
    val moving get() = velocity > 0.0

    // A temporary sheet transition freezes both the location and the degree
    // of unfolding. A newly installed background starts at its playback state.
    fun freezeFrameClock() { previous = null }

    fun resetFrameClock(playing: Boolean = true) {
        freezeFrameClock()
        velocity = if (playing) 1.0 else 0.0
    }

    fun frame(now: Long, playing: Boolean = true) {
        if (!playing && !moving) return
        val last = previous
        previous = now
        if (last == null) return
        val delta = (now - last).coerceIn(0L, 100_000_000L)
        val target = if (playing) 1.0 else 0.0
        if (velocity == target) {
            elapsedNanos += delta
            return
        }
        // Integrate Melisma's exponential velocity over the frame, including
        // when a quick reversal starts partway through the previous transition.
        val tau = if (playing) 280_000_000.0 else 450_000_000.0
        val next = target + (velocity - target) * exp(-delta / tau)
        elapsedNanos += (target * delta + (velocity - next) * tau).roundToLong()
        velocity = if (abs(next - target) < .01) target else next
        if (velocity == 0.0) previous = null
    }
}

internal fun lyricsPinchDuration(distance: Float): Int = (400 * distance).roundToInt().coerceAtLeast(1)

internal fun emitLyricsPinch(now: Long, last: Long, finished: Boolean) =
    finished || last == Long.MIN_VALUE || now - last >= 15_000_000L

private suspend fun prepareBackground(
    source: Bitmap?, tier: BackgroundTier, warm: Boolean, motion: PlayerBackgroundMotion, trimBlackBars: Boolean,
): BackgroundRenderer? = withContext(Dispatchers.Default) {
    val texture = try {
        source?.takeUnless { it.isRecycled }?.let { AlbumTextureProcessor.processVariants(it, artworkContent(it, trimBlackBars)) }
    } catch (error: RuntimeException) {
        android.util.Log.w("PlayerBackground", "Artwork processing failed", error)
        null
    }
    val side = AlbumTextureProcessor.Side
    val (regular, lyrics) = texture ?: AlbumTextureProcessor.processVariants(
        Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF808080.toInt()) }
    ) ?: return@withContext null
    val sources = BackgroundTextures(regular, lyrics)
    if (tier == BackgroundTier.Mesh && Build.VERSION.SDK_INT >= 33) {
        MeshGradientRenderer(sources, motion.geometry).also { if (warm) it.warmUp() }
    } else BitmapBackground(sources)
}

@Composable
fun PlayerFluidBackground(
    artwork: PlayerArtworkState,
    isPlaying: Boolean,
    behindLyrics: Boolean,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    autoMix: PlayerAutoMix? = null,
    pauseMotion: Boolean = false,
    opacity: (() -> Float)? = null,
) = PlayerFluidBackground(artwork, isPlaying, behindLyrics, modifier, active, autoMix, pauseMotion, opacity,
    remember { PlayerBackgroundMotion() })

@Composable
internal fun PlayerFluidBackground(
    artwork: PlayerArtworkState,
    isPlaying: Boolean,
    behindLyrics: Boolean,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    autoMix: PlayerAutoMix? = null,
    pauseMotion: Boolean = false,
    opacity: (() -> Float)? = null,
    motion: PlayerBackgroundMotion,
    trimBlackBars: Boolean = false,
    lyricBackdrop: LyricBackdrop? = null,
) {
    val tier = backgroundTier(Build.VERSION.SDK_INT)
    val latest by rememberUpdatedState(artwork)
    val visible by rememberUpdatedState(active)
    // Keep the previous valid texture on screen while the next track prepares to avoid black flashes.
    val frames = remember { BackgroundFrames() }
    DisposableEffect(frames) { onDispose { frames.clear() } }
    val current = frames.current
    val mix = remember(current) { Animatable(if (frames.outgoing == null) 1f else 0f) }
    LaunchedEffect(current, active) {
        if (!active) {
            current?.discardLayer()
            frames.finishFade()
            mix.snapTo(1f)
        } else if (frames.outgoing != null) {
            mix.animateTo(1f, tween(667))
            if (frames.current === current) frames.finishFade()
        } else if (mix.value != 1f) {
            mix.snapTo(1f)
        }
    }
    val pair = autoMix.takeIf { active }
    val incoming = pair?.incoming?.artwork
    val latestMix by rememberUpdatedState(pair)
    val fullIncoming = pair != null && pair.followId == artwork.queueId && artwork.bitmap != null
    val serialPair = remember(pair?.serial) { arrayOf(pair) }
    if (pair != null) serialPair[0] = pair
    DisposableEffect(pair?.serial) {
        onDispose {
            val finished = serialPair[0]
            frames.finishMix(shouldPromoteAutoMix(finished, latest.queueId), finished?.followId)
        }
    }
    val sameArt = incoming != null && incoming.artworkKey == pair.outgoing?.artwork?.artworkKey
    LaunchedEffect(pair?.serial, incoming?.artworkKey, sameArt, fullIncoming, trimBlackBars) {
        if (pair == null || fullIncoming) return@LaunchedEffect
        if (sameArt || incoming == null) {
            frames.stage(null)
            return@LaunchedEffect
        }
        val source = incoming.readBitmap(256) ?: return@LaunchedEffect
        frames.stage(prepareBackground(source, tier, false, motion, trimBlackBars))
    }
    LaunchedEffect(artwork, trimBlackBars) {
        // The controller can switch to B well before the envelope ends. Preserve A until promotion.
        val source = artwork.readBitmap(256)
        // Only a settled miss replaces the previous album with a neutral texture.
        if (source == null && artwork.pending && (frames.current != null || !visible)) return@LaunchedEffect
        val prepared = prepareBackground(source, tier, !visible, motion, trimBlackBars)
        if (prepared == null) return@LaunchedEffect
        if (latest.matches(artwork)) {
            frames.applyArtwork(prepared, artwork.queueId, source != null, latestMix?.followId, visible)
        } else prepared.discardLayer()
    }

    val hasBackground = active && current != null
    LaunchedEffect(motion, hasBackground, pauseMotion, isPlaying) {
        if (!hasBackground) {
            motion.resetFrameClock(isPlaying)
            return@LaunchedEffect
        }
        if (pauseMotion || !isPlaying && !motion.moving) {
            motion.freezeFrameClock()
            return@LaunchedEffect
        }
        val mesh = if (tier == BackgroundTier.Mesh) motion.geometry else null
        runMeshFrames(33_333_333L, needsAnimation = { isPlaying || motion.moving }) {
            motion.frame(it, isPlaying)
            mesh?.advance(motion.elapsedNanos, unfolded = motion.relaxation == 1f)
        }
    }
    val target = if (behindLyrics) 1f else 0f
    val pinch = remember { Animatable(target) }
    var pinchMix by remember { mutableFloatStateOf(target) }
    LaunchedEffect(target, active, pauseMotion) {
        val distance = abs(target - pinch.value)
        if (!active || distance == 0f) {
            pinch.snapTo(target)
            pinchMix = target
        } else if (!pauseMotion) {
            var last = Long.MIN_VALUE
            pinch.animateTo(target, tween(lyricsPinchDuration(distance), easing = LinearEasing)) {
                val now = System.nanoTime()
                if (emitLyricsPinch(now, last, value == target)) {
                    last = now
                    pinchMix = EaseInOut.transform(value)
                }
            }
        }
    }
    if (!active) return
    val meshOpacity = opacity.takeIf { tier == BackgroundTier.Mesh }
    val retainFrame = meshOpacity != null
    val next = frames.incoming
    val frozenWeight = if (pauseMotion) remember(current, next, pair?.serial) {
        pair?.sample?.backgroundProgress() ?: 0f
    } else null
    val surface = if (retainFrame) Modifier else {
        val fade = if (opacity == null) Modifier else Modifier.graphicsLayer { alpha = opacity() }
        fade.background(PlayerBackgroundBase)
    }
    val blur = if (tier == BackgroundTier.Blur && Build.VERSION.SDK_INT >= 31) {
        BlurBackground.effect()
    } else Modifier
    val viewport = if (tier == BackgroundTier.Mesh) {
        val view = LocalView.current
        var work by remember { mutableStateOf(IntSize.Zero) }
        LaunchedEffect(motion, work, view) {
            if (work != IntSize.Zero) motion.geometry.prepareViewport(work, view.isHardwareAccelerated)
        }
        if (behindLyrics && isPlaying && !pauseMotion && hasBackground) {
            val mesh = motion.geometry.viewport
            if (mesh != null && mesh.size == work) {
                LaunchedEffect(mesh) { motion.geometry.prepareNext() }
            }
        }
        Modifier.onSizeChanged { work = if (view.isHardwareAccelerated) meshWorkingSize(it) else it }
    } else Modifier
    Canvas(modifier.fillMaxSize().then(viewport).clipToBounds().then(surface).then(blur)) {
        val sheetOpacity = meshOpacity?.invoke() ?: 1f
        if (size.isEmpty() || sheetOpacity <= 0f) return@Canvas
        val fade = if (frames.current === current) mix.value else 0f
        val follow = frozenWeight ?: pair?.sample?.backgroundProgress() ?: 0f
        val relax = motion.relaxation
        lyricBackdrop?.record(frames, tier, if (tier == BackgroundTier.Mesh) motion.geometry.viewport else null,
            motion.elapsedNanos, pinchMix, fade, follow, relax)
        drawBackgroundFrame(
            frames = frames,
            tier = tier,
            canvas = drawContext.canvas.nativeCanvas,
            viewport = IntSize(size.width.toInt(), size.height.toInt()),
            nanos = motion.elapsedNanos,
            pinchMix = pinchMix,
            fadeMix = fade,
            sheetOpacity = sheetOpacity,
            retainFrame = retainFrame,
            mixWeight = follow,
            relax = relax,
            drawBase = { alpha -> drawRect(PlayerBackgroundBase.copy(alpha = alpha)) },
        )
    }
}

/** A rotating, overscanned 32px texture covers both orientations without exposed corners. */
internal class BitmapBackground(override val textures: BackgroundTextures) : BackgroundRenderer {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bounds = RectF()

    override fun snapshotFade(
        current: BackgroundRenderer, currentWeight: Float, incoming: BackgroundRenderer?, incomingWeight: Float,
    ) = BitmapBackground(textures.blend(
        (current as BitmapBackground).textures, currentWeight, (incoming as BitmapBackground?)?.textures, incomingWeight,
    ))

    override fun draw(canvas: Canvas, size: IntSize, nanos: Long, pinch: Float, opacity: Float,
        retainFrame: Boolean, relax: Float) {
        val angle = meshArtworkOrbitAngle(meshMotionSeconds(nanos, DefaultMeshFlowSpeed), PrimaryArtworkOrbitBaseSeconds)
        val radius = hypot(size.width.toFloat(), size.height.toFloat()) * (0.5f + 0.08f * pinch) * backgroundZoom(relax)
        val detail = backgroundDetail(pinch, relax)
        bounds.set(-radius, -radius, radius, radius)
        val save = if (opacity < 1f) canvas.saveLayerAlpha(null, (255 * opacity).toInt()) else canvas.save()
        canvas.translate(size.width / 2f, size.height / 2f)
        canvas.rotate(Math.toDegrees(angle.toDouble()).toFloat())
        paint.alpha = 255
        canvas.drawBitmap(textures.regular, null, bounds, paint)
        if (detail > 0f) {
            paint.alpha = (255 * detail).toInt()
            canvas.drawBitmap(textures.lyrics, null, bounds, paint)
        }
        canvas.restoreToCount(save)
    }
}
