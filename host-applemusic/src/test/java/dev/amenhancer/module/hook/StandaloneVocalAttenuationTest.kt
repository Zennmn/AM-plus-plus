package dev.amenhancer.module.hook

import android.os.Bundle
import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import io.github.zennmn.lyrickt.LyricLine
import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.LyricVoice
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class StandaloneVocalAttenuationTest {
    @Test
    fun resolvesAllProfilesAndOnlySendsTheDeclaredBrowserCommand() {
        for ((version, build, method) in listOf(
            Triple("7.0.0", 1614L, "q0"),
            Triple("7.0.1", 1622L, "q0"),
            Triple("7.0.2", 1624L, "q0"),
            Triple("7.0.3", 1626L, "q0"),
            Triple("7.1.0-beta", 1629L, "p0"),
            Triple("7.1.0-beta", 1631L, "p0"),
            Triple("7.1.0", 1635L, "p0"),
        )) {
            val bridge = bridge(version, build)
            val browser = Browser()
            bridge.setEnabled(browser, true, null)
            assertEquals(listOf(method, method), browser.methods)
            assertEquals(listOf(ENABLE, ENABLE + "_LEVEL"), browser.commands.map { it.action })
            assertEquals(1, browser.commands[0].args.getInt(ARG_MODE))
            assertEquals(.1f, browser.commands[0].args.getFloat(ARG_LEVEL), 0f)
            assertEquals(.1f, browser.commands[1].args.getFloat(ARG_LEVEL), 0f)

            val remembered = bridge.setLevel(browser, .01f)
            assertEquals(.064f, browser.commands.last().args.getFloat(ARG_LEVEL), 0f)
            bridge.setEnabled(browser, false, remembered)
            assertEquals(4, browser.commands.size)
            assertEquals(ENABLE, browser.commands.last().action)
            assertEquals(0, browser.commands.last().args.getInt(ARG_MODE, -1))
            assertFalse(browser.commands.last().args.containsKey(ARG_LEVEL))
            bridge.setEnabled(browser, true, remembered)
            assertEquals(.064f, browser.commands.last().args.getFloat(ARG_LEVEL), 0f)
        }
    }

    @Test
    fun missingOrIncompatibleOptionalContractResolvesToNull() {
        assertNull(resolve(JSONObject()))
        val player = profile("7.1.0", 1635L)
        player.getJSONObject("vocalAttenuation").getJSONObject("methods").getJSONObject("sendCustomCommand")
            .put("returns", "java.lang.String")
        assertNull(resolve(player))
    }

    @Test
    fun requiresSupportedStateAndCurrentTimedLocalAudioLyrics() {
        val bridge = bridge("7.0.0", 1614L)
        val line = lyrics("Line")
        val word = lyrics("Word")
        assertEquals(PlaybackVocalAttenuation(true, .4f), bridge.state(extras(0, 1), line, false))
        assertEquals(PlaybackVocalAttenuation(false, .4f), bridge.state(extras(1, 0), word, false))
        for (unsupported in 2..4) assertNull(bridge.state(extras(unsupported, 1), line, false))
        assertNull(bridge.state(Bundle(), line, false))
        assertNull(bridge.state(extras(0, 1), lyrics("None"), false))
        assertNull(bridge.state(extras(0, 1), PlaybackLyrics.Pending, false))
        assertNull(bridge.state(extras(0, 1), word, true))
        val remote = extras(0, 1).apply { putBoolean("com.apple.android.music.IS_REMOTE_PLAYBACK", false) }
        assertNull(bridge.state(remote, word, false))
    }

    private fun extras(state: Int, mode: Int) = Bundle().apply {
        putInt(EXTRA + "STATE", state)
        putInt(EXTRA + "MODE", mode)
        putFloat(EXTRA + "LEVEL", .4f)
    }

    private fun lyrics(timing: String) = PlaybackLyrics.Available(
        LyricSong(timing = timing, lines = listOf(LyricLine(0, 1000, LyricVoice()))), 0, false, false, false,
    )

    private fun bridge(version: String, build: Long) = checkNotNull(resolve(profile(version, build)))

    private fun profile(version: String, build: Long) =
        checkNotNull(AppleMusicHostProfiles.find("com.apple.android.music", version, build))
            .document.getJSONObject("standalonePlayer").let { JSONObject(it.toString()) }

    private fun resolve(player: JSONObject): StandaloneVocalAttenuation? {
        val loader = object : ClassLoader(Browser::class.java.classLoader) {
            override fun loadClass(name: String): Class<*> = when (name) {
                "J4.B", "b0d", "s1d", "d1d" -> Browser::class.java
                "J4.o4", "J4.r4", "y3j", "b5j", "a5j" -> Command::class.java
                "ag.q", "Zf.q", "pyb", "nzb", "qyb" -> Result::class.java
                else -> super.loadClass(name)
            }
        }
        return StandaloneVocalAttenuation.resolve(loader, player, Browser::class.java)
    }

    private class Command(val action: String, val args: Bundle)
    private class Result

    private class Browser {
        val methods = mutableListOf<String>()
        val commands = mutableListOf<Command>()

        fun q0(command: Command, args: Bundle): Result = record("q0", command, args)
        fun p0(command: Command, args: Bundle): Result = record("p0", command, args)

        private fun record(method: String, command: Command, args: Bundle): Result {
            assertSame(command.args, args)
            methods += method
            commands += command
            return Result()
        }
    }

    private companion object {
        const val EXTRA = "com.apple.android.music.playback.playbackstate.PLAYBACK_STATE_EXTRA_VOCAL_ATTENUATION_"
        const val ENABLE = "com.apple.android.music.playback.action.ACTION_ENABLE_VOCAL_ATTENUATION"
        const val ARG_MODE = ENABLE + "_ARG_MODE"
        const val ARG_LEVEL = ENABLE + "_ARG_LEVEL"
    }
}
