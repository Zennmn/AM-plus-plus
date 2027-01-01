<p align="center">
  <img src="docs/images/am-plus-plus-logo-source.svg" alt="AM++" width="104" />
</p>

<h1 align="center">AM++</h1>

<p align="center">
  <strong>Apple Music for Android 增强模块</strong>
</p>

<p align="center">
  简体中文 · <a href="README.en.md">English</a>
</p>

<p align="center"><a href="https://github.com/Zennmn/AM-plus-plus/releases/latest"><img src="https://img.shields.io/github/v/release/Zennmn/AM-plus-plus?style=flat-square&color=F45F6B" alt="Release" /></a> <a href="https://github.com/Zennmn/AM-plus-plus/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/Zennmn/AM-plus-plus/build.yml?style=flat-square&label=build" alt="Build" /></a> <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 8.0+" /> <img src="https://img.shields.io/badge/libxposed-API%20102-7F52FF?style=flat-square" alt="libxposed API 102" /> <a href="LICENSE"><img src="https://img.shields.io/github/license/Zennmn/AM-plus-plus?style=flat-square" alt="License" /></a> <a href="#支持项目"><img src="https://img.shields.io/badge/支持项目-微信赞赏-E3B341?style=flat-square&logo=wechat&logoColor=white" alt="微信赞赏支持项目" /></a></p>

<p align="center">
  没有 Root 或 LSPosed？直接使用免 Root 的 <a href="https://github.com/Zennmn/AM-plus-plus/releases/tag/embedded"><strong>npatch 嵌入版</strong></a>
</p>

<p align="center">
  <img src="docs/images/hero-showcase.png" alt="AM++ 平板横屏双栏播放器与手机端液态玻璃底栏" width="100%" />
</p>

<br />

## 动效预览

<div align="center">
<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/images/demo-liquid-glass.gif" alt="液态玻璃底栏与滚动收缩动画" width="250" /><br />
      <strong>液态玻璃底栏</strong><br />
      <sub>折射反色 · 滚动收缩 · 弹簧回弹</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/demo-automix.gif" alt="AutoMix 自动混音与封面溶解过渡" width="250" /><br />
      <strong>AutoMix 自动混音</strong><br />
      <sub>节拍过渡 · 拂晓进度条 · 封面溶解</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/demo-ruby-lyrics.gif" alt="逐字扫光与日语假名注音" width="250" /><br />
      <strong>逐字扫光与注音</strong><br />
      <sub>Ruby 振假名 · 罗马音 · 双向模糊</sub>
    </td>
  </tr>
</table>
</div>

## 歌词引擎与实时补全

<p align="center">
  <img src="docs/images/lyrics-showcase.png" alt="逐字辉光、日文音译、左右对唱排版与播放页歌词菜单" width="100%" />
</p>

- **独立歌词组件**：双向渐变模糊（可调半径）、CJK 长尾辉光与逐字扫光、左右对唱排版、Ruby 振假名与罗马音注音；支持字号 / 行距 / 字重微调，并可导入任意 TTF / OTF 字体。
- **多源自动补全** 支持手动 **TTML**、**AM-Lyrics**、**AMLL** 和 **Lunabeat**，按歌名和歌手查找时优先使用地区修正结果。可在播放页的「歌词菜单」或「歌词管理 → 自动实时补全」开启 **QQ 音乐与网易云音乐**。原生没有逐字歌词且其他来源未命中时才自动查这两个平台，也可在歌词菜单里手动匹配版本。支持 ZIP 备份恢复和缓存管理。
- **LLM 翻译与音译** 接入 OpenAI 兼容接口，为官方、QQ 音乐和网易云音乐歌词补全译文。QQ 音乐和网易云音乐的中文歌可单独翻译外语段落。所有歌词源均支持按行补全音译，纯英文行在本地处理，隐藏中文音译时可保留粤拼。生成结果在本地缓存。
- **播放页歌词菜单**：随时切换当前歌曲来源、查看 LLM 生成状态、毫秒级调整歌词时间偏移。

## 界面、混音与细节

- **液态玻璃界面（Android 13+）**：手机与横屏平板双端适配，提供「常规 / 清透」双材质、扩散强度调节、背景自动反色，以及可微调回弹幅度的 iOS 同款滚动收缩动画。
- **AutoMix 自动混音**：基于 Apple 原生风格规划与无损变速滤波引擎，为支持的歌曲匹配节拍进行无缝混音过渡，配合拂晓进度条光效与双封面溶解。
- **平板横屏双栏**：播放控件与实时歌词并排展示，支持液态玻璃翻译菜单与展开隐藏状态栏。
- **系统级细节**：恢复原生蜂窝数据入口、Apple Music 独立内部 DPI、导航一级页面启动预热。

### 歌曲名地区修正

按歌曲原地区、中国大陆或日本还原原始歌名与艺人名，覆盖歌单列表与 Compose 艺人页：

<p align="center">
  <img src="docs/images/title-correction.png" alt="歌曲名地区修正前后对比" width="660" />
</p>

## 模块设置与插件

模块无独立桌面图标，安装后直接在 **Apple Music → 设置 → AM++ 模块设置** 中管理全部选项。

<p align="center">
  <img src="docs/images/settings-showcase.png" alt="平板与手机端 Miuix 风格模块设置页" width="100%" />
</p>

内置 **SDK v2 插件系统**，支持导入 ZIP 插件扩展功能，兼容 v1 插件，支持原生库、链式 Hook、优先级、ART 反优化以及接管指定内置功能。编写插件请参阅 [插件开发手册](docs/plugin-development.md) 与 [插件作者教程](docs/plugin-author-guide.md)。

## 安装

当前维护基线为 **Apple Music 7.0.0（1614）– 7.1.0（1635）**。

**Xposed 模块（推荐）** — 需要支持 `libxposed API 102` 的框架（如 LSPosed）：
1. 从 [Releases](https://github.com/Zennmn/AM-plus-plus/releases/latest) 下载并安装 AM++ APK。
2. 在 LSPosed 中启用 **AM++**，作用域仅勾选 **Apple Music**（`com.apple.android.music`）。
3. 强制停止并重新打开 Apple Music，在设置中找到 **AM++ 模块设置**。

**npatch 嵌入版（免 Root）** — 从 [embedded](https://github.com/Zennmn/AM-plus-plus/releases/tag/embedded) 按对应 Apple Music 版本号下载安装，无法与官方版共存。

<details>
<summary><strong>从源码构建与参与开发</strong></summary>

<br />

需要 **JDK 21**、**Android SDK 37** 与 **Build Tools 37.0.0**。构建 Release APK 前，将 `keystore.properties.example` 复制为 `keystore.properties` 并填写签名配置（Debug 构建无需配置）。

```bash
# Linux / macOS
./gradlew test :app:lintDebug :app:lintVitalRelease :app:assembleRelease
```

```powershell
# Windows
.\gradlew.bat test :app:lintDebug :app:lintVitalRelease :app:assembleRelease
```

产物输出至 `app/build/outputs/apk/release/app-release.apk`。

- 开发与版本适配文档：[文档目录](docs/README.md) · [宿主适配手册](docs/host-adaptation-guide.md) · [TTML 格式说明](docs/apple-music-ttml-format.md)
- 欢迎提交 Issue 与 Pull Request；提交前请阅读 [贡献指南](CONTRIBUTING.md) 与 [贡献者许可协议（CLA）](CLA.md)。

</details>

## 致谢与许可

AM++ 基于 [GNU Affero General Public License v3.0](LICENSE) 开源，完整第三方许可声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

感谢以下上游开源项目：
[AndroidLiquidGlass / Backdrop](https://github.com/Kyant0/AndroidLiquidGlass) · [Glasmio](https://github.com/NEORUAA/Glasmio) · [AMLL Core](https://github.com/amll-dev/applemusic-like-lyrics) · [MelismaKit](https://github.com/kmgcc/melismakit) · [Miuix](https://github.com/compose-miuix-ui/miuix) · [HyperLyrics-Enhanced](https://github.com/juren233/HyperLyrics-Enhanced)

## Star History

<p align="center">
  <a href="https://www.star-history.com/?repos=Zennmn%2FAM-plus-plus&amp;type=date">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=Zennmn/AM-plus-plus&amp;type=date&amp;theme=dark" />
      <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=Zennmn/AM-plus-plus&amp;type=date" />
      <img src="https://api.star-history.com/chart?repos=Zennmn/AM-plus-plus&amp;type=date" alt="Star History Chart" width="780" />
    </picture>
  </a>
</p>

## 支持项目

AM++ 完全免费开源。如果它让你的听歌体验更好了一点，欢迎请作者喝杯咖啡（纯属自愿，不影响任何功能）。

<p align="center">
  <a href="docs/images/wechat-appreciation.png">
    <img src="docs/images/wechat-appreciation.png" alt="微信赞赏码" width="240" />
  </a>
</p>
