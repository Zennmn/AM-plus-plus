# Source provenance

AndroidLiquidGlass / Backdrop 2.0.1, by Kyant.

- Upstream: https://github.com/Kyant0/AndroidLiquidGlass
- Pinned commit: `65ab177e90e5c1d8c62e70cf7755841982da65f6`
- License: Apache-2.0; see LICENSE in this directory.
- `src/commonMain` and the original `src/androidMain` files come from upstream. `DrawBackdropModifier.kt` has AM++ options for clip compositing and a minimum backdrop-layer size, plus scoped CPU trace markers. Rendering options retain the original defaults. `upstream-sha256.json` retains the original SHA256 values; `local-patches-sha256.json` pins the modified upstream files. Both normalize CRLF to LF for cross-platform checkouts.
- `src/androidMain/.../backdrops/ViewBackdrop.kt` is an AM++ addition for a hardware-recorded Android View source.
- `ViewBackdrop` can borrow a validated, live host RenderNode. It updates its wrapper when the node, capture size or window background changes. Fragment phone consumers can share a bounded compositing strip when their padded recording clip fits. HWUI shares the rasterized strip and still walks display-list references during tree preparation. The View fallback clips only `source.draw` to the source-local strip.
- The `regularGlass` renderer under `src/androidMain/.../regular/` is adapted from Glasmio `611819e` under Apache-2.0. It uses the shared draw node and a hardware-linear Compute13Tap mip atlas with Regular SDR completion. One offscreen GraphicsLayer records L0. Chained effects write the remaining atlas rectangles and clamp taps to the source rectangle of each step. The same node owns the TabBarIndicator raw, glyph, quarter-resolution Gaussian and optical scene planes, and releases them on detach. See [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md).
- Build configuration targets Android only and keeps a Java 17 bytecode target. Desktop, browser, Apple targets and publication tasks are not included.

Run `python scripts/verify-glass-reference.py` from the repository root to verify the original rendering sources and the declared local patches.

Every file AM++ modified, and every file AM++ added inside the upstream
packages, carries a header naming the upstream commit, the Apache-2.0 license
and the change itself, as Apache-2.0 section 4(b) requires. Files without an
entry in `local-patches-sha256.json` remain byte-identical to the upstream
hashes apart from line endings.

The seven catalog component/helper files in `glass/src/main/kotlin/com/kyant/backdrop/catalog` have the same source commit and license. AM++ changes: optional host accent and tap-only native reselection in LiquidBottomTabs/DampedDragAnimation, Android-only awaitFrame helper, native touch entry points on InteractiveHighlight, and an opt-in collapse rendering path in LiquidBottomTabs (`optimizeCollapseRendering`, default `false`; enabled only by `GlassNavigation` when it has a collapse progress). This path retains material modifiers and the indicator and compact layout nodes. Unplaced controls skip measurement and drawing, and unused refraction sources remain suspended. Visible and refracted tab contents keep expanded measurement constraints inside the moving cells. Accessibility semantics cover the settled controls. The panel, search and mini use Glasmio Regular completion with fused press glow. The moving TabBarIndicator uses the live Regular export and recording-only glyph layer. The settled indicator draws its fill directly with the same outline and shows the accent in the visible row. Tab and Regular press motion use Glasmio springs, with Apple Music retaining native View, action and selection ownership. NativeLiquidButton receives its minimum backing from the collapse-capable phone host while the full player is closed.

`backdrop/src/commonMain/kotlin/dev/amenhancer/backdrop/VibrantBlur.kt` is an AM++ addition under AM++'s own `dev.amenhancer.backdrop` namespace. It caches the size-independent `vibrancy() + blur(radiusPx)` prefix per pixel radius (converted from Dp with the current density), and exposes `paddedSize` to reserve its pre-lens padding. It adds no entry to `backdrop/upstream-sha256.json`. The catalog directory is not covered by that manifest; its AM++ changes are recorded here.

The optional `minLayerSize` in `DrawBackdropModifier` is an allocation floor in pixels, including effect padding, defaulting to zero. Recording callbacks keep their current logical padded size, effects keep the actual surface size, and output is restricted to the original padded bounds. Callers derive the floor from current expanded geometry and material padding; it is not a historical maximum and does not freeze the backdrop or scale content. Actual larger bounds still take precedence. The existing node owns layer release, including its Regular atlas resources. For Regular, the allocation floor is independent of the texture grid and material output clip. A Regular press uses pre-transform capture coordinates and updates only completion uniforms and its final effect. The export display list references that live layer. Tab rendering uses the fully transformed consumer coordinates for both source planes.

Collapse consumers keep an expanded backing floor across motion and settled states. The floor follows current window geometry. Mini uses the current parent width as the rebound bound while the full player is closed.

`dev.amenhancer.backdrop.BackdropTracing` is an AM++ common/Android tracing bridge. Static `AM++/` CPU markers cover effect updates, effect-layer recording/creation and ViewBackdrop source recording only while system tracing is enabled. Sections close in `finally`; no rendering inputs or scheduling are changed. These markers measure CPU-side scopes, not GPU execution, and live outside the upstream namespace.

The opted-in LiquidBottomTabs path derives shared geometry snapshots and reads continuous values in measurement/layer callbacks. Composition observes only visibility, interaction and reservation gates; drag/highlight consumers read current geometry providers. `dev.amenhancer.glass.GlassCollapseModifiers` keeps required-size rebound semantics and the original alpha clipping rule; other callers retain stock sizing/alpha modifiers. Selection lift changes the optical bounds in measurement while preserving the row's resting layout and hit bounds.

`LiquidBottomTabs` accepts optional equivalent `refractionContent` for its hidden source row, defaulting to the original content. Collapse-enabled `GlassNavigation` keeps visible labels as `BasicText` and retains only their latest layout per current tab. The hidden row can draw that result for identical constraints, style, density, direction and live font resolver; otherwise its original `BasicText` is measured. Configuration/menu changes replace the per-navigation table. Dynamic ellipsis, baseline and visible semantics stay with the visible row. Its pixels are masked by the current lens outline, mapped through the same layout coordinates used to replay the glyph plane.

The reused hidden label is drawn by a Canvas child measured and placed at the cached layout's real size and baselines. Only the redundant BasicText child is skipped; a cache miss measures and places that BasicText instead. Do not replace the source label with an empty placement block or rely on a draw modifier whose inner coordinator was never placed.

`DrawBackdropModifier` exposes an optional sampler for adaptive glass foregrounds. It replays the prepared effect layer and surface tint before content. AM++ reuses the existing recording for a small sample of each participating panel. After the first sample, it waits for interaction and material changes to settle, with a low-frequency limit for a continuously changing source at rest.

Phone scroll-collapse surfaces use cached Circular capsule outlines from `dev.amenhancer.glass.GlassCollapseShapes`, including tab clipping and press feedback. This is a runtime collapse policy, not a diagnostic build switch. Circular outlines differ from the original Continuous/Generic curve; appearance and performance still require manual acceptance for each new host. `LiquidBottomTab` and `NativeLiquidButton` accept a shape with the original Capsule default. Other hosts and the full-player shape keep their original behavior. Preserve these local integrations when syncing upstream; no renderer, lens shader or dependency binary is replaced.

Regular is used by the shared bottom and tablet navigation panels, detached search and native mini.
While the selection lens is active, the panel exports its prepared face and the accent row records to
its own backdrop layer. The settled indicator needs neither recording. The native mini keeps its foreground in the host
View and clips only the press light to the dynamic material shape. The old phone scrim retains its
existing effect chain.
