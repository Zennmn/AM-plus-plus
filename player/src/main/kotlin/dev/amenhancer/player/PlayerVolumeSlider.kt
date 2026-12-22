package dev.amenhancer.player

import android.content.*
import android.media.AudioManager
import android.media.AudioManager.STREAM_MUSIC
import android.os.Build
import android.view.View
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection
import dev.amenhancer.module.hook.TabletArtworkLayoutPolicy
import dev.amenhancer.module.i18n.ModuleText.PLAYER_VOLUME
import kotlin.math.tanh
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Adapted from AM++ IosVolumeSliderView and IosVolumeIcons (Kifranei/AM-plus-plus-media-plugin, GPL-3.0).
private class MusicVolume(context: Context) {
    private val audio by lazy { context.getSystemService(AudioManager::class.java) }
    var min by mutableIntStateOf(0)
    var max by mutableIntStateOf(0)
    var level by mutableIntStateOf(-1)
    var enabled by mutableStateOf(false)

    fun refresh() {
        try {
            min = if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(STREAM_MUSIC) else 0
            max = audio.getStreamMaxVolume(STREAM_MUSIC)
            level = audio.getStreamVolume(STREAM_MUSIC)
            enabled = max > min && !audio.isVolumeFixed
        } catch (_: RuntimeException) {
            enabled = false
        }
    }

    fun set(fraction: Float) {
        val target = volumeLevel(fraction, min, max)
        if (!enabled || target == level) return
        try {
            audio.setStreamVolume(STREAM_MUSIC, target, 0)
        } catch (_: RuntimeException) {
            refresh()
            enabled = false
            return
        }
        refresh() // Safe-volume and routing limits can override the requested value.
    }
}

@Composable
private fun rememberMusicVolume(active: Boolean): MusicVolume {
    val view = LocalView.current
    val context = view.context
    val volume = remember(context) { MusicVolume(context) }
    LaunchedEffect(view, volume, active) {
        if (!active) {
            if (volume.level < 0) withContext(Dispatchers.IO) { volume.refresh() }
            return@LaunchedEffect
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (view.isShown && view.windowVisibility == View.VISIBLE) volume.refresh()
            }
        }
        val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION").apply {
            addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            addAction(AudioManager.ACTION_HEADSET_PLUG)
        }
        var registered = false
        try {
            withContext(Dispatchers.IO) {
                registered = runCatching {
                    if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                    else context.registerReceiver(receiver, filter)
                }.isSuccess
                volume.refresh()
            }
            while (true) {
                delay(500)
                if (view.isShown && view.windowVisibility == View.VISIBLE) volume.refresh()
            }
        } finally {
            if (registered) withContext(NonCancellable + Dispatchers.IO) {
                try {
                    context.unregisterReceiver(receiver)
                } catch (_: IllegalArgumentException) {
                    // The host context has already torn down the registration.
                }
            }
        }
    }
    return volume
}

@Composable
internal fun PlayerUi.PlayerVolumeSlider(modifier: Modifier, tablet: Boolean = false) {
    val active = controlsActive
    val volume = rememberMusicVolume(active)
    val scale = if (tablet) TabletArtworkLayoutPolicy.REFERENCE_PIXEL_SCALE
        else androidx.compose.ui.platform.LocalDensity.current.density
    var compact by remember { mutableStateOf(false) }
    val left = (if (compact) 24f else if (tablet) 32f else 25f) * scale
    val end = (if (compact) 24f else if (tablet) 43f else 34f) * scale
    var raw by remember { mutableStateOf<Float?>(null) }
    val fraction = volumePreview(raw, volume.level, volume.min, volume.max)
    val enabled = active && volume.enabled
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val enlarged = raw != null || tablet && hovered
    val hover = if (tablet) Modifier.hoverable(interaction, enabled) else Modifier
    val overflow = raw?.takeIf { it.isFinite() }?.let { it - unitFraction(it) } ?: 0f
    val bounce by animateFloatAsState(tanh(overflow * 2f) * 12f, spring(.35f, 300f))
    val thickness by animateFloatAsState(
        if (enlarged) (if (tablet) 20f else 12f) else if (tablet) 8f else 7f,
        if (enlarged) tween(280, easing = EaseOut) else spring(.43f, 200f),
    )
    val pulses = remember { List(4) { Animatable(1f) } }
    var previousLevel by remember(enabled, volume.min, volume.max) { mutableIntStateOf(volume.level) }
    LaunchedEffect(enabled, volume.level, volume.min, volume.max) {
        val endpoint = volumeEndpoint(previousLevel, volume.level, volume.min, volume.max)
        previousLevel = volume.level
        pulses.forEach { it.snapTo(1f) }
        if (enabled && endpoint != null) {
            pulses.forEachIndexed { index, pulse ->
                if (index == 0 || endpoint) launch {
                    delay(index * 50L)
                    pulse.animateTo(1f, keyframes {
                        durationMillis = 600
                        1.2f at 200
                        .85f at 400
                    })
                }
            }
        }
    }
    Canvas(modifier.onSizeChanged { compact = tablet && it.height < 32f * scale }.then(hover)
        .playerSlider(text(PLAYER_VOLUME), enabled, fraction, (volume.max - volume.min - 1).coerceAtLeast(0),
            left, end, dragThreshold = 3f * scale,
            keyboardStep = if (tablet && enabled) 1f / (volume.max - volume.min) else null,
            keyboardValue = volumeFraction(volume.level, volume.min, volume.max),
            trackOffset = { if (tablet) bounce * scale else 0f },
            preview = {
                raw = it
                if (it != null) volume.set(it)
            }, commit = volume::set)) {
        val opacity = if (volume.enabled) 1f else .32f
        val rtl = layoutDirection == LayoutDirection.Rtl
        withTransform({
            scale(if (rtl) -1f else 1f, 1f, center)
            translate(left = bounce * scale)
        }) {
            capsuleRail(left, size.width - end, thickness * scale, fraction, opacity * if (tablet) .55f else .9f)
            fun speaker(high: Boolean, x: Float, width: Float) {
                val viewport = if (high) 43f else 32f
                val fit = if (compact) .60f * scale else if (tablet) scale else .82f * scale
                translate(x + (width - viewport * fit) / 2f, center.y - 20f * fit) {
                    scale(fit, pivot = Offset.Zero) {
                        for (i in if (high) 1..4 else 0..0) {
                            val amount = if (high == (volume.level == volume.max)) pulses[(i - 1).coerceAtLeast(0)].value else 1f
                            scale(amount, pivot = Offset(viewport / 2, 20f)) {
                                drawPath(speakerPaths[i], Color.White.copy(alpha = opacity * .76f))
                            }
                        }
                    }
                }
            }
            speaker(false, 0f, left)
            speaker(true, size.width - end, end)
        }
    }
}

/** True is the upper endpoint, false is the lower one. The initial sample has no crossing. */
internal fun volumeEndpoint(previous: Int, current: Int, min: Int, max: Int): Boolean? =
    when {
        min >= max || previous !in min..max || previous == current -> null
        current == max -> true
        current == min -> false
        else -> null
    }

// AMLL VolumeControlSlider, 32x40 and 43x40 viewBoxes.
internal fun prepareSpeakerPaths() { speakerPaths }

private val speakerPaths by lazy { listOf(
    "M14.9042 27.1802C14.4202 27.1802 14.0473 26.9897 13.595 26.5612L10.3815 23.5461C10.3339 23.5065 10.2863 23.4906 10.2228 23.4906H8.01703C6.70778 23.4906 5.99365 22.7527 5.99365 21.38V18.4442C5.99365 17.0715 6.70778 16.3257 8.01703 16.3257H10.2307C10.2863 16.3257 10.3418 16.3019 10.3815 16.2622L13.595 13.2709C14.079 12.8107 14.4361 12.6282 14.8883 12.6282C15.6104 12.6282 16.142 13.1915 16.142 13.8977V25.9344C16.142 26.6406 15.6104 27.1802 14.9042 27.1802Z",
    "M24.0403 27.1802C23.5642 27.1802 23.1913 26.9897 22.739 26.5612L19.5176 23.5461C19.4779 23.5065 19.4224 23.4906 19.3668 23.4906H17.161C15.8518 23.4906 15.1377 22.7527 15.1377 21.38V18.4442C15.1377 17.0715 15.8518 16.3257 17.161 16.3257H19.3668C19.4303 16.3257 19.4779 16.3019 19.5255 16.2622L22.739 13.2709C23.223 12.8107 23.5721 12.6282 24.0324 12.6282C24.7544 12.6282 25.286 13.1915 25.286 13.8977V25.9344C25.286 26.6406 24.7544 27.1802 24.0403 27.1802Z",
    "M28.0948 23.6653C27.6028 23.3559 27.4996 22.7687 27.8964 22.1101C28.2931 21.4991 28.5232 20.7136 28.5232 19.8964C28.5232 19.0712 28.301 18.2856 27.8964 17.6826C27.4917 17.032 27.6028 16.4369 28.0948 16.1274C28.547 15.8418 29.1104 15.9529 29.404 16.3576C30.0863 17.3097 30.491 18.5713 30.491 19.8964C30.491 21.2214 30.0863 22.4831 29.404 23.4273C29.1104 23.8399 28.547 23.943 28.0948 23.6653Z",
    "M31.6733 25.8711C31.1576 25.5696 31.0942 24.9428 31.4432 24.3794C32.2526 23.1257 32.7207 21.5468 32.7207 19.8964C32.7207 18.2459 32.2605 16.6591 31.4432 15.4133C31.0942 14.8499 31.1576 14.2231 31.6733 13.9137C32.1415 13.6439 32.7128 13.755 33.0143 14.2152C34.0855 15.7783 34.6885 17.8016 34.6885 19.8964C34.6885 21.9911 34.0775 23.9985 33.0143 25.5775C32.7128 26.0377 32.1415 26.1488 31.6733 25.8711Z",
    "M35.2362 28.1007C34.7363 27.7992 34.6569 27.1803 34.9981 26.6249C36.1883 24.7286 36.9104 22.4196 36.9104 19.9122C36.9104 17.397 36.1883 15.0881 34.9981 13.1917C34.6569 12.6362 34.7363 12.0174 35.2362 11.7159C35.7123 11.4302 36.3073 11.5651 36.6088 12.0571C38.0133 14.2866 38.8702 16.9765 38.8702 19.9122C38.8702 22.8401 38.0291 25.5379 36.6088 27.7675C36.3073 28.2515 35.7123 28.3864 35.2362 28.1007Z",
).map { PathParser().parsePathString(it).toPath() } }
