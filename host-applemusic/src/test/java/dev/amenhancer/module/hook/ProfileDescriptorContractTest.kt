package dev.amenhancer.module.hook

import org.junit.Assert.*
import org.junit.Test

class ProfileDescriptorContractTest {
    @Test fun `descriptor rejects wrong name return parameter staticness and owner`() {
        val exact = ProfileMethodContract(Methods::class.java.name, "renamed", listOf("long"), "void", false)
        assertTrue(exact.matches(Methods::class.java.getDeclaredMethod("renamed", Long::class.javaPrimitiveType)))
        assertFalse(exact.matches(Methods::class.java.getDeclaredMethod("renamed", Int::class.javaPrimitiveType)))
        assertFalse(exact.matches(Methods::class.java.getDeclaredMethod("other", Long::class.javaPrimitiveType)))
        assertFalse(exact.copy(returns="boolean").matches(Methods::class.java.getDeclaredMethod("renamed", Long::class.javaPrimitiveType)))
        assertFalse(exact.copy(isStatic=true).matches(Methods::class.java.getDeclaredMethod("renamed", Long::class.javaPrimitiveType)))
        assertFalse(exact.matches(Foreign::class.java.getDeclaredMethod("renamed", Long::class.javaPrimitiveType)))
    }

    @Test fun `field descriptor rejects foreign holder and same name with wrong type`() {
        val exact = ProfileFieldContract(Fields::class.java.name, "current", "java.lang.String")
        assertTrue(exact.matches(Fields::class.java.getDeclaredField("current")))
        assertFalse(exact.copy(type="int").matches(Fields::class.java.getDeclaredField("current")))
        assertFalse(exact.matches(ForeignFields::class.java.getDeclaredField("current")))
    }

    @Test fun releasesMatchTheirExactLyricInstallerAndCurrentItemDescriptors() {
        val profiles = dev.amenhancer.host.applemusic.AppleMusicHostProfiles
        for (profile in profiles.all) {
            val indexed = profile.document.getJSONObject("indexed")
            val install = indexed.getJSONObject("methodContracts").getJSONObject("lyrics-install-method")
            val field = indexed.getJSONObject("fieldContracts").getJSONObject("lyrics-current-item-field")
            val aliases = indexed.getJSONObject("classes")
            assertEquals(aliases.getString("LYRICS_FRAGMENT"), install.getString("owner"))
            assertEquals(aliases.getString("SONG_INFO_PTR"), install.getJSONArray("parameters").getString(0))
            assertEquals("void", install.getString("returns"))
            assertFalse(install.getBoolean("static"))
            assertEquals(aliases.getString("LYRICS_CURRENT_ITEM_FIELD"), field.getString("owner"))
        }
    }

    class Methods {
        fun renamed(value: Long) = Unit
        fun renamed(value: Int) = Unit
        fun other(value: Long) = Unit
    }
    class Foreign { fun renamed(value: Long) = Unit }
    class Fields { @JvmField var current: String? = null }
    class ForeignFields { @JvmField var current: String? = null }
}
