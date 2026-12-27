# `:lyrics` Module Guide

[中文](README.md) | English

The `:lyrics` module provides `NativeLyricsView`, a TTML lyrics parser, and the `LyricSong` model, with support for word-by-word sweep, focus scrolling, duets, background vocals, interludes, Ruby annotations, translations, and pronunciations.

## Dependencies

The module targets `compileSdk = 35`, `minSdk = 26`, and JVM 17, with `google()` and `mavenCentral()` configured. This repository builds with Gradle 8.11.1, AGP 8.7.3, and Kotlin 2.1.0.

**Source module**

Copy `lyrics/` into your project, add `include(":lyrics")` to `settings.gradle.kts`, and add the dependency in your host module:

```kotlin
dependencies {
    implementation(project(":lyrics"))
}
```

**AAR**

Run `./gradlew :lyrics:assembleRelease` (`.\gradlew.bat` on Windows) from the repository root, copy `lyrics/build/outputs/aar/lyrics-release.aar` into your host module's `libs/`, and declare its runtime dependencies:

```kotlin
dependencies {
    implementation(files("libs/lyrics-release.aar"))
    implementation("com.google.budoux:budoux:0.10.5")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
}
```

Dependency versions match [lyrics/build.gradle.kts](build.gradle.kts).

## Line wrapping

ICU identifies line breaks and BudouX analyzes Chinese, Japanese and Thai phrases offline. For runs of Han characters without kana, `LyricSong.language` helps select the Japanese, Simplified Chinese or Traditional Chinese model. Translations are analyzed independently.

Wrapping preserves explicit breaks and minimizes the row count. Among those layouts, main lyrics favor balanced widths, translations favor intact phrases and readings favor spaces. Punctuation carries less weight beside a very short row. Timed lyrics can wrap at a different pause on each repeat. Oversized text and Ruby annotations can also wrap within a column while retaining their original timing.

Call `NativeLyricsView.prepareSong(song)` on a worker thread to prepare breaks before display. Songs set on the UI thread initially use cached breaks or ICU. Once attached, the view finishes phrase analysis in the background and refreshes the layout. If a model is unavailable, the remaining models or ICU handle that language.

Optionally call `lyricsView.setProtectedPhrases(listOf("周杰伦", "New York"))` to keep phrases together when they fit. Matching is exact and case-sensitive. Each call replaces the list for that view. Pass `emptyList()` to clear it.

## Minimal Example

Call `mountLyrics` from a main-thread coroutine. Parsing and preparation run on `Dispatchers.Default`, and the view is created and bound on the main thread. Cancel pending loads on track changes or verify the track ID before attaching. Compose screens can mount the same `NativeLyricsView` via `AndroidView`.

```kotlin
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import io.github.zennmn.lyrickt.NativeLyricsView
import io.github.zennmn.lyrickt.TtmlLyricsParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class PlaybackSample(val positionMs: Long, val playing: Boolean)

suspend fun FrameLayout.mountLyrics(
    xml: String,
    readPlayback: () -> PlaybackSample,
    requestSeek: (targetMs: Long) -> Unit,
): NativeLyricsView {
    val prepared = withContext(Dispatchers.Default) {
        NativeLyricsView.prepareSong(TtmlLyricsParser.parse(xml, preferredLanguage = "zh-Hans"))
    }
    val sample = readPlayback()
    val view = NativeLyricsView(context).apply {
        onSeek = requestSeek
        setPreparedSong(prepared, sample.positionMs, sample.playing)
    }
    addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    return view
}
```

## Playback Synchronization

All timestamps are in milliseconds on the same media timeline. View methods and callbacks run on the main thread.

| Host event | Call |
| --- | --- |
| Position sample, play, pause, or buffering change | `syncPlayback(positionMs, playing)`. By default, the view advances its own clock between samples. |
| Host position on each playing frame (optional) | Set `playbackPositionReader` to a callback that returns the player position in milliseconds. Return `null` to hold the displayed position. Continue reporting playback state and seeks through their corresponding methods. |
| Track loop or external seek (no active preview) | `syncPlayback(positionMs, playing, discontinuity = true)`. |
| User taps a lyric line | `onSeek(targetMs)` receives the original line start time. The view enters seek preview automatically; trigger a player seek in the host. |
| User drags host seek bar | `previewSeek(targetMs)` updates the preview position. Execute the seek on release, or end the preview with the actual position if cancelled. |
| Seek accepted by player | `confirmSeek(actualPositionMs, playing, requestedPositionMs = targetMs)` with the player's reported position and the requested target. |
| Seek failed or scrub cancelled | `confirmSeek(actualPositionMs, playing)` to return to the real position. Ensure you only finish the latest request. |

While a preview is active, regular `syncPlayback` updates can keep running while the display stays on the preview target until confirmed or cancelled. A tap preview times out after 8 seconds and falls back to the latest player position; scrub previews stay active until the host ends them. If a user taps multiple lines quickly, track a request ID in the host and ignore stale completions (`requestedPositionMs` cannot distinguish repeated taps on the same line).

## API Reference

| API | Description |
| --- | --- |
| `TtmlLyricsParser.parse(xml, preferredLanguage)` | Suspend function that parses TTML lyrics. `preferredLanguage` selects translations and pronunciations (default `"zh-Hans"`). Pass `TtmlLyricsOptions` for optional QRC/LRC annotation merging. |
| `LyricSong` | Structured lyric model that can be passed directly. `timing` is `"Word"`, `"Line"`, or `"None"`. `LyricLine.main` and `background` belong to the same row; word timings and inline pronunciations live in `LyricVoice.tokens`, and line-level translation/pronunciation live on `LyricVoice`. |
| `setSong(song, positionMs, playing)` | Installs a new track and resets the clock. Pass `null` to clear. |
| `replaceSong(song)` | Updates timings or annotations for the same track while keeping active seek previews and manual scroll position. |
| `NativeLyricsView.prepareSong(song)` | Compiles voice alignment, row order, and timeline off the main thread. A `PreparedSong` can be reused across view instances; each view keeps its own playback cursor. |
| `setPreparedSong(prepared, positionMs, playing)` / `replacePreparedSong(prepared)` | Installs or replaces a pre-prepared song on the main thread. |
| `showAnnotations(translation, pronunciation)` | Toggles translation and pronunciation lines independently. |
| `setLightweightMode(enabled)` | Disables distance blur and decorative motion while keeping word sweep. |
| `setDistanceBlur(enabled, offsetPx)` | Toggles distance blur and adjusts its radius in pixels. Enabled by default with a zero offset. Requires Android 12 (API 31) or newer. |
| `setTypography(value)` | Overrides text sizes, row spacing, and horizontal insets, reflowing the current lyrics immediately. |
| `setFocusCenter(centerPx)` | Sets the focus Y coordinate in pixels relative to the view top (e.g., to align with album art in a two-pane layout). Pass `null` for the default portrait anchor. |
| `setViewport(centerPx, typography)` | Updates focus center and typography together. Can be called before installing a song once container dimensions are known. |
| `setBottomObstruction(insetPx)` | Clips lyrics and interludes above bottom overlay controls (`height - insetPx`). Pass `0` to restore full height. |
| `NativeLyricsView(context, theme, applyViewportFade)` | Implement `LyricInkTheme` to supply custom typefaces, row press backgrounds, and attribution icons. Edge fading is enabled by default. Pass `false` when the host supplies its own fade. |
| `setFontWeight(weight)` / `refreshTypeface()` | Sets the font weight. Call `refreshTypeface()` after the theme loads or replaces a font to reflow the rows at the current playback state. |
| `onLyricLongPress` / `onUserScroll` | Optional callbacks. Long-press receives the original line start time and returns `true` if consumed; `onUserScroll` fires when dragging starts. |

Source entry points: [NativeLyricsView](src/main/java/io/github/zennmn/lyrickt/NativeLyricsView.kt), [TtmlLyricsParser](src/main/java/io/github/zennmn/lyrickt/NativeTtmlParser.kt), and [LyricSong](src/main/java/io/github/zennmn/lyrickt/LyricSong.kt).

Inline TTML Ruby annotations are parsed into `LyricToken.ruby`. When constructing `LyricSong` manually, each `LyricRuby` accepts optional `begin` and `end` timestamps in milliseconds. Plain romanization uses `pronunciation`.

Word-timed groups follow the earliest vocal onset. When backing vocals start first, the group opens early with the backing text above the lead. Each voice follows its own word timestamps. Any overlap in vocal timing, including a backing-vocal tail, can highlight adjacent word-timed groups together. A finished group stays highlighted until another group enters, an interlude takes focus, or the lyrics end. When one ends exactly as the next begins, the highlight passes directly to the next group. A voice without word timing uses its own time range or falls back to the line timing.

## Custom Typography

For rotation, split-screen, or wide two-pane layouts, compute sizes for the current viewport and call `setTypography` on the main thread:

```kotlin
import io.github.zennmn.lyrickt.InlinePronunciationLayout
import io.github.zennmn.lyrickt.LyricTypography

lyricsView.setTypography(
    LyricTypography(
        mainTextSizeSp = 42f,
        backgroundTextSizeSp = 28f,
        translationTextSizeSp = 22f,
        pronunciationTextSizeSp = 20f,
        lineSpacingDp = 16f,
        leftContentInsetDp = 40f,
        rightContentInsetDp = 32f,
        backgroundTranslationTextSizeSp = 16f,
        backgroundPronunciationTextSizeSp = 16f,
        inlinePronunciationLayout = InlinePronunciationLayout.CENTERED,
    ),
)
```

| Field | Unit | Default and behavior |
| --- | --- | --- |
| `mainTextSizeSp` | sp | Primary lyric text: 34 for timed lyrics, 20 for plain text. Interlude dots scale with this value. |
| `backgroundTextSizeSp` | sp | Background vocals use 22 for timed lyrics and 16 for plain text. |
| `translationTextSizeSp` | sp | Lead translations: 20 for timed lyrics, 15 for plain text. |
| `pronunciationTextSizeSp` | sp | Lead pronunciations use 20 for timed lyrics and 15 for plain-text line pronunciations. |
| `backgroundTranslationTextSizeSp` / `backgroundPronunciationTextSizeSp` | sp | Background translations and pronunciations both default to 14 for timed lyrics and 13 for plain text. |
| `inheritBackgroundAnnotationSizes` | Boolean | Defaults to `true`. Background annotations use explicitly set lead annotation sizes if they have no override of their own. |
| `textSizeOffsetSp` | sp | Defaults to 0. Scales all voices, annotations, and interlude dots in proportion to the change in lead text size. |
| `lineSpacingDp` | dp | Extra spacing between rows defaults to 20 for timed lyrics and 14 for plain text. Each plain-text row also has 4 dp of bottom padding, giving about 18 dp between lines in a paragraph. |
| `lineSpacingOffsetDp` | dp | Defaults to 0. Adds to the spacing between lyric rows, with a minimum result of 0. |
| `leftContentInsetDp` / `rightContentInsetDp` | dp | Each side defaults to 32 for timed lyrics and 24 for plain-text lyrics and their credits. |
| `inlinePronunciationLayout` | enum | Column alignment for timed inline pronunciation: `CENTERED` by default, or `AMLL` to align to the column start with a shared vertical sweep. |

Any omitted or `null` field keeps its default. Text sizes must be finite positive numbers. Base spacing and insets must be finite and nonnegative. Both offsets accept finite positive or negative values. Existing rows are remeasured and rewrapped immediately while preserving the visible anchor during manual browsing. Pass `LyricTypography()` to reset to defaults.

Plain text (`timing == "None"`) follows the input order. Set `LyricLine.sectionBreakBefore` to `true` to start a paragraph. It defaults to `false`. The TTML parser marks the first line of each subsequent nonempty `<div>`. The reader drops leading and trailing blank lines and turns one or more blank lines between lyrics into a single paragraph break. A row is retained if either voice contains text, token text, a translation, or a pronunciation. Paragraphs have an extra 18 dp above them, giving about 36 dp between paragraphs by default. Writer credits use 14 sp and the same paragraph spacing.

A newly installed plain-text song opens at the top. The first row has at least 24 dp above it and clears the top 10% fade when enabled, including in two-pane layouts. The last row has 32 dp of space above any bottom obstruction. Readers can scroll freely. Taps and long presses do not invoke lyric callbacks.
