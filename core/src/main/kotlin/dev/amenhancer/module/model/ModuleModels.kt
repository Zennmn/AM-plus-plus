package dev.amenhancer.module.model

import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.config.TitleCorrectionMode
import dev.amenhancer.module.i18n.ModuleText

data class LyricsDeviceOffset(val name: String, val offsetMs: Int)

data class ModuleSettings(
    /** Hide only the status bar while the tablet dual-pane player is expanded. */
    val dualPaneHideStatusBarEnabled: Boolean = false,
    val phoneLiquidGlassEnabled: Boolean = false,
    /** Chooses black or white glass foregrounds from the sampled material. */
    val glassAdaptiveForegroundEnabled: Boolean = true,
    /** Distance in dp between the bottom-bar capsule and the screen bottom; glass-gated. */
    val phoneLiquidGlassBottomGapDp: Int = EnhancementDefaults.GLASS_BOTTOM_DP,
    /** Backdrop blur radius in dp shared by the nav panel and the mini-player. */
    val phoneLiquidGlassDiffusionPercent: Int = EnhancementDefaults.GLASS_DIFFUSION_PERCENT,
    val phoneLiquidGlassMaterialStyle: GlassMaterialStyle = EnhancementDefaults.GLASS_MATERIAL_STYLE,
    /**
     * Collapses the bottom bar and mini player while the page scrolls down, detaching the
     * search tab into its own control. Read live, so it needs no host restart.
     */
    val phoneLiquidGlassCollapseEnabled: Boolean = true,
    /**
     * Rebound amplitude while **collapsing**, as a percentage of the spring's own overshoot.
     *
     * Applies to **both** collapsed side controls — the capsule and the detached search button —
     * which share this one value so they cannot animate differently. 35 is the tuned default;
     * 0 removes the rebound and leaves the plain narrowing. Read live.
     */
    val phoneLiquidGlassCollapseReboundPercent: Int = EnhancementDefaults.GLASS_COLLAPSE_REBOUND_PERCENT,
    /**
     * Rebound amplitude while **expanding**, as a percentage.
     *
     * This is the expand spring's own overshoot, which makes each side button grow back **towards
     * the mini player** and settle. 100 is the reference (the expand spring, unfiltered); 0
     * disables the expand rebound. Read live.
     */
    val phoneLiquidGlassExpandReboundPercent: Int = EnhancementDefaults.GLASS_EXPAND_REBOUND_PERCENT,
    /**
     * Rebound amplitude of the **mini player** while collapsing and expanding, as a percentage.
     *
     * Its own setting rather than a share of the side buttons', because the mini's travel is
     * `ROW_DP + GAP_DP = 51dp` against the buttons' ~317dp: one percentage cannot serve both. At a
     * shared 100% the buttons would move 8dp (already clamped by the gap) while the mini moved
     * 1.4dp, so tuning for one visibly ruins the other. Read live.
     */
    val phoneLiquidGlassMiniReboundPercent: Int = EnhancementDefaults.GLASS_MINI_REBOUND_PERCENT,
    /**
     * How far past its resting height the mini player dips on the collapse spring's overshoot
     * before springing back, in dp. 0 disables the dip. Read live.
     */
    val phoneLiquidGlassMiniSinkBounceDp: Int = EnhancementDefaults.GLASS_MINI_SINK_BOUNCE_DP,
    val futureBlurEnabled: Boolean = true,
    val lyricsLightweightMode: Boolean = false,
    val lyricsHdrGlow: Boolean = false,
    val hideChinesePronunciation: Boolean = false,
    val autoMixEnabled: Boolean = false,
    val autoMixAlgorithm: AutoMixAlgorithm = AutoMixAlgorithm.CORE27,
    val lyricsTypography: LyricsTypographyOverrides = LyricsTypographyOverrides(),
    /** Restores native Data settings and the app's cellular availability predicate. */
    val forceCellularDataEntryEnabled: Boolean = false,
    /** Prepare native bottom-tab roots on startup; restart required, exact host opt-in only. */
    val startupPagePrewarmEnabled: Boolean = EnhancementDefaults.STARTUP_PAGE_PREWARM_ENABLED,
    val lyricBlurRadiusOffsetPx: Int = 0,
    /** Fixed logical density for Apple Music; 0 follows the system density. */
    val appleMusicDpiOverrideDpi: Int = FOLLOW_SYSTEM_APPLE_MUSIC_DPI,
    val titleCorrectionEnabled: Boolean = false,
    /** Selected metadata profile; ignored while [titleCorrectionEnabled] is false. */
    val titleCorrectionMode: TitleCorrectionMode = TitleCorrectionMode.ORIGINAL_HYPER,
    val globalLyricsOffsetMs: Int = 0,
    val deviceLyricsOffsets: Map<String, LyricsDeviceOffset> = emptyMap(),
    val customLyricsEnabled: Boolean = false,
    /** Enables background AMLL/Lunabeat/user-repository lyric completion. */
    val automaticLyricsEnabled: Boolean = true,
    /** Allow external song searches only after the primary sources have missed. */
    val fallbackLyricsEnabled: Boolean = false,
    /** Automatic provider priority, normalized against [DEFAULT_AUTOMATIC_LYRICS_SOURCE_ORDER]. */
    val automaticLyricsSourceOrder: List<String> = DEFAULT_AUTOMATIC_LYRICS_SOURCE_ORDER,
    /**
     * Translates only the selected AM native lyrics through the configured API.
     * Per-song eligibility gates live in the LLM lyrics runtime.
     */
    val llmLyricsEnabled: Boolean = false,
    /** Adds pronunciation where official or third-party lyrics lack it; independent of translation. */
    val llmLyricsTransliterationEnabled: Boolean = false,
    /** API address shared by translation, transliteration and connection checks. */
    val llmLyricsBaseUrl: String = "",
    /** Optional API key for [llmLyricsBaseUrl]. Never logged or echoed back to the host. */
    val llmLyricsApiKey: String = "",
    /** Model name requested from the configured API. */
    val llmLyricsModel: String = "",
    /** Optional HTTP headers shared by translation, transliteration and connection checks. */
    val llmLyricsCustomHeaders: String = "",
    /** Send the user-selected thinking mode to the configured compatible endpoint. */
    val llmLyricsThinkingEnabled: Boolean = false,
    /** Selects the request shape used for thinking; [LlmLyricsThinkingFormat.NONE] sends none. */
    val llmLyricsThinkingFormat: LlmLyricsThinkingFormat = LlmLyricsThinkingFormat.NONE,
    /** Retained while thinking is disabled; DEFAULT leaves the endpoint's effort unchanged. */
    val llmLyricsThinkingEffort: LlmLyricsThinkingEffort = LlmLyricsThinkingEffort.DEFAULT,
    val fontManifest: LyricsFontManifest = LyricsFontManifest.disabled(),
    val customLyricsManifest: CustomLyricsManifest = CustomLyricsManifest.empty(),
    val schemaVersion: Int = ModuleConstants.CONFIG_SCHEMA_VERSION,
    val trimArtworkBlackBarsEnabled: Boolean = false,
    /** Blend animated artwork into the backdrop on tablets and landscape phones. */
    val immersiveLandscapeArtworkEnabled: Boolean = true,
    val llmLyricsApiFormat: LlmLyricsApiFormat = LlmLyricsApiFormat.OPENAI_COMPATIBLE,
    val llmLyricsGeminiThinkingEffort: LlmLyricsThinkingEffort = LlmLyricsThinkingEffort.DEFAULT,
) {
    val activeLyricsSourceOrder: List<String>
        get() = normalizeAutomaticLyricsSourceOrder(automaticLyricsSourceOrder, fallbackLyricsEnabled)

    val glassDiffusion: Float get() = normalizePhoneLiquidGlassDiffusionPercent(phoneLiquidGlassDiffusionPercent) / 100f
    val clearGlass: Boolean get() = phoneLiquidGlassMaterialStyle == GlassMaterialStyle.CLEAR

    companion object {
        const val MIN_LYRIC_BLUR_RADIUS_OFFSET_PX = -10
        const val MAX_LYRIC_BLUR_RADIUS_OFFSET_PX = 10
        const val FOLLOW_SYSTEM_APPLE_MUSIC_DPI = 0
        const val MIN_APPLE_MUSIC_DPI = 160
        const val MAX_APPLE_MUSIC_DPI = 640
        const val MIN_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP = 0
        const val MAX_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP = 48
        const val MIN_PHONE_LIQUID_GLASS_DIFFUSION_PERCENT = 0
        const val MAX_PHONE_LIQUID_GLASS_DIFFUSION_PERCENT = 100
        const val MIN_PHONE_LIQUID_GLASS_COLLAPSE_REBOUND_PERCENT = 0
        const val MAX_PHONE_LIQUID_GLASS_COLLAPSE_REBOUND_PERCENT = 200
        const val MIN_PHONE_LIQUID_GLASS_EXPAND_REBOUND_PERCENT = 0
        const val MAX_PHONE_LIQUID_GLASS_EXPAND_REBOUND_PERCENT = 200
        const val MIN_PHONE_LIQUID_GLASS_MINI_REBOUND_PERCENT = 0
        const val MAX_PHONE_LIQUID_GLASS_MINI_REBOUND_PERCENT = 200
        const val MIN_PHONE_LIQUID_GLASS_MINI_SINK_BOUNCE_DP = 0
        const val MAX_PHONE_LIQUID_GLASS_MINI_SINK_BOUNCE_DP = 16

        /** Bounds for the stored OpenAI-compatible lyrics-translation configuration. */
        const val MAX_LLM_LYRICS_BASE_URL_LENGTH = 2048
        const val MAX_LLM_LYRICS_API_KEY_LENGTH = 4096
        const val MAX_LLM_LYRICS_MODEL_LENGTH = 256
        const val MAX_LLM_LYRICS_CUSTOM_HEADERS_LENGTH = 16 * 1024

        val DEFAULT_AUTOMATIC_LYRICS_SOURCE_ORDER: List<String> = listOf(
            CustomLyricsSources.AM_LYRICS,
            CustomLyricsSources.AM_NATIVE,
            CustomLyricsSources.AMLL,
            CustomLyricsSources.LUNABEAT,
        )

        fun normalizeAutomaticLyricsSourceOrder(
            values: List<String>,
            includeFallback: Boolean = values.any { it.trim() in CustomLyricsSources.FALLBACKS },
        ): List<String> {
            val known = DEFAULT_AUTOMATIC_LYRICS_SOURCE_ORDER.toSet()
            val normalized = values.map { it.trim() }.filter { it in known }.distinct()
            val ordered = (normalized + DEFAULT_AUTOMATIC_LYRICS_SOURCE_ORDER.filterNot { it in normalized })
                .toMutableList()
            val lunabeatIndex = ordered.indexOf(CustomLyricsSources.LUNABEAT)
            val nativeIndex = ordered.indexOf(CustomLyricsSources.AM_NATIVE)
            if (lunabeatIndex in 0 until nativeIndex) {
                // Correct old configurations without reordering the other providers.
                ordered.removeAt(lunabeatIndex)
                ordered.add(ordered.indexOf(CustomLyricsSources.AM_NATIVE) + 1, CustomLyricsSources.LUNABEAT)
            }
            if (includeFallback) {
                val tail = CustomLyricsSources.FALLBACKS
                ordered += (values.map(String::trim).filter { it in tail } + tail).distinct()
            }
            return ordered
        }

        fun isValidAppleMusicDpi(value: Int): Boolean =
            value == FOLLOW_SYSTEM_APPLE_MUSIC_DPI || value in MIN_APPLE_MUSIC_DPI..MAX_APPLE_MUSIC_DPI

        fun normalizeAppleMusicDpi(value: Int): Int =
            value.takeIf(::isValidAppleMusicDpi) ?: FOLLOW_SYSTEM_APPLE_MUSIC_DPI

        fun normalizeLlmLyricsBaseUrl(value: String): String =
            value.trim().take(MAX_LLM_LYRICS_BASE_URL_LENGTH)

        fun normalizeLlmLyricsApiKey(value: String): String =
            value.trim().take(MAX_LLM_LYRICS_API_KEY_LENGTH)

        fun normalizeLlmLyricsModel(value: String): String =
            value.trim().take(MAX_LLM_LYRICS_MODEL_LENGTH)

        fun normalizeLlmLyricsCustomHeaders(value: String): String =
            value.replace("\r\n", "\n").trim(' ', '\t', '\n')
                .take(MAX_LLM_LYRICS_CUSTOM_HEADERS_LENGTH)

        fun normalizePhoneLiquidGlassBottomGapDp(value: Int): Int =
            value.coerceIn(MIN_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP, MAX_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP)

        fun normalizePhoneLiquidGlassDiffusionPercent(value: Int): Int =
            value.coerceIn(MIN_PHONE_LIQUID_GLASS_DIFFUSION_PERCENT, MAX_PHONE_LIQUID_GLASS_DIFFUSION_PERCENT)

        fun normalizePhoneLiquidGlassCollapseReboundPercent(value: Int): Int =
            value.coerceIn(
                MIN_PHONE_LIQUID_GLASS_COLLAPSE_REBOUND_PERCENT,
                MAX_PHONE_LIQUID_GLASS_COLLAPSE_REBOUND_PERCENT,
            )

        fun normalizePhoneLiquidGlassExpandReboundPercent(value: Int): Int =
            value.coerceIn(
                MIN_PHONE_LIQUID_GLASS_EXPAND_REBOUND_PERCENT,
                MAX_PHONE_LIQUID_GLASS_EXPAND_REBOUND_PERCENT,
            )

        fun normalizePhoneLiquidGlassMiniReboundPercent(value: Int): Int =
            value.coerceIn(
                MIN_PHONE_LIQUID_GLASS_MINI_REBOUND_PERCENT,
                MAX_PHONE_LIQUID_GLASS_MINI_REBOUND_PERCENT,
            )

        fun normalizePhoneLiquidGlassMiniSinkBounceDp(value: Int): Int =
            value.coerceIn(
                MIN_PHONE_LIQUID_GLASS_MINI_SINK_BOUNCE_DP,
                MAX_PHONE_LIQUID_GLASS_MINI_SINK_BOUNCE_DP,
            )
    }
}

enum class AutoMixAlgorithm(val storageValue: String, val displayText: ModuleText) {
    CORE27("core27", ModuleText.AUTO_MIX_CORE_27),
    CORE26("core26", ModuleText.AUTO_MIX_CORE_26);

    companion object {
        fun decode(value: String): AutoMixAlgorithm =
            entries.firstOrNull { it.storageValue == value } ?: CORE27
    }
}

enum class GlassMaterialStyle(val storageValue: String, val displayText: ModuleText) {
    REGULAR("regular", ModuleText.GLASS_MATERIAL_REGULAR),
    CLEAR("clear", ModuleText.GLASS_MATERIAL_CLEAR);

    companion object {
        fun decode(value: String?): GlassMaterialStyle =
            entries.firstOrNull { it.storageValue == value } ?: EnhancementDefaults.GLASS_MATERIAL_STYLE
    }
}

/** Horizontal placement of timed inline pronunciation within a word column. */
enum class LyricsInlinePronunciationAlignment(val storageValue: String) {
    CENTERED("centered"),
    ALIGNED("aligned");

    companion object {
        fun decode(value: String?): LyricsInlinePronunciationAlignment =
            values().firstOrNull { it.storageValue == value } ?: CENTERED
    }
}

/** Zero follows the current layout's default size, spacing, and weight. */
data class LyricsTypographyOverrides(
    val textSizeOffsetSp: Int = 0,
    val lineSpacingOffsetDp: Int = 0,
    val fontWeight: Int = 0,
    val inlinePronunciationAlignment: LyricsInlinePronunciationAlignment =
        LyricsInlinePronunciationAlignment.CENTERED,
) {
    val isDefault: Boolean
        get() = textSizeOffsetSp == 0 &&
            lineSpacingOffsetDp == 0 &&
            fontWeight == 0 &&
            inlinePronunciationAlignment == LyricsInlinePronunciationAlignment.CENTERED

    companion object {
        val TEXT_SIZE_OFFSET_RANGE = -10..16
        val LINE_SPACING_OFFSET_RANGE = -12..24
        val FONT_WEIGHT_RANGE = 0..1000
    }
}

enum class LlmLyricsApiFormat(val storageValue: String) {
    OPENAI_COMPATIBLE("openai_compatible"),
    GEMINI("gemini");

    companion object {
        fun decode(value: String?): LlmLyricsApiFormat =
            entries.firstOrNull { it.storageValue == value } ?: OPENAI_COMPATIBLE
    }
}

/** OpenAI-compatible request shapes for endpoint-specific thinking controls. */
enum class LlmLyricsThinkingFormat(val storageValue: String) {
    NONE("none"),
    THINKING_TYPE("thinking_type"),
    REASONING_EFFORT("reasoning_effort");

    fun supportsEffort(effort: LlmLyricsThinkingEffort): Boolean = when (this) {
        NONE -> effort == LlmLyricsThinkingEffort.DEFAULT
        THINKING_TYPE -> effort.supportsApiFormat(LlmLyricsApiFormat.OPENAI_COMPATIBLE)
        REASONING_EFFORT -> effort == LlmLyricsThinkingEffort.DEFAULT ||
            effort == LlmLyricsThinkingEffort.LOW ||
            effort == LlmLyricsThinkingEffort.HIGH
    }

    companion object {
        fun decode(value: String?): LlmLyricsThinkingFormat =
            values().firstOrNull { it.storageValue == value } ?: NONE
    }
}

/** Stable request values shared by settings, translation and its independent cache. */
enum class LlmLyricsThinkingEffort(val storageValue: String) {
    DEFAULT("default"),
    MINIMAL("minimal"),
    LOW("low"),
    MEDIUM("medium"),
    HIGH("high"),
    XHIGH("xhigh"),
    MAX("max");

    fun supportsApiFormat(apiFormat: LlmLyricsApiFormat): Boolean = when (this) {
        DEFAULT, LOW, HIGH -> true
        MINIMAL, MEDIUM, XHIGH -> apiFormat == LlmLyricsApiFormat.GEMINI
        MAX -> apiFormat == LlmLyricsApiFormat.OPENAI_COMPATIBLE
    }

    companion object {
        fun decode(value: String?): LlmLyricsThinkingEffort =
            values().firstOrNull { it.storageValue == value } ?: DEFAULT
    }
}

/** Shared, Android-free description of the font file selected by the user. */
data class LyricsFontManifest(
    val enabled: Boolean = false,
    val fileId: String = "",
    val displayName: String = "",
    val sizeBytes: Long = 0L,
    val sha256: String = "",
) {
    companion object {
        fun disabled(): LyricsFontManifest = LyricsFontManifest()
    }
}

/** One Apple Music ID -> TTML file mapping. */
data class CustomLyricsEntry(
    val appleMusicId: Long,
    val displayName: String,
    val fileId: String,
    val sizeBytes: Long,
    val sha256: String,
    val source: String,
    val enabled: Boolean = true,
    /** True only when the automatic publisher owns this mapping; never inferred from [source]. */
    val autoManaged: Boolean = false,
    val textMatch: LyricsTextMatch? = null,
    val platformId: String? = null,
)

data class LyricsTextMatch(val title: String, val artist: String)

/** Small index shared through remote preferences; TTML bodies stay in remote files. */
data class CustomLyricsManifest(
    val entries: List<CustomLyricsEntry> = emptyList(),
) {
    companion object {
        fun empty(): CustomLyricsManifest = CustomLyricsManifest()
    }
}

object CustomLyricsSources {
    const val MANUAL = "manual"
    const val AUTO_CACHE = "auto-cache"
    const val AMLL = "amll-ttml-db"
    const val AM_LYRICS = "am-lyrics"
    const val LUNABEAT = "lunabeat-ttml-hub"
    const val QQ_MUSIC = "qq-music"
    const val NETEASE = "netease-music"
    val FALLBACKS = listOf(QQ_MUSIC, NETEASE)
    val REMOTE = setOf(AMLL, AM_LYRICS, LUNABEAT) + FALLBACKS
    /** Native Apple Music selection placeholder; never a source for publishing or saving custom lyrics. */
    const val AM_NATIVE = "am-native"
}

enum class FeatureState {
    ACTIVE,
    DISABLED,
    UNSUPPORTED,
    DEGRADED,
    FAILED,
}

data class FeatureHealth(
    val feature: String,
    val state: FeatureState,
    val message: String,
    val targetVersion: String = "",
)
