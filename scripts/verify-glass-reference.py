"""Verify pinned upstream sources and declared AM++ patches without a reference checkout."""
import hashlib
import json
from pathlib import Path

root = Path(__file__).resolve().parents[1]
manifest = json.loads((root / "backdrop/upstream-sha256.json").read_text())
local_patches = json.loads((root / "backdrop/local-patches-sha256.json").read_text())
# The menu field extends the existing Glasmio renderer, outside the Kyant upstream manifest.
regular = "src/androidMain/kotlin/com/kyant/backdrop/regular/"
menu_patches = {regular + name for name in (
    "RegularGlass.kt", "GlassSdf.kt", "NavigationGlassFilter.kt", "NativeGlassCompletion.kt",
)}
unexpected = local_patches.keys() - manifest.keys() - menu_patches
if unexpected:
    raise SystemExit("Unrecognized local Backdrop patches:\n" + "\n".join(sorted(unexpected)))
missing = menu_patches - local_patches.keys()
if missing:
    raise SystemExit("Missing menu renderer patches:\n" + "\n".join(sorted(missing)))
failed = []
for relative, expected in (manifest | local_patches).items():
    path = root / "backdrop" / relative
    if not path.is_file() or hashlib.sha256(path.read_bytes().replace(b"\r\n", b"\n")).hexdigest() != expected:
        failed.append(relative)
if failed:
    raise SystemExit("Backdrop rendering source differs from its pinned hash:\n" + "\n".join(failed))
print(
    f"PASS: {len(manifest.keys() - local_patches.keys())} original Backdrop files match "
    "commit 65ab177e90e5c1d8c62e70cf7755841982da65f6; "
    f"{len(local_patches)} declared AM++ patch(es) match their pinned hashes"
)
