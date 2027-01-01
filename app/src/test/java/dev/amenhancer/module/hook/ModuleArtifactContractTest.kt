package dev.amenhancer.module.hook

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Packaging boundaries that the compiler does not verify on its own. */
class ModuleArtifactContractTest {
    private fun projectFile(path: String): File = sequenceOf(File(path), File("../$path"))
        .firstOrNull(File::exists) ?: error("$path was not found")

    @Test
    fun `targets libxposed api 102 with embedded-only manifest and no legacy xposed imports`() {
        val manifest = projectFile("app/src/main/AndroidManifest.xml").readText()
        val properties = projectFile("app/src/main/resources/META-INF/xposed/module.prop").readText()
        val entry = projectFile("app/src/main/resources/META-INF/xposed/java_init.list").readText()
        val production = projectFile("app/src/main/java").walkTopDown()
            .filter(File::isFile)
            .joinToString("\n", transform = File::readText)

        assertFalse(manifest.contains("<activity"))
        assertFalse(manifest.contains("<activity-alias"))
        assertFalse(manifest.contains("android:exported=\"true\""))
        assertTrue(properties.contains("targetApiVersion=102"))
        assertTrue(entry.contains("dev.amenhancer.module.hook.HookEntry"))
        assertFalse(production.contains("de.robv.android.xposed"))
    }
}
