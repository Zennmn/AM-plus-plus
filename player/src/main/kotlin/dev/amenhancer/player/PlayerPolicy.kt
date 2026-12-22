package dev.amenhancer.player

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.amenhancer.glass.GlassPolicy
import dev.amenhancer.module.i18n.ModuleText.*
import dev.amenhancer.player.contract.PlayerAudioQualityState.Variant
import dev.amenhancer.player.contract.*
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

enum class PlayerLayout { Portrait, Narrow, Tablet }

fun StandalonePlayerChromeGeometry.playerLayout(dualPane: Boolean): PlayerLayout? =
    playerLayout(hostBounds.width / density, hostBounds.height / density, dualPane)

internal fun playerLayout(widthDp: Float, heightDp: Float, dualPane: Boolean): PlayerLayout? = when {
    !widthDp.isFinite() || !heightDp.isFinite() || minOf(widthDp, heightDp) <= 0f -> null
    heightDp >= widthDp -> PlayerLayout.Portrait
    heightDp < 600f || !dualPane -> PlayerLayout.Narrow
    else -> PlayerLayout.Tablet
}

internal fun tabletLyricsCentered(availability: LyricsAvailability, previouslyCentered: Boolean): Boolean =
    when (availability) {
        LyricsAvailability.Pending -> previouslyCentered
        LyricsAvailability.Missing -> true
        LyricsAvailability.Available -> false
    }

internal fun PlayerPageState.visibleDetail(
    tablet: Boolean, allowLyrics: Boolean, allowQueue: Boolean, tabletCentered: Boolean = false,
): PlayerDetail? {
    val requested = if (tablet) tabletDetailOpen else detailVisible
    if (!requested) return null
    return when (detail) {
        PlayerDetail.Queue -> if (allowQueue) PlayerDetail.Queue else null
        PlayerDetail.Lyrics -> PlayerDetail.Lyrics.takeIf {
            allowLyrics && lyrics != LyricsAvailability.Missing && !(tablet && tabletCentered)
        }
    }
}

/** Default material/content/touch rectangle for hosts without a measured mini. All inputs in px. */
fun playerMiniBounds(host: Rect, bottom: Float, density: Float): Rect {
    if (!host.isFinite || host.isEmpty || !bottom.isFinite() || !density.isFinite() || density <= 0f) return Rect.Zero
    val wide = host.width > host.height || host.width >= 600f * density
    val width = if (wide) minOf(host.width, 768f * density) - 48f * density
        else host.width - 2f * GlassPolicy.HORIZONTAL_DP * density
    if (width <= 0f) return Rect.Zero
    val height = if (wide) 64 else GlassPolicy.MINI_HEIGHT_DP
    return Rect(host.center.x - width / 2f, bottom - height * density, host.center.x + width / 2f, bottom)
}

internal fun elapsedText(ms: Long, locale: Locale): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return String.format(locale, "%d:%02d", seconds / 60, seconds % 60)
}

internal fun remainingText(position: Long, duration: Long?, locale: Locale): String =
    if (duration == null || duration <= 0) "-:--"
    else "-" + elapsedText(duration - position.coerceIn(0, duration), locale)

internal fun unitFraction(value: Float) = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f

internal fun playerFallbackForeground(isDark: Boolean): Color =
    if (isDark) Color.White else Color.Black

internal fun playerFallbackMaterialColor(isDark: Boolean): Color =
    if (isDark) Color(0xFF1C1C1E) else Color(0xFFF7F7FA)

internal fun playerMiniForeground(sampled: Color?, isDark: Boolean): Color =
    sampled ?: playerFallbackForeground(isDark)

// Same discrete STREAM_MUSIC mapping as AM++ PlayerVolumeGeometry.
internal fun volumeLevel(fraction: Float, min: Int, max: Int): Int =
    if (max <= min) min else (min + unitFraction(fraction) * (max - min)).roundToInt().coerceIn(min, max)

internal fun volumeFraction(level: Int, min: Int, max: Int): Float =
    if (max <= min) 0f else unitFraction((level - min).toFloat() / (max - min))

/** Preserve continuous thumb motion only when Android accepted the requested step. */
internal fun volumePreview(raw: Float?, actual: Int, min: Int, max: Int): Float =
    if (raw != null && volumeLevel(raw, min, max) == actual) unitFraction(raw)
    else volumeFraction(actual, min, max)

internal fun Variant.label(locale: Locale): String = when (this) {
    Variant.Lossless -> PLAYER_LOSSLESS
    Variant.HiResLossless -> PLAYER_HI_RES
    Variant.DolbyAtmos -> PLAYER_ATMOS
    Variant.DolbyAudio -> PLAYER_DOLBY
}.text(locale = locale)

internal fun PlayerAudioQualityState.description(locale: Locale): String {
    val bits = bitDepth?.takeIf { it > 0 }?.let { PLAYER_BITS.text(it, locale = locale) }
    val rate = sampleRateHz?.takeIf { it > 0 }?.let {
        PLAYER_RATE.text(NumberFormat.getNumberInstance(locale).format(it / 1000.0), locale = locale)
    }
    val mime = codecMimeType?.substringBefore(';')?.substringAfterLast('/')?.trim()?.takeIf { it.isNotEmpty() }
    val codec = when (mime?.lowercase(Locale.ROOT)) {
        "alac", "x-alac" -> PLAYER_ALAC.text(locale = locale)
        "flac", "x-flac" -> PLAYER_FLAC.text(locale = locale)
        "aac", "mp4a-latm" -> PLAYER_AAC.text(locale = locale)
        else -> mime?.uppercase(Locale.ROOT)
    }
    val format = listOfNotNull(bits, rate).joinToString("/").ifEmpty { null }
    return listOfNotNull(format, codec).joinToString(" ")
}

internal const val LyricsHideDelayMs = 5_000L

internal fun canHideLyricsControls(
    layout: PlayerLayout, detail: PlayerDetail?, expanded: Boolean, playing: Boolean, blocked: Boolean,
) = layout != PlayerLayout.Tablet && detail == PlayerDetail.Lyrics && expanded && playing && !blocked

internal val StandalonePlayerState.lyricsPlaybackId: Any? get() = currentQueueId ?: mediaId

internal class LyricSwipe(private val slop: Int) {
    private var origin = Offset.Zero
    private var axis = SliderAxis.Waiting

    fun begin(position: Offset) {
        origin = position
        reset()
    }

    fun move(position: Offset): Boolean? {
        val delta = position - origin
        if (axis == SliderAxis.Waiting) {
            axis = when {
                abs(delta.x) > slop && abs(delta.x) >= abs(delta.y) -> SliderAxis.Horizontal
                abs(delta.y) > slop -> SliderAxis.Vertical
                else -> SliderAxis.Waiting
            }
        }
        if (axis != SliderAxis.Vertical || abs(delta.y) <= slop) return null
        origin = position
        return delta.y > 0f
    }

    fun reset() { axis = SliderAxis.Waiting }
}

internal fun Density.inLyricsControlsArea(y: Float, height: Int, controlsHeightPx: Float) =
    y >= height - controlsHeightPx - 60.dp.toPx()

internal fun controlsFadeRange(
    height: Float, shift: Float, translationY: Float, controlsTop: Float,
): ClosedFloatingPointRange<Float> {
    val end = controlsTop.coerceIn(0f, height)
    val start = end - height * .15f
    val travel = (height - start) * (shift / .6f).coerceIn(0f, 1f)
    return (start + travel - translationY)..(end + travel - translationY)
}
