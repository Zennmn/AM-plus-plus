package dev.amenhancer.module.hook

import android.os.Bundle
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import java.lang.reflect.Field
import java.lang.reflect.Method

/** Reads the same local player position used by the native lyrics scheduler. */
internal class AppleMusicLyricsLocalClock private constructor(
    private val routeExtras: Method,
    private val positionSupplier: Field,
    private val positionUs: Method,
) {
    fun localExtras(controller: Any): Bundle? = runCatching {
        val extras = routeExtras.invoke(controller) as? Bundle ?: return null
        extras.takeUnless { it.containsKey(REMOTE_PLAYBACK) }
    }.getOrNull()

    fun supplier(): Any? = runCatching { positionSupplier.get(null) }.getOrNull()

    fun positionMs(supplier: Any): Long? = runCatching {
        val position = positionUs.invoke(supplier) as? Long ?: return null
        position.takeIf { it >= 0L }?.div(1_000L)
    }.getOrNull()

    companion object {
        private const val SECTION = "lyricsComponentLocalClock"
        private const val REMOTE_PLAYBACK = "com.apple.android.music.IS_REMOTE_PLAYBACK"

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
