<p align="center">
  <img src="docs/images/am-plus-plus-logo-source.svg" alt="AM++" width="104" />
</p>

<h1 align="center">AM++</h1>

<p align="center">
  <strong>Apple Music for Android enhancement module</strong>
</p>

<p align="center">
  <a href="README.md">简体中文</a> · English
</p>

<p align="center"><a href="https://github.com/Zennmn/AM-plus-plus/releases/latest"><img src="https://img.shields.io/github/v/release/Zennmn/AM-plus-plus?style=flat-square&color=F45F6B" alt="Release" /></a> <a href="https://github.com/Zennmn/AM-plus-plus/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/Zennmn/AM-plus-plus/build.yml?style=flat-square&label=build" alt="Build" /></a> <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 8.0+" /> <img src="https://img.shields.io/badge/libxposed-API%20102-7F52FF?style=flat-square" alt="libxposed API 102" /> <a href="LICENSE"><img src="https://img.shields.io/github/license/Zennmn/AM-plus-plus?style=flat-square" alt="License" /></a> <a href="#support"><img src="https://img.shields.io/badge/Support-WeChat-E3B341?style=flat-square&logo=wechat&logoColor=white" alt="Support via WeChat" /></a></p>

<p align="center">
  No root or LSPosed? Try the pre-patched <a href="https://github.com/Zennmn/AM-plus-plus/releases/tag/embedded"><strong>npatch embedded edition</strong></a>.
</p>

<p align="center">
  <img src="docs/images/hero-showcase.png" alt="AM++ tablet dual-pane player and phone Liquid Glass navigation bar" width="100%" />
</p>

<br />

## In Motion

<div align="center">
<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/images/demo-liquid-glass.gif" alt="Liquid Glass navigation bar and collapse animation" width="250" /><br />
      <strong>Liquid Glass Bar</strong><br />
      <sub>Refraction · Collapse on scroll · Spring rebound</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/demo-automix.gif" alt="AutoMix transitions with dawn progress bar and cover dissolve" width="250" /><br />
      <strong>AutoMix</strong><br />
      <sub>Beat-matched mix · Dawn bar · Cover dissolve</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/demo-ruby-lyrics.gif" alt="Word-by-word lyrics with Ruby furigana and romaji" width="250" /><br />
      <strong>Lyrics &amp; Furigana</strong><br />
      <sub>Ruby readings · Romaji · Bidirectional blur</sub>
    </td>
  </tr>
</table>
</div>

## Lyrics Engine & Live Completion

<p align="center">
  <img src="docs/images/lyrics-showcase.png" alt="Word glow, romaji and translation, duet alignment, and in-player lyrics menu" width="100%" />
</p>

- **Standalone lyrics renderer**: Bidirectional blur with adjustable radius, CJK tail glow and word-by-word sweep, duet alignment, Ruby furigana & romanization, fine-grained typography controls (size, spacing, weight), and custom TTF/OTF font import.
- **Multi-source live completion** supports manual **TTML**, **AM-Lyrics**, **AMLL**, and **Lunabeat**. Title and artist searches try corrected names first. Turn on **QQ Music & NetEase** in the player’s Lyrics menu or under Lyrics management → Automatic live lyrics. Automatic lookup uses these two services only when Apple Music lacks word-synced lyrics and the other sources find none. You can also pick a recording from the lyrics menu. Includes ZIP backup, restore, and cache management.
- **LLM translation & transliteration** Connect an OpenAI-compatible API to translate Apple Music, QQ Music, and NetEase Cloud Music lyrics. For Chinese songs from QQ Music and NetEase, only foreign-language lines are translated. All sources support line-by-line transliteration. Latin-only lines stay local, and hiding Chinese readings preserves Cantonese Jyutping. Results are cached locally.
- **In-player lyrics menu**: Switch lyrics source on the fly, monitor LLM status, and adjust millisecond timing offsets per track.

## Interface, Mixing & Polish

- **Liquid Glass UI (Android 13+)**: Available on phones and landscape dual-pane tablets, with *Regular* / *Clear* materials, adjustable diffusion, adaptive foreground inversion, and tunable iOS-style scroll collapse animations.
- **AutoMix**: Beat-matched transitions between supported tracks powered by Apple-style planning, lossless tempo-stretching and filter DSP, dawn progress glow, and artwork dissolve.
- **Tablet dual-pane player**: Side-by-side controls and live lyrics in landscape, paired with a Liquid Glass translation menu and optional status bar hiding.
- **Quality of life**: Native cellular data settings entry, per-app internal DPI override, and startup prewarming for navigation tabs.

### Song Title Region Correction

Restore original track titles and artist names by original release region, Mainland China, or Japan across playlists and Compose artist pages:

<p align="center">
  <img src="docs/images/title-correction.png" alt="Song title region correction before and after" width="660" />
</p>

## Embedded Settings & Plugins

There is no separate launcher icon. After installation, configure everything in **Apple Music → Settings → AM++ Module Settings**.

<p align="center">
  <img src="docs/images/settings-showcase.png" alt="Miuix-styled module settings on tablet and phone" width="100%" />
</p>

Ships with **Plugin SDK v2** for ZIP plugins (backward-compatible with v1), supporting native libraries, chained hooks, hook priorities, ART deoptimization, and selective replacement of built-in features. See the [plugin development guide](docs/plugin-development.md) and [plugin author tutorial](docs/plugin-author-guide.md).

## Installation

Maintained for **Apple Music 7.0.0 (1614) – 7.1.0 (1635)**.

**Xposed module (recommended)** — requires a `libxposed API 102` framework (such as LSPosed):
1. Download and install the APK from [Releases](https://github.com/Zennmn/AM-plus-plus/releases/latest).
2. Enable **AM++** in LSPosed and scope it exclusively to **Apple Music** (`com.apple.android.music`).
3. Force stop and reopen Apple Music, then open **AM++ Module Settings** in Settings.

**npatch embedded edition (rootless)** — grab the pre-patched build matching your Apple Music version from [embedded](https://github.com/Zennmn/AM-plus-plus/releases/tag/embedded). Cannot coexist with the official app.

<details>
<summary><strong>Building from source &amp; contributing</strong></summary>

<br />

Requires **JDK 21**, **Android SDK 37**, and **Build Tools 37.0.0**. For release builds, copy `keystore.properties.example` to `keystore.properties` and fill in your signing config (not required for debug builds).

```bash
# Linux / macOS
./gradlew test :app:lintDebug :app:lintVitalRelease :app:assembleRelease
```

```powershell
# Windows
.\gradlew.bat test :app:lintDebug :app:lintVitalRelease :app:assembleRelease
```

The release APK is written to `app/build/outputs/apk/release/app-release.apk`.

- Documentation: [Docs Index](docs/README.md) · [Host Adaptation Guide](docs/host-adaptation-guide.md) · [TTML Format Guide](docs/apple-music-ttml-format.md)
- Issues and pull requests are welcome. Please review the [Contributing Guide](CONTRIBUTING.en.md) and [Contributor License Agreement (CLA)](CLA.md) before submitting code.

</details>

## License & Credits

Licensed under the [GNU Affero General Public License v3.0](LICENSE). Full third-party attributions are in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

Built on top of great open-source work:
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

## Support

AM++ is free and open source. If it improves your listening experience, feel free to buy the author a coffee — completely voluntary, with no locked features.

<p align="center">
  <a href="docs/images/wechat-appreciation.png">
    <img src="docs/images/wechat-appreciation.png" alt="WeChat appreciation QR code" width="240" />
  </a>
</p>
