package dev.amenhancer.module.hook

import android.os.Bundle
import org.json.JSONObject
import java.lang.reflect.Modifier

internal class StandaloneVocalAttenuation private constructor(loader: ClassLoader, names: JSONObject, browserType: Class<*>) {
    private val members = FragmentProfileMembers(loader, names, "standalonePlayer.vocalAttenuation",
        FragmentMemberRequirements(methods = setOf("sendCustomCommand"), constructors = setOf("customCommand")))
    private val command = members.constructor("customCommand")
    private val send = members.method("sendCustomCommand")

    init {
        check(send.declaringClass.isAssignableFrom(browserType) && !Modifier.isStatic(send.modifiers) &&
            send.parameterTypes.contentEquals(arrayOf(command.declaringClass, Bundle::class.java)) &&
            command.parameterTypes.contentEquals(arrayOf(String::class.java, Bundle::class.java))) {
            "Incompatible standalonePlayer.vocalAttenuation command descriptors"
        }
    }

    fun state(extras: Bundle?, lyrics: PlaybackLyrics, isVideo: Boolean): PlaybackVocalAttenuation? {
        if (extras == null || isVideo || !AppleMusicLyricsLocalClock.isLocalRoute(extras) ||
            extras.getInt(STATE, -1) !in 0..1) return null
        val song = (lyrics as? PlaybackLyrics.Available)?.song ?: return null
        if (song.lines.isEmpty() || song.timing != "Line" && song.timing != "Word") return null
        return PlaybackVocalAttenuation(
            enabled = extras.getInt(MODE) == 1,
            level = extras.getFloat(LEVEL, 1f).takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 1f,
        )
    }

    fun setEnabled(browser: Any, enabled: Boolean, rememberedLevel: Float?) {
        val level = (rememberedLevel ?: PlaybackVocalAttenuation.DEFAULT_LEVEL)
            .coerceIn(PlaybackVocalAttenuation.MIN_LEVEL, 1f)
        dispatch(browser, ENABLE, Bundle().apply {
            putInt(ARG_MODE, if (enabled) 1 else 0)
            if (enabled) putFloat(ARG_LEVEL, level)
        })
        // The host's mode handler reads only ARG_MODE.
        if (enabled) setLevel(browser, level)
    }

    fun setLevel(browser: Any, level: Float): Float {
        val bounded = level.coerceIn(PlaybackVocalAttenuation.MIN_LEVEL, 1f)
        dispatch(browser, SET_LEVEL, Bundle().apply { putFloat(ARG_LEVEL, bounded) })
        return bounded
    }

    private fun dispatch(browser: Any, action: String, args: Bundle) {
        send.invoke(browser, command.newInstance(action, args), args)
    }

    companion object {
        fun resolve(loader: ClassLoader, player: JSONObject, browserType: Class<*>): StandaloneVocalAttenuation? =
            runCatching { StandaloneVocalAttenuation(loader, player.getJSONObject("vocalAttenuation"), browserType) }
                .onFailure { ModernXposedRuntime.log("Standalone Sing contract unavailable", it) }.getOrNull()

        private const val EXTRA = "com.apple.android.music.playback.playbackstate.PLAYBACK_STATE_EXTRA_VOCAL_ATTENUATION_"
        private const val MODE = EXTRA + "MODE"
        private const val STATE = EXTRA + "STATE"
        private const val LEVEL = EXTRA + "LEVEL"
        private const val ENABLE = "com.apple.android.music.playback.action.ACTION_ENABLE_VOCAL_ATTENUATION"
        private const val SET_LEVEL = ENABLE + "_LEVEL"
        private const val ARG_MODE = ENABLE + "_ARG_MODE"
        private const val ARG_LEVEL = ENABLE + "_ARG_LEVEL"
    }
}
