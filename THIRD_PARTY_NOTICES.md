# Third-Party Notices

## Tcrrry Lyrics terminal CJK gradient

The terminal CJK feather-margin rule, native last-word selection, and delayed
rush-gradient removal are adapted from Tcrrry-Lyrics-Plugin 1.0.6's
`NativeTerminalGradientFix.kt` (Tcrrry, GPL-3.0).
Source: https://github.com/tcrrry/Tcrrry-Lyrics-Plugin
AM++ adds exact host member contracts and binds installation to the existing
CJK glow setting. Source license: `LICENSE` in the upstream project.

## AM++ media plugin tablet components

Selected output-routing, output icons, volume controls, and native playback-mode
contracts are adapted from Kifranei/AM-plus-plus-media-plugin, commit `9e3f72b`
(GPL-3.0). The host retains its own tablet proportions and artwork layout.
The Halcyon Bluetooth name rules and Kifranei output vectors are retained.
Flamingo volume vectors and their source record are packaged under `tablet-media/`.
Apple's speaker/AirPods images retain their source and copyright notice in
`tablet-media/AppleMusicOutputIcons.txt`; they are not covered by GPL.

## AMLL reference tablet player

The reference tablet layout rules, speaker and AirPlay vector paths, volume
interaction, and supplemental mode-button feedback are adapted from
[Apple Music-like Lyrics (AMLL)](https://github.com/amll-dev/applemusic-like-lyrics)
(`packages/react-full`). The original AMLL license is GNU Affero General Public
License, version 3; its full text is packaged as `assets/licenses/AMLL.txt`.
Native Apple Music artwork, transport glyphs, and state bindings remain supplied
by the host application.

## Fantastic-Android lyrics renderer

AM++ imports the `:lyrics` module from the 2026-11-29 working-tree snapshot of
[Fantastic-Android](https://github.com/kid141252010/Fantastic-Android). The
original Fantastic-Android Apache 2.0 license is retained in
[lyrics/LICENSE](lyrics/LICENSE).

The renderer adapts [Apple Music-like Lyrics (AMLL) Core](https://github.com/amll-dev/applemusic-like-lyrics)
from the 0.6.0 snapshot bundled in [MusicPlus](https://github.com/Zennmn/MuiscPlus/tree/main/vendor/amll).
The Kotlin/Android port includes word lift and emphasis, interlude dots, spring
scrolling, lyric entry and highlighting, and line-breaking rules. AMLL Core is
licensed under AGPL-3.0-only. The full license is available in
[host-applemusic/src/main/assets/licenses/AMLL.txt](host-applemusic/src/main/assets/licenses/AMLL.txt).

The cadence-dependent scroll springs, highlight and blur transitions,
directional scrolling, synchronized row motion, non-bouncing return to
playback, in-place annotation transitions, progressive layout,
sweep anticipation and completion, coordinated line descent, glyph prefetch,
background motion easing and mesh transitions are adapted from
[MelismaKit](https://github.com/kmgcc/melismakit/tree/a8313e30cb41cde2d37487edbbe121c6defaf6fc)
(Copyright (C) 2026 the MelismaKit contributors, AGPL-3.0-only).
See the [upstream notices](https://github.com/kmgcc/melismakit/blob/a8313e30cb41cde2d37487edbbe121c6defaf6fc/NOTICE).

`AmllWordMotion.kt` adapts the cubic Bézier inverse solver from
[bezier-easing 3.2.0](https://github.com/gre/bezier-easing/tree/6b423c61f5d7c4464061afc724cd951b7c22cae2)
under the MIT License.

```text
Copyright (c) 2014 Gaëtan Renaudeau

Permission is hereby granted, free of charge, to any person
obtaining a copy of this software and associated documentation
files (the "Software"), to deal in the Software without
restriction, including without limitation the rights to use,
copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the
Software is furnished to do so, subject to the following
conditions:

The above copyright notice and this permission notice shall be
included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES
OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT
HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY,
WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR
OTHER DEALINGS IN THE SOFTWARE.
```

## AMLyricBlur

This project includes code adapted from `a23bc/amlyricblur`, commit
`3417e217d7692ae742bbae80d2bd51aadffcd59e`.

MIT License

Copyright (c) 2026 a23bc

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

## AndroidLiquidGlass / Backdrop

Includes Backdrop 2.0.1 and catalog components from Kyant0/AndroidLiquidGlass,
commit `65ab177e90e5c1d8c62e70cf7755841982da65f6`.

Copyright 2025 Kyant. Licensed under the Apache License, Version 2.0.
Full license: `backdrop/LICENSE`; also packaged as `assets/licenses/AndroidLiquidGlass.txt`.
Source provenance and AM++ changes: `backdrop/UPSTREAM.md`.

Compose Multiplatform 1.12.0 and io.github.kyant0:shapes:1.2.1 are Apache-2.0 dependencies.

## Glasmio glass rendering and motion

SDR Regular and TabBarIndicator rendering in `backdrop/src/androidMain/kotlin/com/kyant/backdrop/regular/`
is adapted from [Glasmio](https://github.com/NEORUAA/Glasmio), commit
`611819ef9d62a65ebe7cff01275d234a450bf958`. Copyright 2026 NEORUAA and
Glasmio contributors. Glasmio was extracted from MeiloX and is licensed under
Apache-2.0. The license text is in [backdrop/LICENSE](backdrop/LICENSE).
Existing Backdrop and Shapes attributions apply to their respective code.

AM++ integrates the Regular geometry, hardware-linear mip atlas, optical filter,
SDR material completion, highlights and analytic exterior shadow into the
existing Backdrop node. The TabBarIndicator slice uses the native control lens
optics and plane packing with hardware-linear sampling. The Regular completion
includes the press glow transfer from PressHighlightRenderer. The catalog
motion adapts GlassBottomBar, NavigationTabMotion, IosLoupeMotion, GlassSurface
and InteractiveHighlight to AM++ gesture ownership and foreground transforms.
The tablet translation menu adapts LiquidMenuMorphMotion and the analytic
CASDF union to the shared Backdrop renderer.
The standalone player's More Actions overlay adapts `IosSheetMotion`,
`IosSheetLayout`, `GlasmioSheetState` and the sheet scroll handoff from Glasmio
commit `7117f623`, under the same license.
The standalone player's title navigation panel adapts row layout and placement from
Glasmio's `IosCascadingMenu` and `IosMenus` and uses the shared AM++ liquid menu
morph and Regular glass renderer.
AM++ specializes these paths to SDR and binds GPU layer ownership to the node
lifecycle.

## Miuix and AndroidX Activity

The embedded settings and lyrics menu use Miuix 0.9.5-rc08
(`miuix-preference`, `miuix-nav`, `miuix-glass`, `miuix-icons-symbol`
and their Miuix dependencies under `top.yukonga.miuix.kmp`), by the
[compose-miuix-ui contributors](https://github.com/compose-miuix-ui/miuix).
Its dialog host uses `androidx.activity:activity`. Both are licensed under the
[Apache License, Version 2.0](https://www.apache.org/licenses/LICENSE-2.0).

## HyperLyrics-Enhanced cellular data settings and title correction

Parts of AM++ are adapted from [HyperLyrics-Enhanced](https://github.com/juren233/HyperLyrics-Enhanced)
(Copyright 2026 juren233, Apache License, Version 2.0):

- **Cellular data settings**: The cellular data settings scope and hook behavior
  in `host-applemusic/src/main/java/dev/amenhancer/module/hook/FragmentCellularDataEntryTarget.kt`
  are adapted from HyperLyrics-Enhanced's `AppleCellularDataSettingsHooks.kt`
  (source snapshot `38cf511`). AM++ adds its own configuration, exact target
  profiles, capability installation, and a gate that keeps partially registered
  hooks dormant.
- **Song title / metadata region correction**: The Apple Music catalog
  localization, original-region resolution, metadata caching, and in-app
  surface hook subsystem under
  `host-applemusic/src/main/java/io/github/proify/lyricon/amprovider/`,
  `host-applemusic/src/main/java/com/juren233/hyperlyricsenhanced/`, and
  `core/src/main/kotlin/com/juren233/hyperlyricsenhanced/` is adapted from
  HyperLyrics-Enhanced. AM++ integrates it through `HleMetadataRuntime` with
  explicit region profiles, independent request-token and DexKit cache
  namespaces, and AM++ host profile wiring.

License: https://www.apache.org/licenses/LICENSE-2.0

## libxposed API and service

This project uses `io.github.libxposed:api:102.0.0` and
`io.github.libxposed:service:102.0.0`.

Licensed under the Apache License, Version 2.0. The license is available at:

    https://www.apache.org/licenses/LICENSE-2.0

## Kotlin standard library

This project uses `org.jetbrains.kotlin:kotlin-stdlib:2.4.10`.

Licensed under the Apache License, Version 2.0. The license is available at:

    https://www.apache.org/licenses/LICENSE-2.0
