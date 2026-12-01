# AM++ 内置 Android 歌词组件

Gradle 模块 `:lyrics` 提供原生 `NativeLyricsView`、Apple Music TTML 解析器和 `LyricSong` 数据模型。组件接收歌词和播放器时钟，负责逐字扫光、焦点、滚动、对唱、和声、间奏及译文和音译。宿主负责提供数据、挂载 View 和执行播放跳转。

本目录从 Fantastic-Android 的 `lyrics/` 模块按 2026-11-29 工作区源码引入。AM++ 版使用 AGP 9 内置 Kotlin，以普通 Kotlin 数据类提供歌词模型，并保留距离模糊、触摸命中和字体刷新等宿主扩展。Fantastic-Android 原有的 Apache 2.0 许可见 [LICENSE](LICENSE)。AMLL Core 和 `bezier-easing` 的移植来源及许可见[第三方声明](../THIRD_PARTY_NOTICES.md#fantastic-android-lyrics-renderer)。

## 添加依赖

模块使用 `compileSdk = 37`、`minSdk = 26` 和 JVM 17。项目的依赖仓库需包含 `google()` 和 `mavenCentral()`。

AM++ 已在 `settings.gradle.kts` 中包含本模块，并由 `:host-applemusic` 以源码依赖接入。构建使用仓库根目录的 Android Gradle Plugin 9.3.2 和 AGP 内置 Kotlin。

```kotlin
dependencies {
    implementation(project(":lyrics"))
}
```

**按 AAR 接入 Android 应用**时，在 AM++ 根目录运行 `.\gradlew.bat :lyrics:assembleRelease`。产物位于 `lyrics/build/outputs/aar/lyrics-release.aar`。将它放入宿主应用模块的 `libs/`，并在同一模块声明其依赖。本地 AAR 不携带传递依赖的 Gradle 元数据。Android Library 模块优先用项目依赖，或用带依赖元数据的 Maven 制品。

```kotlin
dependencies {
    implementation(files("libs/lyrics-release.aar"))
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
```

版本与 [模块构建文件](build.gradle.kts) 对应。

## 最小接入示例

从页面的主线程协程调用 `mountLyrics`。在后台解析并准备歌词，结果就绪后读取当前播放位置并挂载 View。换歌时取消旧的歌词加载任务，或在提交前检查曲目 ID。Compose 页面也可在 `AndroidView` 中挂载同一个 `NativeLyricsView`。

```kotlin
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import io.github.kid141252010.fantastic.lyrics.NativeLyricsView
import io.github.kid141252010.fantastic.lyrics.TtmlLyricsParser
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

## 播放器事件

所有歌词和播放器时间均使用同一媒体时间轴上的毫秒值。View 的方法和回调都在主线程使用。

| 宿主事件 | 调用 |
| --- | --- |
| 位置采样、开始播放、暂停或缓冲状态变化 | `syncPlayback(positionMs, playing)`。组件会在播放期间自行推进时钟，宿主按播放器事件和进度采样更新即可。 |
| 曲内循环或外部跳转，当前无预览 | `syncPlayback(positionMs, playing, discontinuity = true)`。 |
| 用户点击歌词 | `onSeek(targetMs)` 收到原始歌词行起点，组件已自动预览。宿主执行一次播放器跳转。 |
| 宿主进度条拖动 | `previewSeek(targetMs)` 更新歌词预览。松手后由宿主执行跳转，取消拖动时用实际位置结束预览。 |
| 跳转确认 | `confirmSeek(actualPositionMs, playing, requestedPositionMs = targetMs)`。传播放器接受本次跳转后报告的位置和对应请求目标。 |
| 跳转失败或拖动取消 | `confirmSeek(actualPositionMs, playing)` 恢复实际位置。宿主需确认自己结束的是最新请求。 |

预览期间，常规 `syncPlayback` 可以继续提供时钟采样，显示位置留在预览目标，直至确认或取消。点句预览 8 秒未确认会自动回到最近的播放器位置，进度条预览由宿主显式结束。连续点句时，宿主可为请求编号并丢弃旧结果。`requestedPositionMs` 只能区分不同目标，连续点同一句仍应由宿主按请求编号判断。

## 数据与展示 API

| API | 用途 |
| --- | --- |
| `TtmlLyricsParser.parse(xml, preferredLanguage)` | 挂起函数，解析完整的 Apple Music TTML。语言用于选取注解，默认 `zh-Hans`。由宿主处理解析错误及空歌词。也可传 `TtmlLyricsOptions`。 |
| `LyricSong` | 已有结构化歌词可直接传入。`timing` 使用 `Word`、`Line` 或 `None`。`LyricLine.main` 和 `background` 归属同一组，逐字时间和逐字音译放进各自的 `LyricVoice.tokens`。整句译文、音译放进对应 `LyricVoice`。有声部身份时保留 `agent`。 |
| `setSong(song, positionMs, playing)` | 换曲时安装文档并重置时钟。`setSong(null)` 清空。 |
| `replaceSong(song)` | 更新同一首歌的时间轴或注解，保留正在进行的跳转预览和手动浏览位置。 |
| `NativeLyricsView.prepareSong(song)` | 可在后台整理声部、行和时间线。已准备的文档可以复用于重新挂载的视图，每个视图独立跟踪播放时钟。 |
| `setPreparedSong(prepared, positionMs, playing)`、`replacePreparedSong(prepared)` | 在主线程安装或替换后台已准备的文档。 |
| `showAnnotations(translation, pronunciation)` | 独立控制译文与音译。 |
| `setTypography(value)` | 可选。传入宿主计算的字号、行间距和左右边距，立即安排当前歌词重排。 |
| `setDistanceBlur(enabled, offsetPx)` | 控制距离模糊。半径偏移使用物理像素，仅应用于需要模糊的歌词行。 |
| `setFocusCenter(centerPx)` | 可选。传相对 View 顶部的像素坐标，让当前歌词组对齐双栏页面的封面中心。传 `null` 使用竖屏默认焦点。 |
| `setViewport(centerPx, typography)` | 同时设置焦点和排版。宿主已拿到最终容器尺寸时，可在安装文档之前调用。 |
| `NativeLyricsView(context, theme, applyViewportFade = false)` | 父容器负责歌词渐隐时，关闭组件自带的顶部和两侧渐隐。 |
| `setBottomObstruction(insetPx)` | 可选。用底部遮挡高度裁切歌词与间奏圆点，单位为像素，暂停时也可动态更新。 |
| `hasSeekableLyricAt(x, y)` | 使用 View 本地坐标判断该处是否命中可点击跳转的歌词，用于宿主触摸分发。 |
| `NativeLyricsView(context, theme)`、`setFontWeight(weight)`、`refreshTypeface()` | 可选。实现 `LyricInkTheme` 提供字体、行点击背景和译文来源标记。后台字体就绪或替换后调用 `refreshTypeface()`，重建当前歌词行，不重装文档或重置播放会话和滚动位置。Android 12（API 31）及以上支持距离模糊。 |
| `onLyricLongPress`、`onUserScroll` | 可选。长按回调接收原始行起点，返回 `true` 表示消费事件。手动滚动回调在开始拖动时触发。 |

`LyricInkTheme.typeface()` 只在歌词行构建文字布局时读取，绘制和测量热路径不会重复解析字体。宿主可先以回退字体显示，后台字体可用后再调用 `refreshTypeface()`。

源码入口见 [NativeLyricsView](src/main/java/io/github/kid141252010/fantastic/lyrics/NativeLyricsView.kt)、[TtmlLyricsParser](src/main/java/io/github/kid141252010/fantastic/lyrics/NativeTtmlParser.kt) 和 [LyricSong](src/main/java/io/github/kid141252010/fantastic/lyrics/LyricSong.kt)。

## 自定义宽屏排版

宿主在旋转、分屏和歌词面板尺寸变化时计算所需尺寸，在主线程更新当前 View。以下数值是一个双栏布局示例。

```kotlin
import io.github.kid141252010.fantastic.lyrics.LyricTypography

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
    ),
)
```

| 参数 | 单位 | 默认值与作用 |
| --- | --- | --- |
| `mainTextSizeSp` | sp | 主歌词，定时歌词 34，纯文本 20。间奏点也随主歌词字号缩放。 |
| `backgroundTextSizeSp` | sp | XBG 和声，定时歌词 22，纯文本 20。 |
| `translationTextSizeSp` | sp | 译文，定时歌词 20，纯文本 15。显式设置时也作为和声译文字号。 |
| `pronunciationTextSizeSp` | sp | 行内和整行音译，主歌词默认 20。显式设置时也作为和声音译字号。 |
| `backgroundTranslationTextSizeSp`、`backgroundPronunciationTextSizeSp` | sp | 可选的和声注解独立字号。定时歌词默认均为 14，纯文本和声译文默认为 15。 |
| `inheritBackgroundAnnotationSizes` | 布尔值 | 默认为 `true`。设为 `false` 后，和声注解未指定独立字号时使用自身默认字号。 |
| `lineSpacingDp` | dp | 歌词行之间的额外间距，定时歌词 20，纯文本 40。折行的行高由字号决定，间奏占位自带间距。 |
| `leftContentInsetDp`、`rightContentInsetDp` | dp | 物理左、右两侧独立的内容边距，定时歌词各 32，纯文本各 16。 |
| `textSizeOffsetSp` | sp | 默认 0。对主唱基准字号施加偏移，所得比例用于各声部的正文及注解，比例最低为 0.5，计算所得字号最低为 1 sp。间奏按定时主唱字号缩放。 |
| `lineSpacingOffsetDp` | dp | 默认 0。对普通歌词行之间的额外间距施加偏移，结果最低为 0 dp。间奏沿用独立的间距规则。 |

可空尺寸省略或传 `null` 时使用默认值。字号须为有限正数，基础行距和边距须为有限非负数，两个偏移接受有限的正负值。已经在显示的歌词会重新测量、换行，并按当前播放位置绘制新的扫光。手动浏览时保留可见歌词的滚动锚点。切回默认时调用 `lyricsView.setTypography(LyricTypography())`。

`LyricInkTheme.typeface()` 仍在歌词行构建文字布局时读取。宿主在后台字体就绪或替换后调用 `refreshTypeface()`，以当前字号重建 TextPaint，不重装文档或重置播放和滚动状态。

## 现有 UI 边界

主唱、和声、译文和音译的默认字号按 Apple Music 资源基准提供。`LyricTypography` 供宿主按宽屏或分屏布局覆盖字号、行间距和内容边距；`LyricInkTheme` 负责字体、按压背景和署名图标。距离模糊上限固定为 AMLL 的 5 个像素，AM++ 的若干像素半径偏移只在启用距离模糊时叠加。

AM++ 不序列化或持久化 `LyricSong`，因此 vendored 副本使用普通 Kotlin 数据类，不应用 serialization 编译器插件，也不向宿主暴露 JSON 序列化依赖。

## 接到新宿主

宿主适配层负责在歌词页创建和挂载 `NativeLyricsView`，给它完整 TTML 或 `LyricSong`，把播放器的实际位置和状态交给 `syncPlayback`，并将 `onSeek` 接回播放器。Apple Music 升级时需要核对这些宿主入口。

上游 Fantastic 的现有挂载和时钟接线可参考 Fantastic-Android 的 `FantasticLyricsView` 与 `LyricsController`。
