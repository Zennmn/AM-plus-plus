# AM++ 插件 SDK v2

首次开发请先阅读 [插件作者教程](plugin-author-guide.md)，本文作为 SDK 与包格式参考。

插件是作者独立构建、用户在 AM++ 设置中导入的 ZIP。作者维护功能逻辑、Apple Music 目标定位及版本适配；AM++ 维护稳定 SDK、加载器与管理入口。插件与宿主同进程执行，不是隔离沙箱。

## 模块边界

plugin-api 定义 Android/Java 公共接口，不依赖项目其他模块；plugin-runtime 依赖 SDK 与 hook-runtime。app 装配运行时和管理 UI；hook-runtime 与 host-applemusic 的 HLE 注册出口登记 Hook 记录。配置、歌词缓存、profile 和玻璃等功能仍由各自模块维护。

同一套运行时可以同时加载不同 ID 的 v1 和 v2 插件。已有 v1 插件无需重新编译。同 ID 导入会更新已有插件，两个版本不会并行启动。

AM++ 先确认当前 Apple Music 构建受支持，再启动插件。SDK 和加载器不保存 Apple Music 私有符号或版本表。宿主升级时，AM++ 维护内置功能的接入，插件作者维护各自依赖的宿主目标。

## 构建与包格式

JDK 17+、项目 Gradle Wrapper、Android SDK/Build Tools 37。导出 SDK：

```text
./gradlew :plugin-api:exportSdk
```

产物是 `plugin-api/build/sdk/ampp-plugin-api-v2.jar`，供插件 compileOnly 使用，不允许打包 SDK 自身。

验证独立开发路径：

```text
python scripts/build-plugin-example.py --android-sdk /absolute/android/sdk
```

脚本将样例复制到仓库外的临时目录，仅携带 SDK JAR 构建。沿用旧接口的 `basic-plugin.zip`（1/1）、使用链式 Hook 的 `chain-plugin.zip`（2/2）和 SDK 输出到 `build/plugin-example/`。作者可以直接复制 `examples/basic-plugin/` 为自己的项目，参照其 README 构建。

ZIP 根目录：

```text
plugin.json
code.jar
assets/       # 可选普通素材
lib/<abi>/libexample.so  # 可选，要求 formatVersion 2
```

code.jar 必须包含 classes.dex 和可选 classes2.dex 等 Android DEX。不接受普通 JVM JAR、AAR、资源表或 XML 布局，也不注册插件 Activity、Service 或 Provider。设置 UI 通过 View 交付，新开发界面使用 Miuix 标准组件；UI 依赖由插件工程管理，仍遵守上述资源与打包边界。普通素材通过 openAsset 读取。

plugin.json 示例：

```json
{
  "formatVersion": 2,
  "apiVersion": 2,
  "id": "org.example.myplugin",
  "name": "我的插件",
  "author": "作者",
  "versionName": "1.0.0",
  "versionCode": 1,
  "entryClass": "org.example.MyPlugin",
  "minAndroidApi": 26,
  "description": "说明插件功能和支持范围"
}
```

`description` 和 `replaces` 可省略，其余字段必填。普通扩展请省略 `replaces`。`id` 为小写反向域名（最长 180 字符，各段以字母开头，后接字母、数字或下划线）。`name`、`author`、`versionName` 和全限定 `entryClass` 均为非空字符串，最长 1024 字符。入口必须是有公开无参构造的 public 非抽象 `AmppPlugin` 子类。`versionCode` 为正整数，`minAndroidApi` 为至少 26 的整数，描述最多保留 8192 字符。

| formatVersion | apiVersion | 能力 |
|---|---|---|
| 1 | 1 | 既有 ZIP 和 Java 接口 |
| 2 | 1 | 可携带 Native 库，仍调用旧接口 |
| 1 | 2 | 可用新 Hook 接口，无 lib 和 replaces |
| 2 | 2 | 全部能力，lib 与 replaces 均可选 |

`formatVersion` 指定 ZIP 结构，`apiVersion` 指定所需的 SDK 接口。携带 `lib/` 时格式设为 2，调用新接口时 API 设为 2，声明 `replaces` 时两项都设为 2。未知版本会被拒绝。`PluginContext.API_VERSION` 是编译期常量，运行时兼容性由清单声明。

1/1 清单沿用 Android `JSONObject` 的字段转换规则，兼容旧包中的数字字符串。任一版本为 2 时，`formatVersion`、`apiVersion`、`versionCode` 和 `minAndroidApi` 必须是 JSON 整数，文本字段必须是字符串。

导入不执行插件代码。上限：输入 128 MiB，解包 256 MiB，4096 条目，说明文件 64 KiB；内层 DEX JAR 同样检查实际解压大小，验证 DEX 头、长度、校验和与 SDK 重复定义。ZIP 路径穿越和重复条目被拒绝。

## Native 库

格式 2 允许 `lib/arm64-v8a/`、`lib/armeabi-v7a/`、`lib/x86_64/`、`lib/x86/` 的任意子集。文件名匹配 `lib[A-Za-z0-9_+.-]+\.so`，不允许子目录。按实际文件识别，无需 `nativeCode`。导入会校验每个库的 ELF 标识、小端、ET_DYN、位数和机器类型。所有 ABI 的实际解压量计入总限额。按当前进程位数选系统支持列表中的首个匹配 ABI，只有该组写入版本目录。代码和库在写入时即设置只读。无匹配仍可导入，管理页标为不支持，不能启动或接管。改变进程位数或更换设备后如缺少对应目录，重新导入兼容包。Android API 低于声明时拒绝导入，已安装包也在启动时检查。

每个插件由自己的 `DexClassLoader` 加载，匹配目录作为 `librarySearchPath`。在插件类中按需调用 `System.loadLibrary("example")`，对应 `libexample.so`。作者负责 JNI 注册、方法签名、符号、依赖库和装载顺序，建议用唯一库名和 SONAME，确保每个 ABI 自带完整依赖。类加载器不能保证同进程同名库、JNI 绑定或链接器命名空间完全隔离。应自行验证 16 KB 页设备上的段对齐和运行行为，导入不强制检查。原生崩溃可能终止整个 Apple Music 进程。只导入可信包，无自动熔断、强制卸载或热替换。

## SDK 与生命周期

- onLoad(PluginContext) 在后台调用，用于定位目标并注册 Hook，此时回调未激活。可抛 PluginUnsupportedException 给出不支持原因。
- onStart() 在冲突检查通过后、主线程调用。网络与耗时工作由作者放到后台。
- onStop() 关闭作用域后在主线程尽力调用一次；进程被杀死不保证调用。
- `createSettings(Context)` 在主线程调用。运行中的插件可返回 `PluginSettingsSession` 提供设置页，无设置页时返回 `null`。

### 设置页与会话

从插件管理或已接管功能的设置项进入子页，返回时回到原入口。AM++ 提供顶栏、返回和转场，插件通过 `getView()` 提供正文并控制滚动。退出子页、切换分类或销毁设置窗口时关闭对应会话。布局要求见[作者教程](plugin-author-guide.md#71-设置页)。

手机大标题优先跟随 `AndroidView` 嵌套滚动，宽屏使用小标题。宿主在挂载期间启用正文根 View 的嵌套滚动，移出时恢复原值。正文使用有界视口，宿主不再套纵向滚动容器。

兼容旧插件时，`PluginSettingsScrollBridge` 在 `createSettings()` 前绑定，只弱引用当前页。声明上报模式后，顶栏按 `report()` 提供的 0～1 比例折叠，测量完成或尺寸变化后重新映射，不同时消费原生滚动。没有输入时标题保持固定。关闭或创建失败时解除绑定，已排队的更新须核对页面身份。

### 观察与修改

PluginContext 提供 Application、宿主 ClassLoader、包名和版本、专属 data/cache 目录、素材流、日志、cleanup 登记及资源声明。SDK 的 ClassLoader 来自模块；插件定位宿主目标必须使用 getHostClassLoader()。

插件自行管理精确目标、线程和对象写入。采用与主项目相似的业务/适配/界面分层更便于作者适配新版，但加载器不理解插件业务。

```java
context.getHooks().observe(method, new PluginObserver() { /* before / after */ });
context.getHooks().hook(method, false, new PluginHook() { /* before / after */ });
context.claimResource("org.example.shared-menu", true);
context.onClose(() -> executor.shutdownNow());
```

observe 的参数数组是副本，没有结果/参数写入接口；被引用的宿主对象不是深拷贝。hook 的 PluginCall.getArguments() 可修改本次参数；returnResult 可返回或跳过原方法；throwException 指定异常。修改只在回调成功并通过类型检查后提交，失败保留进入回调前的参数/结果/宿主异常，并关闭该插件。原方法由现有 Hook 运行时执行，不重复重试。

`PluginRegistration.close()` 关闭单条注册。`observe`、`hook` 和 `intercept` 在关闭注册或会话时释放对应的冲突记录，并调用该注册自身的 `HookHandle.unhook()`。关闭不会中断已经进入的回调。并发到达或框架注销失败后残留的回调由作用域检查拦截，继续下游。清理按逆序执行，加载器不能回滚作者直接修改的对象或未登记线程。

### 链式 Hook、优先级与 ART

```java
PluginHooks hooks = context.getHooks();
PluginRegistration handle = hooks.intercept(method, PluginHooks.PRIORITY_HIGH, false, chain -> {
    Object[] args = chain.getArgs();  // 假设目标签名为 int f(int)
    int value = (Integer) args[0];
    if (value == 0) return 0;
    args[0] = Math.max(1, value);
    try {
        return Math.max(0, (Integer) chain.proceed(args));
    } catch (Throwable error) {
        context.log("Downstream failed", error);
        throw error;
    }
});
```

`observe(target, [priority,] observer)` 只观察。`hook(target, [priority,] exclusive, callback)` 分 before / after 提交修改。`intercept(target, [priority,] exclusive, interceptor)` 直接包围框架后续链，三者均返回 `PluginRegistration`。其中方括号表示可省略的参数。

- `PluginInterceptor.intercept(PluginChain)` 返回 Object，可抛 Throwable。链只在当前回调和当前线程有效，不可存储或异步调用。`getExecutable()` 给出目标，`getThisObject()` 在静态方法中为 null。`getArg(i)` 读取单项，`getArgs()` 返回浅副本。
- `proceed()` 传入原参数，`proceed(Object[])` 使用修改后的数组。参数个数、每个值和方法返回值须匹配签名，基本类型要求对应包装类，不能传 null。普通方法可直接返回，跳过余下链。构造器必须继续且不能吞掉构造失败。void 和构造器的 proceed 返回 null，拦截器返回值忽略。
- 每次最多进入下游一次，再次 proceed 抛 IllegalStateException。可以用局部变量、try/finally、捕获方法异常并返回合法替代值，或原样重抛。下游异常按对象身份传播，AM++ 不推断来自原方法还是其他拦截器。抛出新异常（包括包装异常）、非法参数或结果逸出回调，视为本插件失败，关闭会话。若尚未进入下游，使用原参数继续一次。若已进入，恢复已得到的返回值或原异常，绝不重试。注册使用 [libxposed 102.0.0](https://github.com/libxposed/api/blob/102.0.0/api/src/main/java/io/github/libxposed/api/XposedInterface.java) 的 PASSTHROUGH，保护由 SDK 在此边界处理。
- `PRIORITY_HIGHEST` 为 2147483647，`PRIORITY_DEFAULT` 为 50，`PRIORITY_LOWEST` 为 -2147483648，均取自框架。`PRIORITY_HIGH`（100）与 `PRIORITY_LOW`（0）是 SDK 便利值。可传任意 int。优先级较高者先进入同一目标的链，若都继续则较晚返回。提前返回会跳过下游。同优先级无稳定顺序保证，不能据此推断其他模块的调度或嵌套目标顺序。未指定时用 50。优先级不改变冲突和接管资格。
- `boolean deoptimize(Executable target)` 在有效会话中按需调用，支持方法和构造器，直接返回框架结果，框架抛错保留原异常。若 A 内联了已 Hook 的 B，通常应对调用者 A 反优化。避免批量操作，反优化有性能代价，不自动执行，也不保证关闭注册或停用时立即恢复优化。

## 内置功能替换

`replaces` 是可选的功能 ID 数组。例如，能独立提供混音的插件可在 2/2 清单中加入 `"replaces": ["auto_mix"]`。允许的 ID 为 `auto_mix`（自动混音）、`cellular_data_entry`（蜂窝数据设置入口）和 `startup_page_prewarm`（启动页预热）。重复、未知或受保护的 ID 会导致整个插件包导入失败。

维护者通过 `FeatureInstallationPlan.replacementTitle` 开放可独立跳过的安装单元，沿用 `FeatureHook.key` 对应的稳定 ID。构造和前置资源回调不得提前安装该功能。宿主识别、共享服务、设置和插件管理入口始终保留。调整资格时同步设置入口和上面的支持列表。

启动时，AM++ 按已启用的插件版本读取替换声明，检查包版本、Android API 和进程 ABI。只有确定接管者的功能才会跳过内置安装，其他功能保持原有顺序。插件代码在设置入口安装后加载。`exclusive`、`claimResource` 和优先级均不授予替换资格。

若多个符合条件的插件声明同一项，所有争用者都会被阻止启动，各自的全部替换声明随之失效。例如，甲申请替换混音和启动页预热，乙只申请替换混音。两者同时启用时，混音和预热均保留内置实现。

管理卡片按本次会话显示插件身份、状态和接管结果。同 ID 更新后另列已安装版本，替换声明与下次启动计划以已安装包为准。只有运行中的会话可打开设置，重启前仍由当前版本提供页面。接管后内置开关改为插件入口。若加载、启动、运行或后续 Hook 冲突导致插件退出，本次进程不补装内置 Hook。停用或删除接管者并完全重启，确保无其他有效接管者，即可恢复原有内置配置。更新后按新声明重新计算。

## 冲突与用户操作

现有初始化结束后按 ID 顺序提交各插件的独立加载任务；onLoad 可并发执行，完成顺序和启动顺序不作保证。每个插件加载完成后检查已有注册，再在主线程启动；一个插件加载阻塞不会阻止其他插件启动。仍在加载的插件所登记的目标也参与分析，后续出现独占重叠会关闭相关插件作用域。两条内置注册出口与 SDK 注册都纳入记录；按实际 Executable 比较，区分重载和 ClassLoader。

| 重叠 | 行为 |
|---|---|
| 观察者共存 | 允许 |
| 多个普通修改者 | 提示，允许共存，用户自行停用 |
| 插件独占与其他修改者 | 阻止相关冲突插件，用户调整后重启 |
| 插件独占与内置未知/修改注册 | 内置优先，阻止插件 |
| 逻辑资源独占重叠 | 阻止相关插件 |

内置注册无法确定行为时记录“未知”。动态新增注册也执行检查；并发变化串行检查，检查内部释放注册触发的变化会补查。绕过 SDK 注册的 Hook、不同目标之间的语义冲突不在分析范围内。逻辑资源 key 需参与者共同约定，声明本身不会自动创建或挂载 UI。

首次导入默认关闭。同 ID 更新须经用户确认，保留配置与启用状态。启停、更新、删除在完全停止并重开 Apple Music 后生效。下次启动清理旧代码以及已删除插件的配置和缓存。插件数据不进入歌词备份。

安装时沿用原索引和 v1 目录。格式或 API 为 2 的包把原始清单保存为 `plugin-v2.json`，另外生成旧版可读的 `plugin.json`，将 `minAndroidApi` 设为 `Int.MAX_VALUE`。回退到旧版 AM++ 时，旧加载器会跳过这些包。插件作者打包时只提供 `plugin.json`。

## 检查与验收

以下项目供 AM++ 维护者按改动范围选用。仅升级 Apple Music 构建时无需重复执行。

| 改动范围 | 核对内容 |
|---|---|
| SDK、打包或加载器 | 用升级前编译的 v1 ZIP 和 v2 示例同时加载。核对导入取消、同 ID 更新、停用、删除与回退。用新版 JAR 重编译的 1/1 示例只能说明源码兼容。 |
| Native | 核对 ABI 选择、错误 ELF 拒绝、无匹配 ABI 的禁用提示、只读安装与实际 JNI 调用。 |
| Hook 运行时 | 核对优先级、异常归属、下游调用次数、关闭注册及冲突释放。反优化用已确认发生内联的调用者验证。 |
| 功能安装与替换 | 核对安装和启动使用同一版本快照。接管后内置 Hook 不注册，其余功能顺序不变。冲突或不兼容时保留内置功能。接管插件启动失败后，停用并重启可恢复原配置。 |
| 管理界面与设置页 | 同一卡片显示名称、版本、状态和操作，保留失败原因。区分会话版本、已安装版本和重启计划。检查两个入口的返回路径、宽窄屏切换、顶栏滚动及会话关闭。 |

导入测试可用 `-PpluginFixture=/absolute/basic-plugin.zip` 指定示例包。涉及设备行为时，按改动覆盖 LSPosed、NPatch Manager 和 NPatch Embedded。构建和 JVM 检查不能证明设备上的 DEX、JNI 或 Hook 已正常运行。
