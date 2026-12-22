package dev.amenhancer.module.hook

import android.content.Context
import android.content.res.Resources
import android.graphics.Typeface
import android.os.Build
import io.github.zennmn.lyrickt.DefaultLyricInkTheme
import io.github.zennmn.lyrickt.LyricInkTheme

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
