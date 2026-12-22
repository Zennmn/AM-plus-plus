package dev.amenhancer.player.background

import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Mesh
import android.graphics.MeshSpecification
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

private const val VertexStride = 40

internal fun PlayerMeshViewport.meshVertices(): FloatBuffer {
    val bytes = ByteBuffer.allocateDirect(flatPositions.size / 2 * VertexStride).order(ByteOrder.nativeOrder())
    val vertices = bytes.asFloatBuffer()
    for (i in flatPositions.indices step 2) {
        vertices.put(flatPositions[i]).put(flatPositions[i + 1])
        vertices.put(textureCoordinates[i]).put(textureCoordinates[i + 1])
        vertices.put(firstOffset[i]).put(firstOffset[i + 1])
        vertices.put(lastOffset[i]).put(lastOffset[i + 1])
        vertices.put(midpointCorrection[i]).put(midpointCorrection[i + 1])
    }
    vertices.flip()
    return vertices
}

/** Geometry shared by HWUI display-list recordings at one pixel size. */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal class RetainedPlayerMesh private constructor(private var mesh: Mesh?) {
    private var appliedWarpMix = -1f
    private var appliedPinchMix = -1f

    fun draw(canvas: Canvas, paint: Paint, warpMix: Float, pinchMix: Float): Boolean {
        val current = mesh ?: return false
        return try {
            if (appliedWarpMix != warpMix || appliedPinchMix != pinchMix) {
                current.setFloatUniform("crease", warpMix, pinchMix, meshOverscan(pinchMix), meshMidpointWeight(warpMix))
                appliedWarpMix = warpMix
                appliedPinchMix = pinchMix
            }
            // Match drawVertices when a paint shader supplies the color.
            canvas.drawMesh(current, BlendMode.MODULATE, paint)
            true
        } catch (error: RuntimeException) {
            mesh = null
            Log.w(TAG, "HWUI rejected drawMesh, using drawVertices for this viewport", error)
            false
        }
    }

    companion object {
        private const val TAG = "RetainedPlayerMesh"
        private val specification by lazy {
            val float2 = MeshSpecification.TYPE_FLOAT2
            try {
                MeshSpecification.make(
                    arrayOf(
                        MeshSpecification.Attribute(float2, 0, "pos"),
                        MeshSpecification.Attribute(float2, 8, "tex"),
                        MeshSpecification.Attribute(float2, 16, "firstOffset"),
                        MeshSpecification.Attribute(float2, 24, "lastOffset"),
                        MeshSpecification.Attribute(float2, 32, "midpointCorrection"),
                    ),
                    VertexStride,
                    arrayOf(MeshSpecification.Varying(float2, "tex")),
                    """
                    uniform float4 crease;
                    uniform float2 viewportCenter;
                    Varyings main(const Attributes a) {
                        Varyings v;
                        float2 offset = mix(a.firstOffset, a.lastOffset, crease.x) + a.midpointCorrection * crease.w;
                        v.position = a.pos + (a.pos - viewportCenter) * crease.z + offset * crease.y;
                        v.tex = a.tex;
                        return v;
                    }
                    """.trimIndent(),
                    "float2 main(const Varyings v) { return v.tex; }",
                )
            } catch (error: RuntimeException) {
                Log.w(TAG, "HWUI rejected the player mesh specification", error)
                null
            }
        }

        fun prepare(viewport: PlayerMeshViewport): RetainedPlayerMesh? {
            val spec = specification ?: return null
            val vertices = viewport.meshVertices()
            val vertexCount = viewport.flatPositions.size / 2
            val indices = viewport.indices
            val indexBuffer = ByteBuffer.allocateDirect(indices.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
            indexBuffer.put(indices).flip()
            val width = viewport.size.width.toFloat()
            val height = viewport.size.height.toFloat()
            val horizontalPad = width * MeshRestOverscan * .5f
            val verticalPad = height * MeshRestOverscan * .5f
            // At rest the grid extends past the viewport; both fold endpoints fit inside it.
            val bounds = RectF(-horizontalPad, -verticalPad, width + horizontalPad, height + verticalPad)
            return try {
                val mesh = Mesh(spec, Mesh.TRIANGLES, vertices, vertexCount, indexBuffer, bounds)
                mesh.setFloatUniform("viewportCenter", width * .5f, height * .5f)
                RetainedPlayerMesh(mesh)
            } catch (error: RuntimeException) {
                Log.w(TAG, "HWUI rejected a player mesh", error)
                null
            }
        }
    }
}
