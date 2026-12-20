"""Export the space look's maps for the phone (the laptop makes them in app/agent_orbs/space.py).

    app/.venv/Scripts/python.exe android/space_maps.py

Writes app/src/main/assets/space/<name>.png (and <name>.1.png for a map of more than three channels): each channel
of the map as a colour channel of an opaque PNG, 0..1 as 0..255. Maps are halved (256 x 128 on the sphere: a phone
orb is drawn 72 pixels across at most, plenty), but for the coronas' (angle x radius), kept whole.
Run it again whenever a recipe in space.py changes, then build the app.
"""

from __future__ import annotations

import sys
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "app"))

from PySide6.QtGui import QGuiApplication, QImage  # noqa: E402

from agent_orbs import space  # noqa: E402

WHOLE = {"corona", "corona-red"}  # rows are angles, columns radii, as the disc map's (streaks)


def write_png(path: Path, chans: np.ndarray) -> None:
    h, w, c = chans.shape
    rgb = np.zeros((h, w, 3), np.uint8)
    q = np.clip(np.round(chans * 255), 0, 255).astype(np.uint8)
    if c == 1:
        rgb[...] = q
    else:
        rgb[..., :c] = q
    argb = np.empty((h, w, 4), np.uint8)
    argb[..., 0], argb[..., 1], argb[..., 2], argb[..., 3] = rgb[..., 2], rgb[..., 1], rgb[..., 0], 255
    img = QImage(argb.tobytes(), w, h, w * 4, QImage.Format.Format_ARGB32)
    if not img.save(str(path), "PNG"):
        raise SystemExit(f"could not write {path}")


def main() -> None:
    QGuiApplication(["x", "-platform", "offscreen"])
    out = HERE / "app" / "src" / "main" / "assets" / "space"
    out.mkdir(parents=True, exist_ok=True)
    for name in space.RECIPES:
        mp = space.make(name)
        if mp.ndim == 2:
            mp = mp[..., None]
        if name not in WHOLE:  # 512 x 256 -> 256 x 128, each pixel the mean of four
            h, w, c = mp.shape
            mp = mp.reshape(h // 2, 2, w // 2, 2, c).mean(axis=(1, 3))
        for k in range(0, mp.shape[2], 3):
            part = mp[..., k:k + 3]
            path = out / (f"{name}.png" if k == 0 else f"{name}.{k // 3}.png")
            write_png(path, part)
            print(path.name, part.shape, path.stat().st_size // 1024, "KB")


if __name__ == "__main__":
    main()
