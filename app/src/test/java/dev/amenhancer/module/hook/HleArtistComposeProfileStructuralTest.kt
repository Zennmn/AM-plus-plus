package dev.amenhancer.module.hook

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class HleArtistComposeProfileStructuralTest {
    @Test fun composeUsesOnlyTheSharedLockupAndItsRowState() {
        val relative = "host-applemusic/src/main/java/io/github/proify/lyricon/amprovider/xposed/metadata/AppleComposeLockupMetadataHooks.kt"
        val source = listOf(File(relative), File("../$relative")).first(File::isFile).readText()
        assertTrue(source.contains("""setOf("createState", "readState", "writeState", "lockup", "lockupOverride")"""))
        assertTrue(source.contains("listOf(lockup, lockupOverride)"))
        assertTrue(source.contains("lockupOverride.declaringClass.superclass == lockup.declaringClass"))
        assertTrue(source.contains("installScopedHook(row"))
        assertTrue(source.contains("!rendering.isActive"))
        assertTrue(source.contains("read.invoke(state)"))
        assertFalse(source.contains("chain.args"))
        assertTrue(source.contains("write.invoke(state, effectiveAlias(mediaId))"))
        assertTrue(source.contains("exit = rendering::exit"))
        listOf("requestForcedModelBuild", "NeverEqualPolicy", "MutableLiveData", "Snapshot.sendApplyNotifications").forEach {
            assertFalse(it, source.contains(it))
        }
    }
}
