package dev.amenhancer.player

import android.os.Build
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.regular.regularGlass
import com.kyant.shapes.RoundedRectangle
import dev.amenhancer.module.i18n.ModuleText.*
import dev.amenhancer.player.contract.PlayerAudioQualityState
import dev.amenhancer.player.contract.PlayerAudioQualityState.Variant
import java.util.Locale

/** An in-layer modal keeps the backdrop and the host in the same window. */
@Composable
internal fun AudioQualityDetailsDialog(
    quality: PlayerAudioQualityState,
    locale: Locale,
    glassEnabled: Boolean,
    backdrop: Backdrop?,
    onClose: () -> Unit,
) {
    val variant = quality.variant ?: return
    val shape = RoundedRectangle(26.dp)
    val surface = if (glassEnabled && backdrop != null && Build.VERSION.SDK_INT >= 33) {
        Modifier.regularGlass(backdrop, shape = { shape }, isDark = true, diffusion = .7f,
            tint = Color.Black.copy(alpha = .28f))
    } else Modifier.background(Color(0xFF29292D), shape)
    val heading = variant.label(locale)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = .45f))
            .playerClick(onClick = onClose).clearAndSetSemantics {})
        Column(Modifier.padding(24.dp).widthIn(max = 320.dp).fillMaxWidth().then(surface)
            .semantics { dialog(); paneTitle = heading; dismiss { onClose(); true } }
            .pointerInput(Unit) { detectTapGestures {} }
            .verticalScroll(rememberScrollState()).padding(top = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            if (variant == Variant.Lossless || variant == Variant.HiResLossless) {
                Icon(Glyph.Wave, Modifier.size(36.dp))
            }
            BasicText(heading, Modifier.padding(horizontal = 14.dp),
                TextStyle(Color.White, 19.sp, FontWeight.SemiBold, textAlign = TextAlign.Center))
            val body = quality.description(locale)
            val style = TextStyle(Color.White.copy(alpha = .82f), 15.sp, textAlign = TextAlign.Center)
            if (body.isNotEmpty()) BasicText(body, Modifier.padding(10.dp), style)
            if (quality.hiResAvailable && variant == Variant.Lossless) {
                BasicText(PLAYER_HI_RES_NOTE.text(locale = locale), Modifier.padding(horizontal = 20.dp), style)
            }
            Spacer(Modifier.height(20.dp))
            Spacer(Modifier.fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = .14f)))
            BasicText(CLOSE.text(locale = locale), Modifier.fillMaxWidth().playerClick(onClick = onClose)
                .padding(15.dp), style.copy(color = Color.White, fontWeight = FontWeight.SemiBold))
        }
    }
}
