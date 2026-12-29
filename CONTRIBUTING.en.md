# Contributing to AM++

[简体中文](CONTRIBUTING.md) · English

Thanks for helping improve AM++. Bug reports, documentation fixes, new Apple Music version adaptations, and code pull requests are all welcome.

---

## Ways to Contribute

| Area | Where to Start |
|---|---|
| Bug reports & feature ideas | Open an issue using the [issue templates](.github/ISSUE_TEMPLATE) |
| Bug fixes & new features | Check the baseline and module boundaries below before opening a PR |
| New Apple Music builds | See the [host adaptation guide](docs/host-adaptation-guide.md), [checklist](docs/host-adaptation-checklist.md), and [feature preservation matrix](docs/feature-preservation.md) |
| UI copy & translations | See [localization.md](docs/localization.md) and update both locales in `ModuleText.kt` |
| Standalone extensions | Build a Plugin SDK v2 ZIP plugin — see the [plugin dev guide](docs/plugin-development.md) and [author tutorial](docs/plugin-author-guide.md) |

> **Support baseline**: AM++ targets **Apple Music 7.0.0 stable (`1614`) and newer** (tracked builds live in [host-profiles/index.json](host-applemusic/src/main/resources/host-profiles/index.json)). Fixes and new work do **not** target 6.5.x or 7.0.0-beta.

---

## Filing an Issue

Blank issues are disabled. Pick the template that matches your report (lyrics, UI/layout, crash/activation, version adaptation, or feature request):

1. Search existing issues first to avoid duplicates.
2. Include the exact **Apple Music version and versionCode**, **AM++ version**, **Android version**, **device type (phone/tablet)**, and **setup (LSPosed or npatch embedded)**.
3. For crashes, activation failures, or broken hooks, include reproduction steps and relevant logs.

---

## Architecture & Module Boundaries

Before changing code, check where it belongs. CI enforces these boundaries through `scripts/verify-architecture.py` and structural unit tests.

| Module | Responsibility | Boundary Rules |
|---|---|---|
| `:core` | Settings schema, lyrics/font logic, multi-source fetch, caches, layout policy, and text catalog | Pure JVM; no Android APIs, reflection, or Xposed |
| `:host-api` | Host capability ports, track identity, and install result contracts | Only Android types required by the port; no obfuscated host symbols or reflection |
| `:hook-runtime` | `libxposed API 102` entry, registration scopes, and hook records | No Apple Music version rules or feature screens |
| `:host-applemusic` | Exact host profiles, symbol resolution, and Apple Music bridges | All private host members, obfuscated names, and version differences stay here |
| `:automix` | AutoMix transition planner and DSP / PCM audio engine | Pure JVM 17 Kotlin; no Android or host dependencies |
| `:lyrics` | Standalone TTML parser, word-synced lyrics renderer, and motion | Independent of other AM++ modules; fed data and clock by the host bridge |
| `:player` | Standalone player screen, queue, tablet dual-pane, and expand/collapse animations | Talks only to `:host-api` ports; no private host members |
| `:backdrop` / `:glass` | Liquid Glass rendering pipeline, backdrop sampling, and glass components | Host-version agnostic; upstream changes require provenance updates |
| `:plugin-api` / `:plugin-runtime` | Plugin SDK v2/v1 contracts, ZIP loader, lifecycle, and conflict analysis | Stable public API; decoupled from host obfuscation |
| `:app` | Feature wiring, settings storage, Miuix embedded settings UI, and lyrics/glass sessions | Calls host ports only; never discovers obfuscated members directly |

### Things to Keep in Mind

- **Glass upstream provenance**: If you modify upstream files (AndroidLiquidGlass / Glasmio) in `backdrop/` or `glass/`, update their file headers and `backdrop/local-patches-sha256.json` per [backdrop/UPSTREAM.md](backdrop/UPSTREAM.md), or `verify-glass-reference.py` will fail in CI.
- **Localization**: Settings and diagnostic strings live in `core/src/main/kotlin/dev/amenhancer/module/i18n/ModuleText.kt`. Add both English and Simplified Chinese entries with matching format placeholders (see [docs/localization.md](docs/localization.md)).
- **Third-party code & assets**: Make sure any adapted code, icons, or assets are compatible with AGPL-3.0 and the [CLA](CLA.md), preserve upstream copyright headers, and document the source and license in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
- **Docs**: Update [docs/host-adaptation-guide.md](docs/host-adaptation-guide.md), [docs/host-adaptation-checklist.md](docs/host-adaptation-checklist.md), or [docs/feature-preservation.md](docs/feature-preservation.md) only when shared seams, adaptation rules, or manual acceptance cases change. Keep one-off logs and test notes in your PR description.

---

## Local Setup & Checks

### Prerequisites

- **JDK 21** (Temurin 21 recommended)
- **Android SDK 37** and **Build Tools 37.0.0**
- **Python 3** (for architecture, profile, and glass verification scripts)

Debug builds need no signing config. For local release builds, copy `keystore.properties.example` to `keystore.properties` and fill in your signing details — never commit keystores or `keystore.properties`.

### Quick Module Builds

During development, compile or test only the modules you touched:

```bash
# Linux / macOS
./gradlew :core:test :host-applemusic:testDebugUnitTest :app:compileDebugKotlin
```

```powershell
# Windows
.\gradlew.bat :core:test :host-applemusic:testDebugUnitTest :app:compileDebugKotlin
```

### Full Pre-PR Verification

GitHub Actions ([.github/workflows/build.yml](.github/workflows/build.yml)) runs the following checks on every PR:

```bash
# 1. Glass provenance, architecture boundaries, and host profile checks
python3 scripts/verify-glass-reference.py
python3 scripts/verify-architecture.py
python3 scripts/verify-profile-data.py
python3 -m unittest discover -s scripts/tests

# 2. Build plugin SDK & example fixtures for plugin-runtime tests
python3 scripts/build-plugin-example.py

# 3. Unit tests, lint, and debug APK build
./gradlew test :app:lintDebug :app:lintVitalRelease :glass:lintDebug :host-applemusic:lintDebug :plugin-api:lintDebug :plugin-runtime:lintDebug :app:assembleDebug -PpluginFixture="$PWD/build/plugin-example/basic-plugin.zip"
```

On Windows, use `python`, `.\gradlew.bat`, and the full path instead of `$PWD`.

---

## Pull Requests & CLA

1. **Branch from `main`**: Fork the repo and work on a focused branch (e.g. `fix/lyrics-offset`, `feat/tablet-layout`).
2. **Commit messages**: Conventional Commits are preferred (`feat(lyrics): ...`, `fix(metadata): ...`, `docs(readme): ...`, `refactor(player): ...`).
3. **PR description**: Explain what changed, why, and how it was tested. Attach before/after screenshots or recordings for UI changes.
4. **CLA sign-off**: Before a PR can be merged, each author must read the [AM++ Contributor License Agreement (CLA) 1.0](CLA.md) (in Chinese) and comment from their own GitHub account:

> I have read and agree to the AM++ Contributor License Agreement (CLA) 1.0, and I am authorized to grant the stated rights for my contributions.

---

## License

AM++ is licensed under the [GNU Affero General Public License v3.0](LICENSE). Contributions are distributed under the project license in accordance with [CLA.md](CLA.md).
