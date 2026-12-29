# 贡献指南

简体中文 · [English](CONTRIBUTING.en.md)

感谢你对 **AM++** 的关注与支持！无论是反馈问题、改进文档、适配 Apple Music 新版本，还是提交代码修复与新功能，都非常欢迎。

---

## 一、贡献方向

| 方向 | 建议起点 |
|---|---|
| 反馈 Bug / 提出建议 | 使用仓库提供的 [Issue 模板](.github/ISSUE_TEMPLATE) 提交 |
| 修复问题 / 新增功能 | 先确认下文的维护基线与模块边界，再提交 Pull Request |
| 适配 Apple Music 新版本 | 阅读 [宿主适配手册](docs/host-adaptation-guide.md)、[宿主适配清单](docs/host-adaptation-checklist.md) 与 [功能保全矩阵](docs/feature-preservation.md) |
| 优化文案与双语翻译 | 阅读 [本地化说明](docs/localization.md)，在 `ModuleText.kt` 中同步维护中英文 |
| 开发独立扩展功能 | 阅读 [插件开发手册](docs/plugin-development.md) 与 [插件作者教程](docs/plugin-author-guide.md)，以 SDK v2 插件发布 |

> **维护基线**：AM++ 当前维护基线自 **Apple Music 7.0.0 正式版（1614）** 起（当前已收录版本见 [host-profiles/index.json](host-applemusic/src/main/resources/host-profiles/index.json)）。修 Bug、维护或新增功能**不再兼容 7.0.0 正式版之前的版本（6.5.x 与 7.0.0-beta）**。

---

## 二、提交 Issue

仓库已关闭空白 Issue，请根据问题类型选择对应模板（歌词、界面与排版、崩溃/未激活、新版本适配、功能建议）：

1. 提交前先搜索已有 Issue，避免重复反馈。
2. 请提供准确的 **Apple Music 版本号与 versionCode**、**AM++ 版本**、**Android 版本**、**设备形态（手机/平板）** 以及 **运行模式（LSPosed / npatch 嵌入版）**。
3. 崩溃、未激活或功能失效类问题，请尽量附带可复现步骤与相关日志。

---

## 三、架构与模块边界

提交代码前，请先了解仓库的模块职责与边界约束（CI 会通过 `scripts/verify-architecture.py` 和结构回归测试自动检查）：

| 模块 | 职责 | 边界约定 |
|---|---|---|
| `:core` | 配置 schema、歌词/字体业务、多源补全、缓存、布局与本地化文本目录 | 纯 JVM 模块，禁止引入 Android API、反射或 Xposed |
| `:host-api` | 宿主能力端口接口、歌曲身份与安装结果契约 | 仅使用接口所需 Android 类型，禁止暴露宿主混淆成员或反射 |
| `:hook-runtime` | `libxposed API 102` 接入、注册作用域与 Hook 注册记录 | 不承载 Apple Music 版本策略或具体页面逻辑 |
| `:host-applemusic` | 精确版本 profile、符号解析与宿主桥接实现 | 所有 Apple Music 私有成员、混淆映射与版本差异集中于此 |
| `:automix` | AutoMix 混音规划与 DSP / PCM 音频处理引擎 | 纯 JVM 17 Kotlin，不直接依赖 Android 或宿主混淆 |
| `:lyrics` | 独立 TTML 解析、逐字歌词视图与动画组件 | 独立于其余 AM++ 模块，由宿主桥接提供数据与时钟 |
| `:player` | 独立播放页、队列、平板双栏与展开收起动画 | 通过 `:host-api` 端口工作，不含宿主私有成员 |
| `:backdrop` / `:glass` | 液态玻璃渲染管线、背景采样与玻璃组件 | 不判断宿主版本资格；修改上游代码须同步维护溯源清单 |
| `:plugin-api` / `:plugin-runtime` | SDK v2/v1 公共协议、ZIP 插件加载、生命周期与冲突分析 | 公共协议保持稳定，不随宿主混淆变化 |
| `:app` | 功能装配、配置存储、Miuix 内嵌设置页与歌词/玻璃会话 | 经宿主端口调用能力，不自行发现混淆成员 |

### 需要特别注意的规范

- **玻璃模块上游溯源**：若修改了 `backdrop/` 或 `glass/` 中来自上游（AndroidLiquidGlass / Glasmio）的文件，必须按 [backdrop/UPSTREAM.md](backdrop/UPSTREAM.md) 同步更新文件头说明与 `backdrop/local-patches-sha256.json`，否则 CI 中的 `verify-glass-reference.py` 会失败。
- **文案本地化**：设置页与诊断文案统一放在 `core/src/main/kotlin/dev/amenhancer/module/i18n/ModuleText.kt`，新增条目须同时补全中英文并保持格式占位符一致，详见 [docs/localization.md](docs/localization.md)。
- **第三方代码与许可**：若引入或改编第三方开源代码、图标或素材，须确认其许可证与本项目（AGPL-3.0）及 [CLA](CLA.md) 兼容，保留原有版权声明，并在 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 中登记来源与许可证。
- **文档同步**：仅当架构接缝、通用适配规则或人工验收项发生变化时，同步更新 [docs/host-adaptation-guide.md](docs/host-adaptation-guide.md)、[docs/host-adaptation-checklist.md](docs/host-adaptation-checklist.md) 或 [docs/feature-preservation.md](docs/feature-preservation.md)；单次排查过程与验收日志留在 PR 说明中即可。

---

## 四、本地开发与验证

### 环境要求

- **JDK 21**（推荐 Temurin 21）
- **Android SDK 37** 与 **Build Tools 37.0.0**
- **Python 3**（用于架构、profile 与玻璃溯源校验脚本）

Debug 构建无需任何签名配置；如需本地构建 Release APK，可将 `keystore.properties.example` 复制为 `keystore.properties` 并填写签名信息（勿将私钥或 `keystore.properties` 提交到仓库）。

### 常用开发命令

开发期间可按受影响模块增量编译或跑单测，例如：

```bash
# Linux / macOS
./gradlew :core:test :host-applemusic:testDebugUnitTest :app:compileDebugKotlin
```

```powershell
# Windows
.\gradlew.bat :core:test :host-applemusic:testDebugUnitTest :app:compileDebugKotlin
```

### 提交 PR 前的完整自检

PR 的 GitHub Actions 流水线（见 [.github/workflows/build.yml](.github/workflows/build.yml)）会执行以下检查，建议提交前在本地跑通：

```bash
# 1. 上游玻璃校验、模块架构边界与宿主 profile 校验
python3 scripts/verify-glass-reference.py
python3 scripts/verify-architecture.py
python3 scripts/verify-profile-data.py
python3 -m unittest discover -s scripts/tests

# 2. 构建示例插件夹具（供插件运行时集成测试使用）
python3 scripts/build-plugin-example.py

# 3. 完整单测、Lint 与 Debug APK 构建
./gradlew test :app:lintDebug :app:lintVitalRelease :glass:lintDebug :host-applemusic:lintDebug :plugin-api:lintDebug :plugin-runtime:lintDebug :app:assembleDebug -PpluginFixture="$PWD/build/plugin-example/basic-plugin.zip"
```

Windows 下将 `python3` 替换为 `python`、`./gradlew` 替换为 `.\gradlew.bat`，并将 `$PWD` 替换为当前绝对路径即可。

---

## 五、Pull Request 流程与 CLA

1. **Fork 并新建分支**：从 `main` 拉取清晰命名的特性/修复分支（如 `fix/lyrics-offset`、`feat/tablet-layout`）。
2. **提交信息风格**：推荐使用 Conventional Commits 格式，例如：
   - `feat(lyrics): ...`
   - `fix(metadata): ...`
   - `docs(readme): ...`
   - `refactor(player): ...`
3. **填写 PR 描述**：清楚说明变更背景、修改内容与测试方式；涉及界面改动时请附对比截图或录屏。
4. **同意贡献者许可协议（CLA）**：合并前，每位贡献作者须先阅读 [AM++ 贡献者许可协议（CLA）1.0](CLA.md)，并使用自己的 GitHub 账号在 PR 中发表以下评论（中英文任选其一）：

> 我已阅读并同意 AM++ 贡献者许可协议（CLA）1.0，并有权就我的贡献作出该授权。

> I have read and agree to the AM++ Contributor License Agreement (CLA) 1.0, and I am authorized to grant the stated rights for my contributions.

---

## 六、许可证

AM++ 基于 [GNU Affero General Public License v3.0](LICENSE) 开源。向本项目提交的贡献将依据 [CLA.md](CLA.md) 及项目许可证对外发布。
