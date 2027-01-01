# Apple Music 宿主适配手册

本手册供维护者为具体 Apple Music 构建建立和维护 AM++ 接入。适配身份取实际宿主 `packageName` 与 `TargetBuild` 的 `versionName`、`versionCode`；正式版、beta 和同名不同构建分别处理。

| 要解决的问题 | 阅读位置 |
|---|---|
| 适配一个新构建 | [版本资料与解析](#profile-contracts) → [适配流程](#adaptation-workflow) → 对应页面族与功能域 |
| 修改业务、交互或渲染策略 | [架构边界](#architecture)及对应功能域的“通用维护”；只改混淆映射时不重写这些策略 |
| 逐项提供证据、登记缺口 | [适配清单](host-adaptation-checklist.md)，复制到任务记录填写 |
| 确认用户可见行为与人工场景 | [功能保全矩阵](feature-preservation.md)，按精确构建和设备记录结果 |

精确版本、混淆名字、完整描述符、资格和该构建的证据以 [host-profiles](../host-applemusic/src/main/resources/host-profiles/) 为准；必需角色和类型关系以对应 Contract / Inventory 为准。手册说明角色语义与维护方法，清单登记证据与判定，矩阵集中人工场景。单次分析、构建日志与实际验收结果保存在任务记录中。

<a id="scope"></a>

## 1. 版本准入与能力资格

实际宿主的版本信息由 [TargetBuildLookup.targetBuild](../host-applemusic/src/main/java/dev/amenhancer/module/hook/TargetBuildLookup.kt) 按 `packageName` 查询包信息读取，并以实际 `packageName`、`versionName`、`versionCode` 构造 `TargetBuild`。[AppleMusicHostProfiles](../host-applemusic/src/main/java/dev/amenhancer/host/applemusic/AppleMusicHostProfiles.kt) 只按精确 `versionName`+`versionCode` 选择共享 profile，生产入口另检查 `productionEnabled`。文件名为 `<versionName>-<versionCode>.json`，同一组合在 `index.json` 中只登记一次。HLE 按当前档案的目标顺序解析。`profile.packageName` 描述原包及内部类、方法、资源命名空间，不是运行时包名白名单。

精确生产档案满足 `supportsPlayer` 时，独立播放器默认接管展开页，平板宽屏默认双栏。两者均无独立开关。隐藏状态栏是单独的显示偏好，关闭它仍保留双栏。

本规则只覆盖 Android 安装包名（application ID）变化；内部类、方法和资源命名空间保持原包，其他改包行为不获得兼容。实际安装包名只用于身份、版本和组件。

生产准入、能力可用和人工通过分别判断：

1. 精确 `versionName`+`versionCode` 组合已登记且生产入口启用，才允许模块接入。
2. 功能按当前 profile 的能力位、独立契约、设置、Android API 和设备形态共同判断。组件只在声明精确契约的生产构建安装，启用与否以安装结果及实际挂载为准。
3. 成员解析与 Hook 安装成功只说明该阶段就绪，不能代替页面完成、显示结果或人工验收。`productionEnabled` 与 `runtimeVerified` 各自依据实际证据维护，局部反馈不扩展为整个构建通过。


最低支持和维护基线为 Apple Music `7.0.0` 正式版（1614）。确认当前构建使用 `fragment-content` 的入口、生命周期和实际布局后，再按完整版本元组核对资格。独立播放器安装或挂载失败时按窗口会话恢复原生展开。

<a id="architecture"></a>

## 2. 架构与改动位置

| 模块 | 职责 | 适配边界 |
|---|---|---|
| `core` | 配置模型、歌词/字体业务、来源、缓存、布局和会话策略 | 保持 JVM 业务，不引入 Android、反射或 Xposed |
| `host-api` | 宿主能力、歌曲身份、语义区域、配置读取、安装结果与可关闭订阅 | 可使用接口所需的 Android SDK 类型；不暴露混淆成员、反射或宿主 AndroidX |
| `hook-runtime` | Xposed 接入、注册作用域、通用调用缓存、Hook 注册记录 | 不承载 Apple Music 版本策略或业务页面 |
| `host-applemusic` | profile、符号与独立契约解析、歌词、设置、播放器、导航、元数据适配 | 私有成员和页面族差异集中于此，含原生位移读取与 Compose 边界识别 |
| `lyrics` | TTML 解析、歌词视图与动画 | 由 `host-applemusic` 提供文档、生命周期和媒体时钟。组件独立于 AM++ 的其余 Gradle 模块 |
| `player` | 独立播放页、队列、歌词布局、展开与收起动画 | 通过播放端口和窗口几何工作，宿主私有成员留在适配层 |
| `app` | 功能装配、配置存储、设置界面、歌词服务与玻璃会话 | 经宿主能力/端口使用功能，不自行发现混淆成员 |
| `glass` / `backdrop` | 材质、几何呈现、背景采样 | 不判断 Apple Music 版本资格；本地上游补丁按来源说明维护 |
| `plugin-api` / `plugin-runtime` | 公共 SDK、导入加载、生命周期与冲突分析 | 公共协议不随宿主混淆变化；冲突分析使用通用注册记录 |

部分模块共享 `dev.amenhancer.module.hook` 等包名，代码归属以目录和 Gradle 依赖为准。定位入口时同时记录模块路径，不能仅凭 import 判断边界。

### 2.1 装配与执行链

[HookEntry](../app/src/main/java/dev/amenhancer/module/hook/HookEntry.kt) 在 Application 资源准备前按实际宿主 `packageName` 完成一致性校验，保留首次加载（`isFirstPackage`）与声明主进程过滤，再完成精确版本门禁、配置迁移/绑定与 DPI 接入。[FeatureInstallation](../app/src/main/java/dev/amenhancer/module/hook/FeatureInstallation.kt) 分开资源注册和 Application 后的能力安装；[AppleMusicAssembly](../app/src/main/java/dev/amenhancer/module/hook/AppleMusicAssembly.kt) 装配歌词服务，[AppleMusicHostFactory](../host-applemusic/src/main/java/dev/amenhancer/module/hook/AppleMusicHostFactory.kt) 将当前 profile、ClassLoader 与服务注入 [TargetAdaptation](../host-api/src/main/java/dev/amenhancer/module/hook/TargetAdaptation.kt)。

`AppleMusicHostFactory` 按精确档案装配播放、歌词、设置及元数据。`StandalonePlayback` 连接宿主浏览器和播放服务，`StandalonePlayerSession` 管理窗口中的独立层、输入及原生交接。导航与 Mini 仍由 `fragmentChrome` 提供锚点。沿安装计划分别核对资源、服务和视图绑定。

### 2.2 改动分流

| 实际变化 | 修改与复核范围 |
|---|---|
| 混淆名、类型别名、资源名变化，语义不变 | 当前精确 profile 与证据；复核相关角色、资源和适用功能 |
| 参数、返回、模型关系或调用语义变化 | 对应 Contract、解析器和调用处；同步必需角色与离线覆盖 |
| 生命周期、线程、原生发布或布局覆盖变化 | 对应 Runtime / Coordinator / Session，重新确认归属、失效、恢复与降级 |
| 来源、缓存、设置或渲染策略变化 | `core` / `app` / `glass` 中的策略与对应通用维护规则、行为矩阵；宿主私有变化仍在适配层 |
| 新页面族或不兼容协议 | 独立分析其接缝及契约版本，不能默认套入旧工厂或冒用原 schema |

内部职责沿用现有结构：**Contract** 解析并校验成员、资源和类型关系；**Runtime / Coordinator** 注册 Hook、管理活动宿主与能力；**Session / Binding** 持有视图、监听、延迟任务与属性恢复。普通版本适配复用业务规则，避免另建固定旧映射与新映射两条活动路径。

<a id="profile-contracts"></a>

## 3. 版本资料、解析与成员证据

### 3.1 profile 归属

| 区域 | 应表达的宿主事实 |
|---|---|
| 身份、资格与证据 | `id`、`packageName`（原包）/`versionName`+`versionCode`、`family`、`productionEnabled`、`profileRevision`、`capabilities`、`evidence`、`knownDegradations` |
| `indexed` | 符号映射及适用的 `methodContracts` / `fieldContracts` |
| `hookTargets` / `catalogQueryRenames` | HLE 入口、签名/调用方约束、`runtimeMemberNames`、目录查询映射 |
| `settings` | 原生设置模型、分类和动作。由 `settings.members` 声明完整的偏好列表与 Compose 入口 |
| `standalonePlayer` | 播放命令与事件、队列身份、封面、音质、动作、视频、歌词模型、返回手势与原生面板交接 |
| `fragmentChrome` | 手机及平板导航、Mini、抽屉、背景采样、滑动与 BottomSheet 状态及资源 |
| `lyricResultSubmission` / `lyricPronunciation` | 当前请求的结果与指针、官方发音请求 |
| `lyricsComponentLocalClock` | 本机路由、精确位置供应者及微秒读数 |
| `lyricsComponentPresentation` / `lyricsMenu` | 两个注解偏好写入方法、歌词菜单末端图标 |
| `autoMix` | 共享 [auto-mix-v1.json](../host-applemusic/src/main/resources/host-profiles/auto-mix-v1.json) 的音频与过渡采样契约 |
| `startupPagePrewarm` / `metadataPresentation` | 独立预热的成员与通用元数据行接缝 |
| `verification` / 匹配策略 | 离线描述符/资源证据、`ambiguityPolicy` |

JSON 保存宿主事实，参数变换、线程、回退和生命周期策略由 Kotlin 实现。共享 profile 只按精确 `versionName`+`versionCode` 选择；`profile.packageName` 描述原包及内部类、方法、资源命名空间，实际运行时包名由 `TargetBuild` 单独记录。profile schema、各独立契约的版本字段和应用配置 schema 分别维护，以当前解析器及 [ModuleConstants](../core/src/main/kotlin/dev/amenhancer/module/ModuleConstants.kt) 为准；普通混淆适配不附带修改配置格式。

### 3.2 三种接入方式

| 方式 | 入口与行为 | 使用边界 |
|---|---|---|
| 索引符号 | [IndexedTargetSymbolResolver](../host-applemusic/src/main/java/dev/amenhancer/module/hook/TargetSymbols.kt) 缓存成功、缺失及歧义；显式精确描述符不匹配即缺失 | 稳定名/结构回退由符号策略决定，不能用相似符号补齐必需成员 |
| HLE 精确目标 | 按当前构建的 `hookTargets` 解析完整签名与调用契约 | 对重名成员补充类型和调用证据，仍有歧义则降级。[AppleMusicHookProfiles](../host-applemusic/src/main/java/io/github/proify/lyricon/amprovider/xposed/AppleMusicHookProfiles.kt) |
| 独立区域契约 | [FragmentProfileMembers](../host-applemusic/src/main/java/dev/amenhancer/module/hook/FragmentProfileMembers.kt) 解析完整方法/字段/构造器，能力 Contract 再校验类型关系 | 用于歌词结果、预热、Fragment 等；名字中的 Fragment 不限制其只能用于该页面族 |

按运行时代码的 Inventory 和 requirements 确认必需角色。`FragmentProfileMembers` 还会解析段内额外声明的成员，复制无关的旧描述符也会导致初始化失败。按各能力报告解析、安装和运行结果。

新增依赖时统一同步：当前 profile、代码必需角色/关系校验、适用的 `verification` 及 `scripts/verify-host-profile.py` 等离线覆盖；清单记录该能力的证据与结论，不复制完整描述符。协议发生不兼容变化时，连同契约版本和解析器设计升级。

新档案使用 `reject-ambiguous`，HLE 目标使用 `exact-required`。多个候选需要补充类型或调用证据，仍无法唯一定位时降级对应能力。

### 3.3 语义证据要求

| 对象 | 必须确认的内容 |
|---|---|
| 方法 | 实际声明 owner、完整参数顺序/类型、返回、static、abstract/bridge/synthetic 与调用方式 |
| 字段 | 声明 owner、完整类型、实例归属及被读写含义 |
| 构造器 | owner、完整参数及顺序、创建对象的用途 |
| 接口或继承成员 | 实际声明接口/父类、返回对象实现关系；抽象成员仅按需声明 `invocationOnly` 调用契约 |
| Hook 目标 | 实际活跃链中的具体实现；抽象调用契约不能代替可 Hook 实现 |
| 资源与布局 | 名称/类型、限定符、实际值、递归 include、运行时父容器、LayoutParams 与 binding 后续写入 |

Java 反编译用于理解流程，原始 owner 与擦除签名以 DEX/smali 为准。类型推断、命名修复、大小写冲突后的文件名不能作为原始契约。“存在”“参数个数相同”“可以反射调用”均不能替代调用语义证据；数组、primitive、装箱与实例/静态不能互换。

类结构、字段顺序、相似描述符或反编译浏览中的近似签名只能提出结构候选，用于缩小核查范围；在缺少语义闭合前不能据此认定目标版本已适配、授予能力或推定运行时兼容。候选转为已确认映射时，须同时核对当前 split 中的原始 owner 与完整擦除签名或字段类型、实际声明及继承/接口关系、调用方与读写语义、Hook 的具体实现，以及页面生命周期中的实际作用；资源与布局还须按上表确认限定符和运行时父链。

适配器基类新增方法造成子类混淆名整体移动时，旧名仍可能存在且签名相同，却已指向其他实现；空实现也无法仅凭方法体归一化或完整签名区分。此时须沿原生调用的同一状态分支和父类声明追踪实际实现，不能按同名或首个候选复用。

布局 XML 与资源值一致时可以沿用资源映射，生成 binding 仍须独立核对。以当前 DEX 的 inflate、赋值和读取链确认视图字段、类型与所属实例，并将简写字段与完整契约同步。

编译器可能把旧工具类中的方法拆到多个 owner，也可能把相同实现复制到不同的合成类。逐角色追踪实际调用点，确认合成实例的构造点、参数和分派分支。共享短名在不同构建中的解析应优先使用当前精确 profile 的入口。

声明一致时，仍须比对任务所涉方法体及其原生调用方，区分反汇编注释、版本常量和实际行为变化。发现实现差异时，追踪变更分支是否经过模块依赖的回调、状态或数据，再决定能否沿用映射。原生库发生变化时，分别记录 JNI 接口兼容证据和待人工确认的行为。

遇到大范围重混淆时，跨全部 DEX 比对方法体和引用关系。候选归一化可以忽略寄存器、调试行号和重排的资源编号，确认角色时再以原始调用方、类型关系及对应资源名称复核。若同签名方法仍有多个候选，沿宿主入口和回调的实际分派追到唯一实现。

复用相邻构建 profile 的 `evidence` 时，各独立区域沿用现有字段，逐个按目标实际包更新 `sourceBuild`、`sourceIdentity`、`memberSource`，并重新核对资源、布局和实际调用；明确区分上游方案来源与当前宿主证据，旧 `runtimeVerified` 不随复制保留。

<a id="adaptation-workflow"></a>

## 4. 每个构建的适配流程

### 4.1 建立基线

1. 从实际 base APK 的二进制 Manifest 和运行时宿主确认 `packageName`、`versionName`、`versionCode`，记录 `TargetBuild` 的实际包名；将 `profile.packageName` 单列为原包和内部命名空间。外层文件名/清单只作辅助。
2. 清点 base、全部配置/功能 split、各 DEX 与资源来源；DEX 不一定只在 base。由原始已适配版直接比较目标版时，先按实际安装计划逐项配对 base 对 base、同类 ABI split 对同 ABI、密度 split 对同密度，其余配置/功能 split 按相同身份与限定符配对；不得以 base 与 split、不同 ABI 或不同密度的产物互相替代。记录各证据的配对来源及目标新增、缺失的 split，再核对对应的 Manifest、DEX、资源和 native 内容。
3. 保存代码基线、实际页面族、对照宿主和可追溯证据；包哈希仅在明确要求时计算。
4. 分别确定源码分析、所需检查、构建和人工验收范围，再在任务记录填写[清单](host-adaptation-checklist.md)。

### 4.2 沿接入链补齐档案

以安装计划、工厂及[功能域索引](#feature-index)为入口，逐能力展开直接 Hook、附属 getter/model/binding/listener、资源与清理路径。设置入口、资源回调、服务和 DPI 也在适配范围内。对依赖 Apple Music 的契约，即使成员未变化，也要以当前安装包为依据。

以维护基线内已验证的 `fragment-content` 档案对照新构建。先确认播放、歌词和导航共用的对象，再核对各角色。正式版与 Beta 均按精确构建独立取证。

建立精确 JSON 时保持开发期 `productionEnabled=false`，按实际页面族补齐角色和资源。只改名字时复用现有策略；语义变化按[改动分流](#architecture)处理。对应能力在安装或视图绑定时解析缓存，失败有明确状态并保留原生行为。

### 4.3 现代播放器的最小契约与回退顺序

1. **确认资格。** 精确命中后，`productionEnabled=true`、`family=fragment-content`、`versionCode >= 1614`、`capabilities.standalonePlayer=true` 和 `standalonePlayer` 对象须同时成立。版本号只限定维护范围。未登记或未启用的构建保留宿主行为。
2. **验证播放入口。** 从播放服务创建与销毁、队列和浏览器事件追到 `standalonePlayer` 的全部成员。核对播放控制、随机与循环、当前项和队列 ID、封面加载、面板状态请求、触摸与预测返回。逐组验证 `lyrics`、`actionSheet`、`titleNavigation`、`explicitContent`、`audioQualitySettings`、`vocalAttenuation`、`editorialVideo`、`musicVideo` 及 Dolby 标记。对照 [离线角色表](../scripts/verify-profile-data.py) 检查字段、构造器、资源和调用类型。
3. **核实共用依赖。** 保留 `indexed` 的当前曲目、TTML、元数据与 `tablet-playback-*` 等共用成员。按下文核对歌词、时钟、菜单、字体、`fragmentChrome`、自动混音、设置、蜂窝及启动预热。HLE 对 `AppleMusicHookPoint` 每个枚举名调用 `getJSONArray`，`hookTargets` 中没有候选的键也需登记空数组。核对目录查询、通用列表和 Compose lockup 的实际调用方。
4. **检查初始化。** 播放桥安装后再安装独立歌词数据链，两者就绪才发布播放端口。失败时关闭已创建的播放桥和注册作用域，报告降级，保留原生播放器。单个可选动作不可用时只降级该动作。
5. **检查运行中的交接。** 接管前未满足条件的打开请求交给宿主。已接管后若挂载或渲染失败，先关闭独立会话，释放输入、图层和窗口状态。若已截获打开请求且仍需展开，调用 `restoreNativeOpen` 恢复原生展开并重放待处理的歌词入口。玻璃契约失败时使用仅播放器的内容契约，原生导航和 Mini 继续工作。

**历史升级兼容。** 仅曾发布旧双栏的存量档案保留可选 `retiredFragmentPane`。它通过 `createView`、`childManager`、`findFragment`、`fragmentId`、`tagAccessor`、`remove` 和 `transaction` 构造器识别旧容器 `0x00a71606`，复用 `standalonePlayer.actionSheet.methods.commitNow` 清理恢复的子 Fragment。全新构建省略整块，安装器直接返回。

### 4.4 登记、交付与回退

按实际阶段记录成员/资源分析、所需检查、构建、能力状态与人工场景。完成接入后登记 `index.json`；为用户测试启用精确 `versionName`+`versionCode` 组合时，运行时状态仍按已取得证据保存。交付物与执行范围按[验收与回退](#delivery)处理，不授予邻近构建资格。

<a id="feature-index"></a>

## 5. 功能域与维护入口

每个功能域先说明**生效条件与宿主接缝**，再给出**通用维护规则及重新分析的触发条件**。新构建核对全部适用接缝和人工场景；通用策略未变化时复用其规则，无需重写业务或逐项改动设置/渲染实现。

| 功能域 | profile / 主要接缝 | 人工场景 |
|---|---|---|
| [共用歌词结果提交](#lyrics-result-submission) | `indexed`、`lyricResultSubmission`、Activity 歌词模型与请求身份 | [结果提交](feature-preservation.md#lyrics-result-submission) |
| [独立歌词视图](#lyrics-component) | 独立播放器视口、最终歌词交付、媒体时钟及回退 | [接入清单](host-adaptation-checklist.md#lyrics-component-checks) |
| [玻璃导航](#chrome-glass)、[收缩](#glass-collapse-rendering) | `fragmentChrome`、独立能力位、滚动与 sheet 端口 | [玻璃](feature-preservation.md#6-玻璃导航mini与sheet)、[收缩](feature-preservation.md#glass-collapse-rendering) |
| [启动预热](#startup-page-prewarm) | 独立能力、`startupPagePrewarm` 与形态导航资源 | [预热](feature-preservation.md#startup-page-prewarm) |
| [平板布局、视频与恢复](#tablet-layout) | 独立会话、双栏、状态栏与 MV 全屏交接 | [平板](feature-preservation.md#tablet-layout) |
| [名称修正](#metadata) | 目录查询、播放发布和通用列表接缝 | [名称修正](feature-preservation.md#metadata) |
| [设置、蜂窝、DPI 与数据](#settings-data-plugins) | 设置桥、配置与存储 | [设置与数据](feature-preservation.md#settings-data-plugins) |
| [AutoMix 与音频过渡](#auto-mix) | `autoMix`、`auto-mix-v1.json`、音频分析、播放链与独立过渡样本 | [检查清单](host-adaptation-checklist.md#auto-mix-checks) |

<a id="lyrics-result-submission"></a>

### 5.1 共用歌词结果提交

从 `standalonePlayer.lyrics` 追踪 Activity 的 ViewModelStore、默认工厂、创建参数和歌词 ViewModel。确认 `defaultKey` 对应真实类名，`kClass` 为实例方法时核对静态 `reflectionFactory`。按 `model` 的实际参数顺序传入键和 Kotlin 类型。核对系统语言读取、模型语言更新和异步加载的 `createLoad`、`resumeLoad`。

`lyricResultSubmission` 只登记 `methods.resultSet`、`resultPost`、`loadLyrics`、`pointerGet`、`pointerAdamId`、`clear` 和 `fields.lyricsResult`。

1. 将接收者、当前歌曲 ID、宿主请求 ID、队列项 ID 与语言绑定到一次加载。沿异步恢复路径核对请求标记。
2. 只接收标记与结果容器都匹配的写入。同一 Activity 中宿主自己的无标记写入继续原样派发。回主线程后复核请求和曲目，拒绝旧请求、失效指针或 ID 不符的结果。
3. 由 `StandaloneLyricsReceiver` 接收最终 TTML。切歌时清理旧文档，同曲换源时等待新文档就绪。会话关闭后撤销订阅与待处理任务。

<a id="lyrics-sources"></a>

### 5.2 歌词来源、菜单与候选准备

核对 `CurrentItemIdentitySeam` 的当前 item、公开 ID 与可选 persistentId。配置使用的歌曲 ID 和宿主实际请求 ID 分别取证。`AppleMusicCurrentSongIdentityTarget` 仍解析歌词安装、元数据发布与转换方法，须保留共用索引。在宿主 TTML 解析成功后采集输入文本及返回指针，以该指针关联原始时序，再按来源顺序选择交给[独立歌词视图](#lyrics-component)的文档。

| 层 | 维护入口与职责 |
|---|---|
| `core` | [CustomLyricsReplacementSession](../core/src/main/kotlin/dev/amenhancer/module/hook/CustomLyricsReplacementSession.kt)、[AutoLyricsReplacementSession](../core/src/main/kotlin/dev/amenhancer/module/hook/AutoLyricsReplacementSession.kt)、[AutoLyricsRefreshSession](../core/src/main/kotlin/dev/amenhancer/module/hook/AutoLyricsRefreshSession.kt)、`LyricsPlaybackControls` / `LyricsPlaybackRuntime`：资格、候选、来源与偏移偏好、代次、取消、解析及缓存边界 |
| `core` 来源 | [AutoLyricsSourceResolver](../core/src/main/kotlin/dev/amenhancer/module/lyrics/source/OnlineLyricClients.kt) 负责按 ID 和歌名匹配。[PlatformLyricsClient](../core/src/main/kotlin/dev/amenhancer/module/lyrics/source/PlatformLyricsClient.kt) 负责 QQ 音乐和网易云音乐的曲目选择，[TimedLyricsTtml](../core/src/main/kotlin/dev/amenhancer/module/lyrics/source/TimedLyricsTtml.kt) 将可读的定时歌词转为 Apple TTML |
| `host-applemusic` | `CurrentItemIdentitySeam`、`OpaqueTtmlParser`、`TtmlTimingObservationRegistry` 与结果 Bridge：原生对象及反射只在适配层 |
| `app` | `AppleMusicAssembly`、[AutoLyricsReplacementSession.kt](../app/src/main/java/dev/amenhancer/module/hook/AutoLyricsReplacementSession.kt) 的 `createAutoLyricsRuntime`、`EmbeddedLyricsPlaybackRuntime` 与 `LyricsPlaybackRuntimeRegistry`：存储、执行器、来源服务、共享控制入口及配置装配 |

**选择与回退。** 每首歌的持久来源选择优先于本地内容；未显式选源时，先采用列表中启用的手动 TTML，再进入既有自动来源策略。自动策略遵守 `automatic_lyrics_source_order` 和原生质量门槛；显式选源按稳定 source ID 读取合法可显示文档，不能被缓存淘汰或自动来源顺序改写。失败时保留当前已显示歌词及原选择，不把失败结果标成已选来源；已取得候选但来源偏好保存失败时，不得冒充已记住，保留之前的选择与显示并提示保存失败，下次播放仍按原持久偏好。切回“自动”清除该歌的手动选源偏好，恢复手动 TTML 优先与自动回退。

AM 原生来自宿主结果，不写入第三方来源索引。原生有逐字歌词且不缺所需译文时，只查排在它之前的来源。外语逐字歌词缺译文时，仍按用户顺序查 AM-Lyrics、AMLL 和 Lunabeat，跳过 QQ 音乐、网易云音乐及其缓存。只有原生缺失或未逐字同步时，才在基础来源均未命中后尝试已开启的补充来源。全部未命中时保留可用原生。手动选源不受此限制。

基础来源按稳定 ID 保存，默认顺序为 AM-Lyrics → AM 原生 → AMLL → Lunabeat。配置解码和写入均过滤未知项、去重并补齐缺项。若 Lunabeat 位于 AM 原生之前，只将 Lunabeat 移到 AM 原生之后。`fallback_lyrics_enabled` 默认关闭。开启后在末尾追加 QQ 音乐和网易云音乐，二者只能互换。关闭时保留两者的顺序、匹配记录和缓存，停止使用这两个来源。

配置版本低于 21 且已有排序时，先应用旧开关 `automatic_lyrics_prefer_native`。开启或缺键时将原生移到首位，明确关闭时保留排序。配置版本低于 23 时，已保存顺序或旧开关转换结果恰好为 AM 原生 → AMLL → AM-Lyrics → Lunabeat 的配置迁移为新默认，其余自定义顺序沿用解码结果。先成功写入转换后的排序和配置版本，再清理旧键。达到迁移版本后，用户后续保存的顺序继续生效。

`automaticLyricsLookupSources` 统一计算结果选择、解析观察、可用性补偿和切歌预热的第三方查询范围。等待原生结果时，已核验的同曲逐字记录可提前排除补充来源。宿主明确返回空结果后以本次结果为准。来源范围变化时，若已选来源仍符合条件且前置来源不变，保留当前结果。否则撤销旧请求，迟到的旧候选不得提交。

自动选源按顺序读取合格的逐字缓存，先显示第一份可用歌词。按名称命中的缓存要与当前查询相符，指定的录音版本要与平台绑定一致。QQ 音乐和网易云音乐缓存排在基础来源缓存之后，旧版无来源缓存排在最后。命中后只联网查询排在该缓存之前的来源，未命中时查询全部合格来源。联网时基础来源先查精确 ID，再按修正名、原名查找，最后查询补充来源。只在更高优先级的文档准备好后换源，未命中或请求失败时保留已显示的歌词。手选仍可用逐行歌词。

歌名地区修正开启时，`CurrentSongIdentityCache.lyricsDetails` 按当前已核验的 Apple Music ID 读取同曲修正名和歌手。各来源先用修正结果，未命中再用原名。修正尚未就绪时直接使用原名，当前曲查询未命中后可用新到的修正结果补查。原始播放身份和精确 ID 不变。宿主提供的 `getPlaybackDuration()` 以秒为单位，匹配前转为毫秒。补充来源要求歌名、歌手和版本一致，有宿主时长时还要求时长相差不超过 3 秒。QQ 音乐比对歌手名时忽略汉字间的空格，Android 10 及以上使用系统提供的繁简转换。搜索词、显示名和缓存键保留原写法。多个候选均符合时留给用户选择。

网易云音乐优先取 YRC 及配套译文和音译。QQ 音乐请求 QRC 及其译文和音译并解码有效载荷，解码失败或缺少可用逐字正文时按 QQ MID 查 AMLL，手选还可用逐行 LRC。无法解码或不可读的正文不可用。QQ 的 `startTs` 按毫秒解释，先对齐各轨，再去掉起唱前的行及关联注解，保留等于起唱时间的行和原有时钟。缺少起唱时间、非正值或晚于最后一行时保留原文。译文和音译按时间配对，空行及 `//` 留出对应的空位。

QRC 和 YRC 按原始时间判定逐字资格。写入 TTML 时，开引号和左括号跟随后一个词，逗号、句末标点和闭合符号跟随前一个词。标点不延长唱词时间。正文中不超过 100 毫秒的中日韩文字优先与时间更近的同类单元合并，保留两者的起止范围。合并不跨行、空格、标点、重叠声部或至少 100 毫秒的停顿。

QQ 音乐的逐字音译按合并后的正文时间配对。仅当整行能明确配对，且每段读音超过一半的时长落在对应正文单元内，才把越界不超过 10 毫秒的部分收回到该单元边界。保留一个字内多个音节的分段。音译比起唱时刻略早时，还须核对首句起止时间，修正后不能早于起唱时刻。这条规则不改变正文、译文和其他来源的时间。缺少逐字时间的音译保留整行显示。

自动选源时，独立播放器在首次显示前统一检查歌词首尾，包括原生暂显、缓存命中和刷新结果。手选 QQ 音乐或网易云音乐、在「手动匹配」指定版本时也执行这项检查，即使自动补全已关闭。其他手选来源和本地 TTML 保留原文。

[首尾署名过滤](../core/src/main/kotlin/dev/amenhancer/module/lyrics/LyricsCreditLines.kt)只从两端检查连续的署名行，由独立播放器展示与 LLM 翻译、音译共用同一规则（LLM 请求跳过署名行，保留原 TTML 结构与既有缓存兼容）。片头按原名、地区修正名和已匹配版本核对歌名、歌手，紧接明确署名时才连同标题一起隐藏。片尾和无法核对的片头标题需要两种不同的署名佐证，单行双语职务只算一项。仅有乐器名、演唱提示或歌名时保留原文。

支持中、英、日、韩常见职务以及全角标点、括号标签和复合职务。以空格分隔的单一职务需要相邻的同类格式佐证。遇到正文、和声声部或无法识别的行即停止，保留有时码的独立歌名唱句。若过滤后没有正文，沿用原文。保留行沿用原时间和注解，不回写 TTML 或缓存。同曲同源刷新时，保留过滤后的内容直到新版可用。

缓存读取和联网分别使用独立线程。首次查找没有命中可用缓存，且 AM 原生之前的来源尚未查完时，原生歌词最多等到本次查找开始后 1.5 秒。缓存可用、前置来源查完或计时到期时立即重新选源。来源范围变化不重置计时。会话在内存中记住最近 32 个查找过的歌曲 ID，重播这些歌曲时不再为联网暂缓原生歌词。应用进程重启后重新判断，已保存的第三方缓存仍可直接使用。

同曲自动换源时，旧歌词和对应偏移保留到新文档准备完成。正文或时间轴改变时，按当前播放进度重新入场。只有注解变化时原位重排。

**内容与索引。** 歌词管理列表只保存手动导入或粘贴的 TTML；在线获取、自动补全和刷新得到的第三方正文进入独立来源缓存，不再经 `AutoLyricsPublisher` 转成配置列表项，也不以 `autoManaged` 充当缓存归属。来源索引按歌曲与稳定 provider ID 记录，和手动索引相互独立，两者当前写入上限均为 2 MiB；正文独立存储，不计入索引配额。新增同歌同来源直接替换该槽；索引满额时只淘汰来源缓存中最近最少使用的记录，手动 TTML、来源选择、每歌每来源偏移和 LLM 缓存不参与淘汰。来源缓存代次用于拒绝清缓存前发起的迟到写入；旧索引可继续作为发布成功前的回退，归类重试不能重复或覆盖较新的来源数据。

升级先完整读取旧索引，不能把读取边界直接缩到 2 MiB。旧第三方条目按保存的 source 归入来源索引并继续引用原 `fileId`，正文不复制、不重新下载；未知 provider 按现有保守规则归为手动项。旧手动数据即使超过 2 MiB 仍可读取、删除或缩小，但禁止继续扩大索引；旧第三方索引超过 2 MiB 时按 LRU 收敛到额度内。升级不整体清空来源缓存，未超限的旧正文继续复用。

列表新增已有歌曲 ID 时直接覆盖该歌的 TTML 正文与元数据，不要求先搜索再编辑；批量新增只替换本次输入目标与现有条目的交集，不能误删同文件组或未输入 ID。新文件发布成功后更新当前歌曲会话与[共用结果通道](#lyrics-result-submission)，磁盘保存成功本身不等于当前画面已经切换。播放刷新只更新命中的 provider；设置页批量更新逐来源检查缓存，不覆盖手动索引或同歌的其他来源。ETag、退避及切歌/退役取消继续沿原会话维护。

歌词管理页的“自动实时补全”进入独立二级页，提供自动补全开关、QQ 音乐与网易云音乐共用的开关和来源排序。设置页说明基础来源的逐字与译文规则，补充来源开启时以“兜底来源”分组置于末尾。按住来源行末端的拖动柄上下拖动，松手保存，取消还原。柄外手势归页面滚动，触摸与无障碍上移、下移使用同一排序规则。连续改序只更新当前列表并保存，保持滚动位置与焦点。标题、说明和来源行使用相同内容边界，行高随内容和字体测量，不用拖动柄或装饰尺寸撑高空白。重置动作有无障碍名称。同页刷新不重开窗口或触发跨页动效。

AM 原生一直显示在排序中，Lunabeat 不能移到它之前。补充来源单独成组，不能跨组拖动或用无障碍操作越界。重置恢复可见来源的默认顺序，保留开关和每首歌的手选来源。保存后以最新完整顺序继续处理下一次改序。

TTML 文件有界读取、输入合法性、原生指针存活/ID 检查和来源转换分别保留。只有实际下载且通过当前交付路径解析的候选才写入缓存并计为本次新下载。缓存命中仍可按每次播放一次的规则刷新正在使用的来源，暂未选出来源时保留检查状态。正文相同不重新提交，旧歌词保留到新正文准备成功，再经共用结果通道提交。旧配置里的第三方正文沿用原 `fileId`，先写来源索引再收缩旧索引。播放、设置与在线导入预览共享主进程配置会话和内容存储，迁移延迟时只读，不能写缓存迁移标记。LLM 翻译与音译使用独立双槽缓存。TTML 结构与 AMLL 时间轴整理见[格式说明](apple-music-ttml-format.md)。

<a id="lyrics-playback-menu"></a>

**歌词菜单、时间偏移与清除。** 第一层由独立播放器根据当前文档、宿主偏好及自定义歌词资格生成。`lyricsMenu` 仅保留契约版本和 `resources.endIcon`，核对该 drawable 在当前宿主资源表中可解析。翻译和发音操作见[独立歌词视图](#lyrics-component)。

选择「歌词菜单」后关闭第一层，在当前活动窗口中打开模块弹窗。顶部保留歌词设置和关闭按钮，下面先显示实际歌词来源及自动或手动选择状态，再列出手动匹配、时间偏移与 LLM 歌词。「所有歌曲」下放自动补全与两平台兜底开关。切源用 Miuix 下拉菜单，手动匹配、时间偏移和 LLM 详情在原菜单上叠加，主菜单留在下层并压暗。仅顶层弹窗接收操作，返回时保留主菜单的滚动位置。

左上角的更多按钮直达 AM++「歌词管理」，来源排序在「自动实时补全」页，清理入口在「歌词缓存管理」页。LLM 详情可直达 LLM 设置。播放器打开的设置以目标页为起点，返回原菜单后同步当前配置和歌曲状态。常规设置入口仍使用原有导航。以上入口共用模块设置窗口和已有播放器回调。

菜单和设置页共用两个开关。单项保存成功后通知播放服务重新选源，失败时保留原值和歌曲手选来源。关闭自动补全后仍能手选已开启的来源。自定义歌词替换关闭时，本曲来源行可进入歌词管理，LLM 详情和时间偏移仍可用。歌曲身份未就绪时暂停本曲选源、匹配与本曲偏移，全局和设备偏移仍可调。

模块使用独立 Compose 窗口提供资源、主题和 AndroidX owner。切歌时关闭旧曲菜单，正在编辑偏移时另行核对目标。正常关闭在 Miuix 退场完成后释放窗口，宿主窗口销毁时直接释放。

补充来源开启时，歌词菜单可分别切换 QQ 音乐和网易云音乐。「手动匹配」随开关展开或收起，预填当前曲的优先歌名和歌手。打开、切换平台和主动提交时搜索，按钮和键盘均读取当前输入。输入过程中不发起新请求。常规窗口单独滚动候选列表，高度不足时搜索区随列表滚动。已匹配版本与搜索结果均显示时长。双方时长可用时，在时长下方标出比当前曲长或短多少秒，时长一致时显示「时长相同」。按 Apple Music ID 和平台分别保存匹配，歌词解析成功后再记住选择。切回自动保留匹配，「解除匹配」仅清除所选平台的绑定。失败、取消和切歌均保留已有选择。

第三方索引不可读时，以可读的手动索引继续管理手动 TTML，并保留尚未迁出的旧条目。清除可断开损坏的来源指针，并回收确认属于来源缓存且没有手动索引引用的文件。手动索引不可读时先恢复手动索引，避免误删共享正文。清除推进缓存代次，使在途请求和旧写入失效，保留当前显示、每歌来源选择、平台匹配、偏移、字体和 LLM 缓存。缓存管理页在后台统计占用，忙时合并刷新。统计读取文件大小并去重，包含尚未删除的来源文件，不触发迁移。

**设置中的缓存管理。** 歌词管理一级页提供与“自动实时补全”同级的“歌词缓存管理”二级入口。设置侧的清除操作统一在缓存管理页。页首概览、筛选和歌曲列表各自使用同款 Miuix 圆角设置组。管理页按配置 Apple Music ID 聚合，歌曲条目显示歌名和歌手。缺少有效名称时显示“未知歌曲”及其 Apple Music ID。支持按歌名、歌手或内部 Apple Music ID 搜索、按来源过滤，以及按最近使用或正文大小排序。播放器发布完整的歌名和歌手后，复用已验证的 Apple Music ID，在后台为该曲已有的第三方缓存补写 `displayName`。使用原版歌词或关闭自动实时补全时也会补写，无需打开歌词界面或发起网络请求。缓存管理页仍可复用 AM-Lyrics 与 Lunabeat 目录，按精确 ID 批量补齐其他旧条目。总占用按唯一文件去重，搜索、过滤和排序基于来源快照。自动补全关闭时仍可查看和删除已有缓存。来源索引不可读时显示索引不可用，并提供全量清除入口与实际总占用。

单来源歌曲在条目上直接提供清除。多来源歌曲点击进入独立来源面板，可逐来源清除或清除本曲全部来源。页首概览提供全部清除，各操作分别标明范围并确认。单来源按歌曲与来源定位，整首清除在同一索引事务中移除该歌曲的全部第三方来源条目。用共享写锁内的当前索引确定删除范围，来源索引或保护共享正文所需的手动索引不可读时停止局部清除。全部清除复用现有 runtime 的全量清理。索引提交后只回收没有其他歌曲、来源或手动条目引用的正文。删除成功推进来源缓存代次，使删除前发起的候选准备和刷新失效。当前显示可保留，后续播放按来源策略重新获取。清除确认须说明缓存可再次下载。

歌词时间偏移按 (appleMusicId, source) 保存整数毫秒，正值延后、负值提前，0 ms 取消用户偏移。以组件实际挂载的定时文档为准，官方、手动、自动词源和 LLM 注解歌词均可调整；纯文本或回退原生列表时禁用。换源期间沿用旧文档的来源，待新文档接管后切换；同曲同正文去重也要同步来源。保存偏移只通知状态观察者，组件按生命周期订阅并刷新画面，不改写 TTML、不经 Bridge 重提，也不重新请求 LLM。

AMLL 转换器及 `scripts/amll_to_apple_ttml.py` 的译文/音译和声节点须显式绑定 TTML 默认命名空间和 `ttm` 元数据命名空间。`iTunesMetadata`、轨道及 `text` 属于 Apple 命名空间，内部 `x-bg` 的 `span` 属于 TTML，不能让它继承 Apple 默认命名空间；维护 Kotlin 与 CLI 时同步这项输出约定。

仅原生成员变化时更新精确档案；若原生质量/可用性含义、TTML 时间轴或生命周期变化，再调整对应宿主接缝或业务策略。[来源人工场景](feature-preservation.md#lyrics-sources)负责行为要求。

<a id="llm-lyrics-fallback"></a>

### 5.3 LLM 歌词翻译与音译

**生效与接缝。** 翻译与音译有独立开关，共用 API 配置与独立播放器的文档通道。观察精确的 `TtmlSongInfoFromTtml`，按原生指针弱身份记录有界 TTML 快照并校验当前歌曲。生成的候选由组件解析，不经过 Apple Music 的 TTML 解析器。

#### 通用维护：输入与输出

| 位置 | 职责 |
|---|---|
| [LlmLyricsTtml.kt](../core/src/main/kotlin/dev/amenhancer/module/lyrics/LlmLyricsTtml.kt) 和 [LlmLyricsTransliteration.kt](../core/src/main/kotlin/dev/amenhancer/module/lyrics/LlmLyricsTransliteration.kt) | 分别判断翻译和音译资格，筛选声部，按原 key 与时间写回 Apple 辅助轨 |
| [LlmLyricsClient.kt](../core/src/main/kotlin/dev/amenhancer/module/lyrics/LlmLyricsClient.kt) | 两套提示词、共享请求编码与传输、严格响应校验、期限与取消 |
| [LlmLyricsCache.kt](../core/src/main/kotlin/dev/amenhancer/module/lyrics/LlmLyricsCache.kt) 的 `FileLlmLyricsCache` | 每歌双槽文件缓存、独立槽身份与最近使用淘汰 |
| [LlmLyricsReplacementSession.kt](../core/src/main/kotlin/dev/amenhancer/module/hook/LlmLyricsReplacementSession.kt) | 选中文档门禁、并行请求、先到先提交、两轨合成、取消与原生指针准备 |
| `app` / `host-applemusic` | 设置/私有存储/后台装配，以及原文观察/模块解析排除/共用结果提交，各守既有边界 |

手动/禁用状态及来源选择先于 LLM 缓存，每次再播放重新判断。只增强本次选中的完整文档，不能跨来源拼接歌词和注解。翻译适用于最终选中的 AM 官方原生、QQ 音乐与网易云音乐（含手动切换与匹配）。要求自动实时补全及 LLM 翻译已开启，歌曲未被禁用，所选 TTML 有可用逐行/逐字时间轴且没有已有译文。其余第三方来源和模块手动项不进入 LLM 翻译。

音译可增强最终选中的 AM 官方、手动或自动第三方文档，不要求翻译开关、自定义歌词或自动实时补全开启。来源选择仍先完成；选中第三方便只读取该条目自己的文档，选中官方便只读取当前原生指针关联的原文。已存在可用音译时整首跳过；空的音译容器、空文本项或只有空白的内容不算可用音译，继续判断是否需要生成。音译使用音译槽自身的可用性与文档结构判断，不借用翻译的已有译文/中文门禁；英文内容只做原样复制。

翻译与音译分别判定。单独开启音译时，即使自定义歌词和自动实时补全关闭，也要能读取当前选中文档。原文或身份不满足条件时保留已选歌词。

输入须有可用逐行或逐字时间轴。纯文本、无时间轴、空歌词不调用 LLM。AM 原生翻译遇到根 `xml:lang` 为中文、简繁体/地区标签与中文别名时整首跳过。原生逐字文档缺根语言时不翻译，自动查源仍按所选策略判断。原生日文、韩文中的纯汉字行依据声明语言，明确标中文的行或词保留。

QQ 音乐、网易云音乐和 AMLL 转换共用 [PlatformLyricsLanguage](../core/src/main/kotlin/dev/amenhancer/module/lyrics/source/PlatformLyricsLanguage.kt)。按有效演唱行推断主语言，排除首尾署名、纯数字标点、独立衬词、翻译和音译。混排行按汉字和拉丁单词等判断，日语及韩语可与汉字混写。中文行占比达到 60% 时主语言为中文，否则取行数最多的外语。AMLL 显式粤语优先，迁移的音译使用主语言对应的拉丁标签。已采用 Apple 头部轨的文档保留原声明。读取旧转换缓存时仅在内存中修正标签。

QQ 音乐和网易云音乐的翻译独立判断每个声部，优先采用显式行语言。主语言为中文时仍可翻译整行外文，中文行和零星的 Baby、Yeah、Oh 等衬词不发给模型，译文轨对应位置留空。没有待译行时跳过缓存和请求。AM 原生与两平台的翻译槽分别使用 `translation` 和 `platform-translation`，同一接口格式只保留其中一份。

任意语言已有译文轨阻止整首翻译，空 `translations` 容器不算译文。缺 `itunes:key` 时在输出副本补稳定的唯一键，已有键重复时拒绝翻译。

每个段落的主唱和各个 `x-bg` 和声分别提取、分组并判断语言。声部自身或首个有效子节点的显式语言先于祖先继承，主唱推断语言不传给和声。无需翻译的声部保留原文；音译和声仍隶属原主句并保持原顺序，不能展开为独立段落。

翻译请求使用 `lines[]`。主行和它的 `background[]` 成员各有 `id` 和 `text`，回复只返回与 ID 对应的 `translation`。主行按原文段落生成短 ID `L1`、`L2` 等，和声使用 `L1.bg1`、`L1.bg2` 等。仅和声需要翻译时主行发 `text: null`，回复对应值为 `null`。

音译按主唱及各和声组编号，筛选后保留原 ID（如 `G1`、`G3`）。只把需要音译的组放入 `items[]`，携带 `id`、`count`、`units[]` 和可用的语言提示。每组回复的 `readings[]` 与原单元逐一对应。按 ID 写回，缺失或不合法的组可单独请求一次修正。模型只返回 JSON 文本，原 key、时间和声部关系由本地保留。

翻译提示词要求处理外语、方言和俚语，保留已有目标语言句子及重复音节；结合全篇上下文、语气和意象，逐句审校润色，强调信达雅中的“雅”，简单句不过度复杂化。同句及重复段落按语境和中文语感处理，和声须完整翻译，不能复制主唱译文充数；中文译文不使用逗号和句号。维护时同步清理冲突的旧规则和示例，风格要求与返回格式约束分别维护。

翻译写入 Apple 头部 `translation type="subtitle" xml:lang="zh-Hans"`，可复用已有空译文容器。每个段落只生成一个 `text for="段落key"`，主唱为直接文本，各条和声为其内的 `span ttm:role="x-bg"`，显式声明 `xmlns="http://www.w3.org/ns/ttml"` 和 `xmlns:ttm="http://www.w3.org/ns/ttml#metadata"`。模型的和声译文只写文字；写回时去掉外层全角或半角括号，统一包一对半角 `()`。去除外层后为空或仍残留括号的和声译文视为无效。输出副本保留原词、时轴、声部、音译、既有译文和段落顺序。

音译写入 Apple 头部 `<transliterations>` 辅助轨，按原段落/和声 key 关联。`Line` 文档只写逐行音译，不推测词边界；`Word` 文档按原单元时间生成 TTML 命名空间内的 `<span>`，文字为对应单元的拉丁字母音译，`begin`/`end` 来自原单元，不新增、合并或重算时间。英文内容逐字符原样复制，包括大小写、标点、符号和单元内空白；其他文字允许生成拉丁音译。输出必须保留原文、已有译文、声部关系和全部原时轴。

#### 通用维护：客户端、缓存与取消

接口使用共享的 OpenAI Compatible Chat Completions 配置。翻译、音译与手动连通测试共用 API、模型、密钥、自定义请求头、思考参数、配置快照和 `encodeRequest`，沿用 Bearer、非流式、有界响应。每次 HTTP 请求总时限为 5 分钟，socket 读取超时同为 5 分钟，连接超时保持 10 秒；翻译和音译各自计时，排队及本地解析不计入 HTTP 时限。切歌、改源或配置变化仍立即取消旧任务，失败不自动重试。自定义请求头为空时沿用默认；非空时每行 `名称: 值`，名称不区分大小写，同名以最后一条为准并覆盖默认项（含 Authorization），值内的冒号保留。保存和发送共用 `LlmLyricsConfig.parseCustomHeaders`：拒绝非法名称、控制字符及 Host/Content-Length 等传输管理字段，格式错误不关闭编辑器，也不发出网络请求；错误提示不包含输入内容。思考字段只按用户选择生成，不根据地址或模型猜测：

| 思考参数格式 | 请求中的思考字段 |
| --- | --- |
| 不发送 | 省略 `thinking` 与 `reasoning_effort`，由接口自行决定 |
| `thinking.type` | 随开关发送 `enabled` 或 `disabled`；开启并显式选择 `low`/`high`/`max` 时附加 `reasoning_effort` |
| `reasoning_effort` | 只在选 `low` 或 `high` 时发送 `reasoning_effort`，选「跟随接口」时省略 |

切换格式保留已保存的开关和强度。请求快照与缓存按有效值归一化：未使用的开关、默认或当前格式不支持的档位不进入请求。接口拒绝时按失败处理，不自动改参数重试。连接成功只说明请求可用，不能证明服务采纳了强度。

缓存为宿主私有 `files/ampp-llm-lyrics`，每首歌一个文件，最多 200 首，命中更新 LRU。格式 5 的文件保存原文身份和独立的翻译、音译槽。完整音译与按中文隐藏设置筛选的音译分开缓存，分别使用 `transliteration` 和 `filtered-transliteration`。每槽分别保存目标语言、规范化接口、模型、思考格式与有效值、对应提示词版本及规范化请求头摘要。请求头名称统一大小写后排序再计算身份，值不写入歌词缓存。原文身份变化使各槽同时失效；单槽身份失配只删除该槽，另一槽继续可读。格式 1-3 继续按旧单译文格式读取，格式 1/2 按 `thinking.type` 解释，格式 4 保留双槽读取；旧记录缺少请求头摘要视为空配置，非空自定义请求头不复用该旧槽。旧数据不批量改写，旧客户端拒绝格式 5。API Key 与请求头原值仅保留在普通设置中。仅网络成功不够，只有包含该槽的合成文档通过所用交付路径的文档解析后才持久化；失败不写缓存，也不删除同歌另一有效槽。不调用 `AutoLyricsPublisher`，不生成自定义条目，不参与自定义歌词备份或在线更新。

“歌词管理 → LLM 歌词”在功能开关与 API 设置之间显示缓存占用，可同时清除翻译和音译，功能关闭时仍可操作。清除只作用于 LLM 缓存目录；不改动第三方缓存、手动歌词、API 设置或当前已显示的歌词，也不主动重生成。任务入队时记录缓存代次，清除与写入在同一缓存锁内判断代次，清除前入队的任务不能回填。后续符合条件的歌曲可重新生成，可能消耗 API 额度。

请求与回复协议、声部分组、逐字轨写回或输出约定变化并影响已有结果时，翻译提升 `LlmLyricsClient.PROMPT_VERSION`，音译提升其独立提示词版本，使对应旧槽在下一次合格查询时失效。单纯调整风格可保留相应版本。缓存身份或读取兼容规则变化时维护缓存格式，不增加第二缓存目录，也不批量改写自定义歌词。

**提交顺序。** 当前选中文档同时满足两种增强资格时，翻译和音译各自独立入队并并行请求，不等待对方。先通过校验的任务立即与原文中另一已接受槽合成、经共用结果通道准备并提交；后到任务必须从原文重新合成“已接受槽 + 本次槽”，再经同一通道提交，不能用只含单槽的迟到结果覆盖两轨或更新版本。合成与发布串行化，但网络请求不串行。切歌、选中文档/原文变化、API/模型/请求头/思考参数变化、任一功能开关关闭或会话关闭时，取消两个任务及未完成的候选准备；旧代次迟到结果不得回写缓存或发布到新歌曲。

合成文档仍由 [共用结果提交](#lyrics-result-submission) 处理。由独立视图解析最终 TTML。单任务失败不影响另一任务；另一槽成功后仍可按原门禁提交，失败任务不循环重试。正常资格跳过不弹提示、不写排查日志；原生 TTML 观察属于功能输入，不能随临时日志删除。手动连通测试继续独立于播放请求。

**当前歌曲状态。** 歌词菜单、详情和 LLM 设置页按同一歌曲 ID 和配置判断状态。菜单始终保留 LLM 入口，未启用时显示「未开启」。摘要优先报告正在处理的任务和失败，详情列出模型、翻译与音译各自的进度和失败原因。长状态在窄窗或大字号下可换行。Miuix 加载动画必须同时指定组件 `size`、线宽与布局约束，不能仅靠外层 `Modifier.size` 缩放默认绘制。状态文字保持轻量过渡。状态来自同一 `LlmLyricsReplacementSession` 的请求代次：app 报告已有轨、资格跳过、缓存命中与实际发网，客户端只上报固定的鉴权、限流、超时、请求或响应错误；缓存结果也须完成合成并通过所用交付路径的文档解析后才能显示为可用。就绪表示候选已生成并通过解析，不承诺原生发音或翻译开关已开启。失败保留原歌词和已接受的另一轨，不因状态展示自动重试。

所有来源的音译在请求前按行和声部分别筛选。纯拉丁文字、罗马字、数字和标点组在本地处理，带重音的字母和组合音标同样适用。混合组保留整组上下文。整首只有拉丁文字时，读取缓存前报告“拉丁文字无需音译”。无待处理组时不发请求。

开启「隐藏中文音译」后跳过明确的普通话等中文组，保留日语、韩语和其他需要注音的组。日、韩语境的纯汉字依照显式语言及主语言处理。粤语标签和已有粤拼仍优先。需要辨别粤语的中文歌曲可由模型返回粤拼或跳过。若还含其他待音译声部，仅将待辨别的中文组标为 `cantonese_only`，非粤语时略过这些组，其他组仍须返回。隐藏组保留原时码占位，播放器不为纯占位读音预留一行。

状态仅保存当前歌曲的只读快照，经现有 `LyricsPlaybackRuntimeRegistry` 的独立 `StateFlow` 订阅，不持有宿主指针、原文、API Key、请求头或服务返回正文，不维护历史或假进度。切歌、换源、配置或功能开关变化按现有代次退役；状态快照的歌曲和配置身份必须与界面一致，旧 runtime 的迟到状态不能覆盖新 owner。打开、关闭、重组或观察卡片不发网、不扫描缓存、不唤醒歌词结果 Bridge，避免状态刷新引起歌词闪烁；订阅跟随 Compose 生命周期释放。

**变更触发。** 新构建复核现有原文解析、指针身份、请求标记和结果通道；原生不再经过可观察入口或现有匹配 Hook 无法关联选中歌曲时，先停用相应功能，再在宿主层建立有证据的输入，不靠新增混淆名兜底。时间轴/语言/轨道变化在通用 TTML 层适配，版本名、反射、Hook 不进入客户端或缓存。

[证据清单](host-adaptation-checklist.md#llm-lyrics-fallback-checks) · [人工场景](feature-preservation.md#llm-lyrics-fallback)

<a id="lyrics-component"></a>

### 5.4 独立歌词视图

`:player` 持有歌词视口并使用 `:lyrics` 渲染文档。先核对 `StandaloneLyricsReceiver` 的歌曲、来源和解析结果，再检查布局与播放位置。手动、在线和 LLM 文档无需写回原版 Fragment。

- **纯文本歌词。** 官方和直供 TTML 都应保留原始行序、`<div>` 边界和空行，交给组件统一分段。双栏沿用右栏的左右边距，字号和行距使用组件的纯文本默认值，再叠加用户偏移。同曲切换来源时按新文档的计时类型选择排版。新装入的纯文本从首行开始阅读。即使歌曲已经播到中途，宿主也应继续传入实际播放位置，以便同曲换成定时歌词时对齐当前进度。
- **官方音译请求。** 组件档案在 `lyricPronunciation.methods` 中只登记 `requestLyrics`。沿宿主在线请求追踪传入 `l[script]` 的语言数组。数组中没有 `en-Latn` 时在末尾追加，比较时忽略大小写。`l[lyrics]` 继续使用宿主语言。请求钩子在宿主启动时安装，组件从实际返回的 TTML 读取音译。
- **TTML 语言与文本。** 原生文档和直供文档都以宿主进程当前 Locale 选择译文及音译。同一语言的地区和脚本参与匹配，简繁地区标签可推断脚本。没有匹配的注解时可保留词源自带轨道，带语言标签的正文替换须匹配语言及已知脚本。CDATA 按普通 XML 字符数据处理，正文、注解与词间空格沿用对应文本提取规则。
- **TTML 时码。** 独立组件按毫秒对齐冒号时码、裸数字秒和带 `ms`、`s`、`m`、`h` 的时间。核对直供 TTML 转换时，还要按换算后的起唱时间判断前置和声。
- **播放时钟。** 宿主常规采样提供播放状态和位置突变检测。播放时，AM++ 通过 `playbackPositionReader` 在每帧读取播放器位置，换句和逐字扫光使用同一读数。位置停住或暂时读不到时保留当前歌词时间。可选精确契约须复核宿主的本机路由条件、时钟归属及微秒转换。为当前歌词所属曲目接入新的本机精确位置供应者时，以 500 毫秒的控制器位置差验证；同一供应者已验证后，按其实际位置推进。远程播放或无法验证精确时钟时直接读取控制器位置。宿主播放状态变化时立即采样，位置突变和跳转确认用控制器的落点重新对齐。点句先安排组件的预览帧，宿主在该帧之后于主线程提交跳转，同帧只提交最后一次点句。确认命中已有预览时直接校准时钟并消费对应的位置突变。避免把原生歌词动画的补偿时钟交给组件。
- **独立播放器的本机时钟。** `standalonePlayer` 复用 `lyricsComponentLocalClock`。核对两个区域读取同一 `MediaBrowser` 的路由和位置。队列与浏览器元数据匹配后才校验供应者，缺少契约、远程路由或校验失败时使用浏览器位置。暂停和恢复命令立即下发，切换期间进度和歌词先取浏览器位置，避免与音频启停争用 `AudioTrack` 的状态锁。首次复查时限到达、宿主确认且未缓冲后，再校验精确时钟。切歌、跳转、退后台和播放不可用时清除供应者，跳转等待落点期间保留浏览器采样。点句预览等待确认时暂停逐帧位置读取。
- **歌词偏移。** 核对本机控制器的 `routeExtras` 是否仍提供 `com.apple.android.music.playback.playbackstate.PLAYBACK_STATE_EXTRA_PLAYBACK_FORMAT_CODECS`。以原生 `applyLyricsOffset` 的编码判断和 `SongInfoParser` 的取值为准。组件以 `NativeLyricsView.lyricOffsetMs` 合成用户偏移与格式偏移。用户偏移独立于本机时钟。仅当前文档匹配当前歌曲且本机播放 `ec+3` 时叠加最后一个 audio 节点的 `audio@lyricOffset`。退出该编码只清除格式偏移。关闭自定义歌词仅归零用户偏移，杜比 `ec+3` 格式偏移仍按本机编码生效。切歌、清空文档或退出接管后总偏移归零。歌词时间为媒体位置减总偏移。点句预览、跳转和长按使用行起点加总偏移，最低为 0 ms。独立播放器用 `wordLeadMs` 将主唱、和声、Ruby 和音译的逐字扫光提前 50 ms。上浮、缩放、辉光起唱时间、换句和间奏沿用歌词时间。播放采样和跳转保留媒体时间。
- **视口与手势。** 按当前布局向独立视图提供尺寸和排版。播放控件、菜单、歌词浏览及点句跳转按命中区域处理。平板在收起态预备右栏，过渡时冻结歌词，展开落稳后按当前媒体位置激活。
- **进度条与歌词预览。** 横向拖动锁定按下时的曲目和时长，按媒体毫秒调用 `previewSeek`。拖动期间整组歌词同步移动、暂时清除距离模糊，常规时钟和旧回执不能覆盖预览。松手只提交最终坐标一次。缓冲期间沿用进度条的落点判定，取消时恢复上一次待确认位置或当前播放位置。切歌或 AutoMix 交接时取消旧手势。
- **歌词结束。** 末句结束后清除高亮，保留歌词列表与点句交互。动画收尾后由常规位置采样识别循环和回拖。
- **独立播放器的翻译菜单。** `StandalonePlaybackPort` 随快照交付共用的 `TabletTranslationMenu`。`AppleMusicLyricsMenuTarget` 根据当前文档和宿主偏好生成菜单行，字符串和图标从宿主资源及 `ModuleText` 取得。新档案核对 `standalonePlayer` 的偏好读取和队列身份，以及 `lyricsComponentPresentation` 的 `setTranslationPreference`、`setPronunciationPreference`。沿设置列表实际写入路径确认 `lyricDisplayKey`（`key_player_lyrics_larger_text_option_int`）、`lyricDisplayDefault`（`LYRICS`）和枚举序号。独立播放器用 `readLyricPreference` 直接读取主行选项，避免依赖原版歌词页收集偏好流才会更新的缓存。选择注解行时，在主线程核对浏览器队列 ID、歌曲及菜单行可用性，取消在途偏好读取，调用同一宿主 setter 并发布内存选中态。发音为主的排版根据可用性和枚举判定，副行开关切换原文。`LYRICS_MENU` 通过 `onOpenLyricsMenu` 打开 `showEmbeddedLyricsMenu()`。
- **独立播放器的菜单布局。** 平板双栏仅在 `TabletLyricsStage.Live` 显示 42dp 圆钮和 48dp 触区，238dp 面板以右上角向左下展开，歌词右侧预留触区与文字间隔。手机竖屏以 `Progress.onTrackPositioned` 的轨道左缘定位，窄横屏以右栏 `Toolbar` 上方定位。两者共用 37dp 圆钮、48dp 触区、44dp 行高和 `BottomStart` 锚点，菜单受安全区约束并可滚动。菜单与播放器录制层同级，玻璃采样使用播放器自己的 `LayerBackdrop`。API 33 以下或关闭液态玻璃时使用半透明圆钮及面板。展开初段和回吸期间同时保留锚点与跟随圆钮的触区，按下后固定本次触区直到抬手或取消。菜单内容可读后接收新的点击和滚动。外部点击和返回键关闭菜单。回吸完成或菜单退场时释放遮罩、sheet 拖拽和播控自动隐藏门控。
- **独立播放器的 Apple Music Sing。** 在候选 APK 中沿原生人声按钮、浏览器自定义命令和播放服务追踪读写。在 `standalonePlayer.vocalAttenuation` 的 `constructors.customCommand` 登记 `(String, Bundle)`，`methods.sendCustomCommand` 登记浏览器、命令类、参数和返回类型。档案缺失、签名不符或宿主调用失败时记录诊断并隐藏按钮。
- **人声状态与命令。** 在当前队列与浏览器元数据匹配后，从同一份 extras 读取 `PLAYBACK_STATE_EXTRA_VOCAL_ATTENUATION_MODE`、`PLAYBACK_STATE_EXTRA_VOCAL_ATTENUATION_STATE` 和 `PLAYBACK_STATE_EXTRA_VOCAL_ATTENUATION_LEVEL`。本机音频且当前有同步歌词时，只接受 `state = 0/1`，开关以 mode 为准。写入前重新核对浏览器队列、本机路由和当前状态。开启发送 `ACTION_ENABLE_VOCAL_ATTENUATION` 的 `mode = 1` 和记忆的 level，再调用 `ACTION_ENABLE_VOCAL_ATTENUATION_LEVEL`，以适配只读取 mode 的宿主处理分支。初次开启用 `0.1f`，关闭发送 `mode = 0`。人声比例写入范围为 `0.064f..1f`，`1f` 对应原声。
- **人声控件布局。** 竖屏和窄横屏在翻译按钮对侧向上展开。平板共用右栏锚点列，人声胶囊向下展开，翻译圆钮顶边跟随胶囊底边并保留 13dp 间隔。Sing 不可用时沿用原翻译锚点。拖动即时预览，约每 300ms 合并最新值，松手发送终值。切歌、路由或能力变化、退出歌词或打开翻译菜单时取消拖动及待发值。使用播放器的 `overlayBackdrop` 在胶囊轮廓内做一层 `regularGlass` 采样，内部比例填充按轮廓裁切，低版本或关闭玻璃时沿用翻译菜单的深色材质。
- **原版字体。** 歌词组件主题从宿主包按名称解析并缓存 `regular`、`medium`、`semibold` 和 `bold`，分别用于默认的 400、500、600 和 700 字重。导入字体加载成功后优先使用；宿主资源缺失时使用组件的系统字体兜底。适配新构建时核对歌词行样式引用及字体资源的语言变体。
- **行内音译对齐。** 支持经 `LyricTypography.inlinePronunciationLayout` 切换居中与起始对齐两种模式。居中模式在同一词格内按对应字体实测正文和音译的首尾标点与空白，让两者的文字中心尽量对齐；对齐模式将正文与音译向词格起始边对齐，同时保持 Ruby 居中于基字上方。两种模式均在词格内预留 0.15em 留白而不写入歌词文本，折行与共享扫光使用同一实测词格。词内已折行时沿用各行原有的对齐规则。
- **音译去重。** 主唱与和声各自比较整行正文和音译。逐字模式用完整声部文本比较，忽略大小写。纯拉丁复制行允许分词空白不同，混合文字行仍保留词时已配对的音译，包括与原词相同的拉丁词。结构化文档安装和同曲更新也执行整行去重。
- **切换注解。** 同一首歌的正文和时间轴不变时，后到的翻译、音译与手动开关共用注解动画。等新文档就绪后从当前可见位置重排，腾出位置后淡入新注解，关闭时淡出再收拢。保持扫光时钟、间奏和手动浏览位置。轻量模式、拖动预览和视图暂停时直接应用。 播放中替换正文或时间轴时，按当前播放进度定位，让歌词从下方依次进场。
- **正文折行。** 保留显式换行，逐行正文按 ICU 换行边界、逐字或含 Ruby 的正文按实测词格选点。保留 TTML 语言标签，供纯汉字片段选择日文、简中或繁中模型，译文按自身文字分析。优先减少正文行数，再兼顾短语、词间停顿、标点和行宽，尽量避开单字中日韩词相邻边界和过短的行。重复句各自使用原始词时，停顿只影响断点选择。能放进一行的英文跨计时片词组保持成组，超宽内容可用 Android 排版兜底。正文空格和自动间距只在词格同行时占宽。逐字遮罩按折行后的字形几何继续使用原始词时。单个计时片在词格内软换行时，行尾字形和扫光边界按所在的视觉行取坐标。对唱的每个视觉行保持对应的显示侧，字符读序由各段文本方向决定。
- **逐词扫光。** 连续词和视觉换行共用同一条柔边。正常播放时，在相邻词间 31–300 ms 的短空隙里，柔边可小幅向前移动，到下一段结束时与原进度重合。正文和行内音译按同一时刻投影到各自字宽，Ruby 内部音符和长停顿保留原有间隔。暂停保持当前画面，拖动预览用目标时刻。
- **入场与高亮。** 逐行和逐字共用入场时间轴。逐字歌词按各声部的词时确定组边界。主唱与 x-bg 以最早的开唱时间排定行序和入场，以最晚的词尾确定组尾。缺少词时的声部沿用声部或段落时间。下一组开唱时，上一组剩余演唱时间满 50 ms 才允许两组同时高亮，和声尾词也计入。按原始演唱时间判断，视觉提前量不计入重叠。不足 50 ms 时交接焦点，上一组仍可扫完末字。先唱完的一组继续保持高亮，下一组入场时清除已经唱完的组。间奏取得焦点或歌词结束时也会清除高亮。首尾恰好相接时在交界处切行。各声部按自身词时扫光。连续播放时，新行入场才按最早的高亮行更新自动跟随焦点。逐字对唱时，从滚动焦点到最后一条高亮行之间的已唱行保持已扫亮的字形，离开该范围后再淡出。逐行歌词按实际高亮状态控制整行不透明度，目标为高亮 85%、未高亮 20%。正文和 Ruby 使用实色，和声另有声部透明度。
- **间奏布局。** 用前面歌词的最晚原始结束时间与下一句原始开唱时间判断 7 秒门槛。下一组有前置和声时，三点在该组提前入场时撤位，让和声有时间展开。其他间奏在下一组原始开唱时交接焦点。三点区域与前后的歌词行框各相隔主歌词字号的 0.4 倍。定时歌词与三点默认各侧留白 32dp，宿主指定边距时使用宿主值。前后行的自然过渡沿用错峰，插拔时用稳定 ID 保留可见行的位置和速度。手动浏览时沿用可见歌词锚点。
- **TTML Ruby。** 解析时分别保留正文、上置注音及注音片段的时间。Ruby 位于对应正文上方，行内音译（`x-roman`）开关只控制音译。逐字歌词中，正文与 Ruby 沿用该声部的扫光游标。有独立注音时码时按片段推进并在间隔保持原位置，缺少独立时码的 Ruby 随有时码正文整词扫光。
- **和声展开与收起。** XBG 位移随歌词滚动节奏选用同一档弹簧。快速反向时取消待执行的旧位移，透明度从当前值按新方向的时长过渡。下方和声收起时先释放布局占位，文字继续淡出。前置和声上下各使用和声字号的 0.2 倍内边距，主唱与和声的组内间隔为主唱字号的 0.3 倍。前置和声用同一弹簧进度更新主唱位移和实测行高，邻行随行高展开与收起。焦点重叠时保持中间歌词组的和声展开，该组实际高亮时启动扫光。
- **字体与效果。** `LyricInkTheme` 使用已导入的字体，异步就绪后重新测量当前歌词。手动浏览已请求滚动时，字重或断行更新应保留待生效的滚动目标。模糊、模糊半径、和声与辉光均由组件处理。
- **渐进排版。** `prepareSong` 在后台先为播放位置附近最多 20 行准备断行信息。安装时重新读取播放位置，按实际可见行检查断行。遇到首批未覆盖、需要折行且可能受分词影响的文字，先补齐对应范围与邻行，再绘制并启动入场动画。已准备好的行和能直接放下的短句无需等待。手动浏览时换源，发布新文档前也要准备当前可见区域。其余行继续在后台处理，切歌时取消旧任务。
- **断行与动效。** 行内音译先沿用正文及 Ruby 的断点，带上音译后宽度不够才重排。取相邻两次换句间距中较短的一段，结合上一声部唱完到本句起唱的实际停顿，调整滚动阻尼、逐字上浮和长音辉光。同起点的声部共享节奏，重叠时按最后结束的声部计算停顿。保留原始词时和点句目标。
- **换句过渡。** 每行入场时，位移、缩放和焦点亮度采用相同的启动时间与弹簧参数。逐字声部入场时，已扫过的区域独立提亮，时间常数为 20 ms，不等待行错峰。未扫过的主唱正文保持 20% 不透明度。跳转时直接显示目标进度。长音辉光沿用 AMLL 的扫光遮罩，自然入场用 200 ms 渐入。交接时旧行高亮和距离模糊同时开始过渡。逐字高亮与辉光用 450 ms 淡出，逐行歌词亮度和距离模糊用 400 ms 过渡。遇到重叠音节时，旧行可在最多 280 ms 内补完扫光，新行按原时钟入场。
- **点句与回位。** 点选下方歌词时，上方旧行先退开，目标行在 80 ms 内启动。回点上方歌词时，目标行立即下移，下方各行依次跟随。连续点句从当前画面接续，行距不足时缩短错峰。手动浏览后从移动方向的可见边缘开始回位，使用临界阻尼避免回弹。拖动进度条时取消错峰并解除距离模糊。
- **长音辉光。** 按 AMLL 的分词和时长规则判定长音。无注音的连续汉字按字分配时长，带行内音译的汉字按每字平均时长判定。同一个英文词的相邻定时音节间隔不超过 300 ms 时合并判定，辉光按播放时间连续变化。间隔超过 300 ms 时分开判定。各音节仍按原时间扫光，空格和换行分隔单词。光晕与字形共用位移、缩放和扫光遮罩。弱光晕共用最低纹理半径（0.13 em，至少 1.5 px）。按长音峰值适当增加字外光晕的不透明度，增量在 3 秒时降至零。字内 HDR 亮度单独计算，起亮和淡出仍沿用原曲线。主唱与和声各以末词结束为准，普通字与长音沿同一曲线回落，时长基准 2.4 秒并随节奏变化。点句不会把旧行扫到目标时刻。
- **背景亮度。** 独立播放器用现有封面或画框纹理估算长音位置的亮度。对齐歌词视口、当前网格、暂停缩放和切歌混合。亮底只减弱光晕，弱光晕的衰减幅度更小。取不到纹理时沿用深色背景的强度，避免回读屏幕和视频帧。
- **HDR 歌词辉光。** 实验开关默认关闭。Android 16 及以上的独立播放器只在前台展开的逐字歌词页申请 HDR，复用宿主窗口，限制新增请求为普通白的 3 倍。按实际屏幕余量增强 AMLL 长音扫过的笔画与内层光晕，普通字、注解和播放器控件按 SDR 白点合成。窄横屏和平板的动态封面边缘柔光只取蒙版透明度，避免 HDR 窗口的白点变化压暗边缘。手机窄横屏在两侧过渡区沿用 sRGB 模糊和混色，合成后再转回窗口色彩空间。轻量模式、屏幕不支持或封面带增益图时不申请，拖动预览与余量不足时沿用 SDR 绘制。退出时撤销监听并恢复接管前的窗口参数，保留宿主后续更改。
- **歌词排版。** 手机和双栏各自提供 `setViewport` 的基础排版。统一字号偏移为 −10 至 +16 sp，按主唱相对基准字号的比例同步缩放和声、译文和音译，间奏按定时主唱字号测量。行距偏移为 −12 至 +24 dp，作用于普通歌词行之间的额外间距，结果最低为 0 dp。行内音译对齐通过 `LyricTypography.inlinePronunciationLayout` 透传（默认居中，可切换起始对齐）。通过 `setFontWeight` 应用字重预设。组件在挂载和恢复歌词页时读取设置。
- **歌词效果设置。** 偏移可拖动、步进或点数值直接输入。拖动时更新读数，松手后保存。排版区可一起恢复字号偏移、行距偏移、字重和行内音译对齐的默认值。字体卡片和字重选项使用异步读取的导入字体展示样文。模糊偏移仅在距离模糊生效时显示。配置沿用已保存的字重，旧的分项字号和绝对行距键由配置加载清理，两项新偏移从 0 起步。
- **歌词轻量模式。** 在支持组件的构建显示，默认关闭。通过 `setLightweightMode` 同步设置。开启后减轻动画，保留逐字扫光、点句及注解。

歌词行在呈现期间持有正文纹理，行隐藏、脱离列表或重新排版时归还缓存。正文与按字形、半径缓存的光晕共用纹理预算。硬件绘制逐字歌词时，按实测字形预热即将入场的行、下方最近一行及展开中的和声。行内音译与 Ruby 共用正文队列，普通译文复用排版结果。暂停、轻量模式、跳转预览或手动浏览时停止预热。硬件绘制过的长音字形可异步准备光晕。适配时核对宿主传入的可见性和排版更新事件，尤其是有多声部和音译的长行。

定位点句掉帧时，从工作树运行 `pwsh -File .\scripts\capture-lyrics-jank.ps1`，在同一首歌中间隔至少三秒点一次普通句、一次带辉光的句子，再点回同一句观察缓存复用。需要核对冷开时，在开始采集后手动打开 Apple Music、播放器和歌词页。脚本在 `build/diagnostics/lyrics-jank` 保存系统轨迹和本次探针日志，结束后还原设备日志级别。

用日志的 `bootNs` 与系统轨迹对照。先看点句后约 120 毫秒的窗口帧预算和布局、绘制、同步、GPU 耗时，再沿 `LyricKt.seek.tap` 对照预览帧、字形或辉光栅格、播放器事件和跳转确认。观察暂停或恢复时，对照 `browser-pause` 或 `browser-resume` 的指令耗时、`player-toggle` 的界面状态提交、`clock-verify` 的精确读数与后续帧。判断实际出声时间还需核对音频输出轨迹。看双栏冷开时，对照原生展开、预热、歌词安装及双栏预绘制。系统 FrameTimeline 和完整应用跟踪区段以 Android 12 及以上为准。探针日志只记录事件和时间数据，常规使用时无需启用。

[组件接口](../lyrics/README.md) · [证据清单](host-adaptation-checklist.md#lyrics-component-checks)

<a id="chrome-glass"></a>

### 5.5 玻璃导航、mini 与原生面板

**生效与接缝。** 玻璃要求 Android 13 起及精确 `capabilities.glass`，材质、菜单及几何就绪后才接管。分别核对手机底导航、平板顶导航和抽屉，以及各自的底部 Mini。播放器布局和玻璃资格各自取证。资源/成员在 `fragmentChrome`，应用经 [ChromeHostBinding](../host-api/src/main/java/dev/amenhancer/module/hook/ChromeHostBinding.kt) / PlayerSurfacePort 使用语义端口。

| 每构建接缝 | 维护要求 |
|---|---|
| 导航模型、getter、选择 callback、菜单与资源 | 沿实际路径确认标签身份、重复点击、搜索/抽屉与原生选择。按类型和名称核对 `fragmentChrome.resources` 与 `fragmentChrome.phone.resources`，再确认当前视图树。资源类型 `id`、`color`、`dimen` 不参与 DEX 类名映射 |
| sheet 状态/坐标/peek、settleSheet、refreshCollapsedOffset | 原生计算收回终点前同步模块占位并刷新坐标，同 peek 也可刷新；模块值不成为新的原生恢复基线 |
| miniBlur、登录/当前对象及显示入口 | 精确核对静态/实例调用、显示语义与手机/平板资源；不用直接改 visibility 代替原生显示 |
| 原生滚动容器、Compose 场景与 pager | 由宿主绑定识别并缓存，经端口提供位移和方向边界，应用不发现反射或强转宿主 AndroidX |

导航菜单就绪与原生布局完成分别判断。当前 Fragment 平板顶栏须从仅抽屉按钮的方形占位展开为宽大于高的材质；新构建须确认这一形态语义，不以固定像素或菜单数量代替布局完成。接管还要求原生锚点与玻璃承载均无待布局、宽高一致，且 Compose 内容度量满足当前布局约束。窗口或配置变化、导航暂时透明时仍继续跟随锚点；每帧先同步几何，再用同一就绪结果控制原生显隐、玻璃透明度与背景采样启停。布局尚未稳定时保留或恢复原生，并使玻璃导航在同一帧透明，避免两套导航重叠。

#### 内容根的帧序与属性归属

每个 Fragment 内容根由 `FragmentContentRuntime` 持有一个 `FragmentChromeFrame`。准备、附着、销毁和同根重挂都按根对象管理。核对内容根重建时的展开状态与首帧期限，旧树的延迟回调只能操作原会话。独立播放器未接管或失败后，原生 slide 仍走下列帧序。

1. 实读当前导航和模糊层、协调器、sheet、Mini 根与内容、材质父容器及采样源。检查视图身份、父子关系、附着、原生显隐、尺寸和 Insets。节点暂缺时保留原生，后续布局或附着时再挂载。
2. 消费最新播放器运动状态，先写回原生端点，再校准 peek 和底距，同步状态栏、三路收缩进度与按压。端点回调可能重建子树或请求布局，归还前重新核对锚点，待新布局完成再切材质。
3. 分别判断导航和 Mini 的替换资格，通过 `FragmentPlayerSurfacePort.commitChrome` 一次提交。原生触摸隔离、无障碍与模糊绘制拦截只认提交成功的视图。手机菜单未就绪时保留原生导航和 `navBlur.draw()`。
4. 按可见消费者和预热需求更新采样开关、条带与宿主 RenderNode 借用，帧入口直接调用 `ViewBackdrop.onPreDraw()`。不要再调用会注册第二个监听的 `start()`。捕获失败或恢复未就绪时，当帧撤销玻璃压制。完全展开且静止时跳过无消费者的采样。
5. 完成手机承载岛与平板局部层的测量和放置，发布显隐、透明度、层级、前景及实时消费者矩阵。即使矩形未变也要处理待布局。只有在有界等待内才可延迟首帧，超时放行原生。

`FragmentSurfaceBinding` 按 View 身份保存宿主原值和模块上次提交值。玻璃替换、收缩与按压、播放器接管共享这一记录。透明度按宿主原值乘有效系数，任一隐藏通道生效时保持隐藏。接管期间核对 `playerMotion` 自身的 visibility，宿主延迟 42 ms 的模糊任务会读取它。所有模块写入先比较并标记，释放只归还仍持有的属性。`NativeLiquidButton` 的最终按压回调也按当前内容身份交给同一记录合成。

复用既有 `View.setAlpha` 观察先记录宿主意图。原值变化即唤醒内容根，即使压制后的实际写入仍为 `0f → 0f`。显隐和树变化由预绘制实读、布局与附着观察承接，勿增加框架热路径 Hook。平板组装时以同根 `miniBlur` 的窗口实测位置换算播放器落点与局部层矩形，避免重复扣除底距和 Insets。Mini 应显示时，锚点或父容器更换、局部层未完成当前布局、采样未就绪均须保留原生材质。前台恢复、Insets 重排及端点变化都要退出静止快路径。

#### 通用维护：sheet 与 mini 生命周期

原生收回 settling 中只在同 owner、sheet、目标状态下，目标坐标确实改变时通过原生平滑入口更新剩余终点；拖动/展开/隐藏、新目标或稳定状态清旧记录，不直接改 top/translation，也不因相同目标重启动画。终态 `reconcileCollapsedSheet` 只作兜底：已折叠而实际落点错误时合并布局并在完成前阻止该帧绘制，后续 inset/布局变化同样覆盖。

稳定收起的逐帧 peek 更新可单独声明 `fragmentChrome.phone.behavior.collapsedPeekMode="offset"`，缺省继续调用原生 setter。放行前追踪当前包 setter 及其调用：确认固定 peek 只写已声明字段、重算 collapsed offset，并在 state=4 时请求布局，没有遗漏通知或其他副作用。绑定仅在当前 owner、非自动 peek、sheet/父树无待布局且实际位置已对齐时更新字段、调用原生重算并 `offsetTopAndBottom`；目标越界请求原生布局，拖动/settling/展开/恢复仍走 setter。这不允许直接移动正在运行的原生 sheet 动画。

sheet 校准先于 mini 锚点采样，材质岛尺寸/边距在同轮绘制前完成布局，不依赖多个 pre-draw listener 顺序。底栏收缩弹簧运行时暂停 sheet 落点校准，结束后恢复。核对收起的原生 mini 内容是已布局 mini 根的直接子 View，使宽度变化到弹簧落点都能在 mini 子树内完成测量和布局。

手机档案可声明 `fragmentChrome.phone.presentation.hideCollapsedPlayerBackground`。先核对 `BACKGROUND_LAYERS` 隐藏时暂停动效且保留绘制资源，恢复可见时能继续动效并重绘。模块只在播放器完全收起时将原本可见的背景设为 `INVISIBLE`，打开首帧和释放会话时恢复宿主可见性并继续原有 alpha 过渡。

独立播放器向 mini 收起时，从 `SETTLING` 首帧开始预热 `ViewBackdrop`。刚性下拉的 `p` 可先到 `0f`，壳体跨过材质阈值时仍需通知会话。`TransitionGlass` 等源采样就绪后再缓存预烤。落稳后同步恢复原生 mini 内容、材质可见态和原生触摸，手机与平板的原生 mini 玻璃均需向 `ViewBackdrop` 注册实时坐标追踪并在预绘制前同步，避免 `offsetTopAndBottom` 后首帧读到陈旧的窗口矩阵。

Fragment 手机/平板共用 `FragmentMiniStartup`，在 `FragmentSurfaceBinding` 识别当前 Mini 材质时启动，身份变化即撤销旧任务。先检查一次，条件未就绪每 250ms 再查，最多 40 次；已显示、补调成功或异常即结束。补调要求原生登录且存在当前播放对象；每次确认 owner 当前 root 仍附着，销毁取消全部回调。该接入沿既有玻璃资格，不等同独立播放器恢复能力。

原生内容、材质采样和模块岛按视图会话管理。关闭/失败/视图替换恢复仍拥有的透明度、裁剪、尺寸和原生触摸，旧回调不能影响新树。

适配 Fragment 平板侧栏时，从原生动作沿 binding 核对 `drawerOf` 返回同一个 `DrawerLayout`，再确认 `drawerOpen` 进入 `START` 侧栏的打开分支。顶层映射与 `fragmentChrome.members.methods` 的名称须一致。复核玻璃顶栏的前导按钮能接收点击，标签拖拽的命中范围须扣除前导宽度。

Fragment 手机的播放器角色优先在已识别的 sheet、播放器根或 mini 子树查找，缺失时回退内容根。全局布局只淘汰已脱离窗口或会话根的缓存，前台恢复和关闭清空缓存。核对页面容器及 pager 的子树替换、视口尺寸和显隐变化均能刷新滚动目标，旧目标退出时恢复 padding 和裁剪。

液态玻璃的「自动反色」默认开启，展开导航的未选中标签与图标、mini 的文字和播放控件分别按所在材质的明暗选黑白，无有效样本时使用主题或原生颜色。静止时直接绘制选中胶囊和强调色图文。按压、拖动及切换回弹期间，透镜从主背景、Regular 底板导出及透明强调色行取材，可见行按实时胶囊轮廓裁去覆盖区。两路沿完整坐标矩阵对齐。收缩后的选中图标保留强调色，独立搜索按钮按自身材质取色。mini 只在原生内容根内绑定实际存在的歌名、艺人名和播放控制视图，核对手机和平板的布局资源及图标着色入口，留意完整播放器与歌词面板的同名资源。接管期间记录宿主颜色，保留控件状态；关闭自动反色时停止前景采样，导航使用主题和既有图标色，mini 恢复仍由模块拥有的颜色。离开可见 mini 或释放会话时同样恢复 mini 颜色。

宿主已维护兼容的内容 RenderNode 时，可在 `fragmentChrome.members.fields.contentBackdropNode` 声明完整 owner/name/type，经既有解析器预解析。Fragment 手机和平板端口统一校验直接父类型、唯一内容子树、原点/矩阵/alpha/Z、尺寸、父滚动/padding、父背景及前景为空、display list 就绪。借用时以内容子 View 为采集源，内容失效只检查它和持有节点的直接父 View。宿主正常绘制须在 RenderThread 使用引用前更新录制。节点替换、源尺寸或窗口背景变化、首帧就绪时重建模块 wrapper。同一节点的内容刷新推进采集代次。节点不可用时直接画 View。平板只有在内容子 View 能代表父采集目标时才直接画子 View，父级有额外绘制或几何不匹配时画原目标。模块只管理自己的 wrapper 与材质图层，宿主保有节点的 position、clip 和生命周期。

采集条带采用源局部像素坐标。布局稳定后，以导航和 Mini 的边界和运动包络求并集，并按实际尺寸和密度为两种材质与 Tab 透镜预留采样边界。View 回退时，非空且小于全源的交集只裁剪 `source.draw`。条带改变后现有录制持续可用，下一次预绘制按新范围重录。

手机导航由 Android 父级平移时，将包含主胶囊和独立搜索的 Compose 根绑定到采集端。在可见过渡及落点提交导航位置变化，按 Compose 根内位置和同帧 View 矩阵重录。采样低于内容源底边时填入已录制的窗口底色。

Fragment 手机借用宿主节点时，以导航为固定锚点覆盖展开、收缩、mini 和独立搜索的底部范围，使用一张有界的离屏 RenderNode 合成层。消费者以实际采样剪裁和源坐标核对边界，超出时取完整 wrapper。窗口底色和根背景随宿主内容一同录入，以同一坐标系对齐。进入全屏过渡时切回完整 wrapper，播放器回到收起且布局就绪后才恢复条带，关闭会话时释放共享层。平板借用路径直接取完整 wrapper。共享层合并光栅更新，HWUI 的 `prepareTree` 仍可沿各消费者引用遍历。

`com.kyant.backdrop.regular.regularGlass` 用于常规导航底板、平板标签栏底板、独立搜索和 mini。圆角面在 Android 13 起走 SDR Atlas，其他轮廓和低版本使用裁剪及当前 Android 版本支持的模糊。采集比例以短边规则和 `1.2 / 屏幕密度` 的较小值为准，限制在 `0.25–0.50`，条带边界沿用同一比例。完成层使用原始屏幕像素。导航、独立搜索和 mini 共用材质与扩散强度。Regular 固定 5 dp，扩散调整混合权重、面色和暗部滚降。深色 Regular 的暗部滚降随材质短边平滑过渡，保留紧凑与大尺寸的亮度端点。Clear 采用 0.75 dp 基准、对应的内折射与高光配方，关闭外折射和外阴影。条带覆盖两种材质的最大采样范围，设置变更更新挂载中的材质。动态轮廓在绘制和图层阶段读取；原生前景 mini 使用 `clipContent = false`，按压光由完成着色器按轮廓覆盖率合成。普通按压缩放使用变换前的采集坐标，按压进度和触点只更新完成着色器。启用外阴影时核对宿主承载留白和淡出层边界。自动反色通过 `onSampleMaterial` 小尺寸读回已合成材质。首个可采样代次立即读回，后续等材质静默约 170ms 后取最新代次。复用窗口或内容根触摸观察和 `ViewTreeObserver` 的滚动通知，惯性仍在推进时继续延后。折叠及预缩、Tab 交互和播放器滑动期间暂停读回。持续动态源在无交互、无滚动通知时每约 1 秒可补采。无效像素沿用颜色恢复规则，收到新材质代次才重试。

预绘制中的裁剪和留白更新必须先比较当前值，只在实际变化时调用 setter。不要假设原生控件对同值写入没有副作用：适配原生列表时须追踪其 `setClipToPadding` 等覆写，确认首次布局后是否仍无条件 `requestLayout`。每帧重复写入会形成“预绘制 → 请求布局 → 全局布局通知 → 下帧预绘制”的循环，连带触发层级扫描、背景录制和材质绘制；纯 Compose 场景未进入该分支不能证明原生列表路径正常。保持原值捕获、离开目标/关闭时的恢复，以及宿主真实改值后重新接管的语义；不能用降低动画帧率或冻结背景掩盖布局循环。

**变更触发。** 导航模型、原生落位、资源层级或显示/恢复机制改变时调整绑定/会话，复核当前形态；普通材质修改沿用这些宿主接缝。独立收缩规则见下一节。

[人工场景](feature-preservation.md#6-玻璃导航mini与sheet)

<a id="glass-collapse-rendering"></a>

### 5.6 底栏收缩：宿主资格、输入与渲染

**生效与接缝。** 收缩另需 `capabilities.glassScrollCollapse`，由适配层结合 SDK、精确版本及手机底导航/非 `is_tablet` 形态判断。设置只调用 `SettingsViewBridge.supportsGlassScrollCollapse(activity)`，平板和未授予能力的档案保持展开并隐藏收缩与回弹入口。

新形态先确认 mini 与控件高度前提。当前收缩手机无前导抽屉按钮；若新宿主有 leading 或不同高度，绘制、共享几何和触摸命中须使用同一实际输入，不能只改绘制扣减。菜单末项确认为搜索且剩余标签足够时才分离，否则保持单胶囊。mini 不可见不阻止收缩，中央可留空；图标/强调色取实际分离项身份，不能仅凭 isSearch 回退。

#### 通用维护：方向、触摸与动画协调

`GlassBarCollapseController` 统一持有目标、外观状态、动画及滚动监听。导航用主进度，mini 宽度用横向进度，mini 下沉、peek 与内容占高共用纵向进度。折叠先缩窄、展开先上浮，另一轴延迟 50ms；反向打断且剩余纵向行程不超过 15dp 时，两轴保留速度并立即以临界阻尼收敛。计算剩余行程要计入 peek 引起的整张 sheet 位移。输入由 `GlassBarCollapseInput` 独占，`GlassBarTouchRegions` 负责屏幕命中，`GlassBarCollapseLayout.controls` 提供导航共享几何。

| 输入阶段 | 规则 |
|---|---|
| ACTION_DOWN | 固定页面/导航/搜索/mini 起点归属、当前目标与位移基线；展开态整条拖拽带，收缩态按实际控件、RTL 与最小触摸尺寸命中，中央空白不冒充导航 |
| MOVE | 锁定纵轴后，从 slop 外开始计算 64dp 提交距离。展开静止时，允许向列表末尾滚动的上拖按该距离最多预缩 5%；反向清除提示并重新计距。底栏/mini 起点整次排除，即使移出控件 |
| 边界判定 | 当前目标 canScrollVertically(-1/+1) 决定能否向内容起点/末尾滚；边缘外推、静态短内容或未知区域不改状态，拒绝意图不成为惯性方向 |
| UP / CANCEL | 抬手、取消、多指和目标丢失清预缩目标。MOVE 已确认则 UP 只结束；未决短滑可按净方向和最小甩动速度补判。CANCEL 不作速度判定 |
| 原生惯性 | 只跟踪起点命中的容器，延续最后确认方向；弹簧期间不因 peek、padding、列表估算或回弹位移反判，也不累加多列表 |
| 导航/配置/会话变化 | `expand()` 清手势与惯性并同步展开，宿主主动选中也处理；重建不沿旧状态，mini start/end 边距随 RTL 交换 |

原生位移缓存实际运行时类的 framework `computeVerticalScrollOffset(): int` 覆写，不用 RecyclerView 的 scrollY 或模块 AndroidX 强转；单类失败只停该类信号，保留页面观察。Compose 外壳不代表可滚动：在 profile 识别场景内找语义 owner，等子树处理 DOWN 后于 MOVE/UP 查询当前位置的 framework 边界。每手势重选目标，层级失效才重新发现容器/更新 owner；每帧仅检查已发现场景 isShown/高度，不缓存可见性结论，关闭清类缓存。

列表回收也可能触发 global layout，层级发现用显式栈遍历，在已识别的外层滚动目标或 Compose 场景停止，不逐行展开列表子树；ViewPager 的页面承载 RecyclerView 不作为滚动目标，继续深入页面。隐藏 Compose 场景仍登记，以覆盖不触发布局的显隐切换；目标替换/分离时恢复旧 padding。资格检查、材质初始化和收缩配置共用会话设置快照，沿既有短周期及前台恢复刷新，不在重复接入时重新解码设置。

收缩和展开弹簧运行时保留已应用的内容底部留白，所有通道停稳后按当前占高提交一次。短列表、接近末尾及边界未知的列表也沿用此规则，检查停稳后的尾行可达性。模块导航/mini材质沿既有隔离容器局部测量，在本轮绘制前刷完。原生 mini 仅在自身与父 FrameLayout 无待布局时局部测量更新边距，其他情形交还正常布局；不重挂原生控件，不抑制滚动输入。

只观察内容根事件，不消费、改写或重新分发。呈现接管后隐藏的原生导航仍可能收触摸：先向该身份发送 ACTION_CANCEL，再按当前 view 呈现状态隔离其子树；撤销/销毁恢复分派。隔离不覆盖内容根、mini、整条玻璃行，也不改菜单启用或程序化选择；未支持收缩的宿主不进入此路径。

收缩或展开收到新目标时撤销旧任务和待启动通道并保存当前值与速度。预缩弹簧逐帧追踪最新目标并延续速度，只变换导航、独立搜索、mini 材质和原生 mini 的绘制，以各自底部中心为枢轴，在退出提示、切换 mini、展开播放器及销毁时恢复原生 scale 与 pivot。`animateTo` 逐帧调用 postInvalidateOnAnimation，折叠结束补末帧。层级接入、前台恢复和设置刷新时更新 ViewTreeObserver，换实例先解绑旧监听，销毁后不重绑。

播放器打开首帧清滚动输入并冻结可见 mini 的起点边距和 sheet 相对偏移。mini 材质完全淡出后，在隐藏期间结算三个折叠通道。返回时接入最新边距，并在已采样的 sheet 相对偏移上补下沉差值；归零前沿原生 sheet 坐标核对 peek 和 mini 平移，归零重新采样。适配新宿主时确认 mini 根与材质容器是否共享 sheet 位移，以及坐标采样是否排除了提示缩放。

#### 通用维护：收缩渲染

下列为修改收缩/材质实现或同步上游时复核的规则。纯版本名字变化复用这些实现，仍按矩阵覆盖适用的显示和操作场景。

| 层面 | 维护约束 |
|---|---|
| 启用 | `LiquidBottomTabs.optimizeCollapseRendering` 默认 false；GlassNavigation 只在非空 collapseProgress 时打开，其他宿主及通用渲染默认保持 |
| 材质复用 | 常规面板、独立搜索、mini 使用 `regularGlass`，Tab 水珠使用 `nativeTabBarIndicator`，modifier 通过 remember 按材质输入复用，未变的 Mip 与高斯 `RenderEffect` 跨尺寸复用 |
| 承载预留 | `minLayerSize` 默认为零。支持收缩的导航、透镜和独立搜索按当前窗口的展开几何与回弹上界预留，停稳与过渡共用同一预留 |
| 逻辑尺寸 | 预留不改变效果 size、背景坐标、圆角或命中，录制仍见当前逻辑尺寸/padding，结束恢复 DrawContext；有效内容超预留仍绘制，额外背景不泄露 |
| Regular Atlas | 每个材质面以单层采集 L0，串联 Compute13Tap 并在各级源矩形的半像素边界内取样。核对 Atlas 两种排列和旧级透传，按压光只更新外层 Completion |
| 合成与形状 | 收缩调用点选 Auto 裁切，材质效果继续负责模糊/镜片，默认 Offscreen 不改。GlassCollapseShapes 仅收缩手机选 Circular，完整播放器/其他宿主保持原圆角路径 |
| mini | `hasPresentation` 为真且完整播放器进度为零时以当前父宽预留，slot 边距不为负。完整播放器开始展开时取消预留，原生布局与输入保持原语义 |
| 隐藏节点 | 手机的透镜与紧凑内容保持挂载，不可见时跳过测量和放置。静止选中态停用透镜录制、底板导出及折射行，保留选中强调色索引。分离搜索不可见时挂起子测量、放置及录制 |
| 帧阶段 | 连续尺寸在测量、位移/alpha 在 graphicsLayer 读当前不可变几何，组合只读显隐/交互/承载门禁；动态 modifier 逐轴按原顺序收敛约束，背板/折射源保留 required 语义 |
| 标签排版 | 可见与折射行的 Tab 子内容共用展开态宽高约束，外层单元按实时尺寸居中裁剪和放置。可见标签使用 `BasicText` 并按 tab ID 保存当前原始约束与 `TextLayoutResult`。折射文字在约束、文字、样式和字体状态匹配时复用，否则用 `BasicText` 独立测量 |
| 交互时效 | 拖拽、索引、按压高亮和补偿读当前几何；外层标签单元与水珠沿 clamped resting width，背板继承回弹。过渡期间隐藏移动控件的无障碍边界，展开与紧凑停稳后恢复 |
| 资源恢复 | 旋转、分屏、密度/配置变化重算预留；移除时释放层/效果，修改本地上游补丁同步维护 `backdrop/UPSTREAM.md` 与源码 pin |

渲染优化保留弹簧参数、共享几何、位移端口、peek、内容留白和 mini 原生输入。不能以整体缩放文字/图标或冻结背景代替承载复用，单设备性能收益不作为所有设备保证。

可见标签仍使用 `BasicText`，并由 `onTextLayout` 捕获真实的 `TextLayoutResult`；当前导航实例按 tab ID 只保存最近一次原始约束与结果，表随菜单、样式、配置、字体 resolver、密度或方向变化重建，容量限于当前菜单。隐藏折射标签仅在文字、样式、字体状态（无 stale）及原始约束匹配时直接使用该结果绘制；不匹配或隐藏层先于可见层测量时，继续由原 `BasicText` 独立测量回退。`LiquidBottomTabs` 的可选 `refractionContent` 默认仍使用原 `content`，`GlassNavigation` 提供应有前导占位的强调色行，收缩路径可复用已测文字。隐藏行只录制图标和文字，保留尺寸、缩放、方向和底边位移，触摸与无障碍归可见行。透镜激活时依次取得原始背景、导出的 Regular 底板与强调色行。停稳时沿用同一胶囊轮廓与位置，用固定的明暗模式底色近似静止材质，选中图文直接着强调色。交互开始或结束时检查底色衔接、图文对齐和遮罩同步。

折射文字命中复用时，仍须按排版结果的实际尺寸测量、放置独立绘制节点，并保留基线；仅跳过重复 `BasicText` 的测量与放置。不能用空的 placement 块替代文字承载，或依赖未放置子树的绘制 modifier，否则选中指示器采样的源可能缺字。未命中时只测量、放置原 `BasicText`，两条路径都保留原有折射层坐标、颜色滤镜和显隐门禁。

需要测量时沿既有 `AM++/` Trace：collapse/progress（进度×10000）/running、source/record、effects/update、backdrop/record/createLayer 及导航/mini measure/layout/recordView 分段；CPU 区段成对结束，不采样不写标记，CPU 分段不等于 GPU 耗时。操作与视觉标准见[收缩矩阵](feature-preservation.md#glass-collapse-rendering)，[清单](host-adaptation-checklist.md#glass-collapse-rendering-checks)仅登记证据及结果。

性能对照使用同一页面、刷新率及相近滑动方式，按动画标记分别分析过渡与稳定区间；核对 Trace 缓冲区覆盖，只分析实际保留的时间。录制边界、CPU 父子区段及并行线程分别解释，不直接相加，不把整段录制掉帧率称为动画掉帧率。标记未覆盖的开销保留为未归因项，不直接归为纹理分配、shader 编译或 GPU 成本。

<a id="startup-page-prewarm"></a>

### 5.7 导航一级页面启动预热

**生效与接缝。** 独立宿主能力，与玻璃/收缩/双栏无依赖。精确生产档案须授予 `startupPagePrewarm`、提供解析器支持的完整 v1 契约及当前形态导航资源，入口和安装共同限定 schema。普通配置默认由 EnhancementDefaults 与缺键解码共用，已有关闭值保留；默认开启不授予未知构建或形态资格，重开应用生效。

`StartupPagePrewarmContract` 使用 FragmentProfileMembers 解析生命周期、tab 模型、容器构造/参数、原生隐藏事务和共享状态保护；`FragmentStartupPagePrewarmTarget` 安装及隔离失败，`StartupPagePrewarmSession` 持有当前内容 root 的有界任务。原生必须按标签隐藏/显示保留实例，所有导航图、参数键和真实根页面以当前包为证据。

`tabArgumentKey` 与 `titleArgumentKey` 须追溯原生正常创建容器的参数写入点和对应读取点，记录当前包的完整键值与 Bundle 值类型。若键由 `Class.getName()` 与后缀拼接，须确认常量初始化引用的实际类；不能直接沿用旧值或只按类映射推导。成员描述符通过无法证明参数键有效，错误键会使异步 Fragment 事务在原生创建视图时失败。

手机 navigationResource 位于内容根的底部导航；平板可选 tabletNavigationResource 从 Activity 取抽屉菜单并需 tabletMenu 角色，顶部 Compose 不套手机 API。菜单 checked、选中模型及主导航标签一致，不主动开抽屉或选中项；抽屉关闭/玻璃隐藏导航时仍可读取。hostResource 指向一级页面视口，不能预热抽屉/播放器。就绪依据实际视口尺寸与原生菜单/选中状态，不要求平板底部导航具有可见高度。

#### 通用维护：有界任务与副作用

就绪后逐个创建缺失可用一级页面，按原生标签加入隐藏容器并允许事务重排，再用实际视口测量/布局。已访问/系统恢复实例复用并预布局，容器存在不等于已布局；无 View 时有界等待，完成才标记该实例。不创建详情，不维护额外全局页面缓存。

全轮使用 10 秒就绪期限，每次只提交一个事务，完成后再推进；独立超时覆盖事务不回调的等待，全部结束路径撤销。触摸/滑动/切页不中断本轮，每步读取最新选中项与实例，不回切启动页。root 隐藏/脱离/销毁、后台或已保存状态、tab 列表变化停止后续任务；已提交原生事务可完成，迟到回调不预布局新 root。

不调用切页、不改 primaryNavigationFragment、选中项、上次访问或返回栈。隐藏容器播放上下文观察与资料库工具栏重置按精确调用范围保护；普通访问和真实显示继续原生。资料库保护只适用于主线程 view 生命周期内同步派发的事件，新构建若变异步/跨线程须重定归属，不能沿旧窗口。

若宿主把观察入口内联到生命周期，沿创建视图和首次显示两条路径追踪具体协程。档案声明协程接缝时，核对捕获的容器、首次执行标记、显示后的一次性标记、宿主的 Unit 实例，以及协程在主线程的启动方式。只在隐藏预热容器启动首次持续观察时提前完成；已经开始的续体和原生首次显示回调继续执行。

**变更与降级。** 原生参数、保留机制、共享副作用或事务协议变化先停能力再适配；描述符匹配不替代语义确认，新协议升级契约/解析器。日志区分内容回调、排队、事务完成、完成数量与具体停止/超时门禁，ACTIVE 安装不等于预热完成。启动负载、内存与首次真实显示开销由[人工场景](feature-preservation.md#startup-page-prewarm)分别确认。

<a id="tablet-layout"></a>

### 5.8 独立播放器、平板双栏与窗口交接

`PlayerPolicy.playerLayout` 按宿主可用区域像素和密度计算 dp。高大于或等于宽时用竖屏布局，横屏高度不足 600dp 时用窄横屏，其余横屏默认双栏。旋转、多窗口和 DPI 变化后重新判定。升级时忽略并清理 `standalone_player_enabled` 和 `dual_pane_enabled`，保留 `dual_pane_hide_status_bar_enabled` 的选择。

独立播放器安装时，在主界面创建前按 `fragmentChrome.activityClass` 匹配方向请求。仅将主界面的 `SENSOR_PORTRAIT` 改为 `USER`，遵循系统旋转设置。保留平板的 `UNSPECIFIED`、临时方向锁和全屏视频 Activity 的请求。适配时核对主界面创建路径与清单，避免在生命周期回调中反复写入方向。

窄横屏主播放区保留上一首、播放或暂停、下一首，随机与循环由队列页操作。播放键居于进度条与媒体音量条之间，高度不足时优先保留进度与切歌。定时歌词沿用手机字号和用户设置，按包含换行、译文和音译的实测行高居中。长句优先保证首行可见，空间不足时先让出顶部渐隐余量。

沿 `standalonePlayer.resources` 核对内容根、协调容器、Mini、封面及圆角。结合 `fragmentChrome` 验证顶栏、底栏、抽屉和面板状态。以同一窗口坐标对齐 Mini 封面和独立层，按展开、拖回、取消和收起终点检查可见性与触摸交还。随机和循环继续使用 `indexed` 中的 `tablet-playback-*`，核对命令可用性、后端连接、线程及禁用状态。

手机收起态的上滑起点取可见 Mini 和 `player_sheet_container` 在 `player_coordinator` 内露出的范围。按当前 View 位置判定间隙及外缘，底栏优先使用实际触区。原生底栏取菜单行，液态玻璃复用展开行、收缩胶囊和独立搜索的命中规则。手势从按下位置归属，竖向上移超过宿主的 touch slop 时由内容根先接管，再取消原派发链。保留 Mini 点击、长按和下滑，以及原生视频的手势入口。顶栏形态沿用 Mini 的触区和方向判定。

适配新宿主时核对 `touchIntercept` 和 `touchEvent` 的起点与阈值，以及 `nestedStart`、`nestedPreScroll` 识别的 sheet 内滚动子项。页面列表与 sheet 的滚动归属由实际容器和原生行为确定。

独立播放器默认按静态封面的实际比例显示，按高清图长边判断目标分辨率，用短边排除占位图。核对 `getArtworkUrl` 解码结果与 `submitBitmap` 原生预览的身份、比例和交付顺序。裁切封面黑边开关仅控制方图对称纯黑边的识别与裁切，默认关闭。Mini 的完整封面槽位应能单独测量和隐藏，确保卡片与共享层端点一致。MV 和 Editorial 视频沿用各自的比例契约。

#### 内容视图重建

沿 `FragmentChromeFactory` 核对准备、附着、延迟绑定、脱离与销毁。旧根仍附着且独立层已经接管时，先遮蔽将被丢弃的原生协调容器，再撤销渲染与输入租约。临时脱离的根须能用原生布局重新绑定。

同一任务内重建时，用服务代次、队列项 ID 和媒体 ID 校验保存的展开页。只交接详情选择、面板和播控显隐，歌词可用性及队列内容由新播放会话填充。展开恢复从 `onPreparing` 到 `showPlayer()` 共用 `GlassFirstFrame` 的 750 ms 可见首帧期限，独立于玻璃材质开关。原生收起或隐藏、曲目或服务不匹配、播放不可用、原生视频、失败和视图销毁均释放对应门控。沿当前构建的原生端点与视图回调确认以上时序可由既有生命周期接缝覆盖。

#### 横屏系统栏

窄横屏播放器在展开落稳后隐藏状态栏和导航栏，允许边缘滑动短暂显示。平板双栏仍按隐藏偏好只管理状态栏。收起动画期间保持隐藏，收起落稳、切回竖屏、全屏视频接管或会话关闭时恢复原可见性和系统栏行为。原先隐藏的栏不得被强制显示。

Android 11 起，`PlayerStatusBarInsets` 从 `android.R.id.content` 向上定位 DecorView 下的内容分支，只在一个 View 上使用原生 Insets 监听器和动画回调。普通派发和动画进度分别固定接管前可见的各系统栏占位，保留其他类型和宿主回调。恢复动画结束且真实 Insets 稳定后解除冻结，快速重开复用原窗口状态，脱离窗口时清理。该机制使用零个 Xposed Hook，无需按宿主版本逆向或登记成员。用主页顶栏、列表与 Mini 的窗口坐标检查隐藏和恢复期间是否跳动。

#### 独立播放器标题与队列元数据

沿原生歌名和艺人绑定定位 `standalonePlayer.titleNavigation.methods.open`，核对曲目、来源容器、`ARTIST_ID`、Activity 和 View 的参数顺序，以及 `pendingAction` 对应的可写 `Runnable` 字段。沿 `playeractionsheet` 项点击和单候选的 `Runnable` 追踪共用执行器。将声明在标题操作控制器或其父类上的实例方法登记为 `titleNavigation.direct.methods.route`，核对返回值、模型、View、位置与可空动作上下文的描述符。登记曲目分支实际创建的艺人、专辑、歌单模型构造器，并从当前 APK 核对命名模型的读写方法。找不到共同执行器或构造契约时，保留 `open` 与 `pendingAction`，省略 `direct`。

候选按当前播放项构造。核对原生的无效 ID、特殊内容分支、候选顺序、资料库标志和持久 ID。普通曲目先检查单个 `ARTIST_ID` 和专辑目录 ID，只有来源容器的 `getContentType() == 4` 才加入歌单。零候选无动作。一项交给原生单项分支。多项使用标题区液态玻璃浮层，艺人与专辑副标题沿用独立播放器的显示名，歌单副标题取来源容器标题。Movie、Show、缺少或无法解析 `direct` 时调用原生 `open`，由宿主选择直接导航或展示 `playeractionsheet`。`StandaloneActionSheet` 的替换范围仍为更多操作的 `actionsheet`。

沿原生单候选写入 `pendingAction` 和申请折叠状态 4 的路径核对交接。改由浮层选项时，菜单退场结束后将共用执行器封入同一个 `pendingTitleNavigation`，再申请折叠。宿主端点写回、独立层让出后，从 `releaseMotion` 执行一次。点选时及执行前复核服务代次、队列与媒体身份、宿主操作控制器、已挂载的宿主 View。确认切曲、会话失效、重新展开和折叠取消不会执行过期跳转。

使用实际接收点击的标题区坐标及其所在栏的可用范围定位菜单。标题行放置时采集坐标，宿主元数据就绪后即可按当前队列项启用点击。竖屏以安全视口居中，队列落稳后使用列表内标题。窄横屏和平板使用当前控件所在栏，避开系统栏与挖孔，下方放不下时向上翻转并限制高度。按返回键或点击透明外部触区关闭，换曲、收起、窗口尺寸变化及失焦时清除菜单与选中项。玻璃效果、前景对比度与低版本材质沿用独立播放器的材质路径。

沿原生收藏按钮核对 `standalonePlayer` 的 `canFavorite`、`libraryReady`、`getLikeState`、`favorite` 和 `setLikeState`。按钮显隐以当前曲目的宿主资格和资料库就绪状态为准。核对 `LikeState` 与原生点击分支，`LIKED` 显示实心星，新曲目返回 `NONE`、`DISLIKED` 或 `UNKNOWN` 时显示空心星。切歌后只读与新队列身份一致的宿主曲目，已显示的按钮在写回等待期灰显，收到状态变更或 10 秒超时后重新按当前 `LikeState` 判定可点。

在 `standalonePlayer.explicitContent` 核对实际媒体对象的 `PlayerMediaItem.isExplicitContent()Z`。当前曲、队列、历史及 AutoMix 入场与退场曲目各自保留 Explicit 值，读不到时按未标记显示。标题区点击使用当前可见文案对应的队列 ID。徽标按文字基线对齐，先保留徽标宽度，再按剩余宽度测量跑马灯或单行省略的歌名。

竖屏切页时，大标题与小标题按各自的端点宽度测量，动作按钮随标题移动。队列落稳后由列表内的当前曲行接管点击。封面展开后的空闲预挂载仅准备视图，保持歌词时钟和输入暂停。历史队列与目录元数据预取仍由宿主会话按实际选择及曲目变化触发。

独立播放器在主线程用 `StandalonePlayback` 发布快照时读取已确认别名。当前曲的歌名、艺人、专辑来自同一别名，缺项沿用原值。邻曲、队列及历史按已验证的目录 ID 覆盖显示。资料库持久 ID 只用于核对当前原生队列项及已验证的目录映射，目录查询使用目录 ID。活动会话监听 `PlaybackManager.onCatalogMetadataResolved`，仅在持有对应目录 ID 时更新，模式切换或关闭时从原生快照重发。退出时注销监听，已投递回调仍须检查会话。预取按当前曲、邻曲、待播和最近历史排序，复用目录解析的预算与在途去重。

待播队列在源头与当前项分离，按当前队列 ID 之后切片并去重，避免把当前播放项重新混入待播列表。标题栏与窄横屏封面共享滑动切歌状态：本机控制器通过 `com.apple.android.music.playback.controller.LocalMediaPlayerController.player` 读取 `getPreviousItemIndex()`、`getNextItemIndex()`、`getRepeatMode()` 与 `getQueueItemAtIndex(int)`（返回类型需与 `getCurrentItem()` 一致），在未打开队列页且不调用 `getAllQueueItems()` 的前提下解析上一首与下一首。手动滑动在 `RepeatMode.Off` 与 `RepeatMode.One` 首尾停止、在 `RepeatMode.All` 下可环回且单曲队列不翻向自身；发送 `skipToQueueItemWithId` 前须在控制器线程复核当前项与目标项。命名接口缺失或远程控制器场景下记录诊断日志并回弹，不影响原有切歌按钮。

上一首按钮使用当前曲目的播放时钟。进度严格超过 3000 ms 或没有上一项时，允许定位的当前曲回到开头。回零尚未得到时钟确认时，连点按已提交的位置判断。AutoMix 入场曲占主导或已交接时禁止向旧曲回零。暂停时切歌或回零后恢复播放。Mini 横滑与展开页一样按相邻队列 ID 直切。

队列移除使用独立可选组 `standalonePlayer.queueRemoval`。沿原生歌曲行的 `ITEM_QUEUE_ID`、`REMOVE_QUEUE_ITEM` 和服务接收端核对 `MediaPlayerController.removeQueueItemWithId(long): void`（实例调用，`invocationOnly`）及 Activity 级 `PlayerActivityViewModel.getSharePlayConnected()`。缺少契约或无法判定路由时只关闭移除。仅本机可编辑队列支持移除手动加入、普通待播和 AutoPlay 项。排除 SharePlay、当前曲、历史和正在交接的混音双曲。控制器线程须复核当前项、编辑资格和目标分区。按队列实例 ID 等待宿主快照确认，超时或上下文变化后恢复真实队列。

#### 独立播放器更多操作

从原生播放页的更多按钮开始，追踪曲目和来源容器进入操作控制器、资料库异步刷新、成功与失败回调，直到 `ActionSheetDialogFragment` 的 `show`。同时检查刷新后继续查询来源容器的分支。`standalonePlayer.actionSheet` 登记实际订阅方法和回调类型、展示入口以及 Fragment 生命周期和模型的完整描述符。订阅回调继承本次独立播放器请求，`show` 按请求和控制器身份匹配。兼容组缺失或解析失败时记录诊断，沿原生更多按钮入口展示原弹窗。

沿 `ActionSheetDialogFragment.onCreateView` 定位原生菜单 builder、`ActionSheetDialogViewModel.getDataSource` 和点击执行器。用当前构建的 FragmentManager 驱动视图生命周期，在初始保存状态设定 `android:showsDialog=false`，并将事务的最高生命周期设为 `STARTED`。检查对应的保存状态层级，以及原生 `onResume`、关闭方法、各点击分支对 Dialog Window、Activity、FragmentManager 和宿主 View 的读取。确认退出后原生生命周期释放执行器订阅，并单独核对菜单内睡眠定时器的订阅。

核对 `buildMenu` 的操作控制器参数及其无参页面取值方法，返回类型应与 `standalonePlayer.fields.pane` 一致。独立播放器的控制器还没有页面时，只在独立更多菜单构建期间用 `SONG` 页面上下文确认原生是否允许 `SLEEP_TIMER`。在 Fragment 从数据源复制动作到点击执行器之前补入这一个枚举项，保持其余动作的顺序与索引映射。

按数据源顺序读取行的本地化标题、启用态、枚举语义和 `iconResourceId`。对第 0 位曲目头，从原生 binding 和位置分支核对 `getCollectionId()` 与对应的专辑导航资格，用同一个第 0 位点击执行器转发「前往专辑」。沿执行器确认站内页面、播放动作和二级弹窗的调用目标。抽屉退出完成后转发点击，并对可能被独立播放器遮住的宿主页调用收起。

#### 独立播放器音频质量设置

沿原生音质弹窗的设置按钮追踪宿主导航方法，结合 APK 资源表与导航图确认 Activity、目标 Fragment 及参数。使用站内导航方法时，在可选的 `standalonePlayer.audioQualitySettings` 登记 `activity`、`resources.destination` 和 `methods.open` 的完整描述符，按资源名解析目标 ID。契约、方法或资源不可用时，音质弹窗只显示确认按钮。确认弹窗淡出完成后才导航，宿主返回栈能恢复播放器与返回键焦点。

抽屉挂在 `PlayerOverlay.More`，使用 `PlayerSheetContainer` 的同层录制和玻璃材质。核对手机半展开和全展开的列表滚动交接、平板浮窗以及短窗口的全屏安全区。切歌、视频切换、播放器收起及会话离开时取消当前请求，检查在途刷新完成后原生弹窗仍受该请求的归属约束。

#### 视频、封面与恢复

从 `standalonePlayer.musicVideo` 核对视频输出 Surface、宽高与像素比例、控制线程、全屏 Activity、请求码、动画和停止回调。按 Mini、独立视频卡、全屏和返回顺序确认同一时刻只有当前所有者持有输出。检查切歌、回后台、全屏启动失败和关闭后恢复。

独立播放器接管展开页时立即认领 `standalonePlayer.editorialVideo`，无需等待 URL。检查方卡和 `motion_switcher` 两格的 listener 与当前 registry 的关系。替换内容树或 registry 后重新摘除匹配的绑定，拦截后续 attach。交还时只重放当前 registry 上仍在窗口内且没有新 listener 的绑定。核实原生解码与 42 ms 模糊回调同时停止。

沿 `player-metadata-publish-method` 和播放项转换方法核对 `ALBUM_EDITORIAL_VIDEOS` 的异步回填。按会话代次、队列 ID 及双方可用的目录 ID 对齐，补齐规格和预览图。保留同规格新地址供直读失败时切换。遵守宿主动效、减弱动态效果和网络限制。HLS 清单直连，分片和初始化段可缓存。元数据、registry 和输出晚到均应允许重新评估。

<a id="metadata"></a>

### 5.9 名称修正与元数据表面

[证据清单](host-adaptation-checklist.md#metadata-checks) · [人工场景](feature-preservation.md#metadata)

**适用范围。** 从 Apple Music 7.0.0 正式版（1614）起，以实际构建的包和精确档案为准。名称修正只需要以下八个 `hookTargets` 键。`hookTargets` 仍可包含供独立能力使用的键，清单与 `AppleMusicHookPoint` 枚举保持一致。

| 职责 | 必需键 | 核对内容 |
|---|---|---|
| 目录访问 | `MEDIA_API_REPOSITORY_HOLDER_CLASS` | 以只读原生入口取 MediaApi、账号上下文和目录响应，解析 Attributes 原始快照 |
| 请求隔离 | `MEDIA_API_LOCALIZATION`、`CONTENT_HTTP_LOCALIZATION` | 参数转换保留模块 token，HTTP 按 token 指定地区和语言，去掉出站标记并记录状态码 |
| 当前曲证据 | `LOCAL_MEDIA_PLAYER_METADATA_UPDATED`、`LOCAL_MEDIA_PLAYER_INDEX_CHANGED`、`LOCAL_MEDIA_PLAYER_CONTROLLER_STATE` | 一次解析三种回调及当前项、队列实例 ID、媒体类型和订阅目录 ID 的读入口 |
| 原生队列 | `IN_APP_QUEUE_ADAPTER_SUBMIT`、`IN_APP_QUEUE_ADAPTER_BIND` | 提交时限量预取，绑定时记录已显示位置和队列实例 ID，刷新前复核两者 |

**播放契约。** 从 `PlayerQueueItem#getItem()` 的返回接口核对 `PlayerMediaItem#getType()` 的歌曲值、`getSubscriptionStoreId()` 和文字、曲风及时长 getter。检查资料库、商店项和继承的电台实现。沿 Media3 extras 的生成点核对 `MEDIA_ITEM_TYPE`、`ITEM_QUEUE_ID` 以及 `METADATA_KEY_MEDIA_ID` 与 `PERSISTENT_ID` 的区别。只用可信订阅目录 ID 与队列实例 ID 发布和预取歌曲。

恢复播放时，播放器控制器的 `currentKey()` 可能晚于首个 Media3 发布就绪。展开页与 Mini 仅在 metadata extras 同时通过歌曲类型、数字目录 ID、排除 `PERSISTENT_ID` 和非零 `queueId` 校验后，才可在当前 key 为空时建立候选身份；若当前 key 已存在则必须精确匹配。收到真实当前 key 后立即以它为准。刷新时按最新队列 ID 和目录 ID 复核活跃发布，防止预加载项串台，并在切歌、关闭或模式切换时从各自保存的原文恢复。

**播放发布。** 原生播放页沿 `AppleMusicSymbols.PlayerMetadataPublishMethod` 捕获并改写原始 Media3 元数据。Mini 布局可能位于 `PlayerMainFragment` 下，其全局监听器会在启动、回到前台或 Fragment 重建后直接读取浏览器当前元数据，绕过 `PLAYER_METADATA_HUB` 的发布入口。从 `mini_player_title` 与 `mini_player_artist` 的绑定分别追踪主播放页的全局监听器与浏览器直接监听器：前者在 `metadataPresentation.methods` 登记 `mainPlayerMetadata` 与移除回调的 `removeGlobalPlayerListener`，后者登记 `miniPlayerMetadata` 与 `removeBrowserListener`。每种回调方法按存活接收者分别保存发布记录，多个 Fragment 实例互不覆盖，移除监听器只丢弃对应实例，避免向已注销对象重发。`standalonePlayer.titleNavigation.open` 从当前歌曲创建 `ArtistCollectionItem` 与 `AlbumCollectionItem`；核对这两种行在列表绑定中的标题 getter，并将其分别映射到当前歌曲 `Alias.artist` 和 `Alias.album`。异步查询、热缓存打开与模式关闭均保留原始模型值供回退，不扫描视图文本。各播放发布路径共享 Media3 的复制构造，保留 extras，按媒体 ID 和 `queueId` 校验当前曲。切模式或关闭时用各自的原始对象重发，移除的监听器停止接收重发。身份发布与歌词继续使用原始身份证据。系统入口保持 `MediaSession.setMetadata/setQueue`，显式 ID 优先，只有缺少有效显式 ID 时才用唯一账号文字匹配。独立播放器沿 §5.8 验收。

从 `MetadataToPlaybackItemMethod` 的声明类核对反向转换。由 `MediaPlayerController` 与 `PlayerQueueItem` 构造 Media3 的方法须在原始读取作用域内，避免已修正的资料库行把别名带入播放快照。

**只读覆盖。** 通过 `MediaEntityToSongConverterMethod`、`NativeLibrarySongConverterMethod` 与 `NativeLibraryAlbumConverterMethod` 关联源和转换结果。目录 `MediaEntity` 转成 `model.Album` 的入口也要保留可信目录 ID。核对 `MediaEntity`、`Attributes`、`Song`、`Album`、`CollectionItemView` 与 `BaseContentItem` 的实际读路径。原生专辑使用已验证的目录 `id`，并排除等于本地 `persistentId` 的值；标题、艺人、`getSubTitle()` 和 `getGenreName()` 均从原模型读取。原生 `Song` 从 `BasePlaybackItem#getPlaybackDuration()` 读秒数并换算为毫秒。原生歌曲模型没有曲风 getter 时，可按歌曲的专辑目录 ID 复用同进程已读取的原生专辑 `getGenreName()`；专辑晚于歌曲转换时回填歌曲记录。运行时初始化阶段可在后台线程以 `OPEN_READONLY` 与 `NO_LOCALIZED_COLLATORS` 一次性打开宿主 `MediaLibrary.sqlitedb`，单条 SQL 按 `item_store.item_pid`、`item.genre_id`、`genre.genre_id` 关联读取 `subscription_store_item_id > 0` 且非空 `genre` 的目录歌曲曲风，写入只读线程安全的内存索引后立即关闭 `Cursor` 与 `SQLiteDatabase`。主线程及列表 bind/getter 热路径禁止 SQLite I/O，严禁写入、建表或修改宿主数据库；文件缺失、无权限、被锁或表结构变化时记录日志并降级为空表。歌曲自身与 `LibraryMediaItem` 曲风、专辑曲风继承优先，仍为空时以 O(1) 从内存索引补齐；索引异步到达后回填已登记缺曲风歌曲、同步触发第 2 层证据并通知活跃表面补刷。不得为补曲风发起网络请求，也不要误用 `SVItem` 的作品名等属性。纯本地对象不进入目录请求。原始快照及转换运行在绕过覆盖的作用域内。宿主模型、点击身份、原生行数据和持久记录保持原值。

**查询与行级刷新。** RecyclerView 捕获通用绑定实际读取的可信 ID，按可见 holder、adapter 和绑定位置点刷。核对 `metadataPresentation.recycler` 的 `bindingAdapterPosition` 与 `notifyItemChanged` 描述符。Compose 在共用 `metadataPresentation.methods.lockup` 和 `lockupOverride` 的行组合，以及主线程上非 Epoxy、非 RecyclerView 绑定的展示读取中，通过 `createState/readState/writeState` 读取共享行状态。锁扣外读取覆盖懒加载条目在锁扣方法返回后执行的 `getTitle()`、上层列表过滤和模型组合读取；Compose 运行时的 Snapshot 读观察者据此订阅当前 `RecomposeScope`，异步结果写入同一行状态后触发原地重组，切模式或关闭写入当前别名或原始值。宿主 `MediaEntity`、`Attributes` 与行对象保持原值。Epoxy 在 `buildModelsDispatch` 的控制器构建作用域记录目录 ID 和本次构建的别名状态。异步结果按帧与控制器合并。只有控制器附着于可见 RecyclerView 时才触发重建：控制器公开无参 void 的 `requestForcedModelBuild()` 时，先调用 Epoxy 基类公开无参 void 的 `cancelPendingModelBuild()` 取消已排队构建，再调用该方法清除分页模型缓存并重建，确保清缓存后有对应构建，且普通局部构建不会消费待刷新状态；其他控制器经 Epoxy 基类调用 `requestDelayedModelBuild(0)`。若结果早于可见挂接到达，控制器保留一个待刷新标记，并在后续挂接时重新检查可见性后入队。强制重建完成（含空列表）或新模型读取当前别名后清除待刷新标记，避免循环构建。Epoxy 调度与 Compose 行状态保持轻量，封面连续性使用独立职责。列表首次展示读取仍按页面优先级进入目录批处理。

**集合页模型刷新。** 部分集合页在 ViewModel 中把标题、艺人和副标题复制进不可变行模型，Compose 组合期只消费已生成的行对象；单靠行级重组或 Epoxy 重建无法看到迟到别名。核对 `metadataPresentation.collection` 的 `refreshState`、`publishHeader`、`publishFooter`、`getData`、`distinct`、`trackTransform` 与 `onCleared` 描述符，并确认 `trackTransform` 所属收集器持有基类 ViewModel 字段。转换作用域覆盖页头、页脚发布与曲目列表转换，按 ViewModel 弱引用记录读取的目录 ID；转换期读取优先进入该作用域，不再创建无订阅者的 Compose 行状态，未命中别名仍合帧进入 `PAGE_RESOLUTION`。异步结果和配置变化只标记待刷新并按帧合并到 ViewModel；刷新调用宿主页头/页脚发布方法，并在内存内通过 `refreshState` 重新驱动结果流。身份去重谓词默认过滤同一 `MediaEntity` 与曲目数组，刷新令牌只让对应 ViewModel 的新发射通过一次，再由宿主 `transformToTrackList`、`transformToHeaderMetadata`、`transformToFooter` 重新生成模型。不得调用 `reloadData`、`refreshData`，不得改写实体、`Attributes` 或缓存；清理或回收后取消待刷新并注销索引。切换模式或关闭修正后同样重新转换，以恢复原始快照。

**目录证据。** `library-*` 只以 `Attributes.playParams.catalogId` 关联，归一成对应目录类型。无 `catalogId` 的非资料库资源才核对目录 `href` 与资源 `id`，原生歌曲使用 `subscriptionStoreId`，原生专辑使用目录 `id` 并排除本地 `persistentId`。核对歌曲和专辑响应的 `Attributes.name` 或 `shortName`、`artistName`，分别写入 `Alias.title` 与 `Alias.artist`，使专辑卡片标题和艺人副标题同步覆盖；目录专辑可通过 `relationships.tracks` 与同专辑歌曲双向关联。目标区直查专辑返回明确缺失（404）且非瞬态失败时，先按同一批处理队列回退查询 `us` 区域加目标语种 `l=`（仅当结果与账号专辑名或艺人有差异时采纳，无差异按缺失处理）；仍缺失时，若同专辑已解析或缓存歌曲在目标语言下给出唯一一致的 `Alias.album`，可零网络派生该专辑别名并写入内存与 SQLite 缓存（仅当同专辑歌曲原艺人与专辑原艺人一致且结果唯一时采用歌曲翻译艺人，合辑或合唱条目保留专辑原艺人，专辑名冲突或无变化时跳过）。CN 和 JP 按目标地区及语言批查。Original 的歌曲从强曲风与东亚 ISRC 选唯一地区，艺人和专辑先核对自身 `genreNames` / `genreName`；专辑曲风缺失时，只可使用已验证同专辑歌曲且收敛到单一地区的证据。第 1 层弱证据或冲突跳过直查请求。无唯一地区或账号地区和语言均已匹配时保留原文。大陆、香港、澳门和台湾统一使用 `cn / zh-Hans-CN`。直查与热缓存使用相同的模式、实体类型、目录 ID 与目标语言。

**Original 艺人名。** 核对 `ArtistEpoxyController.buildModels` 中页头取名的 `MediaEntity.getTitle()` 与属性读取。按艺人目录 ID 优先读取当前地区缓存及原地区 `V2:ARTIST` 记录。无明确曲风时只接受唯一目标语言，明确曲风限定目标语言，曲风冲突或账号同区同语时保留原值。歌曲、专辑只在 `relationships.artists` 指向唯一目录艺人且原文和译名均为单人署名时提供反哺。相同 ID 的译名及语言须一致，分歧时撤回并刷新。派生艺人名随模式清除，不参与地区判断，不单独发起请求。

Original 缺少有效本地 ISRC、第 1 层无东亚地区证据且无冲突时，可在未命中本地正缓存复用后使用第 2 层已确认证据：仅强曲风、东亚 ISRC 或第 3 层有效返回的歌曲可写入，按账号侧归一化专辑与主艺人文本索引，专辑唯一证据优先于主艺人唯一证据；合作曲与合辑不写入、不命中主艺人证据，同一专辑或主艺人观测到多个东亚地区、曲风与东亚 ISRC 矛盾或命中 `otherRegionalGenres` 时停止复用。其他有效 ISRC 本身不提供共享地区证据，不影响同专辑或主艺人的已有判断，单曲仍遵守有效 ISRC 的查询限制。Original 缓存库由 v1 升级时仅移除无法追溯来源的旧 `conflict` 行，重新观测后产生的冲突跨重启保留。确认证据保存在现有 Original SQLite 缓存库，随原地区缓存启动预热加载。无可用复用证据时，当前播放歌曲与可见/展示列表路径（RecyclerView、Compose、Epoxy、页外展示读取）可按可信目录歌曲 ID 进入第 3 层账号当前地区批量目录查询；独立播放器后台队列预取等非可见批量预取不触发，已带任意有效 ISRC（含欧美 `US`/`GB` 等）的目录曲目不得进入。查询前批量核对 `original_account_lookup_negative`，单批最多 50 ID，复用 32 ms 合并窗口、优先级调度及最多 2 个并发批次，请求只传 `ids` 与 `platform=android`，不得添加模块请求 token、`l` 或改写共享 storefront。返回有效 ISRC 或强曲风时回填账号证据、写入第 2 层并立即衔接到目标地区批量解析与实时发布；查询完整分页中明确缺项、歌曲实体完整仍无东亚证据或确认非东亚时，将目录 ID 批量持久写入负缓存，跨重启不再复查；网络超时、断网、限流或不完整分页等瞬态失败只保留既有 5 秒内存退避，不写持久负缓存。

目标区已经选定且精确 ID 直查明确返回 `Missing` 后，若本地缺少可用 ISRC，可在现有 ISRC 回退并发槽内先按可信目录 ID 查询账号当前地区单曲，保持无模块请求 token、无 `l` 的账号请求，补全缺失的 ISRC、时长、分级、艺人、专辑和曲风后再继续目标区 `filter[isrc]` 查询。Original 仅在补回后的真实曲风和 ISRC 无冲突且 `originalLanguage` 等于当前目标语言时继续；否则记录真实地区证据并保留账号原文。补查超时、断网或限流按 `Failed` 走既有 5 秒内存退避，不写持久负缓存；成功补回的 ISRC 与目标区正结果按既有机制缓存。

**Room、请求与缓存隔离。** 宿主 Room 及账号 storefront 保持原样，模块只消费原始快照。仅由对应 token 的目录请求改写路径和本地化头。普通宿主请求透传。按模式隔离模块 SQLite，按地区、语言和目录 ID 合并在途工作，切换后旧会话结果不得发布。直查精确 ID 并一次确认歌名、艺人和专辑。只有目标区明确缺项且已有可信 ISRC，或已按上述规则从账号区补全 ISRC 后，才查询同地区候选，分页必须完整，资源类型、规范化 ISRC、已知分级和 15,000 ms 以内时长差需匹配。多候选先按账号 `artist`/`album` 文本一致，或按同一目标语言下已有本地缓存的所属专辑名收窄，无需查询专辑。接着按账号 `album` 的 `- Single` / `- EP` 后缀匹配同发行形态，常规专辑优先排除这两种后缀，且筛选为空时不收窄。剩余候选的 `(title, artist, album)` 全同直接命中；`(title, artist)` 全同但专辑不同，保留一致标题和艺人并回退账号专辑；标题或艺人分歧视为歧义。歌曲目标区直查缺失且无法进入 ISRC 回退，或 ISRC 回退缺失、有歧义时，可在同一队列按原目录 ID 和目标语种批查 `us` 一次。结果须有完整三字段且与账号原文有差异。歌曲仍无有效别名时可用同语言缓存专辑补齐专辑名及同源艺人，仅在内存展示并保留账号歌名。已有歌曲别名时仅补原文字段并更新内存与 SQLite。歌曲提交与专辑直查、兜底或派生完成时均可尝试补齐。明确负结果留在有界内存缓存，网络失败短退避，可见请求可重试。文本比较保留文字脚本与汉字差异。

Original 缺少地区证据时先按当前 Original SQLite 或预热内存缓存尝试本地正缓存复用：已验证目录 ID 唯一命中一条完整别名且目标语言、账号地区/语言和账号文字均通过策略核对时才可本地提交。未命中且无第 2 层唯一证据时，仅当前播放歌曲与可见/展示列表按第 3 层批量规则补查，后台队列预取与浏览批量保持零账号区查询。账号有明确目标语言时只读该语言键；证据冲突、目标语言不匹配或账号已有等价文字时保留原文。SQLite 预热完成后，仅当前活跃模式通知播放发布桥重新核对当前出口，补齐首个发布早于预热的竞态；资料库曲风索引异步完成回填后同样通知活跃表面补刷。

**验收分界。** 实时发布覆盖原生播放页、迷你播放器、原生队列点刷、系统 MediaSession、独立播放器及播放页前往艺人/专辑面板。列表实时覆盖通用 RecyclerView、Epoxy 和 Compose lockup。主页专辑、资料库最近添加/专辑及其他提前保存文字的页面按原生重建验收，检查冷缓存晚到时的刷新、模式切换后的原文恢复、点按、收藏与菜单。封面连续性按 `listen-now-artwork` 与 `in-app-artwork-continuity` 独立核对，两组保持自己的封面身份与缓存。档案保留 `LISTEN_NOW_CUSTOM_IMAGE_VIEW`、`LISTEN_NOW_COLLECTION_ITEM_VIEW`、`LISTEN_NOW_ARTWORK_RESOLVER`、`LISTEN_NOW_MEDIA_ENTITY`、`LISTEN_NOW_DELEGATING_ITEM` 以及封面使用的 `LISTEN_NOW_MODEL_BUILDER`、`LISTEN_NOW_MODEL`。名称修正关闭时也应通过封面与歌曲身份用例。

<a id="settings-data-plugins"></a>

### 5.10 设置、蜂窝、DPI 与数据

**宿主接缝。** 沿精确档案解析设置 ViewModel、分类与动作模型、Compose 入口及 Activity 结果桥。核对分类去重、点击回调和 SAF 结果归属。构造器的 artwork、回调和 Unit 使用当前宿主的类型。UI经SettingsViewBridge等接口查询资格，不读profile或发现私有成员。

在档案的 `settings.members` 声明 `contractVersion=1`，并记录 `methods.preferenceItems` 与 `methods.compose` 的完整 owner/name/parameters/returns/static。两项均在注册前解析，分别核对 ViewModel/List 与设置 Fragment/void 的归属。偏好列表回调数量、函数接口或 Compose 参数变化时，按当前构建更新完整签名。Compose 入口只观察原生参数，不自行调用或重排偏好列表回调；离线覆盖同步核对该区域的必需角色与完整描述符。

蜂窝入口要求独立精确能力，保留原生登录、类别、availability与默认关闭；不同页面族使用各自目标。DPI仅宿主范围，配置合法性、冷启动/重建与失败失活走既有AppleMusicDpiOverride，不把密度变化当新宿主资格。设置入口与 DPI 的组件过滤使用实际宿主 `packageName`；宿主类、方法和资源继续使用现有原包常量，不以安装包名替换。

#### 通用维护：配置与设置界面

模块设置在宿主进程内使用自己的窗口，内置页面和弹层以 miuix Compose 组件为基础，手机和平板复用页面与配置草稿。Android 窗口、宿主入口和插件 View 承担接入职责，不另保留一套设置页面或控件皮肤。窗口提供模块的生命周期、状态保存和返回分发，资源使用模块 APK，配置、密度、布局方向和语言取自当前宿主。宿主适配层负责入口和 Activity 结果桥；渲染层不解析宿主私有成员，模块主题和返回分发也不安装到宿主根视图。

宽屏布局按实际窗口可用宽度判断，不按设备类别命名。可用宽度达到 600dp 时，左侧使用原生 miuix NavigationRail 仅显示六个设置分类，不提供“概览”入口；宽屏打开设置时默认选中歌词管理，导航栈根直接对应当前分类，分类切换替换根页面，不为连续分类访问累积返回历史。一级分类页的顶栏关闭操作和系统返回直接退出模块设置，二级页返回所属分类。收起、展开宽度沿用组件默认 80dp/240dp，宽度达到 1200dp 时默认展开，跨越该宽度阈值时同步默认展开偏好，同一宽度区间内保留手动展开或收起的选择。右侧继续复用同一 NavDisplay 与页面并填满 Rail 之外的剩余空间，不再套用 720dp 居中限宽。窄屏保留带手机 MAIN 概览的单页导航。自动实时补全和 LLM 歌词翻译与音译归入并高亮歌词管理，底栏动画归入并高亮界面与底栏。

宽窄屏切换迁移现有导航状态，不重建设置会话。变窄时为现有分类或二级页补入手机 MAIN 根；变宽时移除 MAIN 前缀，若导航栈只有 MAIN 则进入歌词管理。迁移后保留当前分类或二级页、共享最新草稿、各页滚动位置、全局弹层及已发起的 SAF 会话，顶栏返回和系统返回立即按新宽度下的根页语义执行。共享状态在旋转、分屏、布局方向及键盘变化后继续保留，Rail 的文字、图标、选中态与焦点顺序保持对齐，布局随 RTL 镜像。

页面、顶栏和边距由 miuix `Scaffold` 与顶栏组件提供，路由和切页由 `NavDisplay` 管理，模块弹窗放在根 `Scaffold` 的弹层宿主内。使用组件默认的主题、转场和窗口尺寸适配。手机 MAIN 只保留主标题，不添加说明行或保留副标题空位；标题下留白与卡片组间距统一处理，卡片左右边界保持一致。系统返回先交给键盘和最上层弹层，再按当前宽度返回父页、所属分类或退出模块设置。返回父页恢复滚动位置，同页更新不重建导航。离开页面时撤销只属于该页的任务；宿主销毁或更换时释放窗口、弹层和会话。

宽屏 Rail 与内容区共用同一个根 `Scaffold` 弹层宿主。分类切换和页面导航不得把在途弹层、系统文件选择结果或编辑器会话转移到其他页面；结果仍交给发起页面，后者关闭时按原生命周期释放相关会话。

分栏中的 `NavDisplay` 视口按内容区边界裁剪，覆盖页的视差移动、进退场和手势返回均保持在该区域内，不能越界绘制到侧边导航栏。根弹层宿主保留在裁剪区之外，使全局弹窗仍可覆盖整个模块窗口。

主设置窗口的用户进退使用与 miuix 导航一致的方向和缓动，尊重系统动画时长设置；进退仅移动模块窗口内容，不修改宿主根视图。关闭按钮与根页返回等待退场后移除窗口，宿主销毁、更换及异常清理仍立即释放，不延迟到动画结束。

系统导航栏保持透明且无独立分割线，外观对比度按当前主题同步。滚动视口延伸至底部导航区，底部安全间距放在滚动内容末尾，避免整段列表固定避开小白条区域；顶部、横屏侧边和键盘仍分别处理 inset，嵌套弹层保留各自的安全区。只配置模块窗口，不更改宿主窗口或隐藏系统手势指示条。处理原则见 [Android 的边到边与 Insets 说明](https://developer.android.com/develop/ui/compose/system/insets)。

说明与帮助弹窗只使用弹层本身的一层内容边距，标题、正文和通用提示沿同一阅读边界按布局方向对齐。正文使用正常前景色和正文字号，标题依靠字重区分，不复用面向页面分组的 `SmallTitle` 边距和弱化摘要色。长说明仅滚动正文，确认按钮保留在固定页脚；页面分组、偏好摘要和禁用控件仍使用其各自的主题层级。

歌词管理的快捷操作在统一圆角区域内等宽横排，以竖分割线区分点击范围，长文案可换行而不挤占相邻操作。搜索、结果计数、列表和加载更多保持在同一内容组内，分页按钮与搜索框共用左右内边距，并保持相同的高度、圆角和主题底色；首屏最多 20 条，加载更多每次增加 50 条，筛选结果由空恢复时重新显示最多 20 条，同条件刷新保留已展示窗口并按结果总数收敛。歌词编辑使用紧凑的连续表单，避免为每个字段重复添加标题和卡片，确认操作保留在滚动区外；新增已有歌曲 ID 时直接覆盖，并在成功后刷新当前播放会话。

歌词管理一级页提供“歌词缓存管理”二级入口，与“自动实时补全”并列；自动实时补全页提供自动补全、补充来源和来源排序。管理页顶部概览、搜索和歌曲列表使用同一 Miuix 设置组；歌曲条目显示歌名和歌手，无法识别时显示“未知歌曲”及其 Apple Music ID。单来源条目直接提供清除，多来源条目打开独立来源面板逐项清理，歌曲级和页面级仍可清除本曲或全部缓存。管理页显示第三方歌词缓存的当前实际占用，并按歌曲分组列出来源条目。清理后重新统计剩余空间。手动 TTML、来源/偏移偏好和 LLM 缓存不在该操作范围，也不因清缓存改变当前已显示内容。

来源排序以单层底色和轻微纵向缩放显示抬起，非拖动行连续让位但不额外使用蓝色高亮，原有长按反馈与位移动画保持；松手后归位、底色与缩放同时恢复，取消时让位行也立即回退。静止底色与父卡片一致，不叠加透明阴影或额外原生按压层，避免黑色浮框。动画只改变呈现，松手保存、取消还原及来源约束保持原有语义。

普通参数通过共享 `EmbeddedSettingsDraft` 合并最新草稿并持久化，无全局“保存”；输入弹窗和歌词编辑器保留确认保存。失败保留草稿供重试。

系统文件选择使用原宿主 Activity。只接收当前设置会话发出的结果；编辑器导入与直接为当前歌曲导入分开处理，关闭编辑器后结果不得回落到直接导入路径。

LLM 设置在自定义歌词二级页集中管理，翻译与音译开关彼此独立，API、模型、密钥、自定义请求头和思考参数集中在共享配置区。共享配置和测试入口不因任一功能关闭而隐藏；开关本身不从页面删除字段、清空已保存值或改变另一功能的参数。「思考参数格式」直接显示请求字段；「不发送」不显示思考控制，`thinking.type` 显示开关及跟随接口/低/高/最高四档，关闭时禁用强度行并保留已选值，`reasoning_effort` 只显示跟随接口/低/高。长字段标题与值上下分行、值单行省略、密钥遮蔽；请求头入口只显示已配置条数，点击多行编辑，格式错误留在原编辑器。设置图标复用 `EmbeddedSettingsSvgAssets` 缓存的 ImageVector，使用 24 viewport 的圆角描边，默认描边宽度 1.75，特殊图形沿用各自规格；由 miuix Icon 和导航组件提供主题着色。底栏动画二级页复用原四项配置/defaults，入口受宿主/玻璃/收缩资格，恢复单项/返回不能覆盖其他参数。

请求头弹窗使用短格式说明、随内容增长的原生 Miuix TextField 和下方次要覆盖提示；按行数限制可见内容，不以固定最小高度撑大空框，超过可见行数由输入框滚动。错误在同一提示位以主题错误色展示，保留输入及取消/保存操作；键盘与放大字体下继续沿用窗口的滚动和避让。

手动“测试连接”只显式点击时读取当前 API、模型、密钥、请求头及思考格式与有效参数快照，在后台通过共享客户端发简短 Chat Completions，并采用与正式翻译、音译相同的请求参数映射，验证非空模型内容；不读写歌词/缓存、不改设置、不代替整首歌词资格验证。在途单次、离页/关对话框取消并丢迟到结果；固定本地化原因区分缺配置、认证、404、429、其他HTTP、超时、DNS/TLS/连接及响应错误，不显示密钥、原异常或服务正文。

#### 通用维护：数据和公共协议

配置schema/键、文件ID/目录、迁移marker、SQLite/cache namespace及ZIP格式有明确归属，普通设置保存不覆盖字体/歌词等资产。手动歌词索引与来源缓存索引分别持有指针和代次，引用既有不可变正文文件；来源偏好和每歌每来源偏移属于普通设置数据，不随正文缓存淘汰。旧 8 MiB 索引只用于兼容读取，新索引独立限制为 2 MiB；清缓存保留手动索引、偏好、字体与 LLM 缓存。LLM 的 `llm_lyrics_transliteration_enabled`、`llm_lyrics_thinking_format`、`llm_lyrics_thinking_effort` 和 `llm_lyrics_custom_headers` 使用普通设置编解码、键集合与既有 schema 升级；功能开关分别持久化，共用配置不重复保存。无旧配置时两个功能均关闭且不发思考字段；升级已有配置时保留原来的 `thinking.type` 行为，未知格式安全回退到「不发送」。继续使用既有原子发布、事务恢复、只读迁移重试、导入冲突与取消路径；格式变更单独设计迁移/回退。

宿主普通设置通过 `decodeOrdinarySettings` 解码，跳过独立歌词索引及旧内联歌词 JSON；显示/动画与资格检查不能因读取开关而反复解析歌词资产。歌词查询继续通过 `customLyricsManifest()` 的独立后台读取与缓存，完整 `decode` 保留导入/迁移语义。调整读取路径时核对消费者是否需要资产字段，不能用普通设置快照代替歌词索引。

**插件边界。** Apple Music 版本适配只处理 AM++ 自身依赖的宿主接口。第三方插件作者维护各自的宿主目标。仅升级 Apple Music 时，无需逐项复验插件 SDK。

改动可替换功能的安装路径时，确保跳过 `FeatureInstallationPlan` 后，工厂构造和资源回调不会提前注册该功能的 Hook。保留设置与插件管理入口。详见[替换资格](plugin-development.md#内置功能替换)与[插件专项验收](plugin-development.md#检查与验收)。设置文案见[本地化说明](localization.md)。

[人工场景](feature-preservation.md#settings-data-plugins)

<a id="auto-mix"></a>

### 5.11 AutoMix 与音频过渡

- 生产档案声明 `autoMix: 1`，复用共享 [AutoMix Profile](../host-applemusic/src/main/resources/host-profiles/auto-mix-v1.json)（不再维护按构建变动的 `analysisFetch` 混淆变体）。沿选轨、period 准备、`DefaultAudioSink.handleBuffer` 首帧锚定、`SVAudioRendererV2.getPositionUs` 时钟还原、交接和释放核对调用语义。
- 在播放线程外获取音频分析（`audio-analysis?extend=loudnessCurve`、可选 `flexml-analysis`）。仅 `CORE27` 并行请求目录策略，复用 Developer JWT、storefront 和请求头，扩展 `supportsSmartTransitions`，`include=raw-genres` 遇 400/404 再试 `genres`。分别缓存两类结果，网络失败短时退避。保留只读 `PlayerAudioFadeControl.getAudioAnalysis` 作为离线分析兜底。
- 纯 JVM 模块 `:automix` 使用内置 `TransitionStyles.json`。按内嵌设置选择算法，默认 `CORE27`。缺少完整流派树时，`CORE27` 跳过节拍匹配，仍由本内核评估 Smart、DeadAir 和 Fallback。显式禁混或全局流派拒绝时禁止应急兜底。`CORE26` 保留 1.18 倍速率比上限。切换算法时在播放线程撤销待命候选并重新规划，已启动的过渡沿用原计划。区分目录时长和实际媒体时长，已武装的计划不接受迟到的异步回写。
- 在 following period 描述生成时提交入点，时间线刷新沿用同一入点。确认备用 renderer 和实际入点匹配后，按出歌起点提前武装 A。B 从 `incomingTriggerSongSec` 切入，变速预滚按出歌速率表反推。宿主淡入、交接及视觉进度按两轨重叠区间计算，歌词与曲目元数据沿用宿主位置通知。
- 核对 `handleSourceInfoRefreshed` 返回后再由播放线程复核候选。按队列 UID 区分逻辑下一曲和已预载的 holder，交接前改序须撤销旧过渡，保留宿主已替换的新周期。仅在 reading 仍为当前曲时主动失效旧预载。交接后保留混音资格至宿主禁用退场 renderer 并重置淡化。变速时浏览器外推可能偏离歌曲时间，可用已交接周期的 `PlaybackInfo.periodId` 和 `positionUs` 校验本地歌词时钟。
- 每路 `SVAudioRendererV2` 持有单一复合 `AutoMixDeckAudioProcessor`（`CORE27` Beat 在 `TimePitch` 后运行独立的 `Core27StereoDsp` 再过静音门，其他计划沿用 `Effect → TimePitch → 预滚静音门限 → SmartPcm`），在 sink 格式配置前同时追加到 PCM16 与高位深转 Float 处理链；空闲时零拷贝直通，不改变采样率、编码与 Sound Check。全程停用宿主 Sonic 变速，AAC 与 `audio/alac` / `PCM_FLOAT` 无损统一由纯 Kotlin `AUNewTimePitch` 变速并通过首帧锚定与输出/输入帧账本修正 `getPositionUs()`，算法延迟只用于后置效果与静音门，不再从 renderer 或歌词位置扣除。`outGainInDsp` 样式由音频线程烘焙增益并维持宿主音量为 `1.0`，取消时清空效果状态并保持入歌变速器连续；过渡及 Smart 33/44 尾音排空期间放行原生 `pauseFadeOut`/`resumeFadeOut`，由 `setPlayWhenReadyInternal` 追踪暂停/恢复并在恢复播放时顺延墙钟计时，暂停不打断混音（交接前取消及已交接后暂停态主动取消仍通过 `reseek` 释放闲置渲染器）；Smart 33/44 交接完成后先结束 UI 视觉过渡并延迟释放出歌渲染器以排空 6.5 s 混响尾音（8 s 上限与新曲剩余不足 12 s 保护，已交接且播放态下 seek/切歌时仅释放尾音且不对新曲 `reseek`）。
- 同碟连续、单曲循环、非可 seek 点播、单 renderer、未及时准备或编码直通，交给宿主原生路径。拖动已越过计划起点时按应急兜底重新规划或放行宿主。
- 从音频过渡追到 `AutoMixVisualSample`，确认交叠进度、队列身份、封面与音质随同一次交接更新。进度和视觉过渡由独立播放器绘制，退出交叠或切歌时清除过期样本。
- 独立播放器按 `AutoMixVisualSample.handoffMs` 与 `followId` 对齐音频交接和队列提升。核对 `playWhenReady` 的缓冲态播放意图。对齐前保留 lead，对齐后立即用 follow 的预览、普通封面或占位色接住画面。方卡间沿用 `AutoMixCoverLayer`，手机竖屏优先 3:4 全幅，同构图淡变，跨构图同步切换。只允许一份静态退场画面，最晚在交接后 `holdMs + dissolveMs` 撤下，不能依赖首帧或图片交付。
- 独立播放器暂停时背景减速、舒展并柔化，恢复时从当前位置和形态接续。遮挡时冻结运动。Android 13 及以上的歌词背景在后台准备下一组网格，横屏在共同起点交接，竖屏分两步换掉当前不可见的端点。切歌和 AutoMix 共用当前网格，混合进度仍由各自的时钟控制。
- 每次展开复用单一 `ExoPlayer` 和 `TextureView`，按输出尺寸限流，视频首帧须匹配媒体代次和输出。竖屏与开启“横屏全幅动态封面”（默认开启）时的横屏/平板优先 3:4 素材，缺失或不兼容时回退方版；关闭时横屏/平板优先方版并在常规圆角卡片内播放，背景回退流光。
- 手机竖屏的 3:4 海报、视频和混音退场画面均按歌名位置柔化底部，两侧先于中间过渡。仅镜像封面底部，采样宽度最多 160 像素，不逐帧回读视频。Android 13 及以上硬件绘制时，在小图上柔化并压低局部高光，沿左右和底边延展有效像素。放大后按屏幕像素绘制明暗渐变，抖动位置保持固定。其余情况按当前封面背景色生成渐变。歌名位置变化时同步更新采样范围和裁切边界。
- 平板竖版动态封面和海报由整窗比例决定画幅，分栏时起边对齐播控列，保留素材比例和把手留白，在歌名上方逐渐柔化。居中时保留两侧各自的色彩，进歌词或队列时随现有分栏进度平移并压暗背景，复用同一视频输出及预先取好的两种光影。普通静态封面保留原卡片。连续切歌仅在相同视频地址和构图且新条目通过宿主归属检查时延续已就绪的视频。
- 平板横屏交还迷你播放器时，以宿主确认的收起端点为准。即使缩略图还没测量完、玻璃暂时不可用，也要恢复迷你背景的原生透明度，让全屏背景和动态层保持隐藏。核对下次滑动展开时两层正常恢复。
- 窄横屏的竖版视频与海报共用顶对齐画框，进入歌词或队列时保持构图。后台按预览图生成两侧底色，离画框越远，取色范围越宽。浅色封面在控件区逐渐提亮底色，接近纯白时减弱提亮幅度，保持文字对比度。海报和视频共用从封面到控件区的连续明暗过渡，缺少预览时使用当前曲封面。Android 12 及以上硬件绘制时从同一视频层的左右窄边合成低分辨率柔光，禁止逐帧回读视频。其余情况直接合成缓存底色，混音退场复用上一首的底色。全幅画面遮挡背景时暂停网格时钟，收起、切回卡片或竖屏进入详情时恢复。

<a id="installation"></a>

## 6. 安装、降级与所有权

安装顺序为精确版本识别、配置迁移/绑定、DPI、资源回调、Application后功能与设置入口。资源基础设施失败停止依赖它的安装，单能力失败由该能力报告。Feature状态区分disabled、unsupported、degraded、failed及active，不把局部组成功上报为整功能成功。

仅安装包名改变时，`scope.list` 保留 `com.apple.android.music`，`module.prop` 使用 `staticScope=false`；安装后在 LSPosed 中手动为模块选择改名后的 Apple Music。首次加载与声明主进程过滤仍按实际宿主生效。

新增Hook使用 [HookRegistrationScope](../hook-runtime/src/main/java/dev/amenhancer/module/hook/HookRegistrationScope.kt)：preparing注册，必需项成功后activate，失败/退出close；关闭后回调原生透传，不依赖框架一定unhook。通用 [HookRegistrations](../hook-runtime/src/main/java/dev/amenhancer/module/hook/HookRegistrations.kt) 保存注册元信息，ModernXposedRuntime与AppleHookRegistrar接入内置记录，插件冲突分析复用同一来源。

HLE通过HleMetadataInstallation及AppleHookRegistrar.stageInstallation按表面分组，可选子组单独降级，父组关闭子组，后加getter继承所属组；已捕获的内层失败仍须上报。HostViewSessionController按view身份/config revision先关旧再发新，OwnedHostProperty只恢复自身仍拥有的最后写入，保留原生后续值。监听、observer、动画listener、任务都指明会话与清理入口。

成员缓存按owner、完整签名、ClassLoader身份组织，旧兼容调用保留原候选语义。slide、pre-draw、高亮及逐字热路径不扫DEX或发现新成员；文件、网络、字体和TTML处理用既有后台路径。

<a id="delivery"></a>

## 7. 检查、人工验收与回退

| 阶段 | 能证明什么 | 仍需分别确认 |
|---|---|---|
| 包/源码分析 | 精确身份、描述符、调用与布局语义 | 当前设备是否触发及显示 |
| 静态工具 | 覆盖范围内资料/契约一致性 | 未覆盖辅助路径、资源取值及运行行为 |
| APK构建 | 本次代码可生成安装包 | Hook、视觉及功能正确性 |
| 能力状态 | 当前进程各能力/子组安装与失败结果 | 页面任务完成和全部场景 |
| 人工验收 | 指定构建、设备、设置和操作结果 | 未执行场景及其他构建 |

按证据缺口选用 `verify-profile-data.py`、`verify-architecture.py` 和 `verify-host-profile.py`。宿主静态脚本读取 base 二进制 Manifest 和包内 split DEX 及布局名。显式版本参数须与 Manifest 一致，开发档案可通过 `--profile` 传入。声明歌单副标题或 Fragment 侧栏时，脚本核对 DEX 中的歌手字段写入或 `START` 侧栏打开路径。结合静态校验结果核对资源、调用语义和人工场景。 [脚本说明](../scripts/README.md)

将同构建的 `aapt2 dump resources base.apk` 输出保存成 UTF-8 文件，传给 `verify-host-profile.py --resource-dump PATH`。按 `type/name` 核对导航与 Mini、独立播放器锚点和圆角、专辑动作文案、音质设置目标、启动预热及歌词菜单图标。按报错路径定位映射，再确认限定符、资源值及布局层级。

项目默认由使用者手动验收；不主动操作设备或运行功能脚本、全量测试、哈希验证。仅文档修改不构建APK；构建交付时选择任务所需目标并记录实际产物。维护既有结构回归断言时随共用通道/配置变化更新覆盖，不能因文档重排修改夹具来掩盖差异。

每构建用[清单](host-adaptation-checklist.md)登记实际完成阶段、缺口和回退，以[矩阵记录模板](feature-preservation.md#acceptance-record)记录人工结果。交付至少明确精确profile、必要接入、通用文档、任务所需安装包、未覆盖场景及能力缺口；发布/推送/PR依任务授权。

回退先停新tuple或相应能力并恢复原生路径。配置/数据格式保持时通常无需反向迁移；格式变更须给出独立迁移/回退。已支持构建分别登记回归范围，未执行不填通过，按当前档案成员与实际场景记录证据。


