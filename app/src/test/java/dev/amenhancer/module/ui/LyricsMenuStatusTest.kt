package dev.amenhancer.module.ui

import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.lyrics.LlmLyricsConfig
import dev.amenhancer.module.lyrics.LlmLyricsPhase
import dev.amenhancer.module.lyrics.LlmLyricsStatusSnapshot
import dev.amenhancer.module.model.ModuleSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LyricsMenuStatusTest {
    private val settings = ModuleSettings(
        customLyricsEnabled = true, automaticLyricsEnabled = true,
        llmLyricsEnabled = true, llmLyricsTransliterationEnabled = true,
        llmLyricsBaseUrl = "https://example.invalid/v1", llmLyricsModel = "current",
    )
    private val config = LlmLyricsConfig.fromSettings(settings)
    private val status = LlmLyricsStatusSnapshot(
        appleMusicId = 7L, songTitle = "Song", model = "reported", configurationKey = config.hashCode(),
        translation = LlmLyricsPhase.NATIVE_ONLY, transliteration = LlmLyricsPhase.EXISTS,
    )

    @Test fun `existing pronunciation is visible even when translation requires native lyrics`() {
        val result = resolveLlmLyricsStatus(settings, config, status, 7L)
        assertEquals(ModuleText.LLM_MENU_HAS_TRANSLITERATION, result.menuSummary())
        assertEquals(LlmLyricsPhase.NATIVE_ONLY, result.translation)
        assertEquals("reported", result.model)
    }

    @Test fun `old song and old configuration cannot fill the current menu`() {
        for (old in listOf(status.copy(appleMusicId = 6L), status.copy(configurationKey = config.hashCode() + 1))) {
            val result = resolveLlmLyricsStatus(settings, config, old, 7L)
            assertEquals(ModuleText.LLM_STATUS_WAITING, result.menuSummary())
            assertEquals("current", result.model)
            assertNull(result.songTitle)
        }
    }

    @Test fun `ongoing requests and failures stay visible alongside a completed track`() {
        val partial = status.copy(translation = LlmLyricsPhase.CACHED)
        assertEquals(ModuleText.LLM_MENU_TRANSLITERATING,
            partial.copy(transliteration = LlmLyricsPhase.GENERATING).menuSummary())
        assertEquals(ModuleText.LLM_MENU_FAILED, partial.copy(transliteration = LlmLyricsPhase.AUTH_FAILED).menuSummary())
        assertEquals(ModuleText.LLM_MENU_COMPLETE, partial.copy(transliteration = LlmLyricsPhase.READY).menuSummary())
    }

    @Test fun `disabled translation does not hide independent transliteration`() {
        val manual = settings.copy(customLyricsEnabled = false, automaticLyricsEnabled = false)
        val result = resolveLlmLyricsStatus(manual, config, status, 7L)
        assertEquals(LlmLyricsPhase.REQUIRES_AUTO, result.translation)
        assertEquals(ModuleText.LLM_MENU_HAS_TRANSLITERATION, result.menuSummary())
        val off = manual.copy(llmLyricsEnabled = false, llmLyricsTransliterationEnabled = false)
        assertEquals(ModuleText.LLM_MENU_OFF, resolveLlmLyricsStatus(off, config, status, 7L).menuSummary())
    }
}
