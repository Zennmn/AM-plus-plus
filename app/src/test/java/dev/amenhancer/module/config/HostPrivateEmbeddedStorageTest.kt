package dev.amenhancer.module.config

import android.content.SharedPreferences
import dev.amenhancer.module.settings.saveWithAutoMix
import dev.amenhancer.module.model.AutoMixAlgorithm
import dev.amenhancer.module.model.ModuleSettings
import java.lang.reflect.Proxy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HostPrivateEmbeddedStorageTest {
    @Test
    fun queueAndSettingsShareAutoMixAndOnlyNotifyAfterSuccessfulChanges() {
        val storage = HostPrivateEmbeddedStorage(preferences(mutableMapOf()), temporaryFolder.newFolder())
        val queue = EmbeddedConfigurationSession(storage)
        val settings = EmbeddedConfigurationSession(storage)
        val calls = mutableListOf<Pair<Boolean, AutoMixAlgorithm>>()
        fun change(session: EmbeddedConfigurationSession, enabled: Boolean, algorithm: AutoMixAlgorithm? = null): Boolean {
            val before = session.settings()
            val next = before.copy(autoMixEnabled = enabled, autoMixAlgorithm = algorithm ?: before.autoMixAlgorithm)
            return session.saveWithAutoMix(before, next) { value, core -> calls.add(value to core) }
        }
        assertTrue(queue.saveSettings(ModuleSettings(autoMixEnabled = false, dualPaneHideStatusBarEnabled = true)))
        assertTrue(change(queue, true))
        assertTrue(settings.settings().autoMixEnabled)
        assertTrue(settings.settings().dualPaneHideStatusBarEnabled)
        assertTrue(change(settings, true))
        assertTrue(change(settings, true, AutoMixAlgorithm.CORE26))
        assertTrue(change(queue, false))
        assertFalse(queue.settings().autoMixEnabled)
        assertTrue(settings.settings().autoMixAlgorithm == AutoMixAlgorithm.CORE26)
        assertFalse(change(EmbeddedConfigurationSession(storage, writable = false), true, AutoMixAlgorithm.CORE27))
        assertTrue(calls == listOf(true to AutoMixAlgorithm.CORE27, true to AutoMixAlgorithm.CORE26,
            false to AutoMixAlgorithm.CORE26))
    }

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `settings and files survive a new session over the same host storage`() {
        val values = mutableMapOf<String, Any>()
        val preferences = preferences(values)
        val directory = temporaryFolder.newFolder("embedded-files")
        val first = EmbeddedConfigurationSession(
            HostPrivateEmbeddedStorage(preferences, directory),
        )
        val bytes = "embedded".toByteArray()

        assertTrue(first.saveSettings(ModuleSettings(dualPaneHideStatusBarEnabled = true)))
        assertTrue(first.writeFile("lyrics_42", bytes))

        val restored = EmbeddedConfigurationSession(
            HostPrivateEmbeddedStorage(preferences, directory),
        )
        assertTrue(restored.settings().dualPaneHideStatusBarEnabled)
        assertArrayEquals(bytes, restored.openFile("lyrics_42")?.readBytes())
    }

    @Test
    fun `file names cannot escape the embedded storage directory`() {
        val storage = HostPrivateEmbeddedStorage(
            preferences(mutableMapOf()),
            temporaryFolder.newFolder("embedded-files"),
        )

        assertFalse(storage.writeFile("../outside", byteArrayOf(1)))
        assertTrue(storage.openFile("../outside") == null)
        assertFalse(storage.deleteFile("../outside"))
    }

    private fun preferences(values: MutableMap<String, Any>): SharedPreferences {
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { _, method, args ->
            when (method.name) {
                "putBoolean", "putInt", "putLong", "putString" -> {
                    values[args[0] as String] = args[1] as Any
                    editor
                }
                "commit" -> true
                "apply" -> null
                "toString" -> "host-private-editor"
                else -> editor
            }
        } as SharedPreferences.Editor
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "getAll" -> values.toMap()
                "edit" -> editor
                "contains" -> values.containsKey(args[0] as String)
                "toString" -> "host-private-preferences"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args[0]
                else -> null
            }
        } as SharedPreferences
    }
}
