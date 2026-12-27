# `:lyrics` 模块文档

中文 | [English](README_EN.md)

`:lyrics` 模块提供 `NativeLyricsView`、TTML 歌词解析器和 `LyricSong` 数据模型，支持逐字扫光、焦点滚动、对唱、和声、间奏、Ruby 注音以及译文和音译。

## 依赖配置

模块使用 `compileSdk = 35`、`minSdk = 26` 和 JVM 17，依赖仓库需要包含 `google()` 和 `mavenCentral()`。本仓库使用的构建版本为 Gradle 8.11.1、AGP 8.7.3、Kotlin 2.1.0。

**按源码接入**

把 `lyrics/` 放入宿主工程，在 `settings.gradle.kts` 中加入 `include(":lyrics")`，在宿主模块添加：

```kotlin
dependencies {
    implementation(project(":lyrics"))
}
```

**按 AAR 接入**

在仓库根目录运行 `./gradlew :lyrics:assembleRelease`（Windows 用 `.\gradlew.bat`），把产物 `lyrics/build/outputs/aar/lyrics-release.aar` 放入宿主模块的 `libs/`，并补齐以下依赖：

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

版本与 [模块构建文件](build.gradle.kts) 一致。

## 歌词断行

ICU 判断可换行位置，BudouX 离线分析中文、日文和泰文短语。纯汉字片段参考 `LyricSong.language` 选择日文、简中或繁中模型。译文独立分词。

保留显式换行，优先减少行数，再兼顾词组完整和行宽，避免因标点留下过短的行。原文偏向均衡，翻译偏向保留短语，音译偏向空格。逐字歌词优先在词列间换行，同一句的不同唱法可按各自停顿选择断点。单列超宽时，正文和 Ruby 注音也可在列内折行，原有时码保持不变。

在后台线程调用 `NativeLyricsView.prepareSong(song)` 可提前准备断点。主线程直接设置歌曲时先按已有缓存或 ICU 排版，视图挂载后在后台完成短语分析并更新。模型无法加载时，受影响的语言沿用可用模型或 ICU。

可选调用 `lyricsView.setProtectedPhrases(listOf("周杰伦", "New York"))` 保护能放进一行的词组。按原文精确匹配，区分大小写。每次调用替换当前视图的词表，传入 `emptyList()` 清空。

## 接入示例

在主线程协程里调用 `mountLyrics`：后台解析并预处理歌词，准备好之后读取当前播放位置并挂载 View。切歌时取消旧任务，或在提交前核对曲目 ID。Compose 页面可以在 `AndroidView` 里挂载同一个 `NativeLyricsView`。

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

## 播放器同步

所有歌词和播放位置均使用同一媒体时间轴上的毫秒值。View 的方法和回调都在主线程调用。

| 宿主事件 | 调用方式 |
| --- | --- |
| 进度采样、开始播放、暂停或缓冲变化 | `syncPlayback(positionMs, playing)`。默认由组件在两次上报之间推进内部时钟。 |
| 播放时由宿主提供逐帧位置（可选） | 设置 `playbackPositionReader`，回调返回播放器的毫秒位置。返回 `null` 时保持当前歌词位置。播放状态和跳转继续通过对应方法上报。 |
| 单曲循环或外部跳转（当前无预览） | `syncPlayback(positionMs, playing, discontinuity = true)`。 |
| 用户点击歌词 | `onSeek(targetMs)` 回调原始歌词行起点，组件已切到预览状态，宿主执行一次播放器跳转。 |
| 拖动宿主进度条 | `previewSeek(targetMs)` 更新预览位置。松手后由宿主执行跳转，取消拖动时用实际位置结束预览。 |
| 跳转完成 | `confirmSeek(actualPositionMs, playing, requestedPositionMs = targetMs)`，传入播放器接受跳转后的实际位置和对应请求目标。 |
| 跳转失败或取消拖动 | `confirmSeek(actualPositionMs, playing)` 恢复到实际位置。宿主需要确保结束的是最新一次请求。 |

预览期间常规 `syncPlayback` 可以照常调用，界面会停在预览位置，直到确认或取消。点句预览超过 8 秒未确认会自动回到最近的播放器位置，进度条预览由宿主主动结束。连续点句时建议宿主给请求编号并丢弃旧回调，避免连续点同一句时无法仅靠 `requestedPositionMs` 区分。

## 主要 API

| API | 说明 |
| --- | --- |
| `TtmlLyricsParser.parse(xml, preferredLanguage)` | 挂起函数，解析 TTML 歌词。`preferredLanguage` 用于选取译文和音译，默认 `zh-Hans`。也可以传入 `TtmlLyricsOptions` 配置可选的 QRC/LRC 注解合并。 |
| `LyricSong` | 结构化歌词模型，可直接构造传入。`timing` 取值 `Word`、`Line` 或 `None`。`LyricLine.main` 和 `background` 同属一行，逐字时间和逐字音译放在各自的 `LyricVoice.tokens` 中，整句译文和音译放在对应 `LyricVoice` 上。 |
| `setSong(song, positionMs, playing)` | 切歌时安装歌词并重置时钟，传 `null` 清空。 |
| `replaceSong(song)` | 替换同一首歌的时间轴或注解，保留进行中的跳转预览和手动滚动位置。 |
| `NativeLyricsView.prepareSong(song)` | 在后台整理声部、行顺序和时间线。返回的 `PreparedSong` 可复用于多个视图，各视图独立维护播放时钟。 |
| `setPreparedSong(prepared, positionMs, playing)`、`replacePreparedSong(prepared)` | 在主线程安装或替换已预处理的歌词。 |
| `showAnnotations(translation, pronunciation)` | 分别控制译文与音译的显示。 |
| `setLightweightMode(enabled)` | 关闭距离模糊和装饰动效，保留逐字扫光。 |
| `setDistanceBlur(enabled, offsetPx)` | 独立控制距离模糊，并以像素增减模糊半径。默认启用，偏移为 0。需要 Android 12（API 31）或更新版本。 |
| `setTypography(value)` | 自定义字号、行距和左右边距，立即触发重排。 |
| `setFocusCenter(centerPx)` | 指定相对 View 顶部的焦点纵坐标（例如双栏页面里对齐封面中心）。传 `null` 使用竖屏默认位置。 |
| `setViewport(centerPx, typography)` | 合并更新焦点和排版。容器尺寸已确定时可在安装歌词前调用。 |
| `setBottomObstruction(insetPx)` | 传入底部被播放控件遮挡的像素高度，歌词和间奏会按 `height - insetPx` 裁切。传 `0` 恢复。 |
| `NativeLyricsView(context, theme, applyViewportFade)` | 可选。实现 `LyricInkTheme` 自定义字体、点击态背景和译文来源图标。边缘渐隐默认启用，宿主自带渐隐时可传 `false`。 |
| `setFontWeight(weight)`、`refreshTypeface()` | 设置字重。主题字体加载完成或替换后调用 `refreshTypeface()`，以当前播放状态重新排版。 |
| `onLyricLongPress`、`onUserScroll` | 可选。长按回调收到原始行起点，返回 `true` 表示消费事件；手动拖动列表时触发 `onUserScroll`。 |

源码入口：[NativeLyricsView](src/main/java/io/github/zennmn/lyrickt/NativeLyricsView.kt)、[TtmlLyricsParser](src/main/java/io/github/zennmn/lyrickt/NativeTtmlParser.kt)、[LyricSong](src/main/java/io/github/zennmn/lyrickt/LyricSong.kt)。

TTML 中的行内 Ruby 注音会解析到 `LyricToken.ruby`。直接构造 `LyricSong` 时，每个 `LyricRuby` 可选填 `begin` 和 `end`（毫秒）。普通音译继续使用 `pronunciation` 字段。

逐字歌词按主唱和和声的词时确定显示顺序。和声先唱时，整组提前展开，和声位于主唱上方。主唱与和声分别按各自的词时扫光。相邻逐字歌词组只要有重叠就可共同高亮。先唱完的组保持亮起，直到新组入场、间奏取得焦点或歌词结束。首尾相接时在交界处切行。没有词时的声部使用声部时间，再回退到歌词行时间。

## 自定义排版

旋转屏幕、分屏或宽屏双栏布局下，宿主可以按当前容器尺寸计算字号和边距并调用 `setTypography`：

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

| 参数 | 单位 | 默认值与说明 |
| --- | --- | --- |
| `mainTextSizeSp` | sp | 主歌词字号，定时歌词 34，纯文本 20。间奏点随主歌词字号缩放。 |
| `backgroundTextSizeSp` | sp | 和声字号，定时歌词 22，纯文本 16。 |
| `translationTextSizeSp` | sp | 主唱译文字号，定时歌词 20，纯文本 15。 |
| `pronunciationTextSizeSp` | sp | 主唱音译字号，定时歌词 20，纯文本整行音译 15。 |
| `backgroundTranslationTextSizeSp`、`backgroundPronunciationTextSizeSp` | sp | 和声译文和音译字号，定时歌词默认均为 14，纯文本默认均为 13。 |
| `inheritBackgroundAnnotationSizes` | 布尔值 | 默认 `true`。未指定和声注解字号时，继承显式设置的主唱注解字号。 |
| `textSizeOffsetSp` | sp | 默认 0。按主唱字号的变化比例缩放各声部、注解及间奏点。 |
| `lineSpacingDp` | dp | 歌词行之间的额外间距，定时歌词 20，纯文本 14。纯文本行内另有 4 dp 底部留白，默认段内行距合计约 18 dp。 |
| `lineSpacingOffsetDp` | dp | 默认 0。加到歌词行间距上，结果最低为 0。 |
| `leftContentInsetDp`、`rightContentInsetDp` | dp | 左右内容边距，定时歌词各 32，纯文本正文和创作者行各 24。 |
| `inlinePronunciationLayout` | 枚举 | 逐字内联音译列内对齐方式，默认 `CENTERED`（居中）；`AMLL` 向列起点对齐并与音译共享同一条竖直扫字线。 |

省略或传 `null` 的字段沿用默认值。字号须为有限正数，基础间距和边距须为有限非负数。两个偏移接受有限的正负数。更新后会立即重新测量和换行，手动浏览时保留当前可见锚点。传 `LyricTypography()` 可恢复默认排版。

纯文本（`timing == "None"`）按输入顺序阅读。将 `LyricLine.sectionBreakBefore` 设为 `true` 可另起一段，默认值为 `false`。TTML 解析器会标记后续非空 `<div>` 的首行。显示时，首尾空行会被丢弃，两条歌词之间的连续空行合并为一次分段。只要主唱或和声含有正文、词元文字、译文或音译，就会保留该行。段首额外留出 18 dp，默认段间距约 36 dp。创作者行使用 14 sp 字号，与上一行之间也有段间距。

新安装的纯文本歌词从顶部开始。首行上方至少留出 24 dp，启用边缘渐隐时避开顶部 10% 的渐隐区，双栏也使用顶部渐隐。末行下方在宿主遮挡区域之外另留 32 dp。纯文本行支持滚动阅读，点击和长按均不会触发歌词回调。
