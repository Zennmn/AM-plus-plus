package dev.amenhancer.module.config

import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.font.FontImportResult
import dev.amenhancer.module.font.FontImportTransaction
import dev.amenhancer.module.lyrics.LlmLyricsConfig
import dev.amenhancer.module.model.LlmLyricsApiFormat
import dev.amenhancer.module.model.LlmLyricsThinkingEffort
import dev.amenhancer.module.model.LlmLyricsThinkingFormat
import dev.amenhancer.module.model.LyricsFontManifest
import dev.amenhancer.module.model.CustomLyricsEntry
import dev.amenhancer.module.model.CustomLyricsManifest
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.LyricsDeviceOffset
import dev.amenhancer.module.model.ModuleSettings
import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddedConfigurationSessionTest {
    @Test fun removingTheHdrComparisonPreservesTheGlowPreference() {
        val storage = InMemoryEmbeddedStorage(mapOf(
            "schema_version" to ModuleConstants.CONFIG_SCHEMA_VERSION,
            "lyrics_hdr_glow" to true,
            "lyrics_hdr_reference" to true,
        ))
        val session = EmbeddedConfigurationSession(storage)
        assertTrue(session.settings().lyricsHdrGlow)
        assertFalse(storage.values().containsKey("lyrics_hdr_reference"))
        assertTrue(session.saveSettings(session.settings()))
        assertFalse(storage.values().containsKey("lyrics_hdr_reference"))
        assertTrue(EmbeddedConfigurationSession(storage).settings().lyricsHdrGlow)
    }

    @Test fun removesBothFormerPlayerSwitchesFromAnAlreadyCurrentStore() {
        val storage = InMemoryEmbeddedStorage(mapOf(
            "schema_version" to ModuleConstants.CONFIG_SCHEMA_VERSION,
            "standalone_player_enabled" to false,
            "dual_pane_enabled" to false,
            "dual_pane_hide_status_bar_enabled" to true,
            "navigation_compensation_enabled" to true,
        ))
        val session = EmbeddedConfigurationSession(storage)
        assertFalse(storage.values().containsKey("standalone_player_enabled"))
        assertFalse(storage.values().containsKey("dual_pane_enabled"))
        assertTrue(session.settings().dualPaneHideStatusBarEnabled)
        assertFalse(storage.values().containsKey("navigation_compensation_enabled"))
        assertTrue(session.saveSettings(session.settings()))
        assertFalse(storage.values().containsKey("standalone_player_enabled"))
        assertFalse(storage.values().containsKey("dual_pane_enabled"))
    }

    @Test
    fun `ordinary draft cannot undo menu edits and deleting a device preserves other offsets`() {
        val session = EmbeddedConfigurationSession(InMemoryEmbeddedStorage())
        val draft = session.settings()
        val speaker = LyricsDeviceOffset("Speaker", 0)
        assertTrue(session.saveGlobalLyricsOffset(200))
        assertTrue(session.saveDeviceLyricsOffset("builtin", speaker))
        assertTrue(session.saveDeviceLyricsOffset("usb:name:dac", LyricsDeviceOffset("DAC", -100)))
        assertTrue(session.saveSettings(draft.copy(futureBlurEnabled = false)))
        assertEquals(2, session.settings().deviceLyricsOffsets.size)
        assertTrue(session.saveDeviceLyricsOffset("usb:name:dac", null))
        assertEquals(mapOf("builtin" to speaker), session.settings().deviceLyricsOffsets)
        assertEquals(200, session.settings().globalLyricsOffsetMs)
    }

    @Test
    fun `legacy LLM configuration persists thinking type with the current schema`() {
        val storage = InMemoryEmbeddedStorage(
            initialValues = mapOf(
                "schema_version" to 19,
                "llm_lyrics_base_url" to "https://example.test/v1",
                "llm_lyrics_model" to "reasoning-model",
                "llm_lyrics_enabled" to false,
                "llm_lyrics_thinking_enabled" to false,
            ),
        )

        val session = EmbeddedConfigurationSession(storage)

        assertEquals("thinking_type", storage.values()["llm_lyrics_thinking_format"])
        assertEquals(ModuleConstants.CONFIG_SCHEMA_VERSION, storage.values()["schema_version"])
        assertEquals(
            dev.amenhancer.module.model.LlmLyricsThinkingFormat.THINKING_TYPE,
            session.settings().llmLyricsThinkingFormat,
        )
    }

    @Test
    fun `switching API formats preserves each protocol's thinking settings`() {
        val storage = InMemoryEmbeddedStorage(
            initialValues = mapOf(
                "schema_version" to ModuleConstants.CONFIG_SCHEMA_VERSION,
                "llm_lyrics_base_url" to "https://example.test/v1",
                "llm_lyrics_model" to "lyrics-model",
                "llm_lyrics_thinking_format" to "thinking_type",
                "llm_lyrics_thinking_enabled" to true,
                "llm_lyrics_thinking_effort" to "max",
            ),
        )
        val session = EmbeddedConfigurationSession(storage)
        val initial = session.settings()
        val openAi = LlmLyricsConfig.fromSettings(initial)
        assertEquals(LlmLyricsApiFormat.OPENAI_COMPATIBLE, openAi.apiFormat)
        assertTrue(openAi.effectiveThinkingEnabled)
        assertEquals(LlmLyricsThinkingEffort.MAX, openAi.effectiveThinkingEffort)

        assertTrue(session.saveSettings(initial.copy(
            llmLyricsApiFormat = LlmLyricsApiFormat.GEMINI,
            llmLyricsGeminiThinkingEffort = LlmLyricsThinkingEffort.XHIGH,
        )))
        val reopened = EmbeddedConfigurationSession(storage)
        val geminiSettings = reopened.settings()
        val gemini = LlmLyricsConfig.fromSettings(geminiSettings)
        assertEquals(LlmLyricsApiFormat.GEMINI, gemini.apiFormat)
        assertFalse(gemini.effectiveThinkingEnabled)
        assertEquals(LlmLyricsThinkingEffort.XHIGH, gemini.effectiveThinkingEffort)
        assertEquals(gemini, LlmLyricsConfig.fromSettings(geminiSettings.copy(
            llmLyricsThinkingFormat = LlmLyricsThinkingFormat.NONE,
        )))

        assertTrue(reopened.saveSettings(geminiSettings.copy(llmLyricsApiFormat = LlmLyricsApiFormat.OPENAI_COMPATIBLE)))
        val switchedBack = EmbeddedConfigurationSession(storage).settings()
        assertEquals(openAi, LlmLyricsConfig.fromSettings(switchedBack))
        assertEquals(LlmLyricsThinkingEffort.XHIGH, switchedBack.llmLyricsGeminiThinkingEffort)
    }

    @Test
    fun `legacy title correction mode is published before obsolete key cleanup`() {
        listOf(
            "zh-CN" to TitleCorrectionMode.MAINLAND_CHINA,
            "ja-JP" to TitleCorrectionMode.JAPAN,
        ).forEach { (legacyLanguage, expectedMode) ->
            val storage = InMemoryEmbeddedStorage(
                initialValues = mapOf(
                    "schema_version" to 11,
                    "title_correction_enabled" to true,
                    "title_correction_target_language" to legacyLanguage,
                ),
            )

            val session = EmbeddedConfigurationSession(storage)

            assertEquals(expectedMode, session.settings().titleCorrectionMode)
            assertEquals(expectedMode.storageValue, storage.values()["title_correction_mode"])
            assertEquals(
                ModuleConstants.CONFIG_SCHEMA_VERSION,
                storage.values()["schema_version"],
            )
            assertFalse(storage.values().containsKey("title_correction_target_language"))
        }
    }

    @Test
    fun `legacy title correction key remains when new mode cannot be published`() {
        val storage = InMemoryEmbeddedStorage(
            initialValues = mapOf(
                "schema_version" to 11,
                "title_correction_enabled" to true,
                "title_correction_target_language" to "ja-JP",
            ),
            failWrites = true,
        )

        val session = EmbeddedConfigurationSession(storage)

        assertEquals(TitleCorrectionMode.JAPAN, session.settings().titleCorrectionMode)
        assertTrue(storage.values().containsKey("title_correction_target_language"))
        assertFalse(storage.values().containsKey("title_correction_mode"))
    }

    @Test
    fun `ordinary settings round trip preserves file-backed metadata`() {
        val font = LyricsFontManifest(
            enabled = true,
            fileId = "font_existing",
            displayName = "Existing.ttf",
            sizeBytes = 4L,
            sha256 = SHA256,
        )
        val pointer = CustomLyricsIndexPointer(
            fileId = "index_existing",
            generation = 7L,
            sha256 = SHA256,
            sizeBytes = 128L,
        )
        val storage = InMemoryEmbeddedStorage(
            initialValues = buildMap {
                putAll(ModuleSettingsSchema.encodeOrdinarySettings(ModuleSettings()))
                putAll(ModuleSettingsSchema.encodeFontManifest(font))
                putAll(ModuleSettingsSchema.encodeIndexPointer(pointer))
            },
        )
        val session = EmbeddedConfigurationSession(storage)

        assertTrue(session.saveSettings(session.settings().copy(
            dualPaneHideStatusBarEnabled = true,
            forceCellularDataEntryEnabled = true,
        )))
        val target = TargetConfigClient(session)

        assertTrue(target.settings().dualPaneHideStatusBarEnabled)
        assertTrue(target.settings().forceCellularDataEntryEnabled)
        assertEquals(font, target.settings().fontManifest)
        assertEquals(pointer, ModuleSettingsSchema.decodeIndexPointer(storage.values()))
    }

    @Test
    fun `font transaction publishes a file readable by target features`() {
        val storage = InMemoryEmbeddedStorage()
        val session = EmbeddedConfigurationSession(storage)
        val bytes = byteArrayOf(0, 1, 0, 0, 1, 2, 3)
        val result = FontImportTransaction(
            fileIdFactory = { "font_embedded" },
            writeRemoteFile = session::writeFile,
            publishManifest = session::saveFontManifest,
            deleteRemoteFile = { session.deleteFile(it) },
            validateTypeface = { true },
        ).import("Embedded.ttf", bytes)

        assertTrue(result is FontImportResult.Imported)
        val imported = result as FontImportResult.Imported
        val target = TargetConfigClient(session)
        assertEquals(imported.manifest, target.settings().fontManifest)
        assertArrayEquals(bytes, target.openFile(imported.manifest.fileId)?.readBytes())
    }

    @Test
    fun `custom lyrics index commit is readable through the target client`() {
        val storage = InMemoryEmbeddedStorage()
        val session = EmbeddedConfigurationSession(
            storage = storage,
            newIndexFileId = { "index_embedded" },
        )
        val manifest = CustomLyricsManifest(
            listOf(
                CustomLyricsEntry(
                    appleMusicId = 42L,
                    displayName = "Embedded song",
                    fileId = "lyrics_embedded",
                    sizeBytes = 7L,
                    sha256 = SHA256,
                    source = CustomLyricsSources.MANUAL,
                ),
            ),
        )

        val result = session.commitCustomLyrics(manifest)

        assertTrue(result is CustomLyricsIndexCommitResult.Committed)
        assertEquals(
            listOf(42L),
            TargetConfigClient(session).customLyricsManifest().entries.map { it.appleMusicId },
        )
    }

    @Test
    fun `read-only session preserves reads but rejects every mutation`() {
        val storage = InMemoryEmbeddedStorage(
            initialValues = ModuleSettingsSchema.encodeOrdinarySettings(ModuleSettings()),
        )
        val session = EmbeddedConfigurationSession(storage = storage, writable = false)
        val before = storage.values()

        assertFalse(session.settings().dualPaneHideStatusBarEnabled)
        assertFalse(session.saveSettings(session.settings().copy(dualPaneHideStatusBarEnabled = true)))
        assertFalse(session.saveFontManifest(LyricsFontManifest.disabled()))
        assertFalse(session.writeFile("lyrics_read_only", byteArrayOf(1)))
        assertFalse(session.deleteFile("lyrics_read_only"))
        assertTrue(
            session.commitCustomLyrics(CustomLyricsManifest.empty()) is
                CustomLyricsIndexCommitResult.Failed,
        )
        assertEquals(before, storage.values())
        assertTrue(storage.openFile("lyrics_read_only") == null)
    }

    private class InMemoryEmbeddedStorage(
        initialValues: Map<String, Any> = emptyMap(),
        private val failWrites: Boolean = false,
    ) : EmbeddedConfigurationStorage {
        private val storedValues = initialValues.toMutableMap()
        private val files = mutableMapOf<String, ByteArray>()

        override fun values(): Map<String, *> = storedValues.toMap()

        override fun writeValues(values: Map<String, Any>, synchronous: Boolean): Boolean {
            if (failWrites) return false
            storedValues.putAll(values)
            return true
        }

        override fun removeValues(keys: Set<String>, synchronous: Boolean): Boolean {
            keys.forEach(storedValues::remove)
            return true
        }

        override fun openFile(name: String): InputStream? =
            files[name]?.let(::ByteArrayInputStream)

        override fun writeFile(name: String, bytes: ByteArray): Boolean {
            files[name] = bytes.copyOf()
            return true
        }

        override fun deleteFile(name: String): Boolean = files.remove(name) != null
    }

    private companion object {
        const val SHA256 = "0cba697d61a21fb62408b2411aa2152d1bc24cc2414d2bd162f70e04d20c5e53"
    }
}
