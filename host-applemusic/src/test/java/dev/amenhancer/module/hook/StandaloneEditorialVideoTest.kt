package dev.amenhancer.module.hook

import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import org.junit.Assert.*
import org.junit.Test

class StandaloneEditorialVideoTest {
    @Test fun allCompletePlayerProfilesDeclareTheExactEditorialVideoContract() {
        data class Spec(
            val helper: String,
            val prefs: String,
            val network: String,
            val canLoad: String,
            val registry: String,
            val listener: String,
            val p5: String,
            val p6: String,
        )
        val music = "com.apple.android.music"
        val expected = mapOf(
            "apple-music-7.0.0-1614" to Spec("$music.player.d1", "ja.u0", "lb.b", "h", "Y7.a", "Y7.d", "pi.a", "M.b"),
            "apple-music-7.0.1-1622" to Spec("$music.player.g1", "ja.u0", "mb.b", "h", "Y7.a", "Y7.d", "oi.a", "Rb.g"),
            "apple-music-7.0.2-1624" to Spec("$music.player.g1", "ja.u0", "mb.b", "h", "Y7.a", "Y7.d", "oi.a", "Rb.g"),
            "apple-music-7.0.3-1626" to Spec("$music.player.g1", "ja.u0", "mb.b", "h", "Y7.a", "Y7.d", "oi.a", "Rb.g"),
            "apple-music-7.1.0-beta-1629" to Spec("txf", "fsf", "ox9", "i", "fi", "p89", "um8", "nwf"),
            "apple-music-7.1.0-beta-1631" to Spec("bzf", "ftf", "qy9", "i", "ci", "x99", "go8", "xm2"),
            "apple-music-7.1.0-1635" to Spec("jyf", "tsf", "sy9", "i", "ci", "x99", "ao8", "exf"),
        )
        val profiles = AppleMusicHostProfiles.all.filter { it.document.optJSONObject("standalonePlayer")?.has("editorialVideo") == true }
        assertEquals(expected.keys, profiles.map { it.document.getString("id") }.toSet())
        for (profile in profiles) {
            val spec = expected.getValue(profile.document.getString("id"))
            val helper = spec.helper
            val prefs = spec.prefs
            val network = spec.network
            val registry = spec.registry
            val listener = spec.listener
            val video = "$music.mediaapi.models.internals.EditorialVideo"
            val song = "$music.model.Song"
            val texture = "android.view.TextureView"
            val section = profile.document.getJSONObject("standalonePlayer").getJSONObject("editorialVideo")
            val methods = section.getJSONObject("methods")
            fun check(role: String, owner: String, name: String, returns: String, static: Boolean = false, vararg params: String) {
                val method = methods.getJSONObject(role)
                assertEquals(role, owner, method.getString("owner"))
                assertEquals(role, name, method.getString("name"))
                assertEquals(role, returns, method.getString("returns"))
                assertEquals(role, static, method.getBoolean("static"))
                val parameters = method.getJSONArray("parameters")
                assertEquals(role, params.toList(), (0 until parameters.length()).map(parameters::getString))
            }
            assertEquals(StandaloneEditorialVideo.inventory.methods, methods.keys().asSequence().toSet())
            check("attach", helper, "h", "void", true, "java.lang.String", texture, registry, "java.lang.String",
                "android.util.Size", spec.p5, spec.p6)
            check("detach", helper, "b", "void", true, texture)
            check("selectUrl", helper, "e", "java.lang.String", true, song, "float", "[L$video\$Flavor;")
            check("motionEnabled", prefs, "c", "boolean", true)
            check("reduceMotion", prefs, "e", "boolean", true)
            check("canLoadContent", network, spec.canLoad, "boolean", false, "android.content.Context")
            check("registry", "$music.player.viewmodel.PlayerCoverArtViewModel", "getMotionMgrRegistry", registry)
            check("mediaVideos", "$music.playback.model.PlayerMediaItem", "getEditorialVideos", "java.util.Map")
            assertTrue(methods.getJSONObject("mediaVideos").getBoolean("invocationOnly"))
            check("songVideos", song, "getEditorialVideos", "java.util.Map")
            check("videoUrl", video, "getVideo", "java.lang.String")
            check("previewImage", video, "getPreviewFrameImageUrl", "java.lang.String")
            check("previewColor", video, "getPreviewFrameArtworkBGColor", "java.lang.String")
            check("flavorTitle", "$video\$Flavor", "getTitle", "java.lang.String")
            val field = section.getJSONObject("fields").getJSONObject("listenerRegistry")
            assertEquals(listener, field.getString("owner"))
            assertEquals("b", field.getString("name"))
            assertEquals(registry, field.getString("type"))
            assertFalse(field.getBoolean("static"))
            val ctor = section.getJSONObject("constructors").getJSONObject("network")
            assertEquals(network, ctor.getString("owner"))
            assertEquals(0, ctor.getJSONArray("parameters").length())
        }
    }

    @Test fun lateMetadataFillsMissingFlavorOnlyForTheExactQueueEntry() {
        val direct = PlaybackEditorialArtwork(null, "https://example.test/square.mp4", 1)
        val late = PlaybackEditorialArtwork("https://example.test/tall.m3u8", "https://example.test/late.mp4", 2,
            "https://example.test/900x1200bb.jpg")
        fun readLate(): PlaybackEditorialArtwork = error("Mismatched or redundant metadata was read")
        assertEquals(direct, editorialArtworkForQueue(20, direct, 19, ::readLate))
        assertNull(editorialArtworkForQueue(20, null, null, ::readLate))
        val both = late.copy(squareUrl = direct.squareUrl)
        assertEquals(both, editorialArtworkForQueue(20, direct, 20) { late })
        assertEquals(both, editorialArtworkForQueue(20, both, 20, ::readLate))
        assertEquals(late, editorialArtworkForQueue(20, null, 20) { late })
    }

    @Test fun tallPreviewKeepsItsDimensionsAndCanArriveAfterBothVideoUrls() {
        val preview = "https://example.test/900x1200bb.jpg?ref=cover"
        assertEquals(preview, editorialPreviewUrl(" $preview "))
        assertEquals("https://example.test/1080x1440bb.jpg?ref=cover",
            editorialPreviewUrl("https://example.test/{w}x{h}{c}.{f}?ref=cover"))
        assertNull(editorialPreviewUrl(" "))
        assertNull(editorialPreviewUrl("file:///900x1200bb.jpg"))
        val ready = PlaybackEditorialArtwork("https://example.test/tall.m3u8", "https://example.test/square.mp4")
        val late = ready.copy(tallPreviewUrl = preview)
        assertEquals(late, editorialArtworkForQueue(20, ready, 20) { late })
        assertEquals(ready, editorialArtworkForQueue(20, ready, 21) { late })
        assertEquals(ready, editorialArtworkForQueue(20, ready, 20) { late.copy(tallUrl = "https://example.test/other.m3u8") })
    }

    @Test fun hostMotionSettingsAndNetworkMustAllPermitPlayback() {
        assertFalse(editorialVideoAllowed(false, false) { error("Motion is disabled") })
        assertFalse(editorialVideoAllowed(true, true) { error("Reduce Motion is enabled") })
        assertFalse(editorialVideoAllowed(true, false) { false })
        assertTrue(editorialVideoAllowed(true, false) { true })
    }

    @Test fun coverUrlsAndPreviewColorAllowOnlyUsableValues() {
        val hls = "https://example.test/cover.m3u8?variant=1"
        assertEquals(hls, editorialVideoUrl(" $hls "))
        assertEquals("https://example.test/cover.mp4", editorialVideoUrl("https://example.test/cover.mp4"))
        assertNull(editorialVideoUrl("  "))
        assertNull(editorialVideoUrl("file:///cover.mp4"))
        assertNull(editorialVideoUrl("https:///cover.m3u8"))
        assertEquals(0xff1c1a27.toInt(), editorialVideoColor("1c1a27"))
        assertEquals(0xff1c1a27.toInt(), editorialVideoColor("#ff1c1a27"))
        assertNull(editorialVideoColor("not-hex"))
    }

    @Test fun onlyTheActivePlayerRegistryMatchesByIdentity() {
        data class Registry(val key: String)
        val player = Registry("cover")
        assertTrue(ownsEditorialRegistry(player, player))
        assertFalse(ownsEditorialRegistry(player, Registry("cover")))
        assertFalse(ownsEditorialRegistry(null, player))
        assertFalse(ownsEditorialRegistry(null, null))
    }
}
