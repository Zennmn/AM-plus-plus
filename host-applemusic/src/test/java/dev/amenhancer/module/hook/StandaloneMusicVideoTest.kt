package dev.amenhancer.module.hook

import android.graphics.SurfaceTexture
import android.view.Surface
import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import dev.amenhancer.module.hook.MusicVideoSurface.Owner
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class StandaloneMusicVideoTest {
    @Test fun allCompletePlayerProfilesDeclareTheVerifiedMusicVideoMembersAndLaunchParameters() {
        val profiles = AppleMusicHostProfiles.all.filter { it.document.optJSONObject("standalonePlayer")?.has("musicVideo") == true }
        assertEquals(setOf(
            "apple-music-7.0.0-1614",
            "apple-music-7.0.1-1622",
            "apple-music-7.0.2-1624",
            "apple-music-7.0.3-1626",
            "apple-music-7.1.0-beta-1629",
            "apple-music-7.1.0-beta-1631",
            "apple-music-7.1.0-1635",
        ), profiles.map { it.document.getString("id") }.toSet())
        val music = "com.apple.android.music"
        val controller = "$music.playback.controller.LocalMediaPlayerController"
        val fullScreen = "$music.player2.FullScreenVideoActivity"
        for (profile in profiles) {
            val video = profile.document.getJSONObject("standalonePlayer").getJSONObject("musicVideo")
            val methods = video.getJSONObject("methods")
            assertEquals(StandaloneMusicVideo.inventory.methods, methods.keys().asSequence().toSet())
            assertEquals(fullScreen, video.getString("fullScreenActivity"))
            assertEquals(0x7f01000c, video.getInt("enterAnimation"))
            assertEquals(0x7f01000d, video.getInt("exitAnimation"))
            assertEquals(0x7f0a0406, video.getInt("requestCode"))
            val fields = video.getJSONObject("fields")
            assertEquals(StandaloneMusicVideo.inventory.fields, fields.keys().asSequence().toSet())
            val handler = fields.getJSONObject("controllerHandler")
            assertEquals(controller, handler.getString("owner"))
            assertEquals("controllerHandler", handler.getString("name"))
            assertEquals("android.os.Handler", handler.getString("type"))
            assertFalse(handler.getBoolean("static"))
            fun method(role: String, owner: String, name: String, result: String, vararg params: String) {
                val member = methods.getJSONObject(role)
                assertEquals(role, owner, member.getString("owner"))
                assertEquals(role, name, member.getString("name"))
                assertEquals(role, result, member.getString("returns"))
                assertFalse(role, member.getBoolean("static"))
                val parameters = member.getJSONArray("parameters")
                assertEquals(role, params.toList(), (0 until parameters.length()).map(parameters::getString))
            }
            method("setVideoOutputSurface", controller, "setVideoOutputSurface", "void", "android.view.Surface")
            method("getVideoWidth", controller, "getVideoWidth", "int")
            method("getVideoHeight", controller, "getVideoHeight", "int")
            method("getVideoPixelAspectRatio", controller, "getVideoPixelAspectRatio", "float")
            method("getVideoDisplay", "$music.player.NowPlayingContentView", "getVideoDisplay", "android.view.TextureView")
            method("fullScreenStop", fullScreen, "onStop", "void")
        }
    }

    @Test fun videoDimensionsIncludePixelAspectAndIgnoreUnreportedSizes() {
        assertEquals(16f / 9f, videoDisplayAspectRatio(720, 576, 64f / 45f)!!, .0001f)
        assertEquals(9f / 16f, videoDisplayAspectRatio(1080, 1920, 0f)!!, .0001f)
        assertNull(videoDisplayAspectRatio(1920, 0, 1f))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class MusicVideoSurfaceTest {
    private fun surfaceOwner(
        write: (Any, Surface?) -> Unit,
        afterClear: (() -> Unit) -> Unit = { it() },
        onFailure: (String, Throwable) -> Unit = { operation, error -> throw AssertionError(operation, error) },
    ) = MusicVideoSurface(write, { controller, surface, then ->
        write(controller, null)
        afterClear {
            surface.release()
            then?.invoke()
        }
    }, onFailure)

    @Test fun returningFromFullScreenRebindsBeforeAllowingAnyLateNativeClear() {
        val controller = Any()
        val texture = SurfaceTexture(1)
        val events = mutableListOf<Pair<Owner, String>>()
        val targets = mutableListOf<Surface?>()
        val acknowledgments = ArrayDeque<() -> Unit>()
        lateinit var video: MusicVideoSurface
        video = surfaceOwner({ target, surface ->
            assertSame(controller, target)
            assertFalse("Marked writes must pass the setter hook", video.blocksWrite(target))
            targets += surface
            events += video.owner to if (surface == null) "clear" else "attach"
        }, afterClear = acknowledgments::addLast)
        try {
            video.controllerChanged(controller)
            video.textureChanged(texture, available = true)
            assertFalse(video.blocksWrite(controller))
            assertTrue(events.isEmpty())

            video.showCard()
            assertTrue(video.blocksWrite(controller))
            assertFalse(video.blocksWrite(Any()))
            video.showFullScreen {
                assertFalse(video.blocksWrite(controller))
                events += video.owner to "launch"
            }
            assertEquals(Owner.FullScreen, video.owner)
            assertTrue(video.launchPending)
            assertEquals(Owner.FullScreen to "clear", events.last())
            acknowledgments.removeFirst()()
            assertFalse(video.launchPending)
            assertEquals(Owner.FullScreen to "launch", events.last())
            video.showCard()
            assertTrue("A late surfaceDestroyed(null) is ignored", video.blocksWrite(controller))
            assertNotSame(targets.first(), targets.last())
            assertEquals(listOf(
                Owner.StandaloneCard to "attach",
                Owner.FullScreen to "clear",
                Owner.FullScreen to "launch",
                Owner.StandaloneCard to "attach",
            ), events)

            video.showMini()
            assertEquals(Owner.StandaloneCard to "clear", events.last())
            assertEquals(Owner.NativeMini, video.owner)
            assertFalse(video.blocksWrite(controller))
            video.textureChanged(texture, available = false)
            assertEquals(5, events.size)
        } finally {
            video.showMini()
            while (acknowledgments.isNotEmpty()) acknowledgments.removeFirst()()
            texture.release()
        }
    }

    @Test fun aFullscreenStopDoesNotClearNativeOutputAndNewTextureCanRestoreTheCard() {
        val controller = Any()
        val old = SurfaceTexture(1)
        val next = SurfaceTexture(2)
        val output = mutableListOf<Surface?>()
        val video = surfaceOwner({ _, surface -> output += surface })
        try {
            video.controllerChanged(controller)
            video.textureChanged(old, true)
            video.showCard()
            video.showFullScreen {}
            video.textureChanged(old, false)
            video.showMini()
            assertEquals(2, output.size)
            assertNull(output.last())

            video.showCard()
            assertTrue(video.blocksWrite(controller))
            assertEquals(2, output.size)
            video.textureChanged(next, true)
            video.textureChanged(old, false)
            assertNotNull(output.last())
            assertEquals(3, output.size)

            video.controllerChanged(null)
            video.showMini()
            assertNull(output.last())
            assertEquals(4, output.size)
            assertFalse(video.blocksWrite(controller))
        } finally {
            video.showMini()
            old.release()
            next.release()
        }
    }

    @Test fun launchFailureRestoresTheCardWithoutLeavingTheNativeSetterOpen() {
        val controller = Any()
        val texture = SurfaceTexture(1)
        val failures = mutableListOf<String>()
        val values = mutableListOf<Surface?>()
        val video = surfaceOwner({ _, surface -> values += surface }, onFailure = { operation, _ -> failures += operation })
        try {
            video.controllerChanged(controller)
            video.textureChanged(texture, true)
            video.showCard()
            video.showFullScreen { throw IllegalStateException("Activity unavailable") }
            assertEquals(listOf("launch full screen"), failures)
            assertEquals(Owner.StandaloneCard, video.owner)
            assertTrue(video.blocksWrite(controller))
            assertNull(values[1])
            assertNotNull(values[2])
        } finally {
            video.showMini()
            texture.release()
        }
    }

    @Test fun returningToMiniCancelsAFullScreenLaunchWhileTheControllerIsDetaching() {
        val controller = Any()
        val texture = SurfaceTexture(1)
        val acknowledgments = ArrayDeque<() -> Unit>()
        val video = surfaceOwner({ _, _ -> }, afterClear = acknowledgments::addLast)
        try {
            video.controllerChanged(controller)
            video.textureChanged(texture, true)
            video.showCard()
            video.showFullScreen { error("A stopped session must not start an Activity") }
            assertTrue(video.launchPending)
            video.showMini()
            acknowledgments.removeFirst()()
            assertEquals(Owner.NativeMini, video.owner)
            assertFalse(video.launchPending)
            assertFalse(video.blocksWrite(controller))
        } finally {
            video.showMini()
            texture.release()
        }
    }
}
