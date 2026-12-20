package dev.amenhancer.module.config

import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.model.CustomLyricsEntry
import dev.amenhancer.module.model.CustomLyricsManifest
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.LyricsFontManifest
import dev.amenhancer.module.model.ModuleSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the ordinary runtime settings write contract: an ordinary write
 * must never carry a remote-file manifest key, so a stale ModuleSettings
 * cannot overwrite a manifest committed by a file transaction afterwards.
 */
class OrdinarySettingsWritePolicyTest {
    private val committedManifest = LyricsFontManifest(
        enabled = true,
        fileId = "font_abc123",
        displayName = "Noto Sans.ttf",
        sizeBytes = 7L,
        sha256 = "0cba697d61a21fb62408b2411aa2152d1bc24cc2414d2bd162f70e04d20c5e53",
    )

    /** Captured before the import: it still holds the disabled default manifest. */
    private val staleSettings = ModuleSettings(
        dualPaneEnabled = false,
        futureBlurEnabled = false,
        fontManifest = LyricsFontManifest.disabled(),
    )

    private val fontKeys = listOf(
        "lyrics_font_enabled",
        "lyrics_font_file_id",
        "lyrics_font_display_name",
        "lyrics_font_size_bytes",
        "lyrics_font_sha256",
    )
    private val pointerKeys = listOf(
        "custom_lyrics_index_file_id",
        "custom_lyrics_index_generation",
        "custom_lyrics_index_sha256",
        "custom_lyrics_index_size_bytes",
    )
    private val indexPointer = CustomLyricsIndexPointer(
        fileId = "index_abc123",
        generation = 3L,
        sha256 = "0cba697d61a21fb62408b2411aa2152d1bc24cc2414d2bd162f70e04d20c5e53",
        sizeBytes = 4096L,
    )
    private val customLyricsManifest = CustomLyricsManifest(
        entries = listOf(
            CustomLyricsEntry(
                appleMusicId = 42L,
                displayName = "Example",
                fileId = "lyrics_abc123",
                sizeBytes = 42L,
                sha256 = "0cba697d61a21fb62408b2411aa2152d1bc24cc2414d2bd162f70e04d20c5e53",
                source = CustomLyricsSources.MANUAL,
            ),
        ),
    )

    @Test
    fun `stale ordinary settings write after a new manifest commit leaves the manifest unchanged`() {
        val currentPreferences = mutableMapOf<String, Any>().apply {
            putAll(ModuleSettingsSchema.encodeOrdinarySettings(ModuleSettings()))
            putAll(ModuleSettingsSchema.encodeFontManifest(committedManifest))
            putAll(ModuleSettingsSchema.encodeCustomLyricsManifest(customLyricsManifest))
        }

        val ordinaryWrite = ModuleSettingsSchema.encodeOrdinarySettings(staleSettings)
        val merged = currentPreferences + ordinaryWrite

        assertFalse(
            "ordinary write must not touch any font manifest key",
            ordinaryWrite.keys.any(fontKeys::contains),
        )
        val decoded = ModuleSettingsSchema.decode(merged)
        assertEquals(committedManifest, decoded.fontManifest)
        assertEquals(false, decoded.dualPaneEnabled)
        assertEquals(false, decoded.futureBlurEnabled)
        assertEquals(customLyricsManifest, decoded.customLyricsManifest)
    }

    @Test
    fun `ordinary settings encode carries exactly the runtime toggles and the current schema version`() {
        val encoded = ModuleSettingsSchema.encodeOrdinarySettings(
            ModuleSettings(
                dualPaneEnabled = false,
                disableEditorialVideoOnTablet = false,
                phoneLiquidGlassEnabled = true,
                glassAdaptiveForegroundEnabled = false,
                futureBlurEnabled = false,
                lyricBlurRadiusOffsetPx = 6,
                fontManifest = committedManifest,
            ),
        )

        assertEquals(
            mapOf(
                "dual_pane_enabled" to false,
                "dual_pane_hide_status_bar_enabled" to false,
                "disable_editorial_video_on_tablet" to false,
                "standalone_player_enabled" to false,
                "phone_liquid_glass_enabled" to true,
                "glass_adaptive_foreground_enabled" to false,
                "phone_liquid_glass_bottom_gap_dp" to 16,
                "phone_liquid_glass_diffusion_percent" to 50,
                "phone_liquid_glass_material_style" to "regular",
                "phone_liquid_glass_collapse_enabled" to true,
                "phone_liquid_glass_tablet_collapse_enabled" to false,
                "phone_liquid_glass_collapse_rebound_percent" to 35,
                "phone_liquid_glass_expand_rebound_percent" to 100,
                "phone_liquid_glass_mini_rebound_percent" to 100,
                "phone_liquid_glass_mini_sink_bounce_dp" to 4,
                "future_blur_enabled" to false,
                "lyrics_lightweight_mode" to false,
                "hide_chinese_pronunciation" to false,
                "auto_mix_enabled" to false,
                "lyrics_typography_text_size_offset_sp" to 0,
                "lyrics_typography_line_spacing_offset_dp" to 0,
                "lyrics_typography_font_weight" to 0,
                "lyrics_typography_inline_pronunciation_alignment" to "centered",
                "cjk_karaoke_animation_enabled" to true,
                "lyric_effects_optimization_enabled" to true,
                "navigation_compensation_enabled" to false,
                "force_cellular_data_entry_enabled" to false,
                "startup_page_prewarm_enabled" to true,
                "lyric_blur_radius_offset_px" to 6,
                "apple_music_dpi_override_dpi" to 0,
                "title_correction_enabled" to false,
                "title_correction_mode" to "original_hyper",
                "global_lyrics_offset_ms" to 0,
                "device_lyrics_offsets" to "{}",
                "custom_lyrics_enabled" to false,
                "automatic_lyrics_enabled" to true,
                "automatic_lyrics_source_order" to "am-lyrics,am-native,amll-ttml-db,lunabeat-ttml-hub",
                "llm_lyrics_enabled" to false,
                "llm_lyrics_transliteration_enabled" to false,
                "llm_lyrics_base_url" to "",
                "llm_lyrics_api_key" to "",
                "llm_lyrics_model" to "",
                "llm_lyrics_custom_headers" to "",
                "llm_lyrics_thinking_enabled" to false,
                "llm_lyrics_thinking_format" to "none",
                "llm_lyrics_thinking_effort" to "default",
                "schema_version" to ModuleConstants.CONFIG_SCHEMA_VERSION,
            ),
            encoded,
        )
        assertFalse(encoded.keys.any(fontKeys::contains))
        assertFalse(encoded.containsKey("custom_lyrics_manifest"))
    }

    @Test
    fun `full schema encode keeps writing the font manifest for migration and upgrade`() {
        val encoded = ModuleSettingsSchema.encode(
            ModuleSettings(fontManifest = committedManifest),
        )

        fontKeys.forEach { key -> assertTrue("full encode must keep $key", encoded.containsKey(key)) }
        assertEquals(committedManifest, ModuleSettingsSchema.decode(encoded).fontManifest)
        assertEquals(
            CustomLyricsManifest.empty(),
            ModuleSettingsSchema.decode(encoded).customLyricsManifest,
        )
    }

    @Test
    fun `stale ordinary settings write after a published index pointer leaves the pointer unchanged`() {
        val currentPreferences = mutableMapOf<String, Any>().apply {
            putAll(ModuleSettingsSchema.encodeOrdinarySettings(ModuleSettings()))
            putAll(ModuleSettingsSchema.encodeIndexPointer(indexPointer))
        }

        val ordinaryWrite = ModuleSettingsSchema.encodeOrdinarySettings(staleSettings)
        val merged = currentPreferences + ordinaryWrite

        assertFalse(
            "ordinary write must not touch any index pointer key",
            ordinaryWrite.keys.any(pointerKeys::contains),
        )
        assertFalse("ordinary write must not carry the legacy manifest key", ordinaryWrite.containsKey("custom_lyrics_manifest"))
        assertEquals(indexPointer, ModuleSettingsSchema.decodeIndexPointer(merged))
    }

    @Test
    fun `full schema encode never emits the index pointer keys`() {
        val encoded = ModuleSettingsSchema.encode(
            ModuleSettings(customLyricsManifest = customLyricsManifest),
        )

        assertFalse(encoded.keys.any(pointerKeys::contains))
        assertTrue(encoded.containsKey("custom_lyrics_manifest"))
    }
}
