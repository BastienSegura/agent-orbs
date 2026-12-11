"""The spiral theme's texture: the clouds wound into a slow, off-centre vortex.

Same size and colouring as the clouds (72 x 72, the palette's four stops),
recomputed every frame. Logarithmic arms, roughened by the clouds' noise,
wind into a bright eye that wanders a little off centre. One phase moves
them: on a logarithmic spiral, turning and flowing inward are the same
motion, so the arms seem to pour into the eye. The orb advances that phase
at its state's spin speed (look.STATES "spin"): slow at rest, quicker while
it works, quickest while it speaks or listens.
"""

from __future__ import annotations

import math

import numpy as np
from PySide6.QtGui import QColor, QImage

from .clouds import _FBM3, _FBM4, GRID, _hash_u32, _smoothstep, fbm


class Vortex:
    """One orb's spiral. `render` returns a 72 x 72 QImage for this frame."""

    def __init__(self, seed: float, h: int) -> None:
        self.seed = seed
        self.arms = 2 + (h >> 5) % 2  # two or three arms
        self.twist = 2.6 + 0.8 * ((h >> 9) % 100) / 99  # how tightly they wind
        self.turn = 1.0 if (h >> 3) % 2 else -1.0  # which way they turn
        coords = (np.arange(GRID, dtype=np.float32) + 0.5) / GRID * 2 - 1
        x, y = np.meshgrid(coords, -coords)  # y points up
        self.x, self.y = x, y
        z = np.sqrt(np.maximum(0.0, 1 - np.minimum(x * x + y * y, 0.99)))
        dome = 1.18 - 0.25 * z  # a little tighter at the centre, like the clouds
        self.sx, self.sy = (x * dome).astype(np.float32), (y * dome).astype(np.float32)
        py, px = np.meshgrid(np.arange(GRID), np.arange(GRID), indexing="ij")
        self.grain = ((_hash_u32(px + 311, py + 97) - 0.5) * 0.018).astype(np.float32)
        self._rgb = np.empty((GRID, GRID, 4), dtype=np.uint8)
        self._rgb[..., 3] = 255
        self._image: QImage | None = None

    def render(self, phase: float, drift: float, warp: float, stops: list[QColor]) -> QImage:
        """phase: the spin (it also pulls the arms inward); drift: the clouds'
        own slow time, for the roughness; warp: how rough."""
        s = self.seed
        # the eye wanders slowly, off centre and a little high
        ex = 0.16 * math.cos(0.11 * drift + s) + 0.06 * math.sin(0.23 * drift + 2 * s)
        ey = 0.10 + 0.08 * math.sin(0.13 * drift + 1.3 * s)
        dx, dy = self.sx - ex, self.sy - ey
        r = np.sqrt(dx * dx + dy * dy) + 1e-3
        theta = np.arctan2(dy, dx)
        rough = fbm(1.3 * self.sx + 0.35 * drift + s, 1.3 * self.sy - 0.25 * drift, _FBM3) - 0.5
        # fine cloud grain wound along the arms: the plane turned more toward the
        # eye, as the arms are (no seam, unlike sampling by angle)
        a = -(self.twist * np.log(r) + phase) / self.arms * self.turn
        ca, sa = np.cos(a), np.sin(a)
        fine = fbm(2.4 * (dx * ca - dy * sa) + s, 2.4 * (dx * sa + dy * ca) + 0.15 * drift, _FBM4) - 0.5
        band = self.arms * theta * self.turn + self.twist * np.log(r) + phase
        arms = 0.5 + 0.5 * np.cos(band + 2.1 * warp * rough)
        arms = arms ** 1.5
        rim = np.clip(1.15 - r, 0.0, 1.0)  # the arms soften toward the edge
        eye = np.exp(-((r / 0.24) ** 2))
        lx, ly = -0.40 + 0.10 * math.sin(0.3 * drift + s), 0.75
        sun = np.clip(0.5 + 0.45 * (self.x * lx + self.y * ly), 0, 1)
        v = 0.24 * sun + 0.58 * arms * (0.45 + 0.55 * rim) + 0.50 * eye + 0.12 * rough + 0.30 * fine
        v = _smoothstep(0.10, 0.92, np.clip(v, 0, 1))
        v = np.clip(v + self.grain, 0, 1)
        self._colorize(v, stops)
        if self._image is None:
            self._image = QImage(self._rgb.data, GRID, GRID, GRID * 4, QImage.Format.Format_RGBX8888)
        return self._image

    def _colorize(self, v: np.ndarray, stops: list[QColor]) -> None:
        deep, mid, light, cloud = (np.array([c.redF(), c.greenF(), c.blueF()], dtype=np.float32) for c in stops)
        v = v[..., None]
        low = deep + (mid - deep) * (v / 0.34)
        middle = mid + (light - mid) * ((v - 0.34) / 0.34)
        high = light + (cloud - light) * ((v - 0.68) / 0.32)
        rgb = np.where(v < 0.34, low, np.where(v < 0.68, middle, high))
        self._rgb[..., :3] = np.clip(rgb * 255 + 0.5, 0, 255).astype(np.uint8)
