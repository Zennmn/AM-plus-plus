package dev.amenhancer.module.config

import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.model.CustomLyricsManifest
import dev.amenhancer.module.model.GlassMaterialStyle
import dev.amenhancer.module.model.LlmLyricsApiFormat
import dev.amenhancer.module.model.LlmLyricsThinkingEffort
import dev.amenhancer.module.model.LlmLyricsThinkingFormat
import dev.amenhancer.module.model.LyricsDeviceOffset
import dev.amenhancer.module.model.ModuleSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ModuleSettingsSchemaTest {
    @Test fun hdrGlowIsOptInAndIndependentOfLightweightMode() {
        assertFalse(ModuleSettingsSchema.decodeOrdinarySettings(emptyMap<String, Any>()).lyricsHdrGlow)
        assertFalse(ModuleSettingsSchema.decodeOrdinarySettings(emptyMap<String, Any>()).lyricsHdrReference)
        val values = ModuleSettingsSchema.encodeOrdinarySettings(
            ModuleSettings(lyricsHdrGlow = true, lyricsHdrReference = true, lyricsLightweightMode = true))
        assertEquals(true, values["lyrics_hdr_glow"])
        val restored = ModuleSettingsSchema.decodeOrdinarySettings(values)
        assertEquals(true, restored.lyricsHdrGlow)
        assertEquals(true, restored.lyricsHdrReference)
        assertEquals(true, restored.lyricsLightweightMode)
    }

    @Test fun retiredPlayerKeysAreRemovedOnUpgradeAndIgnoredOnRead() {
        val retired = mapOf(
            "standalone_player_enabled" to false,
            "dual_pane_enabled" to false,
            "disable_editorial_video_on_tablet" to false,
            "phone_liquid_glass_tablet_collapse_enabled" to true,
            "navigation_compensation_enabled" to true,
            "cjk_karaoke_animation_enabled" to false,
            "lyric_effects_optimization_enabled" to false,
        )
        assertEquals(ModuleSettingsSchema.decodeOrdinarySettings(emptyMap<String, Any>()),
            ModuleSettingsSchema.decodeOrdinarySettings(retired))
        assertEquals(retired.keys, ModuleSettingsSchema.obsoleteKeys.intersect(retired.keys))
        val upgraded = checkNotNull(ModuleSettingsSchema.upgrade(
            storedValues = retired + ("dual_pane_hide_status_bar_enabled" to true),
            legacyValues = mapOf("dual_pane_enabled" to false),
        ))
        assertEquals(true, upgraded["dual_pane_hide_status_bar_enabled"])
        assertFalse(upgraded.keys.any { it in retired })
    }

    @Test
    fun `device zero survives ordinary settings and invalid records do not mask valid offsets`() {
        val settings = ModuleSettings(globalLyricsOffsetMs = -120,
            deviceLyricsOffsets = mapOf("builtin" to LyricsDeviceOffset("Speaker", 0)))
        val encoded = ModuleSettingsSchema.encodeOrdinarySettings(settings)
        val decoded = ModuleSettingsSchema.decodeOrdinarySettings(encoded)
        assertEquals(-120, decoded.globalLyricsOffsetMs)
        assertEquals(settings.deviceLyricsOffsets, decoded.deviceLyricsOffsets)

        fun read(raw: String) = ModuleSettingsSchema.decode(encoded + ("device_lyrics_offsets" to raw))
        assertEquals(emptyMap<String, LyricsDeviceOffset>(), read("{").deviceLyricsOffsets)
        val partial = read("""{"builtin":{"name":"Speaker","offsetMs":0},
            "bad":{"name":"Dock","offsetMs":2147483648},"missing":{"name":"USB"}}""")
        assertEquals(settings.deviceLyricsOffsets, partial.deviceLyricsOffsets)
    }

    @Test
    fun `hiding Chinese pronunciation defaults off and is recognized as an ordinary setting`() {
        val key = "hide_chinese_pronunciation"
        assertFalse(ModuleSettings().hideChinesePronunciation)
        assertFalse(ModuleSettingsSchema.decode(emptyMap<String, Any>()).hideChinesePronunciation)
        for (hide in listOf(false, true)) {
            val values = ModuleSettingsSchema.encodeOrdinarySettings(ModuleSettings(hideChinesePronunciation = hide))
            assertEquals(hide, values[key])
            assertEquals(hide, ModuleSettingsSchema.decodeOrdinarySettings(values).hideChinesePronunciation)
        }
        val upgraded = ModuleSettingsSchema.upgrade(mapOf(key to true), mapOf(key to false))
        assertEquals(true, upgraded?.get(key))
    }

    @Test
    fun trimmingArtworkBlackBarsIsOptInAndRoundTrips() {
        assertFalse(ModuleSettings().trimArtworkBlackBarsEnabled)
        assertFalse(ModuleSettingsSchema.decodeOrdinarySettings(emptyMap<String, Any>()).trimArtworkBlackBarsEnabled)
        for (enabled in listOf(false, true)) {
            val values = ModuleSettingsSchema.encodeOrdinarySettings(ModuleSettings(trimArtworkBlackBarsEnabled = enabled))
            assertEquals(enabled, values["trim_artwork_black_bars_enabled"])
            assertEquals(enabled, ModuleSettingsSchema.decodeOrdinarySettings(values).trimArtworkBlackBarsEnabled)
        }
    }

    @Test
    fun immersiveLandscapeArtworkDefaultsOnAndRoundTrips() {
        assertEquals(true, ModuleSettings().immersiveLandscapeArtworkEnabled)
        assertEquals(true, ModuleSettingsSchema.decodeOrdinarySettings(emptyMap<String, Any>()).immersiveLandscapeArtworkEnabled)
        assertEquals(
            true,
            ModuleSettingsSchema.decodeOrdinarySettings(
                mapOf("immersive_landscape_artwork_enabled" to "false"),
            ).immersiveLandscapeArtworkEnabled,
        )
        for (enabled in listOf(false, true)) {
            val values = ModuleSettingsSchema.encodeOrdinarySettings(
                ModuleSettings(immersiveLandscapeArtworkEnabled = enabled),
            )
            assertEquals(enabled, values["immersive_landscape_artwork_enabled"])
            assertEquals(enabled, ModuleSettingsSchema.decodeOrdinarySettings(values).immersiveLandscapeArtworkEnabled)
        }
    }

    @Test
    fun `dual pane status bar hiding defaults off and round trips`() {
        assertFalse(ModuleSettings().dualPaneHideStatusBarEnabled)
        assertFalse(ModuleSettingsSchema.decode(emptyMap<String, Any>()).dualPaneHideStatusBarEnabled)
        assertFalse(ModuleSettingsSchema.decode(
            mapOf("dual_pane_hide_status_bar_enabled" to "true"),
        ).dualPaneHideStatusBarEnabled)
        for (enabled in listOf(false, true)) {
            val values = ModuleSettingsSchema.encodeOrdinarySettings(
                ModuleSettings(dualPaneHideStatusBarEnabled = enabled),
            )
            assertEquals(enabled, values["dual_pane_hide_status_bar_enabled"])
            assertEquals(enabled, ModuleSettingsSchema.decode(values).dualPaneHideStatusBarEnabled)
        }
    }

    @Test
    fun `startup prewarm defaults on and preserves an explicit opt out`() {
        assertEquals(true, ModuleSettings().startupPagePrewarmEnabled)
        assertEquals(true, ModuleSettingsSchema.decode(emptyMap<String, Any>()).startupPagePrewarmEnabled)
        for (enabled in listOf(false, true)) {
            val values = ModuleSettingsSchema.encodeOrdinarySettings(
                ModuleSettings(startupPagePrewarmEnabled = enabled),
            )
            assertEquals(enabled, values["startup_page_prewarm_enabled"])
            assertEquals(enabled, ModuleSettingsSchema.decode(values).startupPagePrewarmEnabled)
        }
    }

    @Test
    fun `cellular entry defaults off rejects malformed values and round trips`() {
        assertFalse(ModuleSettingsSchema.decode(emptyMap<String, Any>()).forceCellularDataEntryEnabled)
        assertFalse(ModuleSettingsSchema.decode(
            mapOf("force_cellular_data_entry_enabled" to "true"),
        ).forceCellularDataEntryEnabled)
        val values = ModuleSettingsSchema.encodeOrdinarySettings(
            ModuleSettings(forceCellularDataEntryEnabled = true),
        )
        assertEquals(true, values["force_cellular_data_entry_enabled"])
        assertEquals(true, ModuleSettingsSchema.decode(values).forceCellularDataEntryEnabled)
    }

    @Test
    fun `cellular entry alone identifies a legacy configuration during upgrade`() {
        val upgraded = ModuleSettingsSchema.upgrade(
            storedValues = mapOf("force_cellular_data_entry_enabled" to true),
            legacyValues = mapOf("dual_pane_hide_status_bar_enabled" to true),
        )!!
        assertEquals(true, upgraded["force_cellular_data_entry_enabled"])
        assertEquals(false, upgraded["dual_pane_hide_status_bar_enabled"])
        assertEquals(ModuleConstants.CONFIG_SCHEMA_VERSION, upgraded["schema_version"])
    }

    @Test
    fun `empty values decode to the documented defaults`() {
        assertEquals(
            ModuleSettings(
                phoneLiquidGlassEnabled = false,
                futureBlurEnabled = true,
                lyricBlurRadiusOffsetPx = 0,
                titleCorrectionEnabled = false,
                schemaVersion = ModuleConstants.CONFIG_SCHEMA_VERSION,
            ),
            ModuleSettingsSchema.decode(emptyMap<String, Any?>()),
        )
    }

    @Test
    fun `encoding writes every setting with the current schema version`() {
        val encoded = ModuleSettingsSchema.encode(
            ModuleSettings(
                dualPaneHideStatusBarEnabled = true,
                phoneLiquidGlassEnabled = true,
                futureBlurEnabled = false,
                lyricBlurRadiusOffsetPx = 6,
                schemaVersion = 1,
            ),
        )

        assertEquals(
            mapOf(
                "dual_pane_hide_status_bar_enabled" to true,
                "trim_artwork_black_bars_enabled" to false,
                "immersive_landscape_artwork_enabled" to true,
                "phone_liquid_glass_enabled" to true,
                "glass_adaptive_foreground_enabled" to true,
                "phone_liquid_glass_bottom_gap_dp" to 16,
                "phone_liquid_glass_diffusion_percent" to 50,
                "phone_liquid_glass_material_style" to "regular",
                "phone_liquid_glass_collapse_enabled" to true,
                "phone_liquid_glass_collapse_rebound_percent" to 35,
                "phone_liquid_glass_expand_rebound_percent" to 100,
                "phone_liquid_glass_mini_rebound_percent" to 100,
                "phone_liquid_glass_mini_sink_bounce_dp" to 4,
                "future_blur_enabled" to false,
                "lyrics_lightweight_mode" to false,
                "lyrics_hdr_glow" to false,
                "lyrics_hdr_reference" to false,
                "hide_chinese_pronunciation" to false,
                "auto_mix_enabled" to false,
                "auto_mix_algorithm" to "core27",
                "lyrics_typography_text_size_offset_sp" to 0,
                "lyrics_typography_line_spacing_offset_dp" to 0,
                "lyrics_typography_font_weight" to 0,
                "lyrics_typography_inline_pronunciation_alignment" to "centered",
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
                "llm_lyrics_api_format" to "openai_compatible",
                "llm_lyrics_gemini_thinking_effort" to "default",
                "lyrics_font_enabled" to false,
                "lyrics_font_file_id" to "",
                "lyrics_font_display_name" to "",
                "lyrics_font_size_bytes" to 0L,
                "lyrics_font_sha256" to "",
                "custom_lyrics_manifest" to CustomLyricsManifestCodec.encode(CustomLyricsManifest.empty()),
                "schema_version" to ModuleConstants.CONFIG_SCHEMA_VERSION,
            ),
            encoded,
        )
    }

    @Test
    fun `an empty remote store upgrades from legacy values`() {
        val upgraded = ModuleSettingsSchema.upgrade(
            storedValues = emptyMap<String, Any?>(),
            legacyValues = mapOf(
                "dual_pane_hide_status_bar_enabled" to true,
                "phone_liquid_glass_enabled" to true,
                "lyrics_pronunciation_enabled" to false,
            ),
        )

        assertEquals(
            mapOf(
                "dual_pane_hide_status_bar_enabled" to true,
                "trim_artwork_black_bars_enabled" to false,
                "immersive_landscape_artwork_enabled" to true,
                "phone_liquid_glass_enabled" to true,
                "glass_adaptive_foreground_enabled" to true,
                "phone_liquid_glass_bottom_gap_dp" to 16,
                "phone_liquid_glass_diffusion_percent" to 50,
                "phone_liquid_glass_material_style" to "regular",
                "phone_liquid_glass_collapse_enabled" to true,
                "phone_liquid_glass_collapse_rebound_percent" to 35,
                "phone_liquid_glass_expand_rebound_percent" to 100,
                "phone_liquid_glass_mini_rebound_percent" to 100,
                "phone_liquid_glass_mini_sink_bounce_dp" to 4,
                "future_blur_enabled" to true,
                "lyrics_lightweight_mode" to false,
                "lyrics_hdr_glow" to false,
                "lyrics_hdr_reference" to false,
                "hide_chinese_pronunciation" to false,
                "auto_mix_enabled" to false,
                "auto_mix_algorithm" to "core27",
                "lyrics_typography_text_size_offset_sp" to 0,
                "lyrics_typography_line_spacing_offset_dp" to 0,
                "lyrics_typography_font_weight" to 0,
                "lyrics_typography_inline_pronunciation_alignment" to "centered",
                "force_cellular_data_entry_enabled" to false,
                "startup_page_prewarm_enabled" to true,
                "lyric_blur_radius_offset_px" to 0,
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
                "llm_lyrics_api_format" to "openai_compatible",
                "llm_lyrics_gemini_thinking_effort" to "default",
                "lyrics_font_enabled" to false,
                "lyrics_font_file_id" to "",
                "lyrics_font_display_name" to "",
                "lyrics_font_size_bytes" to 0L,
                "lyrics_font_sha256" to "",
                "custom_lyrics_manifest" to CustomLyricsManifestCodec.encode(CustomLyricsManifest.empty()),
                "schema_version" to ModuleConstants.CONFIG_SCHEMA_VERSION,
            ),
            upgraded,
        )
    }

    @Test
    fun `a legacy native priority becomes the effective order without overriding later edits`() {
        val legacyOrder = listOf("am-lyrics", "am-native", "amll-ttml-db", "lunabeat-ttml-hub")
        val nativeFirst = listOf("am-native", "am-lyrics", "amll-ttml-db", "lunabeat-ttml-hub")
        val oldValues = mapOf(
            "schema_version" to 20,
            "automatic_lyrics_source_order" to legacyOrder.joinToString(","),
        )
        assertEquals(nativeFirst, ModuleSettingsSchema.decodeOrdinarySettings(oldValues).automaticLyricsSourceOrder)
        val preferredValues = oldValues + ("automatic_lyrics_prefer_native" to true)
        val migrated = preferredValues + ModuleSettingsSchema.legacyAutomaticLyricsSourceOrderMigrationValues(preferredValues)
        assertEquals(nativeFirst, ModuleSettingsSchema.decodeOrdinarySettings(migrated).automaticLyricsSourceOrder)
        val reordered = migrated + ModuleSettingsSchema.encodeAutomaticLyricsSourceOrder(legacyOrder)
        assertEquals(legacyOrder, ModuleSettingsSchema.decodeOrdinarySettings(reordered).automaticLyricsSourceOrder)
    }

    @Test
    fun `missing saved source order uses the new default`() {
        val newDefault = listOf("am-lyrics", "am-native", "amll-ttml-db", "lunabeat-ttml-hub")
        assertEquals(
            newDefault,
            ModuleSettingsSchema.decodeOrdinarySettings(emptyMap<String, Any>()).automaticLyricsSourceOrder,
        )
        for (preferNative in listOf(true, false)) {
            val oldValues = mapOf("schema_version" to 20, "automatic_lyrics_prefer_native" to preferNative)
            assertEquals(newDefault, ModuleSettingsSchema.decodeOrdinarySettings(oldValues).automaticLyricsSourceOrder)
            assertEquals(
                mapOf(
                    "automatic_lyrics_source_order" to newDefault.joinToString(","),
                    "schema_version" to ModuleConstants.CONFIG_SCHEMA_VERSION,
                ),
                ModuleSettingsSchema.legacyAutomaticLyricsSourceOrderMigrationValues(oldValues),
            )
        }
    }

    @Test
    fun `legacy native priority is applied before migrating the previous default`() {
        val legacyOrder = listOf("amll-ttml-db", "am-lyrics", "am-native", "lunabeat-ttml-hub")
        val oldValues = mapOf(
            "schema_version" to 20,
            "automatic_lyrics_source_order" to legacyOrder.joinToString(","),
        )
        val newDefault = ModuleSettings.DEFAULT_AUTOMATIC_LYRICS_SOURCE_ORDER
        assertEquals(newDefault, ModuleSettingsSchema.decodeOrdinarySettings(oldValues).automaticLyricsSourceOrder)
        assertEquals(
            mapOf(
                "automatic_lyrics_source_order" to newDefault.joinToString(","),
                "schema_version" to ModuleConstants.CONFIG_SCHEMA_VERSION,
            ),
            ModuleSettingsSchema.legacyAutomaticLyricsSourceOrderMigrationValues(oldValues),
        )
        val disabled = oldValues + ("automatic_lyrics_prefer_native" to false)
        assertEquals(legacyOrder, ModuleSettingsSchema.decodeOrdinarySettings(disabled).automaticLyricsSourceOrder)
    }

    @Test
    fun `saved source order migrates only when it matches the previous default before schema 23`() {
        val previousDefault = listOf("am-native", "amll-ttml-db", "am-lyrics", "lunabeat-ttml-hub")
        val customOrder = listOf("am-native", "am-lyrics", "amll-ttml-db", "lunabeat-ttml-hub")
        val newDefault = ModuleSettings.DEFAULT_AUTOMATIC_LYRICS_SOURCE_ORDER
        for (version in 21..22) {
            val oldValues = mapOf(
                "schema_version" to version,
                "automatic_lyrics_source_order" to previousDefault.joinToString(","),
            )
            assertEquals(newDefault, ModuleSettingsSchema.decodeOrdinarySettings(oldValues).automaticLyricsSourceOrder)
            assertEquals(
                mapOf(
                    "automatic_lyrics_source_order" to newDefault.joinToString(","),
                    "schema_version" to ModuleConstants.CONFIG_SCHEMA_VERSION,
                ),
                ModuleSettingsSchema.legacyAutomaticLyricsSourceOrderMigrationValues(oldValues),
            )

            val customized = oldValues + ("automatic_lyrics_source_order" to customOrder.joinToString(","))
            assertEquals(customOrder, ModuleSettingsSchema.decodeOrdinarySettings(customized).automaticLyricsSourceOrder)
            assertEquals(emptyMap<String, Any>(), ModuleSettingsSchema.legacyAutomaticLyricsSourceOrderMigrationValues(customized))
        }

        val savedAfterUpgrade = ModuleSettingsSchema.encodeAutomaticLyricsSourceOrder(previousDefault)
        assertEquals(previousDefault, ModuleSettingsSchema.decodeOrdinarySettings(savedAfterUpgrade).automaticLyricsSourceOrder)
        assertEquals(emptyMap<String, Any>(), ModuleSettingsSchema.legacyAutomaticLyricsSourceOrderMigrationValues(savedAfterUpgrade))
    }

    @Test
    fun `a current remote schema does not trigger a rewrite`() {
        val upgraded = ModuleSettingsSchema.upgrade(
            storedValues = mapOf(
                "schema_version" to ModuleConstants.CONFIG_SCHEMA_VERSION,
                "dual_pane_hide_status_bar_enabled" to true,
            ),
            legacyValues = mapOf("dual_pane_hide_status_bar_enabled" to false),
        )

        assertEquals(null, upgraded)
    }

    @Test
    fun `an old remote schema upgrades its own values instead of legacy values`() {
        val upgraded = ModuleSettingsSchema.upgrade(
            storedValues = mapOf(
                "schema_version" to 2,
                "dual_pane_hide_status_bar_enabled" to true,
            ),
            legacyValues = mapOf("dual_pane_hide_status_bar_enabled" to false),
        )

        assertEquals(true, upgraded?.get("dual_pane_hide_status_bar_enabled"))
        assertEquals(ModuleConstants.CONFIG_SCHEMA_VERSION, upgraded?.get("schema_version"))
    }

    @Test
    fun `schema 18 upgrade preserves the legacy lyrics opt out and saved LLM configuration`() {
        val upgraded = ModuleSettingsSchema.upgrade(
            storedValues = mapOf(
                "schema_version" to 18,
                "lyric_effects_optimization_enabled" to false,
                "llm_lyrics_enabled" to true,
                "llm_lyrics_base_url" to "https://example.test/v1",
                "llm_lyrics_api_key" to "test-api-key",
                "llm_lyrics_model" to "reasoning-model",
                "llm_lyrics_thinking_enabled" to true,
            ),
            legacyValues = mapOf(
                "llm_lyrics_enabled" to false,
                "llm_lyrics_thinking_enabled" to false,
            ),
        )!!

        assertEquals(ModuleConstants.CONFIG_SCHEMA_VERSION, upgraded["schema_version"])
        assertFalse(upgraded.containsKey("lyric_effects_optimization_enabled"))
        assertEquals(true, upgraded["llm_lyrics_enabled"])
        assertEquals("https://example.test/v1", upgraded["llm_lyrics_base_url"])
        assertEquals("test-api-key", upgraded["llm_lyrics_api_key"])
        assertEquals("reasoning-model", upgraded["llm_lyrics_model"])
        assertEquals(true, upgraded["llm_lyrics_thinking_enabled"])
        assertEquals("thinking_type", upgraded["llm_lyrics_thinking_format"])
        assertEquals("default", upgraded["llm_lyrics_thinking_effort"])
    }

    @Test
    fun `schema 18 upgrade retains an explicitly saved LLM thinking effort`() {
        val upgraded = ModuleSettingsSchema.upgrade(
            storedValues = mapOf(
                "schema_version" to 18,
                "llm_lyrics_thinking_enabled" to false,
                "llm_lyrics_thinking_effort" to "max",
            ),
            legacyValues = emptyMap<String, Any?>(),
        )!!
        val decoded = ModuleSettingsSchema.decode(upgraded)

        assertEquals("max", upgraded["llm_lyrics_thinking_effort"])
        assertEquals(LlmLyricsThinkingEffort.MAX, decoded.llmLyricsThinkingEffort)
        assertEquals(false, decoded.llmLyricsThinkingEnabled)
    }

    @Test
    fun `legacy format migration preserves only configured stores with no saved choice`() {
        val configured = mapOf("llm_lyrics_base_url" to "https://example.test/v1")
        val cases = listOf(
            configured to "thinking_type",
            mapOf("llm_lyrics_thinking_effort" to "max") to "none",
            configured + ("llm_lyrics_thinking_format" to "reasoning_effort") to "reasoning_effort",
            configured + ("llm_lyrics_thinking_format" to "unknown") to "none",
        )
        for ((stored, expected) in cases) {
            val upgraded = ModuleSettingsSchema.upgrade(
                storedValues = mapOf("schema_version" to 19) + stored,
                legacyValues = emptyMap<String, Any?>(),
            )!!
            assertEquals(expected, upgraded["llm_lyrics_thinking_format"])
        }
        val current = ModuleSettingsSchema.decode(
            configured + ("schema_version" to ModuleConstants.CONFIG_SCHEMA_VERSION),
        )
        assertEquals(LlmLyricsThinkingFormat.NONE, current.llmLyricsThinkingFormat)
    }

    @Test
    fun `ordinary settings round trip the selected thinking format`() {
        for (format in LlmLyricsThinkingFormat.values()) {
            val values = ModuleSettingsSchema.encodeOrdinarySettings(ModuleSettings(llmLyricsThinkingFormat = format))
            assertEquals(format, ModuleSettingsSchema.decode(values).llmLyricsThinkingFormat)
        }
    }

    @Test
    fun `malformed values safely fall back without changing valid values`() {
        val decoded = ModuleSettingsSchema.decode(
            mapOf(
                "dual_pane_hide_status_bar_enabled" to "not-a-boolean",
                "phone_liquid_glass_enabled" to 1,
                "future_blur_enabled" to false,
                "lyric_blur_radius_offset_px" to "too-strong",
                "schema_version" to "three",
            ),
        )

        assertEquals(
            ModuleSettings(
                phoneLiquidGlassEnabled = false,
                futureBlurEnabled = false,
                lyricBlurRadiusOffsetPx = 0,
                titleCorrectionEnabled = false,
                schemaVersion = ModuleConstants.CONFIG_SCHEMA_VERSION,
            ),
            decoded,
        )
    }

    @Test
    fun `a future schema with saved LLM effort is never downgraded or rewritten`() {
        val upgraded = ModuleSettingsSchema.upgrade(
            storedValues = mapOf(
                "schema_version" to ModuleConstants.CONFIG_SCHEMA_VERSION + 1,
                "llm_lyrics_enabled" to true,
                "llm_lyrics_thinking_enabled" to true,
                "llm_lyrics_thinking_effort" to "high",
            ),
            legacyValues = mapOf("dual_pane_hide_status_bar_enabled" to true),
        )

        assertEquals(null, upgraded)
    }

    @Test
    fun `blur radius offset is clamped to the supported range`() {
        assertEquals(
            ModuleSettings.MAX_LYRIC_BLUR_RADIUS_OFFSET_PX,
            ModuleSettingsSchema.decode(
                mapOf("lyric_blur_radius_offset_px" to 99),
            ).lyricBlurRadiusOffsetPx,
        )
        assertEquals(
            ModuleSettings.MIN_LYRIC_BLUR_RADIUS_OFFSET_PX,
            ModuleSettingsSchema.decode(
                mapOf("lyric_blur_radius_offset_px" to -99),
            ).lyricBlurRadiusOffsetPx,
        )
    }

    @Test
    fun `liquid glass extras default to the shipped geometry and round trip`() {
        val defaults = ModuleSettingsSchema.decode(emptyMap<String, Any?>())
        assertEquals(16, defaults.phoneLiquidGlassBottomGapDp)
        assertEquals(50, defaults.phoneLiquidGlassDiffusionPercent)
        assertEquals(.5f, defaults.glassDiffusion, 0f)
        assertEquals(GlassMaterialStyle.REGULAR, defaults.phoneLiquidGlassMaterialStyle)

        val encoded = ModuleSettingsSchema.encodeOrdinarySettings(
            ModuleSettings(
                phoneLiquidGlassBottomGapDp = 32,
                phoneLiquidGlassDiffusionPercent = 75,
                phoneLiquidGlassMaterialStyle = GlassMaterialStyle.CLEAR,
            ),
        )
        assertEquals(32, encoded["phone_liquid_glass_bottom_gap_dp"])
        assertEquals(75, encoded["phone_liquid_glass_diffusion_percent"])
        assertEquals("clear", encoded["phone_liquid_glass_material_style"])
        val decoded = ModuleSettingsSchema.decode(encoded + ("phone_liquid_glass_panel_blur_dp" to 24))
        assertEquals(32, decoded.phoneLiquidGlassBottomGapDp)
        assertEquals(.75f, decoded.glassDiffusion, 0f)
        assertEquals(GlassMaterialStyle.CLEAR, decoded.phoneLiquidGlassMaterialStyle)
    }

    @Test
    fun `retired glass blur has no effect on the default material during upgrade`() {
        val old = mapOf(
            "schema_version" to 21,
            "phone_liquid_glass_enabled" to true,
            "phone_liquid_glass_panel_blur_dp" to 24,
        )
        val decoded = ModuleSettingsSchema.decode(old)
        assertEquals(50, decoded.phoneLiquidGlassDiffusionPercent)
        assertEquals(GlassMaterialStyle.REGULAR, decoded.phoneLiquidGlassMaterialStyle)
        val upgraded = requireNotNull(ModuleSettingsSchema.upgrade(old, emptyMap<String, Any>()))
        assertEquals(ModuleConstants.CONFIG_SCHEMA_VERSION, upgraded["schema_version"])
        assertEquals(true, upgraded["phone_liquid_glass_enabled"])
        assertEquals(50, upgraded["phone_liquid_glass_diffusion_percent"])
        assertEquals("regular", upgraded["phone_liquid_glass_material_style"])
        assertFalse(upgraded.containsKey("phone_liquid_glass_panel_blur_dp"))
    }

    @Test
    fun `liquid glass extras clamp out-of-range values and reject malformed values`() {
        assertEquals(
            ModuleSettings.MAX_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_bottom_gap_dp" to 99),
            ).phoneLiquidGlassBottomGapDp,
        )
        assertEquals(
            ModuleSettings.MIN_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_bottom_gap_dp" to -1),
            ).phoneLiquidGlassBottomGapDp,
        )
        assertEquals(
            ModuleSettings.MAX_PHONE_LIQUID_GLASS_DIFFUSION_PERCENT,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_diffusion_percent" to 101),
            ).phoneLiquidGlassDiffusionPercent,
        )
        assertEquals(
            ModuleSettings.MIN_PHONE_LIQUID_GLASS_DIFFUSION_PERCENT,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_diffusion_percent" to -5),
            ).phoneLiquidGlassDiffusionPercent,
        )
        val malformed = ModuleSettingsSchema.decode(
            mapOf("phone_liquid_glass_diffusion_percent" to "high", "phone_liquid_glass_material_style" to "opaque"),
        )
        assertEquals(50, malformed.phoneLiquidGlassDiffusionPercent)
        assertEquals(GlassMaterialStyle.REGULAR, malformed.phoneLiquidGlassMaterialStyle)
        assertEquals(
            100,
            ModuleSettingsSchema.encodeOrdinarySettings(ModuleSettings(phoneLiquidGlassDiffusionPercent = 101))[
                "phone_liquid_glass_diffusion_percent"
            ],
        )
        assertEquals(
            16,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_bottom_gap_dp" to "high"),
            ).phoneLiquidGlassBottomGapDp,
        )
    }

    @Test
    fun `Apple Music DPI accepts fixed values, reset, and fails open for malformed values`() {
        assertEquals(
            480,
            ModuleSettingsSchema.decode(
                mapOf("apple_music_dpi_override_dpi" to 480),
            ).appleMusicDpiOverrideDpi,
        )
        assertEquals(
            ModuleSettings.FOLLOW_SYSTEM_APPLE_MUSIC_DPI,
            ModuleSettingsSchema.decode(
                mapOf("apple_music_dpi_override_dpi" to 641),
            ).appleMusicDpiOverrideDpi,
        )
        assertEquals(
            240,
            ModuleSettingsSchema.decode(
                mapOf("apple_music_dpi_override_dpi" to 240),
            ).appleMusicDpiOverrideDpi,
        )
        val encoded = ModuleSettingsSchema.encodeOrdinarySettings(
            ModuleSettings(appleMusicDpiOverrideDpi = 240),
        )
        assertEquals(240, encoded["apple_music_dpi_override_dpi"])
    }

    @Test
    fun `custom lyrics defaults to disabled and round trips`() {
        assertEquals(
            false,
            ModuleSettingsSchema.decode(emptyMap<String, Any?>()).customLyricsEnabled,
        )
        assertEquals(
            false,
            ModuleSettingsSchema.decode(
                mapOf("custom_lyrics_enabled" to "not-a-boolean"),
            ).customLyricsEnabled,
        )

        val encoded = ModuleSettingsSchema.encodeOrdinarySettings(
            ModuleSettings(customLyricsEnabled = true),
        )
        assertEquals(true, encoded["custom_lyrics_enabled"])
        assertEquals(
            true,
            ModuleSettingsSchema.decode(encoded).customLyricsEnabled,
        )
    }

    @Test
    fun `automatic lyrics defaults to enabled and round trips`() {
        assertEquals(
            true,
            ModuleSettingsSchema.decode(emptyMap<String, Any?>()).automaticLyricsEnabled,
        )
        val encoded = ModuleSettingsSchema.encodeOrdinarySettings(
            ModuleSettings(automaticLyricsEnabled = false),
        )
        assertEquals(false, encoded["automatic_lyrics_enabled"])
        assertEquals(
            false,
            ModuleSettingsSchema.decode(encoded).automaticLyricsEnabled,
        )
    }

    @Test
    fun `Gemini format and thinking choices round trip independently of OpenAI settings`() {
        val openAi = ModuleSettings(
            llmLyricsThinkingFormat = LlmLyricsThinkingFormat.THINKING_TYPE,
            llmLyricsThinkingEnabled = true,
            llmLyricsThinkingEffort = LlmLyricsThinkingEffort.MAX,
        )
        val choices = listOf(
            LlmLyricsThinkingEffort.DEFAULT to "default",
            LlmLyricsThinkingEffort.MINIMAL to "minimal",
            LlmLyricsThinkingEffort.LOW to "low",
            LlmLyricsThinkingEffort.MEDIUM to "medium",
            LlmLyricsThinkingEffort.HIGH to "high",
            LlmLyricsThinkingEffort.XHIGH to "xhigh",
        )
        for ((level, stored) in choices) {
            val settings = openAi.copy(llmLyricsApiFormat = LlmLyricsApiFormat.GEMINI, llmLyricsGeminiThinkingEffort = level)
            val values = ModuleSettingsSchema.encodeOrdinarySettings(settings)
            assertEquals("gemini", values["llm_lyrics_api_format"])
            assertEquals(stored, values["llm_lyrics_gemini_thinking_effort"])
            val decoded = ModuleSettingsSchema.decodeOrdinarySettings(values)
            assertEquals(settings, decoded)
        }
    }

    @Test
    fun `missing or invalid Gemini options use the legacy format and default effort`() {
        val defaults = ModuleSettingsSchema.decodeOrdinarySettings(emptyMap<String, Any>())
        assertEquals(LlmLyricsApiFormat.OPENAI_COMPATIBLE, defaults.llmLyricsApiFormat)
        assertEquals(LlmLyricsThinkingEffort.DEFAULT, defaults.llmLyricsGeminiThinkingEffort)
        val invalid = ModuleSettingsSchema.decodeOrdinarySettings(
            mapOf("llm_lyrics_api_format" to "other", "llm_lyrics_gemini_thinking_effort" to "max"),
        )
        assertEquals(LlmLyricsApiFormat.OPENAI_COMPATIBLE, invalid.llmLyricsApiFormat)
        assertEquals(LlmLyricsThinkingEffort.DEFAULT, invalid.llmLyricsGeminiThinkingEffort)
    }

    @Test
    fun `LLM thinking effort persists every saved choice while thinking is disabled`() {
        val choices = listOf(
            LlmLyricsThinkingEffort.DEFAULT to "default",
            LlmLyricsThinkingEffort.LOW to "low",
            LlmLyricsThinkingEffort.HIGH to "high",
            LlmLyricsThinkingEffort.MAX to "max",
        )

        for ((effort, storageValue) in choices) {
            val values = ModuleSettingsSchema.encodeOrdinarySettings(
                ModuleSettings(
                    llmLyricsThinkingEnabled = false,
                    llmLyricsThinkingEffort = effort,
                ),
            )
            val decoded = ModuleSettingsSchema.decode(values)

            assertEquals(storageValue, values["llm_lyrics_thinking_effort"])
            assertEquals(effort, decoded.llmLyricsThinkingEffort)
            assertEquals(false, decoded.llmLyricsThinkingEnabled)
        }
    }

    @Test
    fun `missing malformed and unknown LLM thinking efforts safely default`() {
        assertEquals(
            LlmLyricsThinkingEffort.DEFAULT,
            ModuleSettingsSchema.decode(emptyMap<String, Any?>()).llmLyricsThinkingEffort,
        )

        for (invalid in listOf<Any?>(true, 4, "medium")) {
            assertEquals(
                LlmLyricsThinkingEffort.DEFAULT,
                ModuleSettingsSchema.decode(
                    mapOf("llm_lyrics_thinking_effort" to invalid),
                ).llmLyricsThinkingEffort,
            )
        }
    }

    @Test
    fun `title correction defaults off and round trips`() {
        assertEquals(
            false,
            ModuleSettingsSchema.decode(emptyMap<String, Any?>()).titleCorrectionEnabled,
        )
        val encoded = ModuleSettingsSchema.encodeOrdinarySettings(
            ModuleSettings(titleCorrectionEnabled = true),
        )
        assertEquals(true, encoded["title_correction_enabled"])
        assertEquals(true, ModuleSettingsSchema.decode(encoded).titleCorrectionEnabled)
    }

    @Test
    fun `title correction mode defaults to original and round trips`() {
        assertEquals(
            TitleCorrectionMode.ORIGINAL_HYPER,
            ModuleSettingsSchema.decode(emptyMap<String, Any?>()).titleCorrectionMode,
        )

        val encoded = ModuleSettingsSchema.encodeOrdinarySettings(
            ModuleSettings(titleCorrectionMode = TitleCorrectionMode.JAPAN),
        )
        assertEquals("japan", encoded["title_correction_mode"])
        assertEquals(TitleCorrectionMode.JAPAN, ModuleSettingsSchema.decode(encoded).titleCorrectionMode)
    }

    @Test
    fun `schema v11 target language migrates to the selected profile`() {
        val upgraded = ModuleSettingsSchema.upgrade(
            storedValues = mapOf(
                "schema_version" to 11,
                "title_correction_enabled" to true,
                "title_correction_target_language" to "ja_jp",
            ),
            legacyValues = emptyMap<String, Any?>(),
        )

        assertEquals("japan", upgraded?.get("title_correction_mode"))
        assertFalse(upgraded?.containsKey("title_correction_target_language") == true)
        assertEquals(ModuleConstants.CONFIG_SCHEMA_VERSION, upgraded?.get("schema_version"))
    }

    @Test
    fun `legacy mainland target maps to mainland profile and unsupported target maps to original`() {
        val mainland = ModuleSettingsSchema.decode(
            mapOf(
                "title_correction_enabled" to true,
                "title_correction_target_language" to "zh-CN",
            ),
        )
        val unsupported = ModuleSettingsSchema.decode(
            mapOf(
                "title_correction_enabled" to true,
                "title_correction_target_language" to "ko-KR",
            ),
        )
        assertEquals(TitleCorrectionMode.MAINLAND_CHINA, mainland.titleCorrectionMode)
        assertEquals(TitleCorrectionMode.ORIGINAL_HYPER, unsupported.titleCorrectionMode)
    }

    @Test
    fun `an old online lyric setting migrates to the custom lyrics gate`() {
        val upgraded = ModuleSettingsSchema.upgrade(
            storedValues = mapOf(
                "schema_version" to 5,
                "online_lyric_replacement_enabled" to true,
            ),
            legacyValues = emptyMap<String, Any?>(),
        )

        assertEquals(true, upgraded?.get("custom_lyrics_enabled"))
        assertEquals(ModuleConstants.CONFIG_SCHEMA_VERSION, upgraded?.get("schema_version"))
    }

    @Test
    fun `index pointer round trips through its preference keys`() {
        val pointer = CustomLyricsIndexPointer(
            fileId = "index_abc123",
            generation = 7L,
            sha256 = "0cba697d61a21fb62408b2411aa2152d1bc24cc2414d2bd162f70e04d20c5e53",
            sizeBytes = 4096L,
        )

        assertEquals(
            pointer,
            ModuleSettingsSchema.decodeIndexPointer(ModuleSettingsSchema.encodeIndexPointer(pointer)),
        )
    }

    @Test
    fun `malformed index pointers fail closed`() {
        val base = mapOf(
            "custom_lyrics_index_file_id" to "index_abc123",
            "custom_lyrics_index_generation" to 1L,
            "custom_lyrics_index_sha256" to "0cba697d61a21fb62408b2411aa2152d1bc24cc2414d2bd162f70e04d20c5e53",
            "custom_lyrics_index_size_bytes" to 4096L,
        )

        assertNull(ModuleSettingsSchema.decodeIndexPointer(emptyMap<String, Any>()))
        assertNull(ModuleSettingsSchema.decodeIndexPointer(base - "custom_lyrics_index_file_id"))
        assertNull(
            ModuleSettingsSchema.decodeIndexPointer(
                base + ("custom_lyrics_index_file_id" to "../bad"),
            ),
        )
        assertNull(
            ModuleSettingsSchema.decodeIndexPointer(
                base + ("custom_lyrics_index_generation" to 0L),
            ),
        )
        assertNull(
            ModuleSettingsSchema.decodeIndexPointer(
                base + ("custom_lyrics_index_sha256" to "not-a-hash"),
            ),
        )
        assertNull(
            ModuleSettingsSchema.decodeIndexPointer(
                base + ("custom_lyrics_index_size_bytes" to 0L),
            ),
        )
    }

    @Test
    fun `legacy manifest decode reads the v1 preference string`() {
        val values = mapOf(
            "custom_lyrics_manifest" to
                """{"version":1,"entries":[{"appleMusicId":42,"displayName":"Old","fileId":"lyrics_old","sizeBytes":42,"sha256":"0cba697d61a21fb62408b2411aa2152d1bc24cc2414d2bd162f70e04d20c5e53","source":"manual","enabled":true}]}""",
        )

        assertEquals(
            listOf(42L),
            ModuleSettingsSchema.decodeLegacyCustomLyricsManifest(values).entries.map { it.appleMusicId },
        )
    }

    @Test
    fun `AMTool module settings keys are documented but never migrated or decoded`() {
        assertEquals("modify_locale", ModuleSettingsSchema.AMTOOL_MODIFY_LOCALE_KEY)
        assertEquals(
            "modify_locale_target_tag",
            ModuleSettingsSchema.AMTOOL_MODIFY_LOCALE_TARGET_TAG_KEY,
        )

        val decoded = ModuleSettingsSchema.decode(
            mapOf(
                "modify_locale" to true,
                "modify_locale_target_tag" to "zh-CN",
            ),
        )
        assertFalse(decoded.titleCorrectionEnabled)

        val encoded = ModuleSettingsSchema.encodeOrdinarySettings(decoded)
        assertFalse(encoded.containsKey("modify_locale"))
        assertFalse(encoded.containsKey("modify_locale_target_tag"))
        assertEquals("original_hyper", encoded["title_correction_mode"])

        val upgraded = ModuleSettingsSchema.upgrade(
            storedValues = mapOf(
                "modify_locale" to true,
                "modify_locale_target_tag" to "zh-CN",
            ),
            legacyValues = emptyMap<String, Any?>(),
        )
        assertFalse(upgraded!!.containsKey("modify_locale"))
        assertFalse(upgraded.containsKey("modify_locale_target_tag"))
        assertEquals("original_hyper", upgraded["title_correction_mode"])
    }

    @Test
    fun `collapse animation amplitudes default and round trip`() {
        val defaults = ModuleSettingsSchema.decode(emptyMap<String, Any?>())
        // 35% is the recommended, deliberately understated collapse rebound; the expand rebound and
        // the mini's own rebound keep the reference 100%, and the sink dip stays at 4dp.
        assertEquals(35, defaults.phoneLiquidGlassCollapseReboundPercent)
        assertEquals(100, defaults.phoneLiquidGlassExpandReboundPercent)
        assertEquals(100, defaults.phoneLiquidGlassMiniReboundPercent)
        assertEquals(4, defaults.phoneLiquidGlassMiniSinkBounceDp)

        val encoded = ModuleSettingsSchema.encodeOrdinarySettings(
            ModuleSettings(
                phoneLiquidGlassCollapseReboundPercent = 150,
                phoneLiquidGlassExpandReboundPercent = 40,
                phoneLiquidGlassMiniReboundPercent = 60,
                phoneLiquidGlassMiniSinkBounceDp = 7,
            ),
        )
        assertEquals(150, encoded["phone_liquid_glass_collapse_rebound_percent"])
        assertEquals(40, encoded["phone_liquid_glass_expand_rebound_percent"])
        assertEquals(60, encoded["phone_liquid_glass_mini_rebound_percent"])
        assertEquals(7, encoded["phone_liquid_glass_mini_sink_bounce_dp"])
        val decoded = ModuleSettingsSchema.decode(encoded)
        assertEquals(150, decoded.phoneLiquidGlassCollapseReboundPercent)
        assertEquals(40, decoded.phoneLiquidGlassExpandReboundPercent)
        assertEquals(60, decoded.phoneLiquidGlassMiniReboundPercent)
        assertEquals(7, decoded.phoneLiquidGlassMiniSinkBounceDp)

        // 0 is a meaningful value on every one of them (no rebound / no dip), not "unset":
        // decoding must keep it rather than falling back to the default.
        val off = ModuleSettingsSchema.decode(
            mapOf(
                "phone_liquid_glass_collapse_rebound_percent" to 0,
                "phone_liquid_glass_expand_rebound_percent" to 0,
                "phone_liquid_glass_mini_rebound_percent" to 0,
                "phone_liquid_glass_mini_sink_bounce_dp" to 0,
            ),
        )
        assertEquals(0, off.phoneLiquidGlassCollapseReboundPercent)
        assertEquals(0, off.phoneLiquidGlassExpandReboundPercent)
        assertEquals(0, off.phoneLiquidGlassMiniReboundPercent)
        assertEquals(0, off.phoneLiquidGlassMiniSinkBounceDp)
    }

    @Test
    fun `collapse animation amplitudes clamp out-of-range and reject malformed values`() {
        assertEquals(
            ModuleSettings.MAX_PHONE_LIQUID_GLASS_COLLAPSE_REBOUND_PERCENT,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_collapse_rebound_percent" to 9999),
            ).phoneLiquidGlassCollapseReboundPercent,
        )
        assertEquals(
            ModuleSettings.MIN_PHONE_LIQUID_GLASS_COLLAPSE_REBOUND_PERCENT,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_collapse_rebound_percent" to -50),
            ).phoneLiquidGlassCollapseReboundPercent,
        )
        assertEquals(
            ModuleSettings.MAX_PHONE_LIQUID_GLASS_EXPAND_REBOUND_PERCENT,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_expand_rebound_percent" to 9999),
            ).phoneLiquidGlassExpandReboundPercent,
        )
        assertEquals(
            ModuleSettings.MIN_PHONE_LIQUID_GLASS_EXPAND_REBOUND_PERCENT,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_expand_rebound_percent" to -50),
            ).phoneLiquidGlassExpandReboundPercent,
        )
        assertEquals(
            ModuleSettings.MAX_PHONE_LIQUID_GLASS_MINI_REBOUND_PERCENT,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_mini_rebound_percent" to 9999),
            ).phoneLiquidGlassMiniReboundPercent,
        )
        assertEquals(
            ModuleSettings.MIN_PHONE_LIQUID_GLASS_MINI_REBOUND_PERCENT,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_mini_rebound_percent" to -50),
            ).phoneLiquidGlassMiniReboundPercent,
        )
        assertEquals(
            ModuleSettings.MAX_PHONE_LIQUID_GLASS_MINI_SINK_BOUNCE_DP,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_mini_sink_bounce_dp" to 99),
            ).phoneLiquidGlassMiniSinkBounceDp,
        )
        assertEquals(
            ModuleSettings.MIN_PHONE_LIQUID_GLASS_MINI_SINK_BOUNCE_DP,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_mini_sink_bounce_dp" to -3),
            ).phoneLiquidGlassMiniSinkBounceDp,
        )
        // Malformed values fall back to the defaults rather than throwing. The collapse rebound's
        // default is the recommended 35, not the reference 100.
        assertEquals(
            35,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_collapse_rebound_percent" to "lots"),
            ).phoneLiquidGlassCollapseReboundPercent,
        )
        assertEquals(
            100,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_expand_rebound_percent" to "lots"),
            ).phoneLiquidGlassExpandReboundPercent,
        )
        assertEquals(
            100,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_mini_rebound_percent" to "lots"),
            ).phoneLiquidGlassMiniReboundPercent,
        )
        assertEquals(
            4,
            ModuleSettingsSchema.decode(
                mapOf("phone_liquid_glass_mini_sink_bounce_dp" to "deep"),
            ).phoneLiquidGlassMiniSinkBounceDp,
        )
    }
}
