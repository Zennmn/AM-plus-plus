# Independent plugin example

Copy this directory outside the AM++ checkout. Copy the exported SDK JAR to
`lib/ampp-plugin-api-v2.jar`. With JDK 17+, Gradle 9.7.1 and Android SDK 37:

```text
gradle pluginZip -PandroidSdk=/absolute/android/sdk
```

Alternatively point `-PamppSdk=/absolute/ampp-plugin-api-v2.jar` at the SDK.
No AM++ source project dependency is used. Output: `build/dist/basic-plugin.zip`.
Import in AM++ settings → 插件, enable, then restart the host.

This example uses the standard Android View API to demonstrate SDK integration,
persisting a settings toggle, and the `close` lifecycle. It is not a template for
new plugin settings UI.

New plugin settings UI must use the standard Miuix components and follow the
phone, tablet, and split-screen adaptation guidance in the
[plugin author guide](../../docs/plugin-author-guide.md#71-设置页).
The default package uses only v1 methods and declares format/API 1/1.
For a binary compatibility check, import a previously built v1 ZIP unchanged.

The example observes the platform Activity lifecycle. Its observation does not
write the invocation arguments or result. A plugin implementing host-specific
features must locate and maintain its own targets using the supplied host loader.

## SDK v2

Run `gradle clean pluginZip -PchainExample -PandroidSdk=/absolute/android/sdk`
to build `build/dist/chain-plugin.zip` from `v2/`. This independent plugin
times the downstream Activity.onResume call with a high-priority interceptor.
It needs no native libraries and takes over no built-in features. The repository
script builds both examples. To ship your own native binaries, use format 2
and put them in `jniLibs/<abi>/lib*.so`. Keep the SDK JAR in `lib/` for compilation only.
