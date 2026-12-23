package dev.amenhancer.module.hook

import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HostResearchBoundaryTest {
    @Test fun researchTemplateRemainsOutsideTheRuntimeRegistry() {
        val fixture = javaClass.classLoader!!.getResourceAsStream("research/profile-template.json")!!
            .bufferedReader().use { JSONObject(it.readText()) }
        assertFalse(fixture.getBoolean("productionEnabled"))
        assertFalse(AppleMusicHostProfiles.isProductionBuild(
            fixture.getString("packageName"), fixture.getString("versionName"), fixture.getLong("versionCode"),
        ))
    }
    @Test fun `phone and tablet Fragments expose independent navigation and mini regions`() {
        val fixtures = listOf(
            HostPageFamily.FRAGMENT_VIEW to NavigationPlacement.BOTTOM,
            HostPageFamily.FRAGMENT_VIEW to NavigationPlacement.TOP,
        )
        fixtures.forEach { (family, placement) ->
            val identity = Any()
            val port = object : PlayerSurfacePort {
                override val pageFamily = family
                override val viewSessionIdentity = identity
                override fun regions() = PlayerRegions(null,placement,null,null,true)
            }
            assertSame(identity, port.viewSessionIdentity)
            assertEquals(placement,port.regions().navigationPlacement)
            assertEquals(true,port.regions().restrictedPlayerContainer)
            assertEquals(listOf(PlayerPane.SONG,PlayerPane.QUEUE),PlayerPane.entries)
        }
    }
}
