package dev.amenhancer.player

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.geometry.Offset

/** Monochrome paths on a 24-unit grid. */
internal enum class Glyph(data: String, val stroke: Float = 0f) {
    Play("M5 3.5 Q5 1 7.4 2.3 L21 10.5 Q23.4 12 21 13.5 L7.4 21.7 Q5 23 5 20.5 Z"),
    Pause("M4 4 Q4 2 6 2 H8 Q10 2 10 4 V20 Q10 22 8 22 H6 Q4 22 4 20 Z M14 4 Q14 2 16 2 H18 Q20 2 20 4 V20 Q20 22 18 22 H16 Q14 22 14 20 Z"),
    Next("M1 7 Q1 5 3 6 L12 11.6 V7 Q12 5 14 6 L22.5 11 Q24 12 22.5 13 L14 18 Q12 19 12 17 V12.4 L3 18 Q1 19 1 17 Z"),
    Star("M12 2 L15 9 L22 9.5 L16.6 14.4 L18.2 21.5 L12 17.7 L5.8 21.5 L7.4 14.4 L2 9.5 L9 9 Z", 2f),
    More("M4 12 h.1 M12 12 h.1 M20 12 h.1", 4.4f),
    Shuffle("M2 6 H5 C11 6 13 18 18 18 H22 M19 15 L22 18 L19 21 M2 18 H5 Q8 18 10 14 M14 10 Q16 6 18 6 H22 M19 3 L22 6 L19 9", 2.2f),
    Repeat("M17 2 L20 5 L17 8 M20 5 H7 Q3 5 3 10 V12 M7 16 L4 19 L7 22 M4 19 H17 Q21 19 21 14 V12", 2.1f),
    One("M17 2 L20 5 L17 8 M20 5 H7 Q3 5 3 10 V12 M7 16 L4 19 L7 22 M4 19 H17 Q21 19 21 14 V12 M10 11 L12 9 V15", 2f),
    Lyrics("M7 17 H6 Q2 17 2 13 V6 Q2 2 6 2 H18 Q22 2 22 6 V13 Q22 17 18 17 H13 L7 22 Z M8 8 H9 V10 L7 12 M14 8 H15 V10 L13 12", 2f),
    Queue("M3 5 H3.2 M3 12 H3.2 M3 19 H3.2 M8 5 H22 M8 12 H22 M8 19 H22", 2.5f),
    Output("M5 18 A10 10 0 1 1 19 18 M7.5 15.5 A6.5 6.5 0 1 1 16.5 15.5 M10 13 A3 3 0 1 1 14 13", 1.6f),
    Note("M9 5 L20 2 V16 C20 21 13 22 13 18 C13 16 15 15 18 15 V7 L11 9 V19 C11 23 4 24 4 20 C4 18 6 17 9 17 Z"),
    Wave("M1 12 Q4 0 8 12 T15 12 M6 12 Q9 0 13 12 T20 12 M11 12 Q14 0 18 12 T23 12", 1.5f);

    val path = PathParser().parsePathString(data).toPath()
}

private val outputTriangle = PathParser().parsePathString("M12 14 L20 23 H4 Z").toPath()

@Composable
internal fun Icon(
    glyph: Glyph,
    modifier: Modifier,
    filled: Boolean = false,
    color: Color = LocalPlayerForeground.current,
) {
    Canvas(modifier) {
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            drawPath(glyph.path, color, style = if (glyph.stroke == 0f || filled) Fill
                else Stroke(glyph.stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
            if (glyph == Glyph.Output) drawPath(outputTriangle, color)
        }
    }
}
