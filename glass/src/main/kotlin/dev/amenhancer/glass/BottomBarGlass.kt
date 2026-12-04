package dev.amenhancer.glass

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.BackdropEffectScope
import com.kyant.backdrop.effects.lens

/** Sonify-inspired material for AM++'s bottom capsules, independent of their host geometry. */
internal object BottomBarGlass {
    const val PRESS_THRESHOLD = 0.001f

    fun surface(isLight: Boolean): Color =
        (if (isLight) Color.White else Color(0xFF1C1C1E)).copy(alpha = 0.5f)

    fun legacySurface(isLight: Boolean): Color =
        (if (isLight) Color(0xFFFAFAFA) else Color(0xFF121212)).copy(alpha = 0.4f)

    data class Refraction(val depthDp: Float, val strengthDp: Float)

    fun refraction(shortSideDp: Float, press: Float, playerExpansion: Float): Refraction? {
        if (!shortSideDp.isFinite() || shortSideDp <= 0f || press <= PRESS_THRESHOLD) return null
        val edge = minOf(16f, shortSideDp / 2f)
        val strength = minOf(32f, shortSideDp)
        val playerEdge = minOf(24f, shortSideDp * 0.375f)
        return Refraction(
            lerp(edge, playerEdge, playerExpansion) * press,
            lerp(strength, playerEdge, playerExpansion) * press,
        )
    }

    fun BackdropEffectScope.refract(press: Float = 1f, playerExpansion: Float = 0f) {
        if (!size.isSpecified) return
        val optics = refraction(size.minDimension / density, press, playerExpansion) ?: return
        lens(optics.depthDp.dp.toPx(), optics.strengthDp.dp.toPx())
    }

    /** Draw both rims and the inner glow on the existing layer, without another backdrop pass. */
    fun Modifier.rim(shape: Shape, isLight: Boolean, opacity: Float = 1f): Modifier =
        if (opacity <= 0f) this else drawWithCache {
            if (size.minDimension <= 0f) return@drawWithCache onDrawWithContent { drawContent() }
            val outline = shape.createOutline(size, layoutDirection, this)
            val path = Path().apply { addOutline(outline) }
            val dark = Color.Black.copy(alpha = (if (isLight) 0.5f else 0.4f) * opacity)
            val light = Color.White.copy(alpha = (if (isLight) 0.16f else 0.1f) * opacity)
            val band = Color.White.copy(alpha = 0.1f * opacity)
            val darkRim = Brush.horizontalGradient(0f to dark, 0.5f to dark.copy(alpha = dark.alpha * 0.4f), 1f to dark)
            val lightRim = Brush.verticalGradient(0f to light, 0.5f to Color.Transparent, 1f to light)
            val darkStroke = Stroke(width = (if (isLight) 1f else 0.8f).dp.toPx())
            val lightStroke = Stroke(width = 2.dp.toPx())
            val bandHeight = minOf(6.dp.toPx(), size.height / 2f)
            val bottom = size.height - bandHeight
            val topGlow = Brush.verticalGradient(listOf(band, Color.Transparent), endY = bandHeight)
            val bottomGlow = Brush.verticalGradient(listOf(Color.Transparent, band), startY = bottom, endY = size.height)

            onDrawWithContent {
                drawContent()
                clipPath(path) {
                    drawOutline(outline, darkRim, style = darkStroke)
                    drawOutline(outline, lightRim, style = lightStroke, blendMode = BlendMode.Plus)
                    val bandSize = Size(size.width, bandHeight)
                    drawRect(topGlow, size = bandSize, blendMode = BlendMode.Plus)
                    drawRect(bottomGlow, topLeft = Offset(0f, bottom), size = bandSize, blendMode = BlendMode.Plus)
                }
            }
        }
}
