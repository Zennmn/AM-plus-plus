package dev.amenhancer.module.config

import dev.amenhancer.module.model.EnhancementDefaults
import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.model.AutoMixAlgorithm
import dev.amenhancer.module.model.CustomLyricsManifest
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.GlassMaterialStyle
import dev.amenhancer.module.model.LyricsFontManifest
import dev.amenhancer.module.model.LyricsInlinePronunciationAlignment
import dev.amenhancer.module.model.LyricsTypographyOverrides
import dev.amenhancer.module.model.LlmLyricsApiFormat
import dev.amenhancer.module.model.LlmLyricsThinkingEffort
import dev.amenhancer.module.model.LlmLyricsThinkingFormat
import dev.amenhancer.module.model.LyricsDeviceOffset
import dev.amenhancer.module.model.ModuleSettings
import org.json.JSONException
import org.json.JSONObject

object ModuleSettingsSchema {
    /** Retired keys removed when loading preferences. */
    val obsoleteKeys: Set<String> = setOf(
        KEY_STANDALONE_PLAYER,
        KEY_DUAL_PANE,
        KEY_DISABLE_EDITORIAL_VIDEO_ON_TABLET,
        KEY_CJK_KARAOKE_ANIMATION_ENABLED,
        KEY_LYRIC_EFFECTS_OPTIMIZATION_ENABLED,
        KEY_LYRICS_HDR_REFERENCE,
        KEY_NAVIGATION_COMPENSATION,
        KEY_PHONE_LIQUID_GLASS_TABLET_COLLAPSE,
        KEY_TITLE_CORRECTION_TARGET_LANGUAGE,
        KEY_AUTOMATIC_LYRICS_PREFER_NATIVE,
        KEY_PHONE_LIQUID_GLASS_PANEL_BLUR_DP,
        KEY_LYRICS_MAIN_SIZE,
        KEY_LYRICS_BACKGROUND_SIZE,
        KEY_LYRICS_TRANSLATION_SIZE,
        KEY_LYRICS_PRONUNCIATION_SIZE,
        KEY_LYRICS_BACKGROUND_TRANSLATION_SIZE,
        KEY_LYRICS_BACKGROUND_PRONUNCIATION_SIZE,
        KEY_LYRICS_LINE_SPACING,
    )

    fun decode(values: Map<String, *>): ModuleSettings = decode(values, values.customLyricsManifest())

    /** Feature/animation reads never deserialize the independent legacy lyrics index. */
    fun decodeOrdinarySettings(values: Map<String, *>): ModuleSettings = decode(values, CustomLyricsManifest.empty())

    private fun decode(values: Map<String, *>, customLyricsManifest: CustomLyricsManifest): ModuleSettings = ModuleSettings(
        dualPaneHideStatusBarEnabled = values.boolean(KEY_DUAL_PANE_HIDE_STATUS_BAR, default = false),
        trimArtworkBlackBarsEnabled = values.boolean(KEY_TRIM_ARTWORK_BLACK_BARS, default = false),
        immersiveLandscapeArtworkEnabled = values.boolean(KEY_IMMERSIVE_LANDSCAPE_ARTWORK, default = true),
        phoneLiquidGlassEnabled = values.boolean(
            KEY_PHONE_LIQUID_GLASS,
            default = false,
        ),
        glassAdaptiveForegroundEnabled = values.boolean(
            KEY_GLASS_ADAPTIVE_FOREGROUND,
            default = true,
        ),
        phoneLiquidGlassBottomGapDp = values.number(KEY_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP)
            ?.coerceIn(
                ModuleSettings.MIN_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP,
                ModuleSettings.MAX_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP,
            ) ?: EnhancementDefaults.GLASS_BOTTOM_DP,
        phoneLiquidGlassDiffusionPercent = values.number(KEY_PHONE_LIQUID_GLASS_DIFFUSION_PERCENT)
            ?.let { ModuleSettings.normalizePhoneLiquidGlassDiffusionPercent(it) } ?: EnhancementDefaults.GLASS_DIFFUSION_PERCENT,
        phoneLiquidGlassMaterialStyle = GlassMaterialStyle.decode(values.string(KEY_PHONE_LIQUID_GLASS_MATERIAL_STYLE)),
        phoneLiquidGlassCollapseEnabled = values.boolean(
            KEY_PHONE_LIQUID_GLASS_COLLAPSE,
            default = true,
        ),
        phoneLiquidGlassCollapseReboundPercent = values.number(KEY_PHONE_LIQUID_GLASS_COLLAPSE_REBOUND_PERCENT)
            ?.coerceIn(
                ModuleSettings.MIN_PHONE_LIQUID_GLASS_COLLAPSE_REBOUND_PERCENT,
                ModuleSettings.MAX_PHONE_LIQUID_GLASS_COLLAPSE_REBOUND_PERCENT,
            ) ?: EnhancementDefaults.GLASS_COLLAPSE_REBOUND_PERCENT,
        phoneLiquidGlassExpandReboundPercent = values.number(KEY_PHONE_LIQUID_GLASS_EXPAND_REBOUND_PERCENT)
            ?.coerceIn(
                ModuleSettings.MIN_PHONE_LIQUID_GLASS_EXPAND_REBOUND_PERCENT,
                ModuleSettings.MAX_PHONE_LIQUID_GLASS_EXPAND_REBOUND_PERCENT,
            ) ?: EnhancementDefaults.GLASS_EXPAND_REBOUND_PERCENT,
        phoneLiquidGlassMiniReboundPercent = values.number(KEY_PHONE_LIQUID_GLASS_MINI_REBOUND_PERCENT)
            ?.coerceIn(
                ModuleSettings.MIN_PHONE_LIQUID_GLASS_MINI_REBOUND_PERCENT,
                ModuleSettings.MAX_PHONE_LIQUID_GLASS_MINI_REBOUND_PERCENT,
            ) ?: EnhancementDefaults.GLASS_MINI_REBOUND_PERCENT,
        phoneLiquidGlassMiniSinkBounceDp = values.number(KEY_PHONE_LIQUID_GLASS_MINI_SINK_BOUNCE_DP)
            ?.coerceIn(
                ModuleSettings.MIN_PHONE_LIQUID_GLASS_MINI_SINK_BOUNCE_DP,
                ModuleSettings.MAX_PHONE_LIQUID_GLASS_MINI_SINK_BOUNCE_DP,
            ) ?: EnhancementDefaults.GLASS_MINI_SINK_BOUNCE_DP,
        futureBlurEnabled = values.boolean(KEY_FUTURE_BLUR, default = true),
        lyricsLightweightMode = values.boolean(KEY_LYRICS_LIGHTWEIGHT_MODE, default = false),
        lyricsHdrGlow = values.boolean(KEY_LYRICS_HDR_GLOW, default = false),
        hideChinesePronunciation = values.boolean(KEY_HIDE_CHINESE_PRONUNCIATION, default = false),
        autoMixEnabled = values.boolean(KEY_AUTO_MIX, default = false),
        autoMixAlgorithm = AutoMixAlgorithm.decode(values.string(KEY_AUTO_MIX_ALGORITHM)),
        lyricsTypography = values.lyricsTypography(),
        forceCellularDataEntryEnabled = values.boolean(KEY_FORCE_CELLULAR_DATA_ENTRY, default = false),
        startupPagePrewarmEnabled = values.boolean(KEY_STARTUP_PAGE_PREWARM,
            default = EnhancementDefaults.STARTUP_PAGE_PREWARM_ENABLED),
        lyricBlurRadiusOffsetPx = values.number(KEY_LYRIC_BLUR_RADIUS_OFFSET)
            ?.coerceIn(
                ModuleSettings.MIN_LYRIC_BLUR_RADIUS_OFFSET_PX,
                ModuleSettings.MAX_LYRIC_BLUR_RADIUS_OFFSET_PX,
            ) ?: 0,
        appleMusicDpiOverrideDpi = ModuleSettings.normalizeAppleMusicDpi(
            values.number(KEY_APPLE_MUSIC_DPI_OVERRIDE_DPI) ?: ModuleSettings.FOLLOW_SYSTEM_APPLE_MUSIC_DPI,
        ),
        titleCorrectionEnabled = values.boolean(
            KEY_TITLE_CORRECTION_ENABLED,
            default = false,
        ),
        titleCorrectionMode = values.titleCorrectionMode(),
        globalLyricsOffsetMs = values[KEY_GLOBAL_LYRICS_OFFSET] as? Int ?: 0,
        deviceLyricsOffsets = decodeDeviceOffsets(values.string(KEY_DEVICE_LYRICS_OFFSETS)),
        customLyricsEnabled = values.boolean(
            KEY_CUSTOM_LYRICS_ENABLED,
            default = values.boolean(KEY_LEGACY_ONLINE_LYRIC_REPLACEMENT, default = false),
        ),
        automaticLyricsEnabled = values.boolean(KEY_AUTOMATIC_LYRICS_ENABLED, default = true),
        automaticLyricsSourceOrder = values.automaticLyricsSourceOrder(),
        fallbackLyricsEnabled = values.boolean(KEY_FALLBACK_LYRICS_ENABLED, default = false),
        llmLyricsEnabled = values.boolean(KEY_LLM_LYRICS_ENABLED, default = false),
        llmLyricsTransliterationEnabled = values.boolean(
            KEY_LLM_LYRICS_TRANSLITERATION_ENABLED,
            default = false,
        ),
        llmLyricsBaseUrl = ModuleSettings.normalizeLlmLyricsBaseUrl(values.string(KEY_LLM_LYRICS_BASE_URL)),
        llmLyricsApiKey = ModuleSettings.normalizeLlmLyricsApiKey(values.string(KEY_LLM_LYRICS_API_KEY)),
        llmLyricsModel = ModuleSettings.normalizeLlmLyricsModel(values.string(KEY_LLM_LYRICS_MODEL)),
        llmLyricsCustomHeaders = ModuleSettings.normalizeLlmLyricsCustomHeaders(values.string(KEY_LLM_LYRICS_CUSTOM_HEADERS)),
        llmLyricsThinkingEnabled = values.boolean(KEY_LLM_LYRICS_THINKING_ENABLED, default = false),
        llmLyricsThinkingFormat = values.llmLyricsThinkingFormat(),
        llmLyricsThinkingEffort = LlmLyricsThinkingEffort.decode(values.string(KEY_LLM_LYRICS_THINKING_EFFORT))
            .takeIf { it.supportsApiFormat(LlmLyricsApiFormat.OPENAI_COMPATIBLE) } ?: LlmLyricsThinkingEffort.DEFAULT,
        llmLyricsApiFormat = LlmLyricsApiFormat.decode(values.string(KEY_LLM_LYRICS_API_FORMAT)),
        llmLyricsGeminiThinkingEffort = LlmLyricsThinkingEffort.decode(values.string(KEY_LLM_LYRICS_GEMINI_THINKING_EFFORT))
            .takeIf { it.supportsApiFormat(LlmLyricsApiFormat.GEMINI) } ?: LlmLyricsThinkingEffort.DEFAULT,
        fontManifest = values.fontManifest(),
        customLyricsManifest = customLyricsManifest,
        schemaVersion = values.number(KEY_SCHEMA_VERSION)
            ?: ModuleConstants.CONFIG_SCHEMA_VERSION,
    )

    fun encode(settings: ModuleSettings): Map<String, Any> =
        encodeOrdinarySettings(settings) +
            encodeFontManifest(settings.fontManifest) +
            encodeCustomLyricsManifest(settings.customLyricsManifest)

    /**
     * Runtime write map for ordinary settings only. Never carries the
     * lyrics_font_* or custom_lyrics_manifest keys, so a stale ModuleSettings
     * captured before a remote-file transaction cannot overwrite a manifest
     * committed afterwards.
     */
    fun encodeOrdinarySettings(settings: ModuleSettings): Map<String, Any> {
        val values = linkedMapOf<String, Any>(
            KEY_DUAL_PANE_HIDE_STATUS_BAR to settings.dualPaneHideStatusBarEnabled,
            KEY_TRIM_ARTWORK_BLACK_BARS to settings.trimArtworkBlackBarsEnabled,
            KEY_IMMERSIVE_LANDSCAPE_ARTWORK to settings.immersiveLandscapeArtworkEnabled,
            KEY_PHONE_LIQUID_GLASS to settings.phoneLiquidGlassEnabled,
            KEY_GLASS_ADAPTIVE_FOREGROUND to settings.glassAdaptiveForegroundEnabled,
            KEY_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP to
                ModuleSettings.normalizePhoneLiquidGlassBottomGapDp(
                    settings.phoneLiquidGlassBottomGapDp,
                ),
            KEY_PHONE_LIQUID_GLASS_DIFFUSION_PERCENT to
                ModuleSettings.normalizePhoneLiquidGlassDiffusionPercent(settings.phoneLiquidGlassDiffusionPercent),
            KEY_PHONE_LIQUID_GLASS_MATERIAL_STYLE to settings.phoneLiquidGlassMaterialStyle.storageValue,
            KEY_PHONE_LIQUID_GLASS_COLLAPSE to settings.phoneLiquidGlassCollapseEnabled,
            KEY_PHONE_LIQUID_GLASS_COLLAPSE_REBOUND_PERCENT to
                ModuleSettings.normalizePhoneLiquidGlassCollapseReboundPercent(
                    settings.phoneLiquidGlassCollapseReboundPercent,
                ),
            KEY_PHONE_LIQUID_GLASS_EXPAND_REBOUND_PERCENT to
                ModuleSettings.normalizePhoneLiquidGlassExpandReboundPercent(
                    settings.phoneLiquidGlassExpandReboundPercent,
                ),
            KEY_PHONE_LIQUID_GLASS_MINI_REBOUND_PERCENT to
                ModuleSettings.normalizePhoneLiquidGlassMiniReboundPercent(
                    settings.phoneLiquidGlassMiniReboundPercent,
                ),
            KEY_PHONE_LIQUID_GLASS_MINI_SINK_BOUNCE_DP to
                ModuleSettings.normalizePhoneLiquidGlassMiniSinkBounceDp(
                    settings.phoneLiquidGlassMiniSinkBounceDp,
                ),
            KEY_FUTURE_BLUR to settings.futureBlurEnabled,
            KEY_LYRICS_LIGHTWEIGHT_MODE to settings.lyricsLightweightMode,
            KEY_LYRICS_HDR_GLOW to settings.lyricsHdrGlow,
            KEY_HIDE_CHINESE_PRONUNCIATION to settings.hideChinesePronunciation,
            KEY_AUTO_MIX to settings.autoMixEnabled,
            KEY_AUTO_MIX_ALGORITHM to settings.autoMixAlgorithm.storageValue,
            KEY_FORCE_CELLULAR_DATA_ENTRY to settings.forceCellularDataEntryEnabled,
            KEY_STARTUP_PAGE_PREWARM to settings.startupPagePrewarmEnabled,
            KEY_LYRIC_BLUR_RADIUS_OFFSET to settings.lyricBlurRadiusOffsetPx.coerceIn(
                ModuleSettings.MIN_LYRIC_BLUR_RADIUS_OFFSET_PX,
                ModuleSettings.MAX_LYRIC_BLUR_RADIUS_OFFSET_PX,
            ),
            KEY_APPLE_MUSIC_DPI_OVERRIDE_DPI to ModuleSettings.normalizeAppleMusicDpi(
                settings.appleMusicDpiOverrideDpi,
            ),
            KEY_TITLE_CORRECTION_ENABLED to settings.titleCorrectionEnabled,
            KEY_TITLE_CORRECTION_MODE to settings.titleCorrectionMode.storageValue,
            KEY_CUSTOM_LYRICS_ENABLED to settings.customLyricsEnabled,
            KEY_AUTOMATIC_LYRICS_ENABLED to settings.automaticLyricsEnabled,
            KEY_FALLBACK_LYRICS_ENABLED to settings.fallbackLyricsEnabled,
            KEY_LLM_LYRICS_ENABLED to settings.llmLyricsEnabled,
            KEY_LLM_LYRICS_TRANSLITERATION_ENABLED to settings.llmLyricsTransliterationEnabled,
            KEY_LLM_LYRICS_BASE_URL to
                ModuleSettings.normalizeLlmLyricsBaseUrl(settings.llmLyricsBaseUrl),
            KEY_LLM_LYRICS_API_KEY to
                ModuleSettings.normalizeLlmLyricsApiKey(settings.llmLyricsApiKey),
            KEY_LLM_LYRICS_MODEL to
                ModuleSettings.normalizeLlmLyricsModel(settings.llmLyricsModel),
            KEY_LLM_LYRICS_CUSTOM_HEADERS to
                ModuleSettings.normalizeLlmLyricsCustomHeaders(settings.llmLyricsCustomHeaders),
            KEY_LLM_LYRICS_THINKING_ENABLED to settings.llmLyricsThinkingEnabled,
            KEY_LLM_LYRICS_THINKING_FORMAT to settings.llmLyricsThinkingFormat.storageValue,
            KEY_LLM_LYRICS_THINKING_EFFORT to settings.llmLyricsThinkingEffort.storageValue,
            KEY_LLM_LYRICS_API_FORMAT to settings.llmLyricsApiFormat.storageValue,
            KEY_LLM_LYRICS_GEMINI_THINKING_EFFORT to settings.llmLyricsGeminiThinkingEffort.storageValue,
        )
        values.putAll(encodeGlobalLyricsOffset(settings.globalLyricsOffsetMs))
        values.putAll(encodeDeviceLyricsOffsets(settings.deviceLyricsOffsets))
        values.putAll(encodeAutomaticLyricsSourceOrder(settings.automaticLyricsSourceOrder))
        with(settings.lyricsTypography) {
            values[KEY_LYRICS_TEXT_SIZE_OFFSET] = textSizeOffsetSp.coerceIn(
                LyricsTypographyOverrides.TEXT_SIZE_OFFSET_RANGE,
            )
            values[KEY_LYRICS_LINE_SPACING_OFFSET] = lineSpacingOffsetDp.coerceIn(
                LyricsTypographyOverrides.LINE_SPACING_OFFSET_RANGE,
            )
            values[KEY_LYRICS_FONT_WEIGHT] = fontWeight.coerceIn(
                LyricsTypographyOverrides.FONT_WEIGHT_RANGE,
            )
            values[KEY_LYRICS_INLINE_PRONUNCIATION_ALIGNMENT] = inlinePronunciationAlignment.storageValue
        }
        return values
    }

    fun encodeGlobalLyricsOffset(offsetMs: Int): Map<String, Any> =
        mapOf(KEY_GLOBAL_LYRICS_OFFSET to offsetMs)

    fun encodeDeviceLyricsOffsets(offsets: Map<String, LyricsDeviceOffset>): Map<String, Any> {
        val json = JSONObject()
        offsets.forEach { (key, device) ->
            json.put(key, JSONObject().put("name", device.name).put("offsetMs", device.offsetMs))
        }
        return mapOf(KEY_DEVICE_LYRICS_OFFSETS to json.toString())
    }

    private fun decodeDeviceOffsets(raw: String): Map<String, LyricsDeviceOffset> {
        if (raw.isBlank()) return emptyMap()
        val json = try {
            JSONObject(raw)
        } catch (_: JSONException) {
            return emptyMap()
        }
        return buildMap {
            for (key in json.keys()) {
                val device = json.optJSONObject(key) ?: continue
                val name = device.opt("name") as? String ?: continue
                val offset = device.opt("offsetMs") as? Int ?: continue
                if (key.isNotBlank() && name.isNotBlank()) put(key, LyricsDeviceOffset(name, offset))
            }
        }
    }

    fun encodeAutomaticLyricsSourceOrder(order: List<String>): Map<String, Any> = mapOf(
        KEY_AUTOMATIC_LYRICS_SOURCE_ORDER to ModuleSettings.normalizeAutomaticLyricsSourceOrder(order).joinToString(","),
        KEY_SCHEMA_VERSION to ModuleConstants.CONFIG_SCHEMA_VERSION,
    )

    fun encodeFallbackLyricsEnabled(enabled: Boolean): Map<String, Any> =
        mapOf(KEY_FALLBACK_LYRICS_ENABLED to enabled)

    fun encodeAutomaticLyricsEnabled(enabled: Boolean): Map<String, Any> =
        mapOf(KEY_AUTOMATIC_LYRICS_ENABLED to enabled)

    fun encodeFontManifest(manifest: LyricsFontManifest): Map<String, Any> {
        val safe = FontManifestPolicy.sanitize(manifest)
        return linkedMapOf(
            KEY_FONT_ENABLED to safe.enabled,
            KEY_FONT_FILE_ID to safe.fileId,
            KEY_FONT_DISPLAY_NAME to safe.displayName,
            KEY_FONT_SIZE_BYTES to safe.sizeBytes,
            KEY_FONT_SHA256 to safe.sha256,
        )
    }

    fun encodeCustomLyricsManifest(manifest: CustomLyricsManifest): Map<String, Any> =
        linkedMapOf(KEY_CUSTOM_LYRICS_MANIFEST to CustomLyricsManifestCodec.encode(manifest))

    /**
     * Pointer keys point at the remote index file. They are index state, not
     * settings: never emitted by [encode] or [encodeOrdinarySettings], so an
     * ordinary settings write can never overwrite a published index pointer.
     */
    fun encodeIndexPointer(pointer: CustomLyricsIndexPointer): Map<String, Any> =
        linkedMapOf(
            KEY_CUSTOM_LYRICS_INDEX_FILE_ID to pointer.fileId,
            KEY_CUSTOM_LYRICS_INDEX_GENERATION to pointer.generation,
            KEY_CUSTOM_LYRICS_INDEX_SHA256 to pointer.sha256,
            KEY_CUSTOM_LYRICS_INDEX_SIZE_BYTES to pointer.sizeBytes,
        )

    /** Fails closed: a pointer must be complete, well-formed, and published at least once. */
    fun decodeIndexPointer(values: Map<String, *>): CustomLyricsIndexPointer? {
        val fileId = values.string(KEY_CUSTOM_LYRICS_INDEX_FILE_ID)
        val generation = values.long(KEY_CUSTOM_LYRICS_INDEX_GENERATION)
        val sha256 = values.string(KEY_CUSTOM_LYRICS_INDEX_SHA256)
        val sizeBytes = values.long(KEY_CUSTOM_LYRICS_INDEX_SIZE_BYTES)
        if (generation == null || generation < 1L) return null
        if (sizeBytes == null || sizeBytes !in 1L..CustomLyricsManifestPolicy.MAX_INDEX_BYTES.toLong()) {
            return null
        }
        if (!CustomLyricsManifestPolicy.isValidFileId(fileId)) return null
        if (!CustomLyricsManifestPolicy.isValidSha256(sha256)) return null
        return CustomLyricsIndexPointer(
            fileId = fileId,
            generation = generation,
            sha256 = sha256.lowercase(),
            sizeBytes = sizeBytes,
        )
    }

    fun hasIndexPointerValues(values: Map<String, *>): Boolean =
        indexPointerKeys.any(values::containsKey)

    /** Avoid turning an unrelated/empty remote group into a completed migration. */
    fun hasMigratableValues(values: Map<String, *>): Boolean =
        values.keys.any { it in settingKeys || it in obsoleteKeys || it in indexPointerKeys }

    /** Legacy v1 preference-string manifest, kept for pre-migration reads. */
    fun decodeLegacyCustomLyricsManifest(values: Map<String, *>): CustomLyricsManifest =
        CustomLyricsManifestCodec.decode(values.string(KEY_CUSTOM_LYRICS_MANIFEST))

    fun legacyCustomLyricsManifestRaw(values: Map<String, *>): String =
        values.string(KEY_CUSTOM_LYRICS_MANIFEST)

    private fun Map<String, *>.fontManifest(): LyricsFontManifest {
        val raw = LyricsFontManifest(
            enabled = boolean(KEY_FONT_ENABLED, default = false),
            fileId = string(KEY_FONT_FILE_ID),
            displayName = string(KEY_FONT_DISPLAY_NAME),
            sizeBytes = long(KEY_FONT_SIZE_BYTES) ?: 0L,
            sha256 = string(KEY_FONT_SHA256),
        )
        return FontManifestPolicy.sanitize(raw)
    }

    private fun Map<String, *>.customLyricsManifest(): CustomLyricsManifest =
        decodeLegacyCustomLyricsManifest(this)

    private fun Map<String, *>.titleCorrectionMode(): TitleCorrectionMode {
        val storedMode = string(KEY_TITLE_CORRECTION_MODE)
        if (storedMode.isNotBlank()) return TitleCorrectionMode.decode(storedMode)
        if (!boolean(KEY_TITLE_CORRECTION_ENABLED, default = false)) {
            return TitleCorrectionMode.ORIGINAL_HYPER
        }
        return TitleCorrectionMode.fromLegacyTargetLanguage(
            string(KEY_TITLE_CORRECTION_TARGET_LANGUAGE),
        )
    }

    private fun Map<String, *>.hasLegacyAutomaticLyricsSourceOrder(): Boolean =
        (number(KEY_SCHEMA_VERSION) ?: 0) < SOURCE_ORDER_SCHEMA_VERSION &&
            (containsKey(KEY_AUTOMATIC_LYRICS_PREFER_NATIVE) || containsKey(KEY_AUTOMATIC_LYRICS_SOURCE_ORDER))

    private fun Map<String, *>.automaticLyricsSourceOrder(): List<String> {
        val storedOrder = string(KEY_AUTOMATIC_LYRICS_SOURCE_ORDER).split(',')
        return migratedAutomaticLyricsSourceOrder(storedOrder)
            ?: ModuleSettings.normalizeAutomaticLyricsSourceOrder(storedOrder)
    }

    private fun Map<String, *>.migratedAutomaticLyricsSourceOrder(storedOrder: List<String>): List<String>? {
        if ((number(KEY_SCHEMA_VERSION) ?: 0) >= AM_LYRICS_DEFAULT_SCHEMA_VERSION) return null
        val migrateLegacyOrder = hasLegacyAutomaticLyricsSourceOrder()
        if (migrateLegacyOrder && !containsKey(KEY_AUTOMATIC_LYRICS_SOURCE_ORDER)) {
            return ModuleSettings.DEFAULT_AUTOMATIC_LYRICS_SOURCE_ORDER
        }

        val order = if (migrateLegacyOrder) {
            val legacyOrder = ModuleSettings.normalizeAutomaticLyricsSourceOrder(storedOrder + listOf(
                CustomLyricsSources.AMLL,
                CustomLyricsSources.AM_LYRICS,
                CustomLyricsSources.AM_NATIVE,
                CustomLyricsSources.LUNABEAT,
            ))
            if (boolean(KEY_AUTOMATIC_LYRICS_PREFER_NATIVE, default = true)) {
                listOf(CustomLyricsSources.AM_NATIVE) + legacyOrder.filterNot { it == CustomLyricsSources.AM_NATIVE }
            } else legacyOrder
        } else storedOrder

        if (order == PREVIOUS_DEFAULT_AUTOMATIC_LYRICS_SOURCE_ORDER) {
            return ModuleSettings.DEFAULT_AUTOMATIC_LYRICS_SOURCE_ORDER
        }
        return order.takeIf { migrateLegacyOrder }
    }

    /** Publish the migrated order and schema version before removing the legacy key. */
    fun legacyAutomaticLyricsSourceOrderMigrationValues(values: Map<String, *>): Map<String, Any> =
        values.migratedAutomaticLyricsSourceOrder(values.string(KEY_AUTOMATIC_LYRICS_SOURCE_ORDER).split(','))
            ?.let(::encodeAutomaticLyricsSourceOrder).orEmpty()

    /**
     * Returns the host-local values required before removing the v11 target
     * language key.  This is intentionally independent of the schema version:
     * an already-initialized embedded store skips remote migration, so it must
     * still be able to upgrade its own legacy value in place.
     */
    fun legacyTitleCorrectionMigrationValues(values: Map<String, *>): Map<String, Any> {
        if (!values.containsKey(KEY_TITLE_CORRECTION_TARGET_LANGUAGE) ||
            values.string(KEY_TITLE_CORRECTION_MODE).isNotBlank()
        ) {
            return emptyMap()
        }
        return linkedMapOf(
            KEY_TITLE_CORRECTION_MODE to values.titleCorrectionMode().storageValue,
            KEY_SCHEMA_VERSION to ModuleConstants.CONFIG_SCHEMA_VERSION,
        )
    }

    /** Persists the format for an old configured store without rewriting file metadata. */
    fun legacyLlmThinkingFormatMigrationValues(values: Map<String, *>): Map<String, Any> {
        if (!values.usesLegacyLlmThinkingFormat()) return emptyMap()
        return linkedMapOf(
            KEY_LLM_LYRICS_THINKING_FORMAT to LlmLyricsThinkingFormat.THINKING_TYPE.storageValue,
            KEY_SCHEMA_VERSION to ModuleConstants.CONFIG_SCHEMA_VERSION,
        )
    }

    private fun Map<String, *>.string(key: String): String = this[key] as? String ?: ""

    private fun Map<String, *>.long(key: String): Long? = when (val value = this[key]) {
        is Long -> value
        is Int -> value.toLong()
        else -> null
    }

    fun upgrade(
        storedValues: Map<String, *>,
        legacyValues: Map<String, *>,
    ): Map<String, Any>? {
        // Deliberately no AMTool key migration here: AMTool 1.2's
        // modify_locale / modify_locale_target_tag live in the private
        // "module_settings" file of the separate com.mukapp.applemusictool
        // app and are unreadable from AM++ (see AMTOOL_MODIFY_LOCALE_KEY).
        val storedVersion = storedValues.number(KEY_SCHEMA_VERSION)
        if (storedVersion != null && storedVersion >= ModuleConstants.CONFIG_SCHEMA_VERSION) return null
        val source = if (storedValues.hasSettingValue() || storedValues.hasLegacyAutomaticLyricsSourceOrder()) {
            storedValues
        } else legacyValues
        return encode(decode(source))
    }

    /** The old writer always sent thinking.type, even when its switch was off. */
    private fun Map<String, *>.usesLegacyLlmThinkingFormat(): Boolean =
        !containsKey(KEY_LLM_LYRICS_THINKING_FORMAT) &&
            (number(KEY_SCHEMA_VERSION) ?: 0) < LLM_LYRICS_THINKING_FORMAT_SCHEMA_VERSION &&
            (string(KEY_LLM_LYRICS_BASE_URL).isNotBlank() ||
                string(KEY_LLM_LYRICS_MODEL).isNotBlank() ||
                boolean(KEY_LLM_LYRICS_ENABLED, default = false) ||
                boolean(KEY_LLM_LYRICS_THINKING_ENABLED, default = false))

    private fun Map<String, *>.llmLyricsThinkingFormat(): LlmLyricsThinkingFormat =
        if (usesLegacyLlmThinkingFormat()) {
            LlmLyricsThinkingFormat.THINKING_TYPE
        } else {
            LlmLyricsThinkingFormat.decode(string(KEY_LLM_LYRICS_THINKING_FORMAT))
        }

    private fun Map<String, *>.boolean(key: String, default: Boolean): Boolean =
        this[key] as? Boolean ?: default

    private fun Map<String, *>.number(key: String): Int? = (this[key] as? Number)?.toInt()

    private fun Map<String, *>.lyricsTypography(): LyricsTypographyOverrides = LyricsTypographyOverrides(
        textSizeOffsetSp = number(KEY_LYRICS_TEXT_SIZE_OFFSET)
            ?.coerceIn(LyricsTypographyOverrides.TEXT_SIZE_OFFSET_RANGE) ?: 0,
        lineSpacingOffsetDp = number(KEY_LYRICS_LINE_SPACING_OFFSET)
            ?.coerceIn(LyricsTypographyOverrides.LINE_SPACING_OFFSET_RANGE) ?: 0,
        fontWeight = number(KEY_LYRICS_FONT_WEIGHT)
            ?.coerceIn(LyricsTypographyOverrides.FONT_WEIGHT_RANGE) ?: 0,
        inlinePronunciationAlignment = LyricsInlinePronunciationAlignment.decode(
            string(KEY_LYRICS_INLINE_PRONUNCIATION_ALIGNMENT),
        ),
    )

    private fun Map<String, *>.hasSettingValue(): Boolean = settingKeys.any(::containsKey)

    val lyricsOffsetKeys = setOf(KEY_GLOBAL_LYRICS_OFFSET, KEY_DEVICE_LYRICS_OFFSETS)

    private val settingKeys = setOf(
        KEY_DUAL_PANE_HIDE_STATUS_BAR,
        KEY_TRIM_ARTWORK_BLACK_BARS,
        KEY_IMMERSIVE_LANDSCAPE_ARTWORK,
        KEY_PHONE_LIQUID_GLASS,
        KEY_GLASS_ADAPTIVE_FOREGROUND,
        KEY_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP,
        KEY_PHONE_LIQUID_GLASS_DIFFUSION_PERCENT,
        KEY_PHONE_LIQUID_GLASS_MATERIAL_STYLE,
        KEY_PHONE_LIQUID_GLASS_COLLAPSE,
        KEY_PHONE_LIQUID_GLASS_COLLAPSE_REBOUND_PERCENT,
        KEY_PHONE_LIQUID_GLASS_EXPAND_REBOUND_PERCENT,
        KEY_PHONE_LIQUID_GLASS_MINI_REBOUND_PERCENT,
        KEY_PHONE_LIQUID_GLASS_MINI_SINK_BOUNCE_DP,
        KEY_FUTURE_BLUR,
        KEY_LYRICS_LIGHTWEIGHT_MODE,
        KEY_LYRICS_HDR_GLOW,
        KEY_HIDE_CHINESE_PRONUNCIATION,
        KEY_AUTO_MIX,
        KEY_AUTO_MIX_ALGORITHM,
        KEY_LYRICS_TEXT_SIZE_OFFSET,
        KEY_LYRICS_LINE_SPACING_OFFSET,
        KEY_LYRICS_FONT_WEIGHT,
        KEY_LYRICS_INLINE_PRONUNCIATION_ALIGNMENT,
        KEY_FORCE_CELLULAR_DATA_ENTRY,
        KEY_STARTUP_PAGE_PREWARM,
        KEY_LYRIC_BLUR_RADIUS_OFFSET,
        KEY_APPLE_MUSIC_DPI_OVERRIDE_DPI,
        KEY_TITLE_CORRECTION_ENABLED,
        KEY_TITLE_CORRECTION_MODE,
        KEY_TITLE_CORRECTION_TARGET_LANGUAGE,
        KEY_GLOBAL_LYRICS_OFFSET,
        KEY_DEVICE_LYRICS_OFFSETS,
        KEY_CUSTOM_LYRICS_ENABLED,
        KEY_AUTOMATIC_LYRICS_ENABLED,
        KEY_FALLBACK_LYRICS_ENABLED,
        KEY_AUTOMATIC_LYRICS_PREFER_NATIVE,
        KEY_AUTOMATIC_LYRICS_SOURCE_ORDER,
        KEY_LLM_LYRICS_ENABLED,
        KEY_LLM_LYRICS_TRANSLITERATION_ENABLED,
        KEY_LLM_LYRICS_BASE_URL,
        KEY_LLM_LYRICS_API_KEY,
        KEY_LLM_LYRICS_MODEL,
        KEY_LLM_LYRICS_CUSTOM_HEADERS,
        KEY_LLM_LYRICS_THINKING_ENABLED,
        KEY_LLM_LYRICS_THINKING_FORMAT,
        KEY_LLM_LYRICS_THINKING_EFFORT,
        KEY_LLM_LYRICS_API_FORMAT,
        KEY_LLM_LYRICS_GEMINI_THINKING_EFFORT,
        KEY_LEGACY_ONLINE_LYRIC_REPLACEMENT,
        KEY_FONT_ENABLED,
        KEY_FONT_FILE_ID,
        KEY_FONT_DISPLAY_NAME,
        KEY_FONT_SIZE_BYTES,
        KEY_FONT_SHA256,
        KEY_CUSTOM_LYRICS_MANIFEST,
    )

    private val indexPointerKeys = setOf(
        KEY_CUSTOM_LYRICS_INDEX_FILE_ID,
        KEY_CUSTOM_LYRICS_INDEX_GENERATION,
        KEY_CUSTOM_LYRICS_INDEX_SHA256,
        KEY_CUSTOM_LYRICS_INDEX_SIZE_BYTES,
    )

    private const val KEY_DUAL_PANE = "dual_pane_enabled"
    private const val KEY_DUAL_PANE_HIDE_STATUS_BAR = "dual_pane_hide_status_bar_enabled"
    private const val KEY_TRIM_ARTWORK_BLACK_BARS = "trim_artwork_black_bars_enabled"
    private const val KEY_IMMERSIVE_LANDSCAPE_ARTWORK = "immersive_landscape_artwork_enabled"
    private const val KEY_DISABLE_EDITORIAL_VIDEO_ON_TABLET =
        "disable_editorial_video_on_tablet"
    private const val KEY_STANDALONE_PLAYER = "standalone_player_enabled"
    private const val KEY_PHONE_LIQUID_GLASS = "phone_liquid_glass_enabled"
    private const val KEY_GLASS_ADAPTIVE_FOREGROUND = "glass_adaptive_foreground_enabled"
    private const val KEY_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP = "phone_liquid_glass_bottom_gap_dp"
    private const val KEY_PHONE_LIQUID_GLASS_PANEL_BLUR_DP = "phone_liquid_glass_panel_blur_dp"
    private const val KEY_PHONE_LIQUID_GLASS_DIFFUSION_PERCENT = "phone_liquid_glass_diffusion_percent"
    private const val KEY_PHONE_LIQUID_GLASS_MATERIAL_STYLE = "phone_liquid_glass_material_style"
    private const val KEY_PHONE_LIQUID_GLASS_COLLAPSE = "phone_liquid_glass_collapse_enabled"
    private const val KEY_PHONE_LIQUID_GLASS_TABLET_COLLAPSE = "phone_liquid_glass_tablet_collapse_enabled"
    private const val KEY_PHONE_LIQUID_GLASS_COLLAPSE_REBOUND_PERCENT =
        "phone_liquid_glass_collapse_rebound_percent"
    private const val KEY_PHONE_LIQUID_GLASS_EXPAND_REBOUND_PERCENT =
        "phone_liquid_glass_expand_rebound_percent"
    private const val KEY_PHONE_LIQUID_GLASS_MINI_REBOUND_PERCENT =
        "phone_liquid_glass_mini_rebound_percent"
    private const val KEY_PHONE_LIQUID_GLASS_MINI_SINK_BOUNCE_DP =
        "phone_liquid_glass_mini_sink_bounce_dp"
    private const val KEY_FUTURE_BLUR = "future_blur_enabled"
    private const val KEY_LYRICS_LIGHTWEIGHT_MODE = "lyrics_lightweight_mode"
    private const val KEY_LYRICS_HDR_GLOW = "lyrics_hdr_glow"
    private const val KEY_LYRICS_HDR_REFERENCE = "lyrics_hdr_reference"
    private const val KEY_HIDE_CHINESE_PRONUNCIATION = "hide_chinese_pronunciation"
    private const val KEY_AUTO_MIX = "auto_mix_enabled"
    private const val KEY_AUTO_MIX_ALGORITHM = "auto_mix_algorithm"
    private const val KEY_LYRICS_TEXT_SIZE_OFFSET = "lyrics_typography_text_size_offset_sp"
    private const val KEY_LYRICS_LINE_SPACING_OFFSET = "lyrics_typography_line_spacing_offset_dp"
    private const val KEY_LYRICS_MAIN_SIZE = "lyrics_typography_main_size_sp"
    private const val KEY_LYRICS_BACKGROUND_SIZE = "lyrics_typography_background_size_sp"
    private const val KEY_LYRICS_TRANSLATION_SIZE = "lyrics_typography_translation_size_sp"
    private const val KEY_LYRICS_PRONUNCIATION_SIZE = "lyrics_typography_pronunciation_size_sp"
    private const val KEY_LYRICS_BACKGROUND_TRANSLATION_SIZE = "lyrics_typography_background_translation_size_sp"
    private const val KEY_LYRICS_BACKGROUND_PRONUNCIATION_SIZE = "lyrics_typography_background_pronunciation_size_sp"
    private const val KEY_LYRICS_LINE_SPACING = "lyrics_typography_line_spacing_dp"
    private const val KEY_LYRICS_FONT_WEIGHT = "lyrics_typography_font_weight"
    private const val KEY_LYRICS_INLINE_PRONUNCIATION_ALIGNMENT =
        "lyrics_typography_inline_pronunciation_alignment"
    private const val KEY_STARTUP_PAGE_PREWARM = "startup_page_prewarm_enabled"
    private const val KEY_CJK_KARAOKE_ANIMATION_ENABLED = "cjk_karaoke_animation_enabled"
    private const val KEY_LYRIC_EFFECTS_OPTIMIZATION_ENABLED = "lyric_effects_optimization_enabled"
    private const val KEY_NAVIGATION_COMPENSATION = "navigation_compensation_enabled"
    private const val KEY_FORCE_CELLULAR_DATA_ENTRY = "force_cellular_data_entry_enabled"
    private const val KEY_LYRIC_BLUR_RADIUS_OFFSET = "lyric_blur_radius_offset_px"
    private const val KEY_APPLE_MUSIC_DPI_OVERRIDE_DPI = "apple_music_dpi_override_dpi"
    private const val KEY_TITLE_CORRECTION_ENABLED = "title_correction_enabled"
    private const val KEY_TITLE_CORRECTION_MODE = "title_correction_mode"
    private const val KEY_TITLE_CORRECTION_TARGET_LANGUAGE = "title_correction_target_language"
    private const val KEY_GLOBAL_LYRICS_OFFSET = "global_lyrics_offset_ms"
    private const val KEY_DEVICE_LYRICS_OFFSETS = "device_lyrics_offsets"
    private const val KEY_CUSTOM_LYRICS_ENABLED = "custom_lyrics_enabled"
    private const val KEY_FALLBACK_LYRICS_ENABLED = "fallback_lyrics_enabled"
    private const val KEY_AUTOMATIC_LYRICS_ENABLED = "automatic_lyrics_enabled"
    private const val KEY_AUTOMATIC_LYRICS_PREFER_NATIVE = "automatic_lyrics_prefer_native"
    private const val KEY_AUTOMATIC_LYRICS_SOURCE_ORDER = "automatic_lyrics_source_order"
    private const val SOURCE_ORDER_SCHEMA_VERSION = 21
    private const val AM_LYRICS_DEFAULT_SCHEMA_VERSION = 23
    private val PREVIOUS_DEFAULT_AUTOMATIC_LYRICS_SOURCE_ORDER = listOf(
        CustomLyricsSources.AM_NATIVE,
        CustomLyricsSources.AMLL,
        CustomLyricsSources.AM_LYRICS,
        CustomLyricsSources.LUNABEAT,
    )
    private const val KEY_LLM_LYRICS_ENABLED = "llm_lyrics_enabled"
    private const val KEY_LLM_LYRICS_TRANSLITERATION_ENABLED = "llm_lyrics_transliteration_enabled"
    private const val KEY_LLM_LYRICS_BASE_URL = "llm_lyrics_base_url"
    private const val KEY_LLM_LYRICS_API_KEY = "llm_lyrics_api_key"
    private const val KEY_LLM_LYRICS_MODEL = "llm_lyrics_model"
    private const val KEY_LLM_LYRICS_CUSTOM_HEADERS = "llm_lyrics_custom_headers"
    private const val KEY_LLM_LYRICS_THINKING_ENABLED = "llm_lyrics_thinking_enabled"
    private const val KEY_LLM_LYRICS_THINKING_FORMAT = "llm_lyrics_thinking_format"
    private const val KEY_LLM_LYRICS_THINKING_EFFORT = "llm_lyrics_thinking_effort"
    private const val KEY_LLM_LYRICS_API_FORMAT = "llm_lyrics_api_format"
    private const val KEY_LLM_LYRICS_GEMINI_THINKING_EFFORT = "llm_lyrics_gemini_thinking_effort"
    private const val LLM_LYRICS_THINKING_FORMAT_SCHEMA_VERSION = 20
    private const val KEY_LEGACY_ONLINE_LYRIC_REPLACEMENT = "online_lyric_replacement_enabled"
    private const val KEY_FONT_ENABLED = "lyrics_font_enabled"
    private const val KEY_FONT_FILE_ID = "lyrics_font_file_id"
    private const val KEY_FONT_DISPLAY_NAME = "lyrics_font_display_name"
    private const val KEY_FONT_SIZE_BYTES = "lyrics_font_size_bytes"
    private const val KEY_FONT_SHA256 = "lyrics_font_sha256"
    private const val KEY_CUSTOM_LYRICS_MANIFEST = "custom_lyrics_manifest"
    private const val KEY_CUSTOM_LYRICS_INDEX_FILE_ID = "custom_lyrics_index_file_id"
    private const val KEY_CUSTOM_LYRICS_INDEX_GENERATION = "custom_lyrics_index_generation"
    private const val KEY_CUSTOM_LYRICS_INDEX_SHA256 = "custom_lyrics_index_sha256"
    private const val KEY_CUSTOM_LYRICS_INDEX_SIZE_BYTES = "custom_lyrics_index_size_bytes"
    private const val KEY_SCHEMA_VERSION = "schema_version"

    /**
     * AMTool 1.2's own config keys, verified from AMTool_1.2.apk: the
     * `com.mukapp.applemusictool` module stores exactly `modify_locale` and
     * `modify_locale_target_tag` in ITS private `module_settings`
     * SharedPreferences and never writes them into the host's preferences.
     *
     * These constants are documentation only.  Android app-data isolation
     * means neither the AM++ settings process nor the Apple Music hook
     * process can open another package's private storage, so a real read
     * migration is not implementable: [decode] ignores the keys, [encode]
     * never emits them, and they must NOT be added to [settingKeys] — doing
     * so would make an AMTool-owned key look like a migrated AM++ setting.
     * A user moving from AMTool to AM++ re-enters the target language once.
     */
    internal const val AMTOOL_MODIFY_LOCALE_KEY = "modify_locale"
    internal const val AMTOOL_MODIFY_LOCALE_TARGET_TAG_KEY = "modify_locale_target_tag"
}
