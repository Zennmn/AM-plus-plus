package dev.amenhancer.player.background

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.unit.IntSize
import dev.amenhancer.player.backgroundProgress
import dev.amenhancer.player.contract.PlayerArtworkState
import dev.amenhancer.player.contract.PlayerAutoMix
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.hypot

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

internal interface BackgroundRenderer {
    fun draw(canvas: Canvas, size: IntSize, nanos: Long, pinch: Float, opacity: Float, retainFrame: Boolean = false)
    fun setAutoMix(next: BackgroundRenderer?, progress: Float) = Unit
    fun discardLayer() = Unit
}

/** One prepared album per player. A second renderer only lives through a visible crossfade. */
internal class BackgroundFrames {
    var current by mutableStateOf<BackgroundRenderer?>(null)
        private set
    var outgoing by mutableStateOf<BackgroundRenderer?>(null)
        private set

    var incoming by mutableStateOf<BackgroundRenderer?>(null)
        private set

    fun stage(next: BackgroundRenderer?) {
        if (incoming === next) return
        current?.setAutoMix(null, 0f)
        incoming?.discardLayer()
        incoming = next
    }

    fun finishMix(promote: Boolean) {
        val next = incoming ?: return
        current?.setAutoMix(null, 0f)
        incoming = null
        if (promote) install(next, false, 1f) else next.discardLayer()
    }

    fun install(next: BackgroundRenderer, visible: Boolean, mix: Float) {
        if (next === current) return
        if (incoming != null) current?.setAutoMix(null, 0f)
        if (visible && (outgoing == null || mix >= .5f)) {
            finishFade()
            outgoing = current
        } else {
            current?.discardLayer()
            if (!visible) finishFade()
        }
        current = next
    }

    fun finishFade() {
        outgoing?.discardLayer()
        outgoing = null
    }

    fun clear() {
        finishMix(false)
        finishFade()
        current?.discardLayer()
        current = null
    }
}

internal suspend fun PlayerArtworkState.readBitmap(size: Int): Bitmap? = try {
    bitmap?.takeUnless { it.isRecycled } ?: load?.invoke(size)?.takeUnless { it.isRecycled }
} catch (e: CancellationException) {
    throw e
} catch (error: Exception) {
    android.util.Log.w("PlayerBackground", "Artwork read failed", error)
    null
}

private suspend fun prepareBackground(
    artwork: PlayerArtworkState, source: Bitmap?, tier: BackgroundTier, warm: Boolean,
): BackgroundRenderer? = withContext(Dispatchers.Default) {
    val texture = try {
        source?.takeUnless { it.isRecycled }?.let(AlbumTextureProcessor::processVariants)
    } catch (error: RuntimeException) {
        android.util.Log.w("PlayerBackground", "Artwork processing failed", error)
        null
    }
    val (regular, lyrics) = texture ?: AlbumTextureProcessor.processVariants(
        Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF808080.toInt()) }
    ) ?: return@withContext null
    if (tier == BackgroundTier.Mesh && Build.VERSION.SDK_INT >= 33) {
        val seed = (artwork.artworkKey ?: artwork.mediaId).hashCode() and Int.MAX_VALUE
        MeshGradientRenderer(regular, lyrics, PlayerMeshGeometry(
            subdivision = 50,
            compactVariant = compactMeshVariantForDraw(seed % CompactMeshDrawCount),
            wideVariant = seed % WideMeshVariantCount,
        )).also { if (warm) it.warmUp() }
    } else BitmapBackground(regular, lyrics)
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
) {
    val tier = backgroundTier(Build.VERSION.SDK_INT)
    val latest by rememberUpdatedState(artwork)
    val visible by rememberUpdatedState(active)
    // Keep the previous valid texture on screen while the next track prepares to avoid black flashes.
    val frames = remember { BackgroundFrames() }
    DisposableEffect(frames) { onDispose { frames.clear() } }
    val mix = remember { Animatable(1f) }
    val current = frames.current
    LaunchedEffect(current, active) {
        if (!active) {
            current?.discardLayer()
            frames.finishFade()
            mix.snapTo(1f)
        } else if (frames.outgoing != null) {
            mix.snapTo(0f)
            mix.animateTo(1f, tween(667))
            frames.finishFade()
        }
    }
    val pair = autoMix.takeIf { active }
    val incoming = pair?.incoming?.artwork
    val latestMix by rememberUpdatedState(pair)
    val fullIncoming = pair != null && pair.followId == artwork.queueId && artwork.bitmap != null
    DisposableEffect(pair?.serial) {
        onDispose { frames.finishMix(pair != null && latest.queueId == pair.followId) }
    }
    val sameArt = incoming != null && incoming.artworkKey == pair.outgoing?.artwork?.artworkKey
    LaunchedEffect(pair?.serial, incoming?.artworkKey, sameArt, fullIncoming) {
        if (pair == null || fullIncoming) return@LaunchedEffect
        frames.stage(null)
        if (sameArt || incoming == null) return@LaunchedEffect
        val source = incoming.readBitmap(256) ?: return@LaunchedEffect
        frames.stage(prepareBackground(incoming, source, tier, false))
    }
    LaunchedEffect(artwork) {
        // The controller can switch to B well before the envelope ends. Preserve A until promotion.
        val source = artwork.readBitmap(256)
        // Only a settled miss replaces the previous album with a neutral texture.
        if (source == null && artwork.pending && (frames.current != null || !visible)) return@LaunchedEffect
        val prepared = prepareBackground(artwork, source, tier, !visible)
        if (prepared == null || !latest.matches(artwork)) return@LaunchedEffect
        val activePair = latestMix
        if (activePair != null && activePair.followId == artwork.queueId && frames.current != null) {
            // Upgrade the queue thumbnail in place. Keep the promoted texture without a second normal fade.
            if (source != null || frames.incoming == null) frames.stage(prepared)
        } else frames.install(prepared, visible, mix.value)
    }

    if (!active) return
    val elapsed = remember { mutableLongStateOf(0L) }
    val animateMesh = isPlaying && !pauseMotion
    LaunchedEffect(animateMesh, current) {
        if (!animateMesh || current == null) return@LaunchedEffect
        var previous: Long? = null
        runMeshFrames(33_333_333L, needsAnimation = { true }) { now ->
            previous?.let { elapsed.longValue += (now - it).coerceAtMost(100_000_000L) }
            previous = now
        }
    }
    val pinch by animateFloatAsState(if (behindLyrics) 1f else 0f, tween(400))
    val meshOpacity = opacity.takeIf { tier == BackgroundTier.Mesh }
    val retainFrame = meshOpacity != null
    val frozenPinch = if (pauseMotion) remember { pinch } else null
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
    Canvas(modifier.fillMaxSize().clipToBounds().then(surface).then(blur)) {
        val sheetOpacity = meshOpacity?.invoke() ?: 1f
        if (size.isEmpty() || sheetOpacity <= 0f) return@Canvas
        val canvas = drawContext.canvas.nativeCanvas
        val viewport = IntSize(size.width.toInt(), size.height.toInt())
        val nanos = elapsed.longValue
        val pinchMix = frozenPinch ?: pinch
        val currentAlpha = if (current == null) 0f else mix.value * sheetOpacity
        val outgoing = frames.outgoing
        val underlayAlpha = if (retainFrame) meshUnderlayOpacity(sheetOpacity, currentAlpha) else 1f
        if (underlayAlpha > 0f) {
            outgoing?.draw(canvas, viewport, nanos, pinchMix, underlayAlpha, retainFrame)
            if (retainFrame && outgoing == null) drawRect(PlayerBackgroundBase.copy(alpha = underlayAlpha))
        }
        val weight = if (next == null) 0f else frozenWeight ?: pair?.sample?.backgroundProgress() ?: 0f
        if (tier == BackgroundTier.Mesh && next != null) current?.setAutoMix(next, weight)
        if (currentAlpha > 0f) current?.draw(canvas, viewport, nanos, pinchMix, currentAlpha, retainFrame)
        if (tier != BackgroundTier.Mesh && weight > 0f) {
            next?.draw(canvas, viewport, nanos, pinchMix, weight)
        }
    }
}

/** A rotating, overscanned 32px texture covers both orientations without exposed corners. */
private class BitmapBackground(private val regular: Bitmap, private val lyrics: Bitmap) : BackgroundRenderer {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bounds = RectF()

    override fun draw(canvas: Canvas, size: IntSize, nanos: Long, pinch: Float, opacity: Float, retainFrame: Boolean) {
        val angle = meshArtworkOrbitAngle(meshMotionSeconds(nanos, DefaultMeshFlowSpeed), PrimaryArtworkOrbitBaseSeconds)
        val radius = hypot(size.width.toFloat(), size.height.toFloat()) * (0.5f + 0.08f * pinch)
        bounds.set(-radius, -radius, radius, radius)
        val save = if (opacity < 1f) canvas.saveLayerAlpha(null, (255 * opacity).toInt()) else canvas.save()
        canvas.translate(size.width / 2f, size.height / 2f)
        canvas.rotate(Math.toDegrees(angle.toDouble()).toFloat())
        paint.alpha = 255
        canvas.drawBitmap(regular, null, bounds, paint)
        if (pinch > 0f) {
            paint.alpha = (255 * pinch).toInt()
            canvas.drawBitmap(lyrics, null, bounds, paint)
        }
        canvas.restoreToCount(save)
    }
}
