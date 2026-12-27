package dev.amenhancer.player

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Rect
import dev.amenhancer.module.automix.AutoMixCoverDissolve
import dev.amenhancer.module.automix.AutoMixProgressMorph.Phase
import dev.amenhancer.player.contract.PlayerAutoMix
import dev.amenhancer.player.contract.PlayerDetail
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.sheet.MixCover
import dev.amenhancer.player.sheet.SheetArtwork
import kotlinx.coroutines.delay

internal fun artworkMixScene(
    layout: PlayerLayout, detail: PlayerDetail?, status: PlayerSheetStatus, transitioning: Boolean,
    visible: Boolean, focused: Boolean, isVideo: Boolean,
): Pair<PlayerLayout, PlayerDetail?>? = (layout to detail).takeIf {
    status == PlayerSheetStatus.EXPANDED && !transitioning && visible && focused && !isVideo
}

internal class AutoMixArtworkScope(scene: Pair<PlayerLayout, PlayerDetail?>?) {
    private var leadScene by mutableStateOf(scene)
    private var followSeen by mutableStateOf(false)
    private var interrupted by mutableStateOf(false)

    fun accepts(mix: PlayerAutoMix, queueId: Long?, scene: Pair<PlayerLayout, PlayerDetail?>?): Boolean =
        !interrupted && scene != null && scene == leadScene && queueId != null &&
            (queueId == mix.followId || !followSeen && queueId == mix.leadId) &&
            (mix.sample.stamp.phase.visible || mix.sample.stamp.phase == Phase.Complete && mix.sample.handoffMs != null)

    fun present(mix: PlayerAutoMix, queueId: Long?, scene: Pair<PlayerLayout, PlayerDetail?>?, accepted: Boolean) {
        if (mix.sample.handoffMs == null) leadScene = scene
        else {
            if (!accepted) interrupted = true
            if (queueId == mix.followId) followSeen = true
        }
    }
}

@Composable
internal fun SheetArtwork.rememberArtworkMix(
    live: PlayerAutoMix?, queueId: Long?, scene: Pair<PlayerLayout, PlayerDetail?>?,
    present: @Composable (PlayerAutoMix?) -> AutoMixArtworkPresentation?,
): AutoMixArtworkPresentation? {
    var previous by remember { mutableStateOf<PlayerAutoMix?>(null) }
    var lastSerial by remember { mutableStateOf<Long?>(null) }
    val mix = live ?: previous
    val handedOff by remember(mix) { derivedStateOf { mix?.sample?.handoffMs != null } }
    val scope = remember(mix?.serial ?: lastSerial) { AutoMixArtworkScope(scene.takeUnless { handedOff }) }
    val active by remember(mix, live, queueId, scene) { derivedStateOf {
        mix != null && (live != null || mix.sample.stamp.phase == Phase.Complete) && scope.accepts(mix, queueId, scene)
    } }
    val artwork = present(mix.takeIf { active })
    val retain = live != null || active && artwork != null && !artwork.finished
    SideEffect {
        previous = mix.takeIf { retain }
        if (mix != null) {
            lastSerial = mix.serial
            scope.present(mix, queueId, scene, active)
        }
        // Use the follow cover or placeholder when the shared flight takes over.
        if (handedOff && queueId == mix?.followId && track?.first != queueId) {
            requiredArtworkQueueId = queueId
            bitmap = null
        } else if (requiredArtworkQueueId != queueId || track?.first == queueId) requiredArtworkQueueId = null
    }
    return artwork
}

internal data class OutgoingArtwork(
    val portrait: Boolean, val image: Bitmap?, val color: Int?, val content: Rect = WholeArtwork,
    val surround: LandscapeSurround? = null, val tablet: TabletArtwork? = null,
)

internal class AutoMixArtworkPresentation(
    val outgoing: OutgoingArtwork?,
    val progress: State<Float>,
    val finished: Boolean,
) {
    fun cardAlpha(portrait: Boolean): Float = when {
        outgoing == null -> if (portrait) 0f else 1f
        outgoing.portrait == portrait -> if (portrait) 0f else 1f
        portrait -> 1f - progress.value
        else -> progress.value
    }
}

internal const val ArtworkDeadlineMs = AutoMixCoverDissolve.holdMs + AutoMixCoverDissolve.dissolveMs

@Composable
internal fun SheetArtwork.autoMixArtwork(
    mix: PlayerAutoMix?, queueId: Long?, portrait: Boolean, preview: Bitmap?, color: Int?,
    surround: LandscapeSurround? = null, tablet: TabletArtwork? = null,
): AutoMixArtworkPresentation? {
    if (mix == null) return null
    val handoff by remember(mix) { derivedStateOf { mix.sample.handoffMs } }
    val promoted = handoff != null && queueId == mix.followId
    var lead by remember(mix.serial) { mutableStateOf<OutgoingArtwork?>(null) }
    var retired by remember(mix.serial) { mutableStateOf(false) }
    val fade = remember(mix.serial) { Animatable(0f) }
    val start = handoff
    if (!promoted && !retired) {
        val image = preview.takeIf { portrait } ?: bitmap.takeIf { track?.first == mix.leadId }
        val crop = if (image === bitmap) region else WholeArtwork
        SideEffect { lead = OutgoingArtwork(portrait, image, color, crop, surround, tablet) }
    }
    // This deadline also runs if Complete precedes the queue update or there is no follow bitmap.
    LaunchedEffect(mix.serial, start) {
        if (start != null) {
            delay((start + ArtworkDeadlineMs - SystemClock.uptimeMillis()).coerceAtLeast(0L))
            retired = true
            lead = null
        }
    }
    val outgoing = lead
    if (promoted && outgoing != null && !outgoing.portrait) {
        LaunchedEffect(mix.serial, trimBlackBars) {
            lead = outgoing.copy(content = artworkContent(outgoing.image, trimBlackBars))
        }
    }
    val cardPair = !portrait && outgoing?.portrait != true
    val dissolve = MixCover(mix.takeIf { !retired && cardPair }, start.takeIf { promoted }, outgoing)
    if (!promoted && !retired) return AutoMixArtworkPresentation(null, fade.asState(), false)
    if (!retired && !cardPair) {
        LaunchedEffect(mix.serial) {
            fade.animateTo(1f, tween(400))
            retired = true
            lead = null
        }
    } else if (!dissolve && !retired) {
        SideEffect {
            retired = true
            lead = null
        }
    }
    return AutoMixArtworkPresentation(outgoing.takeUnless { cardPair }, fade.asState(), retired)
}
