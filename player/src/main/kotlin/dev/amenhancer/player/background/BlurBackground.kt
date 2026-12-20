package dev.amenhancer.player.background

import android.graphics.RenderEffect
import android.graphics.Shader
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

@RequiresApi(31)
internal object BlurBackground {
    @Composable
    fun effect(): Modifier {
        val radius = with(LocalDensity.current) { 24.dp.toPx() }
        val blur = remember(radius) {
            RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP).asComposeRenderEffect()
        }
        return Modifier.graphicsLayer { renderEffect = blur }
    }
}
