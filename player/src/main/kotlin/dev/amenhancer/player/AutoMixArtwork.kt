package dev.amenhancer.player

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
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
): PlayerAutoMix? {
    var previous by remember { mutableStateOf<PlayerAutoMix?>(null) }
    var lastSerial by remember { mutableStateOf<Long?>(null) }
    val mix = live ?: previous
    val handedOff by remember(mix) { derivedStateOf { mix?.sample?.handoffMs != null } }
    val scope = remember(mix?.serial ?: lastSerial) { AutoMixArtworkScope(scene.takeUnless { handedOff }) }
    val active by remember(mix, live, queueId, scene) { derivedStateOf {
        mix != null && (live != null || mix.sample.stamp.phase == Phase.Complete) && scope.accepts(mix, queueId, scene)
    } }
    SideEffect {
        previous = mix.takeIf { live != null || active }
        if (mix != null) {
            lastSerial = mix.serial
            scope.present(mix, queueId, scene, active)
        }
        // Give the shared flight the new track's cover or placeholder when the mix is interrupted.
        if (!active && handedOff && track?.first != queueId) requiredArtworkQueueId = queueId
        else if (active || requiredArtworkQueueId != queueId || track?.first == queueId) requiredArtworkQueueId = null
    }
    return mix.takeIf { active }
}

private data class OutgoingArtwork(
    val portrait: Boolean,
    val visit: EditorialArtworkVisit?,
    val preview: Bitmap?,
    val square: Bitmap?,
    val color: Int?,
) {
    val still get() = visit?.still ?: preview
}

internal class AutoMixPortraitBlend(
    val outgoing: Bitmap?,
    val outgoingColor: Int?,
    val incomingAlpha: State<Float>,
    val squareReveal: State<Float>,
    val leadPortrait: Boolean,
    val showLeadSquare: Boolean,
    val leadSquare: Bitmap?,
    val incomingSquare: Bitmap?,
    val keepDissolve: Boolean,
) {
    fun squareAlpha() = (1f - incomingAlpha.value) * (if (leadPortrait) squareReveal.value else 1f)
}

internal class AutoMixArtworkPresentation(
    val holdSquareVideo: Boolean,
    val squareStill: Bitmap?,
    val squareStillAlpha: State<Float>,
    val portrait: AutoMixPortraitBlend?,
)

internal fun usePortraitMix(fullPortrait: Boolean, leadPortrait: Boolean, followPortrait: Boolean): Boolean =
    fullPortrait && (leadPortrait || followPortrait)

internal enum class AutoMixPortraitTarget { Waiting, Portrait, Square }

internal fun autoMixPortraitTarget(
    followPortrait: Boolean, previewReady: Boolean, firstFrameReady: Boolean,
    portraitFailed: Boolean, squareDelivered: Boolean, expired: Boolean,
): AutoMixPortraitTarget = when {
    followPortrait && (previewReady || firstFrameReady) -> AutoMixPortraitTarget.Portrait
    squareDelivered && (portraitFailed || !followPortrait && expired) -> AutoMixPortraitTarget.Square
    else -> AutoMixPortraitTarget.Waiting
}

private const val ArtworkFadeMs = 400

@Composable
internal fun SheetArtwork.AutoMixArtwork(
    mix: PlayerAutoMix?, queueId: Long?, fullPortrait: Boolean,
    editorial: EditorialArtworkSource?, player: EditorialArtworkPlayer?, preview: Bitmap?, color: Int?,
): AutoMixArtworkPresentation? {
    if (mix == null) return null
    val handoff by remember(mix) { derivedStateOf { mix.sample.handoffMs } }
    val promoted = handoff != null && queueId != null && queueId == mix.followId
    val square = bitmap.takeIf { track?.first == mix.leadId }
    val view = editorial?.let { player?.visitFor(it) }
    var lead by remember(mix.serial) { mutableStateOf<OutgoingArtwork?>(null) }
    var leadRetired by remember(mix.serial) { mutableStateOf(false) }
    if (!promoted && (queueId == mix.leadId || editorial?.queueId == mix.leadId)) {
        val portrait = fullPortrait && editorial?.portrait == true
        SideEffect {
            lead = OutgoingArtwork(portrait, view.takeIf { portrait || editorial?.portrait == false },
                (preview ?: square).takeIf { portrait }, square, color)
        }
    }

    val outgoing = lead
    val leadPortrait = outgoing?.portrait ?: (!promoted && fullPortrait && editorial?.portrait == true)
    val followPortrait = promoted && fullPortrait && editorial?.takeIf { it.queueId == mix.followId }?.portrait == true
    var portraitStarted by remember(mix.serial) { mutableStateOf(false) }
    val blendPortrait = promoted && (portraitStarted || usePortraitMix(fullPortrait, leadPortrait, followPortrait))
    if (blendPortrait) SideEffect { portraitStarted = true }
    val keepDissolve = remember(mix.serial, blendPortrait) {
        val elapsed = handoff?.let { SystemClock.uptimeMillis() - it } ?: 0L
        // If the square dissolve already started when tall metadata arrived, fade the current card.
        blendPortrait && !leadPortrait && (leadRetired || elapsed >= AutoMixCoverDissolve.holdMs &&
            (cover?.ready == true || elapsed >= AutoMixCoverDissolve.holdMs + AutoMixCoverDissolve.dissolveMs))
    }
    val dissolving = MixCover(mix.takeUnless { leadPortrait || blendPortrait && !keepDissolve }, handoff)
    if (!promoted) return null

    val duration = tween<Float>(ArtworkFadeMs)
    val squareStill = outgoing?.still.takeUnless { blendPortrait || leadPortrait }
    val squareStillFade = remember(mix.serial) { Animatable(1f) }
    val coverShowing by remember(this) { derivedStateOf { cover?.showing == true } }
    val retireSquareStill = coverShowing || !dissolving
    LaunchedEffect(retireSquareStill, squareStill) {
        if (retireSquareStill && squareStill != null) squareStillFade.animateTo(0f, duration)
    }
    val squareStillAlpha = squareStillFade.asState()
    val fadingSquare by remember(squareStillAlpha, squareStill) { derivedStateOf {
        squareStill != null && squareStillAlpha.value > 0f
    } }

    val portrait = if (blendPortrait) {
        val followDelivered = track?.first == mix.followId
        val expired by produceState(false, mix.serial) {
            // A missing URL is provisional. Give follow metadata and pixels one cover interval to arrive.
            delay(AutoMixCoverDissolve.holdMs + AutoMixCoverDissolve.dissolveMs)
            value = true
        }
        val portraitFailed = followPortrait && player?.unavailableForHandoff(editorial, expired) == true
        val target = autoMixPortraitTarget(followPortrait, preview != null, view?.outputReady == true,
            portraitFailed, followDelivered, expired)
        val portraitReady = target == AutoMixPortraitTarget.Portrait
        var revealSquare by remember(mix.serial) { mutableStateOf(false) }
        if (target == AutoMixPortraitTarget.Square) {
            SideEffect { revealSquare = true }
        }
        val incomingFade = remember(mix.serial) { Animatable(0f) }
        val squareFade = remember(mix.serial) { Animatable(0f) }
        LaunchedEffect(portraitReady) { incomingFade.animateTo(if (portraitReady) 1f else 0f, duration) }
        LaunchedEffect(revealSquare) { if (revealSquare) squareFade.animateTo(1f, duration) }
        val incomingAlpha = incomingFade.asState()
        val squareReveal = squareFade.asState()
        val finished by remember(incomingAlpha, squareReveal) { derivedStateOf {
            incomingAlpha.value == 1f || squareReveal.value == 1f
        } }
        if (finished && !leadRetired) {
            SideEffect {
                leadRetired = true
                lead = outgoing?.copy(visit = null, preview = null, square = null)
            }
        }
        AutoMixPortraitBlend(outgoing?.still.takeIf { leadPortrait && !finished && !leadRetired }, outgoing?.color,
            incomingAlpha, squareReveal, leadPortrait, !leadPortrait && !finished && !leadRetired && !keepDissolve,
            outgoing?.still ?: outgoing?.square ?: square, bitmap.takeIf { followDelivered }, keepDissolve)
    } else {
        if (!dissolving && !fadingSquare && !leadRetired) SideEffect {
            leadRetired = true
            lead = null
        }
        null
    }
    val waitingForSquare by remember(portrait?.squareReveal, leadPortrait) { derivedStateOf {
        leadPortrait && (portrait?.squareReveal?.value ?: 1f) < 1f
    } }
    val holdSquareVideo = dissolving || fadingSquare || waitingForSquare
    return AutoMixArtworkPresentation(holdSquareVideo, squareStill.takeIf { fadingSquare }, squareStillAlpha, portrait)
}
