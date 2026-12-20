package dev.amenhancer.player.background

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.annotation.RequiresApi
import androidx.compose.ui.unit.IntSize
import kotlin.math.cos
import kotlin.math.sin

/** Compiled and bound on the artwork worker, then owned by the drawing thread. */
@RequiresApi(33)
internal class MeshGradientRenderer(
    regular: Bitmap,
    lyrics: Bitmap,
    private val geometry: PlayerMeshGeometry,
) : BackgroundRenderer {
    private fun sampler(bitmap: Bitmap) =
        BitmapShader(bitmap, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR).apply {
            setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
        }

    private val shader = RuntimeShader(ShaderSource.MESH_SHADER).apply {
        setInputShader("albumTexture", sampler(regular))
        setInputShader("blendTexture", sampler(lyrics))
        setFloatUniform("textureSize", regular.width.toFloat(), regular.height.toFloat())
    }
    private val paint = Paint().also { it.shader = shader }
    private var resting: RestingMeshQuad? = null
    private var viewport: PlayerMeshViewport? = null

    override fun draw(canvas: Canvas, size: IntSize, nanos: Long, pinch: Float, opacity: Float) {
        // Composite the incoming mesh over the still-animating outgoing album.
        paint.alpha = (255 * opacity).toInt()
        shader.setFloatUniform("textureMix", pinch)
        updateArtworkUniforms(shader, meshMotionSeconds(nanos, DefaultMeshFlowSpeed), pinch)
        if (pinch == 0f) {
            val quad = resting?.takeIf { it.size == size } ?: RestingMeshQuad(size).also { resting = it }
            drawTriangles(canvas, quad.positions, quad.textureCoordinates, RestingMeshQuad.Indices)
        } else {
            val mesh = viewport?.takeIf { it.size == size }
                ?: PlayerMeshViewport(geometry, size).also { viewport = it }
            val positions = mesh.positions(meshCreasePhase(nanos, DefaultMeshFlowSpeed), pinch)
            drawTriangles(canvas, positions, mesh.textureCoordinates, mesh.indices)
        }
    }

    private fun drawTriangles(canvas: Canvas, positions: FloatArray, uv: FloatArray, indices: ShortArray) {
        canvas.drawVertices(
            Canvas.VertexMode.TRIANGLES, positions.size, positions, 0, uv, 0,
            null, 0, indices, 0, indices.size, paint,
        )
    }

    private fun updateArtworkUniforms(shader: RuntimeShader, time: Double, lyrics: Float) {
        val primaryAngle = meshArtworkOrbitAngle(time, PrimaryArtworkOrbitBaseSeconds)
        val upperAngle = meshArtworkOrbitAngle(time, 70.0) + .64f
        val lowerAngle = primaryAngle + meshArtworkOrbitAngle(time, LowerArtworkOrbitBaseSeconds) - .41f
        val primaryCos = cos(primaryAngle)
        val primarySin = sin(primaryAngle)
        shader.setFloatUniform(
            "primaryAndUpperOrbits",
            primaryCos, primarySin, cos(upperAngle), sin(upperAngle),
        )
        // The lower layer spins locally while its sampling center travels with the primary layer.
        shader.setFloatUniform(
            "lowerOrbitAndAnchor",
            cos(lowerAngle), sin(lowerAngle),
            -.10f * primaryCos + .13f * primarySin, .10f * primarySin + .13f * primaryCos,
        )

        shader.setFloatUniform("toneAndZoom", 1f, 1f - 0.12f * lyrics, 1f)
    }

    private class RestingMeshQuad(val size: IntSize) {
        val positions: FloatArray
        val textureCoordinates: FloatArray

        init {
            val width = size.width.toFloat()
            val height = size.height.toFloat()
            val padX = width * MeshRestOverscan * .5f
            val padY = height * MeshRestOverscan * .5f
            val left = -padX
            val top = -padY
            val right = width + padX
            val bottom = height + padY
            positions = floatArrayOf(
                left, top,
                right, top,
                left, bottom,
                right, bottom,
            )
            val textureSide = maxOf(width, height)
            val halfTexW = width / textureSide * .5f
            val halfTexH = height / textureSide * .5f
            val texLeft = .5f - halfTexW
            val texRight = .5f + halfTexW
            val texTop = .5f - halfTexH
            val texBottom = .5f + halfTexH
            textureCoordinates = floatArrayOf(
                texLeft, texTop,
                texRight, texTop,
                texLeft, texBottom,
                texRight, texBottom,
            )
        }

        companion object {
            val Indices = shortArrayOf(0, 1, 2, 1, 3, 2)
        }
    }
}
