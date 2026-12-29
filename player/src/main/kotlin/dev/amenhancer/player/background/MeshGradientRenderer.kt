package dev.amenhancer.player.background

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.media.ImageReader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntSize
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.cos
import kotlin.math.sin

internal fun meshWorkingSize(size: IntSize): IntSize {
    val short = minOf(size.width, size.height)
    val long = maxOf(size.width, size.height)
    if (short <= 0 || (short <= 720 && long <= 1440)) return size
    val scale = minOf(720.0 / short, 1440.0 / long)
    return IntSize((size.width * scale).toInt().coerceAtLeast(1), (size.height * scale).toInt().coerceAtLeast(1))
}

/** Compiled and bound on the artwork worker, then owned by the drawing thread. */
@RequiresApi(33)
internal class MeshGradientRenderer(
    override val textures: BackgroundTextures,
    private val geometry: PlayerMeshGeometry,
) : BackgroundRenderer {
    private fun sampler(bitmap: Bitmap) =
        BitmapShader(bitmap, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR).apply {
            setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
        }

    private val album = sampler(textures.regular)
    private val behindLyrics = sampler(textures.lyrics)
    private var incoming: MeshGradientRenderer? = null
    private var incomingMix = 0f
    private val shader = RuntimeShader(ShaderSource.MESH_SHADER).apply {
        setInputShader("albumTexture", album)
        setInputShader("blendTexture", behindLyrics)
        setInputShader("incomingTexture", album)
        setInputShader("incomingLyrics", behindLyrics)
        setFloatUniform("incomingMix", 0f)
        setFloatUniform("textureSize", textures.regular.width.toFloat(), textures.regular.height.toFloat())
    }
    private val paint = Paint().also { it.shader = shader }
    private var resting: RestingMeshQuad? = null
    private var recordedFrame: Frame? = null

    private data class Frame(val size: IntSize, val nanos: Long, val pinch: Float, val relax: Float)

    private val layerDelegate = lazy {
        RenderNode("Player mesh").apply {
            pivotX = 0f
            pivotY = 0f
            setUseCompositingLayer(true, null)
        }
    }
    private val layer by layerDelegate

    // Mix the sources before orbit sampling and tone correction. Keep one field through the handoff.
    override fun setAutoMix(next: BackgroundRenderer?, progress: Float) {
        val target = next as? MeshGradientRenderer
        val weight = if (target == null) 0f else progress
        if (incoming === target && incomingMix == weight) return
        if (incoming !== target) {
            incoming = target
            shader.setInputShader("incomingTexture", target?.album ?: album)
            shader.setInputShader("incomingLyrics", target?.behindLyrics ?: behindLyrics)
        }
        incomingMix = weight
        shader.setFloatUniform("incomingMix", weight)
        recordedFrame = null
    }

    override fun discardLayer() {
        if (incoming != null) setAutoMix(null, 0f)
        if (layerDelegate.isInitialized()) layer.discardDisplayList()
        recordedFrame = null
    }

    override fun snapshotFade(
        current: BackgroundRenderer, currentWeight: Float, incoming: BackgroundRenderer?, incomingWeight: Float,
    ): MeshGradientRenderer {
        val target = current as MeshGradientRenderer
        val mixed = textures.blend(target.textures, currentWeight, (incoming as MeshGradientRenderer?)?.textures, incomingWeight)
        val field = if (currentWeight + incomingWeight >= .5f) target.geometry else geometry
        return MeshGradientRenderer(mixed, field)
    }

    // RuntimeShader compiles AGSL on construction. Submit the same vertices once to also
    // exercise the GPU program before the first visible frame, without touching the window.
    fun warmUp() {
        if (!warmed.compareAndSet(false, true)) return
        try {
            ImageReader.newInstance(8, 8, PixelFormat.RGBA_8888, 1).use { target ->
                val node = RenderNode("Player mesh warmup")
                node.setPosition(0, 0, 8, 8)
                val canvas = node.beginRecording()
                try { render(canvas, IntSize(8, 8), 0L, 0f, 1f) } finally { node.endRecording() }
                val renderer = HardwareRenderer()
                try {
                    renderer.setSurface(target.surface)
                    renderer.setContentRoot(node)
                    renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
                } finally {
                    renderer.destroy()
                    node.discardDisplayList()
                }
            }
        } catch (error: RuntimeException) {
            android.util.Log.w("PlayerBackground", "Offscreen shader warmup unavailable", error)
        }
    }

    private companion object {
        val warmed = AtomicBoolean()
    }

    override fun draw(canvas: Canvas, size: IntSize, nanos: Long, pinch: Float, opacity: Float,
        retainFrame: Boolean, relax: Float) {
        val work = if (canvas.isHardwareAccelerated) meshWorkingSize(size) else size
        val mesh = if (pinch == 0f || relax == 1f) null else geometry.viewport?.takeIf { it.size == work }
        if ((!retainFrame && work == size) || !canvas.isHardwareAccelerated) {
            render(canvas, size, nanos, pinch, opacity, mesh, relax)
            return
        }
        // Force rasterization before scaling. A canvas transform alone still shades every display pixel.
        layer.setPosition(0, 0, work.width, work.height)
        layer.scaleX = size.width.toFloat() / work.width
        layer.scaleY = size.height.toFloat() / work.height
        val frame = if (retainFrame && (pinch == 0f || relax == 1f || mesh != null)) Frame(work, nanos, pinch, relax) else null
        if (frame == null || frame != recordedFrame || !layer.hasDisplayList()) {
            val recording = layer.beginRecording()
            try {
                if (retainFrame) recording.drawColor(PlayerBackgroundBase.toArgb())
                render(recording, work, nanos, pinch, if (retainFrame) 1f else opacity, mesh, relax)
            } finally {
                layer.endRecording()
            }
            recordedFrame = frame
        }
        layer.alpha = if (retainFrame) opacity else 1f
        canvas.drawRenderNode(layer)
    }

    private fun render(
        canvas: Canvas, size: IntSize, nanos: Long, pinch: Float, opacity: Float, mesh: PlayerMeshViewport? = null,
        relax: Float = 0f,
    ) {
        // Composite the incoming mesh over the still-animating outgoing album.
        paint.alpha = (255 * opacity).toInt()
        val detail = backgroundDetail(pinch, relax)
        shader.setFloatUniform("textureMix", detail)
        updateArtworkUniforms(shader, meshMotionSeconds(nanos, DefaultMeshFlowSpeed), pinch, relax)
        if (mesh == null) {
            val quad = resting?.takeIf { it.size == size } ?: RestingMeshQuad(size).also { resting = it }
            drawTriangles(canvas, quad.positions, quad.textureCoordinates, RestingMeshQuad.Indices)
        } else {
            val phase = meshCreasePhase(nanos, DefaultMeshFlowSpeed)
            if (Build.VERSION.SDK_INT >= 34 && canvas.isHardwareAccelerated &&
                mesh.retained?.draw(canvas, paint, phase, detail) == true) return
            drawTriangles(canvas, mesh.positions(phase, detail), mesh.textureCoordinates, mesh.indices)
        }
    }

    private fun drawTriangles(canvas: Canvas, positions: FloatArray, uv: FloatArray, indices: ShortArray) {
        canvas.drawVertices(
            Canvas.VertexMode.TRIANGLES, positions.size, positions, 0, uv, 0,
            null, 0, indices, 0, indices.size, paint,
        )
    }

    private fun updateArtworkUniforms(shader: RuntimeShader, time: Double, lyrics: Float, relax: Float) {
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

        shader.setFloatUniform("toneAndZoom", backgroundContrast(relax), 1f - .12f * lyrics, meshTextureScale(lyrics, relax))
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
