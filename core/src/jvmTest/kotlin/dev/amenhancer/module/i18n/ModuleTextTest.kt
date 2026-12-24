package dev.amenhancer.module.i18n

import dev.amenhancer.module.config.CatalogLanguagePolicy
import dev.amenhancer.module.config.TitleCorrectionMode
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class ModuleTextTest {
    @Test fun `standalone mixing badge has its own Chinese label`() {
        assertEquals("智能混音", ModuleText.PLAYER_MIXING.text(locale = Locale.CHINESE))
        assertEquals("Mixing", ModuleText.PLAYER_MIXING.text(locale = Locale.ENGLISH))
        assertEquals("过渡", ModuleText.AUTO_MIX_MIXING.text(locale = Locale.CHINESE))
        assertEquals("Mixing", ModuleText.AUTO_MIX_MIXING.text(locale = Locale.ENGLISH))
    }

    @Test fun `output offset labels follow the host language and preserve the signed total`() {
        assertEquals("Bluetooth headphones", ModuleText.LYRICS_OUTPUT_BLUETOOTH.text(locale = Locale.US))
        assertEquals("蓝牙音响", ModuleText.LYRICS_OUTPUT_BT_SPEAKER.text(locale = Locale.CHINESE))
        assertEquals("Headphones · Global · 0 ms", ModuleText.LYRICS_OFFSET_SUMMARY.text(
            "Headphones", ModuleText.LYRICS_OFFSET_FOLLOWING.text("0 ms", locale = Locale.US), locale = Locale.US,
        ))
        assertEquals(" · Total −150 ms", ModuleText.LYRICS_OFFSET_TOTAL.text("−150 ms", locale = Locale.ENGLISH))
        assertEquals("内置扬声器 · 总偏移 +200 ms", "内置扬声器" +
            ModuleText.LYRICS_OFFSET_TOTAL.text("+200 ms", locale = Locale.CHINESE))
    }

    @Test fun `offset controls label directions in both languages`() {
        assertEquals("Earlier", ModuleText.LYRICS_OFFSET_DECREASE.text(locale = Locale.ENGLISH))
        assertEquals("Later", ModuleText.LYRICS_OFFSET_INCREASE.text(locale = Locale.ENGLISH))
        assertEquals("提前", ModuleText.LYRICS_OFFSET_DECREASE.text(locale = Locale.CHINESE))
        assertEquals("延后", ModuleText.LYRICS_OFFSET_INCREASE.text(locale = Locale.CHINESE))
    }

    @Test fun `Chinese locales retain the Chinese interface`() {
        for (tag in listOf("zh-CN", "zh-SG", "zh-TW", "zh-HK", "zh-Hans", "zh-Hant")) {
            assertEquals("AM++ 模块设置", ModuleText.MODULE_SETTINGS.text(locale = Locale.forLanguageTag(tag)))
        }
    }

    @Test fun `unsupported languages fall back to English`() {
        for (locale in listOf(Locale.ENGLISH, Locale.US, Locale.UK, Locale.FRENCH, Locale.JAPANESE,
            Locale.forLanguageTag("ar"), Locale.ROOT)) {
            assertEquals("AM++ module settings", ModuleText.MODULE_SETTINGS.text(locale = locale))
            assertEquals("Plugins", ModuleText.PLUGINS.text(locale = locale))
        }
    }

    @Test fun `explicit host locale is resolved again instead of cached`() {
        assertEquals("保存", ModuleText.SAVE.text(locale = Locale.CHINESE))
        assertEquals("Save", ModuleText.SAVE.text(locale = Locale.ENGLISH))
        assertEquals("保存", ModuleText.SAVE.text(locale = Locale.CHINESE))
        assertEquals("固定日本", TitleCorrectionMode.JAPAN.displayName(Locale.CHINESE))
        assertEquals("Use Japan", TitleCorrectionMode.JAPAN.displayName(Locale.ENGLISH))
    }

    @Test fun `formatting preserves song names and plugin data verbatim`() {
        val song = "我的歌 · 100% · \$x"
        assertEquals("Delete “$song” and its Apple Music ID-to-TTML mappings (2)?",
            ModuleText.DELETE_LYRICS_CONFIRM.text(song, 2, locale = Locale.ENGLISH))
        assertEquals("删除“$song”及其 2 个 Apple Music ID 的 TTML 映射？",
            ModuleText.DELETE_LYRICS_CONFIRM.text(song, 2, locale = Locale.CHINESE))
        assertEquals("Invalid relative path: assets/我的歌.txt",
            ModuleText.PLUGIN_PATH_INVALID.text("assets/我的歌.txt", locale = Locale.ENGLISH))
    }

    @Test fun `all translations have complete matching format arguments`() {
        val placeholder = Regex("%(\\d+)\\\$s")
        for (key in ModuleText.values()) {
            val englishArgs = placeholder.findAll(key.english).map { it.groupValues[1].toInt() }.toList()
            val chineseArgs = placeholder.findAll(key.chinese).map { it.groupValues[1].toInt() }.toList()
            assertEquals(key.name, englishArgs.sorted(), chineseArgs.sorted())
            assertFalse(key.name, key.english.any { it in '\u3400'..'\u9fff' })
            assertTrue(key.name, key.english.isNotBlank())
            assertTrue(key.name, key.chinese.isNotBlank())
            val count = englishArgs.maxOrNull() ?: 0
            assertEquals(key.name, (1..count).toList(), englishArgs.distinct().sorted())
            val args = (1..count).map { "ARG_$it" }.toTypedArray()
            for (locale in listOf(Locale.ENGLISH, Locale.CHINESE)) {
                val rendered = key.text(*args, locale = locale)
                assertFalse(key.name, placeholder.containsMatchIn(rendered))
                args.forEach { assertTrue(key.name, rendered.contains(it)) }
            }
        }
    }

    @Test fun `locale selection leaves catalog language and storage values intact`() {
        assertEquals("mainland_china", TitleCorrectionMode.MAINLAND_CHINA.storageValue)
        assertEquals("zh-Hans-CN", TitleCorrectionMode.MAINLAND_CHINA.catalogLanguage)
        assertEquals("Unchanged (follow Apple Music)", CatalogLanguagePolicy.displayName(null, Locale.ENGLISH))
        assertEquals("不改写（跟随 Apple Music）", CatalogLanguagePolicy.displayName(null, Locale.CHINESE))
        assertEquals("Japanese (ja-JP)", CatalogLanguagePolicy.displayName("ja-JP", Locale.ENGLISH))
    }
}
