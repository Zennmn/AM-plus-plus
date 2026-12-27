package dev.amenhancer.module.hook

import android.os.Bundle
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import java.lang.reflect.Field
import java.lang.reflect.Method
import kotlin.math.abs

/** Reads the same local player position used by the native lyrics scheduler. */
internal class AppleMusicLyricsLocalClock private constructor(
    private val routeExtras: Method,
    private val positionSupplier: Field,
    private val positionUs: Method,
) {
    fun localExtras(controller: Any): Bundle? = runCatching {
        val extras = routeExtras.invoke(controller) as? Bundle ?: return null
        extras.takeIf(::isLocalRoute)
    }.getOrNull()

    fun supplier(): Any? = runCatching { positionSupplier.get(null) }.getOrNull()

    fun positionMs(supplier: Any): Long? = runCatching {
        val position = positionUs.invoke(supplier) as? Long ?: return null
        position.takeIf { it >= 0L }?.div(1_000L)
    }.getOrNull()

    companion object {
        private const val SECTION = "lyricsComponentLocalClock"
        private const val REMOTE_PLAYBACK = "com.apple.android.music.IS_REMOTE_PLAYBACK"
        const val MAX_LOCAL_CLOCK_SKEW_MS = 500L

        fun isLocalRoute(extras: Bundle?): Boolean = extras != null && !extras.containsKey(REMOTE_PLAYBACK)

        fun resolve(profile: AppleMusicHostProfile, loader: ClassLoader): AppleMusicLyricsLocalClock? {
            val contract = profile.document.optJSONObject(SECTION) ?: return null
            return runCatching {
                check(contract.getInt("contractVersion") == 1)
                val members = FragmentProfileMembers(
                    loader, contract, SECTION,
                    FragmentMemberRequirements(
                        methods = setOf("routeExtras", "positionUs"),
                        fields = setOf("positionSupplier"),
                    ),
                )
                val supplier = members.field("positionSupplier")
                val position = members.method("positionUs")
                check(position.declaringClass.isAssignableFrom(supplier.type))
                AppleMusicLyricsLocalClock(members.method("routeExtras"), supplier, position)
            }.onFailure { ModernXposedRuntime.log("Native lyric clock unavailable; using the player controller", it) }
                .getOrNull()
        }
    }
}

/** A process-wide supplier can only be used after this playback session has verified its position. */
internal class StandaloneLyricsClock(
    private val clock: AppleMusicLyricsLocalClock,
    private val handoffPositionMs: (Long) -> Long? = { null },
) {
    private class Verified(val browser: Any, val queueId: Long, val supplier: Any)
    @Volatile private var verified: Verified? = null
    private var handedOffLead: Long? = null
    private var seek: PendingLyricSeek? = null
    private var resumeExactAtMs = 0L

    fun reset() {
        invalidateSupplier()
        seek = null
        resumeExactAtMs = 0L
    }

    fun invalidateSupplier() { verified = null }

    // getCurrentPositionExact reaches AudioTrack.getPlayState(), which shares the lock
    // held across native_start/native_pause. Keep UI frames on the browser clock meanwhile.
    fun playbackChanging(now: Long) {
        invalidateSupplier()
        resumeExactAtMs = now + PlaybackConfirmDelayMs
    }

    fun handoff(leadId: Long?): Boolean {
        if (handedOffLead == leadId) return false
        handedOffLead = leadId
        if (leadId != null && verified?.queueId == leadId) invalidateSupplier()
        return true
    }

    fun seekTo(targetMs: Long, originMs: Long?, now: Long) {
        verified = null
        seek = originMs?.let { PendingLyricSeek(targetMs, it, now) }
    }

    fun sync(browser: Any, queueId: Long, extras: Bundle?, now: Long, browserPosition: () -> Long?) {
        if (now < resumeExactAtMs || queueId == handedOffLead || !AppleMusicLyricsLocalClock.isLocalRoute(extras)) {
            invalidateSupplier()
            return
        }
        val supplier = clock.supplier()
        val current = verified
        if (current != null && current.browser === browser && current.queueId == queueId &&
            current.supplier === supplier) return
        verified = null
        if (supplier == null) return
        val reference = browserPosition() ?: return
        val position = LyricsJankProbe.measure("clock-verify") { clock.positionMs(supplier) } ?: return
        if (abs(position - reference) > AppleMusicLyricsLocalClock.MAX_LOCAL_CLOCK_SKEW_MS) {
            val follow = handoffPositionMs(queueId) ?: return
            if (abs(position - follow) > AppleMusicLyricsLocalClock.MAX_LOCAL_CLOCK_SKEW_MS) return
        }
        val pending = seek
        if (pending != null && !pending.expired(now)) {
            fun landed(value: Long) = pending.landed(value, false, value == pending.targetMs, now)
            if (!landed(reference) || !landed(position)) return
        }
        seek = null
        verified = Verified(browser, queueId, supplier)
    }

    // Refresh and host events run on the browser looper. Frames only sample the verified source.
    fun observeBrowser(browser: Any?) {
        val current = verified ?: return
        if (current.browser !== browser) invalidateSupplier()
    }

    fun validate(matchesTrack: (Any, Long) -> Boolean) {
        val current = verified ?: return
        if (!matchesTrack(current.browser, current.queueId) || clock.localExtras(current.browser) == null ||
            clock.supplier() !== current.supplier) invalidateSupplier()
    }

    fun positionMs(): Long? {
        val current = verified ?: return null
        val position = clock.positionMs(current.supplier)
        // A metadata publication can invalidate the supplier from the service thread.
        if (verified !== current) return null
        if (position == null) invalidateSupplier()
        return position
    }
}
