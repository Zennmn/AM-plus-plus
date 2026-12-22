package dev.amenhancer.host.applemusic
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import dev.amenhancer.module.hook.FragmentChromeFactory
import dev.amenhancer.module.hook.TargetBuild
class HostProfileEligibilityTest {
    private enum class Form { PhoneStacked, TabletDualPane }
    private fun supports(sdk: Int, code: Long, name: String, tablet: Boolean) =
        !tablet && sdk >= 33 && AppleMusicHostProfiles.supportsGlass(code,name)
    private fun supports(sdk: Int, code: Long, name: String, form: Form) =
        sdk >= 33 && AppleMusicHostProfiles.supportsGlass(code,name)
    @Test fun originalEligibilityMatrixIsPreserved() {
        assertTrue(supports(33, 1586, "6.5.2", false))
        assertTrue(supports(36, 1599, "6.5.3", false))
        assertFalse(supports(32, 1586, "6.5.2", false))
        assertFalse(supports(32, 1599, "6.5.3", false))
        assertFalse(supports(36, 1583, "6.5.1", false))
        assertFalse(supports(36, 1586, "6.5.2", true))
        assertFalse(supports(36, 1599, "6.5.3", true))
        assertFalse(supports(36, 1587, "6.5.2", false))
        assertFalse(supports(36, 1600, "6.5.3", false))
        assertFalse(supports(36, 1599, "6.5.4", false))
        assertTrue(supports(33, 1586, "6.5.2", Form.PhoneStacked))
        assertTrue(supports(33, 1586, "6.5.2", Form.TabletDualPane))
        assertTrue(supports(36, 1599, "6.5.3", Form.TabletDualPane))
        assertFalse(supports(32, 1586, "6.5.2", Form.TabletDualPane))
        assertFalse(supports(32, 1599, "6.5.3", Form.PhoneStacked))
        assertFalse(supports(36, 1583, "6.5.1", Form.PhoneStacked))
        assertFalse(supports(36, 1587, "6.5.2", Form.TabletDualPane))
        assertFalse(supports(36, 1599, "6.5.4", Form.TabletDualPane))
        assertTrue(supports(33, 1586, "6.5.2", false))
        assertTrue(supports(36, 1599, "6.5.3", false))
        assertFalse(supports(33, 1586, "6.5.2", true))
        assertFalse(supports(36, 1599, "6.5.3", true))
        assertFalse(supports(32, 1586, "6.5.2", false))
        assertFalse(supports(36, 1587, "6.5.2", false))
    }
    @Test fun referenceAndUnverifiedTuplesAreNotProductionBuilds() {
        assertFalse(AppleMusicHostProfiles.isProductionBuild("com.apple.android.music","6.5.0",1580))
        assertTrue(AppleMusicHostProfiles.isProductionBuild("com.apple.android.music","7.0.0-beta",1606))
        assertFalse(AppleMusicHostProfiles.isProductionBuild("com.apple.android.music","7.0.0",1606))
        assertTrue(AppleMusicHostProfiles.isProductionBuild("com.apple.android.music","7.0.0-beta",1607))
        assertFalse(AppleMusicHostProfiles.isProductionBuild("com.apple.android.music","7.0.0-beta",1608))
        assertTrue(AppleMusicHostProfiles.isProductionBuild("com.apple.android.music.clone","7.0.0-beta",1606))
    }

    @Test fun standaloneIsDefaultOnlyForExactProductionProfilesWithTheContract() {
        val codes = setOf(1614L, 1622L, 1624L, 1626L, 1629L, 1631L, 1635L)
        assertEquals(codes, AppleMusicHostProfiles.all.filter { it.supportsPlayer }.map { it.versionCode }.toSet())
        for (profile in AppleMusicHostProfiles.all) {
            assertEquals(profile.versionCode in codes, FragmentChromeFactory.supportsPlayer(
                TargetBuild(profile.packageName, profile.versionName, profile.versionCode)))
            val copy = JSONObject(profile.document.toString())
            if (profile.supportsPlayer) {
                copy.remove("lyricsComponent")
                val withoutNativeLyrics = AppleMusicHostProfile(copy)
                assertTrue(withoutNativeLyrics.supportsPlayer)
                assertFalse(withoutNativeLyrics.usesLegacyLyrics)
                assertFalse(withoutNativeLyrics.supportsLyricsComponent)
                copy.put("productionEnabled", false)
                assertFalse(AppleMusicHostProfile(copy).supportsPlayer)
                copy.put("productionEnabled", true)
                copy.getJSONObject("capabilities").put("standalonePlayer", false)
                assertFalse(AppleMusicHostProfile(copy).supportsPlayer)
                copy.getJSONObject("capabilities").put("standalonePlayer", true)
                copy.remove("standalonePlayer")
                assertFalse(AppleMusicHostProfile(copy).supportsPlayer)
            } else {
                assertEquals(profile.family == "legacy-activity" || !copy.has("lyricsComponent"), profile.usesLegacyLyrics)
                assertEquals(profile.productionEnabled && !profile.usesLegacyLyrics, profile.supportsLyricsComponent)
            }
        }
        assertFalse(FragmentChromeFactory.supportsPlayer(TargetBuild("com.apple.android.music", "7.2.0", 1700)))
        assertFalse(FragmentChromeFactory.supportsPlayer(TargetBuild("com.apple.android.music", "7.2.0", 1635)))
    }

    @Test fun modernAutoMixNeedsNoNativePaneOrProgressDescriptors() {
        for (profile in AppleMusicHostProfiles.all.filter { it.supportsPlayer }) {
            val copy = JSONObject(profile.document.toString())
            copy.remove("fragmentDualPane")
            val members = checkNotNull(AppleMusicHostProfiles.autoMixMembers(AppleMusicHostProfile(copy)))
            assertTrue(members.getJSONObject("methods").has("startFade"))
            assertFalse(members.getJSONObject("methods").has("progressCreate"))
        }
    }
}
