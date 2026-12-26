package dev.amenhancer.host.applemusic
import org.junit.Assert.*
import org.junit.Test
import dev.amenhancer.module.hook.RetiredFragmentPane
import org.json.JSONObject
import dev.amenhancer.module.hook.FragmentChromeFactory
import dev.amenhancer.module.hook.TargetBuild
class HostProfileEligibilityTest {
    @Test fun acceptsOnlyTheRegisteredModernTuples() {
        val expected = setOf(
            "7.0.0" to 1614L, "7.0.1" to 1622L, "7.0.2" to 1624L, "7.0.3" to 1626L,
            "7.1.0-beta" to 1629L, "7.1.0-beta" to 1631L, "7.1.0" to 1635L,
        )
        val profiles = AppleMusicHostProfiles.all
        assertEquals(expected.size, profiles.size)
        assertEquals(expected, profiles.map { it.versionName to it.versionCode }.toSet())
        for ((version, code) in expected) {
            assertTrue(AppleMusicHostProfiles.isProductionBuild("com.apple.android.music", version, code))
            assertTrue(AppleMusicHostProfiles.supportsGlass(code, version))
            assertTrue(AppleMusicHostProfiles.supportsGlassScrollCollapse(code, version))
            assertTrue(AppleMusicHostProfiles.supportsCellular("com.apple.android.music", version, code))
        }
        val unsupported = listOf(
            "6.5.0" to 1580L, "6.5.1" to 1583L, "6.5.2" to 1586L, "6.5.3" to 1599L,
            "7.0.0-beta" to 1606L, "7.0.0-beta" to 1607L, "7.0.0-beta" to 1609L, "7.0.0-beta" to 1613L,
            "7.0.0-beta" to 1614L, "7.1.0" to 1636L,
        )
        for ((version, code) in unsupported) {
            assertFalse(AppleMusicHostProfiles.isProductionBuild("com.apple.android.music", version, code))
            assertFalse(AppleMusicHostProfiles.supportsGlass(code, version))
        }
    }

    @Test fun standaloneIsDefaultOnlyForExactProductionProfilesWithTheContract() {
        val upgradeBuilds = setOf(1614L, 1622L, 1624L, 1626L, 1629L, 1631L, 1635L)
        assertEquals(upgradeBuilds, AppleMusicHostProfiles.all.filter { it.document.has("retiredFragmentPane") }
            .map { it.versionCode }.toSet())
        for (profile in AppleMusicHostProfiles.all) {
            assertTrue(FragmentChromeFactory.supportsPlayer(
                TargetBuild(profile.packageName, profile.versionName, profile.versionCode)))
            val copy = JSONObject(profile.document.toString())
            assertFalse(copy.has("lyricsComponent"))
            assertFalse(profile.capability("playerRecovery"))
            copy.optJSONObject("retiredFragmentPane")?.let { retired ->
                val methods = setOf("createView", "childManager", "findFragment", "fragmentId", "tagAccessor", "remove")
                assertEquals(methods, retired.getJSONObject("methods").keys().asSequence().toSet())
                assertEquals(setOf("transaction"), retired.getJSONObject("constructors").keys().asSequence().toSet())
            }
            copy.put("productionEnabled", false)
            assertFalse(AppleMusicHostProfile(copy).supportsPlayer)
            copy.put("productionEnabled", true)
            copy.getJSONObject("capabilities").put("standalonePlayer", false)
            assertFalse(AppleMusicHostProfile(copy).supportsPlayer)
            copy.getJSONObject("capabilities").put("standalonePlayer", true)
            copy.remove("standalonePlayer")
            assertFalse(AppleMusicHostProfile(copy).supportsPlayer)
        }
        assertFalse(FragmentChromeFactory.supportsPlayer(TargetBuild("com.apple.android.music", "unregistered", 1700)))
        assertFalse(FragmentChromeFactory.supportsPlayer(TargetBuild("com.apple.android.music", "7.2.0", 1635)))
    }

    @Test fun modernAutoMixNeedsNoNativePaneOrProgressDescriptors() {
        for (profile in AppleMusicHostProfiles.all.filter { it.supportsPlayer }) {
            assertFalse(profile.document.has("fragmentDualPane"))
            val members = checkNotNull(AppleMusicHostProfiles.autoMixMembers(profile))
            assertTrue(members.getJSONObject("methods").has("startFade"))
            assertTrue(members.getJSONObject("methods").has("sinkHandleBuffer"))
            assertFalse(members.getJSONObject("methods").has("progressCreate"))
            assertFalse(members.has("analysisFetch"))
        }
        val stylesheet = checkNotNull(
            AppleMusicHostProfiles.readPackagedResource(dev.amautomix.automix.catalog.StyleCatalog.DEFAULT_RESOURCE_PATH)
        )
        assertTrue(dev.amautomix.automix.catalog.StyleCatalog.parse(stylesheet).size > 0)
    }

    @Test fun newStandaloneProfileSkipsRetiredPaneCleanupWithoutResolvingHostClasses() {
        val document = JSONObject(AppleMusicHostProfiles.all.first { it.supportsPlayer }.document.toString())
        document.put("versionName", "7.2.0").put("versionCode", 1700L)
        document.remove("retiredFragmentPane")
        val profile = AppleMusicHostProfile(document)
        assertTrue(profile.supportsPlayer)
        RetiredFragmentPane.install(javaClass.classLoader!!, profile)
    }
}
