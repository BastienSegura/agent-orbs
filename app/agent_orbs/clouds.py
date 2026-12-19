"""The living-sky texture: 72 x 72, recomputed every frame, then enlarged.

Follows docs/look.md: domain-warped value noise, sampled tighter at
the centre (a fake dome), biased toward a slowly swaying light at the upper
left, and coloured with the palette's four stops (deep, mid, light, cloud).
"""

from __future__ import annotations

import math

import numpy as np
from PySide6.QtGui import QColor, QImage

GRID = 72
_TABLE_BITS = 10
_TABLE = 1 << _TABLE_BITS  # lattice hashes repeat every 1024 cells: never visible


def _hash_u32(ix: np.ndarray, iy: np.ndarray) -> np.ndarray:
    """hash(ix, iy) from the spec, with 32-bit wrap, in 0..1."""
    with np.errstate(over="ignore"):
        n = ix.astype(np.uint32) * np.uint32(374761393) + iy.astype(np.uint32) * np.uint32(668265263)
        n = (n ^ (n >> np.uint32(13))) * np.uint32(1274126177)
        n ^= n >> np.uint32(16)
    return (n & np.uint32(0xFFFFFF)).astype(np.float32) / np.float32(0xFFFFFF)


_iy, _ix = np.meshgrid(np.arange(_TABLE), np.arange(_TABLE), indexing="ij")
HASH_TABLE = _hash_u32(_ix, _iy).ravel()  # [iy * 1024 + ix]
del _ix, _iy


def value_noise(px: np.ndarray, py: np.ndarray) -> np.ndarray:
    fx = np.floor(px)
    fy = np.floor(py)
    ux = px - fx
    uy = py - fy
    ux = ux * ux * ux * (ux * (ux * 6 - 15) + 10)  # quintic fade
    uy = uy * uy * uy * (uy * (uy * 6 - 15) + 10)
    ix = fx.astype(np.int32) & (_TABLE - 1)
    iy = fy.astype(np.int32) & (_TABLE - 1)
    ix1 = (ix + 1) & (_TABLE - 1)
    row0 = iy << _TABLE_BITS
    row1 = ((iy + 1) & (_TABLE - 1)) << _TABLE_BITS
    a = HASH_TABLE[row0 + ix]
    b = HASH_TABLE[row0 + ix1]
    c = HASH_TABLE[row1 + ix]
    d = HASH_TABLE[row1 + ix1]
    ab = a + (b - a) * ux
    cd = c + (d - c) * ux
    return ab + (cd - ab) * uy


# octave steps: a rotation of about 34 degrees with a scale of about 2
_FBM4 = ((1.68, -1.12, 11.3), (1.12, 1.68, 7.1), 0.52, 0.5, 4)
_FBM3 = ((1.62, -1.05, 9.3), (1.05, 1.62, 5.7), 0.62, 0.38, 3)


def fbm(px: np.ndarray, py: np.ndarray, spec) -> np.ndarray:
    (ax, ay, ac), (bx, by, bc), amp, decay, octaves = spec
    total = np.zeros_like(px)
    for _ in range(octaves):
        total += amp * value_noise(px, py)
        px, py = ax * px + ay * py + ac, bx * px + by * py + bc
        amp *= decay
    return total


def djb2_seed(session_id: str) -> tuple[float, int]:
    """(seed, raw hash): seed = djb2(session id) mod 997 x 0.13."""
    h = 5381
    for ch in session_id.encode("utf-8"):
        h = (h * 33 + ch) & 0xFFFFFFFF
    return (h % 997) * 0.13, h


def _smoothstep(e0: float, e1: float, x: np.ndarray) -> np.ndarray:
    t = np.clip((x - e0) / (e1 - e0), 0.0, 1.0)
    return t * t * (3 - 2 * t)


class Sky:
    """One orb's texture. `render` returns a 72 x 72 QImage for this frame."""

    def __init__(self, seed: float, broad: bool, grid: int = GRID) -> None:
        self.seed = seed
        self.broad = broad
        self.grid = grid  # finer for a large still picture, like the app icon
        coords = (np.arange(grid, dtype=np.float32) + 0.5) / grid * 2 - 1
        x, y = np.meshgrid(coords, -coords)  # y points up
        self.x, self.y = x, y
        z = np.sqrt(np.maximum(0.0, 1 - np.minimum(x * x + y * y, 0.99)))
        dome = 1.25 - 0.35 * z  # tighter at the centre
        self.sx, self.sy = (x * dome).astype(np.float32), (y * dome).astype(np.float32)
        py, px = np.meshgrid(np.arange(grid), np.arange(grid), indexing="ij")
        self.grain = ((_hash_u32(px, py) - 0.5) * 0.018).astype(np.float32)
        self._rgb = np.empty((grid, grid, 4), dtype=np.uint8)
        self._rgb[..., 3] = 255
        self._image: QImage | None = None

    def render(self, t: float, warp: float, stops: list[QColor]) -> QImage:
        seed = self.seed
        dx, dy = 0.85 * t + seed, -0.55 * t + 0.7 * seed
        a = 0.25 * t + seed
        sx, sy, x, y = self.sx, self.sy, self.x, self.y
        if self.broad:
            k = 0.65
            wx = fbm(k * sx + dx, k * sy + dy, _FBM3) - 0.5
            wy = fbm(k * sx + (-0.8 * dy + 5.2), k * sy + (0.6 * dx + 1.9), _FBM3) - 0.5
            n = fbm(0.78 * sx + warp * wx + 0.40 * dx, 0.78 * sy + warp * wy - 0.30 * dy, _FBM3)
            lx, ly = -0.38 + 0.14 * math.sin(0.4 * a), 0.78
            sun = np.clip(0.48 + 0.52 * (x * lx + y * ly), 0, 1)
            v = _smoothstep(0.16, 0.86, np.clip(0.72 * sun + 0.58 * n - 0.14, 0, 1))
        else:
            k = 1.15
            wx = fbm(k * sx + dx, k * sy + dy, _FBM4) - 0.5
            wy = fbm(k * sx + (-0.8 * dy + 5.2), k * sy + (0.6 * dx + 1.9), _FBM4) - 0.5
            n = fbm(1.45 * sx + warp * wx + 0.45 * dx, 1.45 * sy + warp * wy - 0.35 * dy, _FBM4)
            lx = -0.42 * math.cos(0.35 * a) + 0.12 * math.sin(0.35 * a)
            ly = 0.72
            sun = np.clip(0.50 + 0.48 * (x * lx + y * ly), 0, 1)
            v = _smoothstep(0.12, 0.88, np.clip(0.64 * sun + 0.72 * n - 0.16, 0, 1))
        v = np.clip(v + self.grain, 0, 1)
        self._colorize(v, stops)
        if self._image is None:
            self._image = QImage(self._rgb.data, self.grid, self.grid, self.grid * 4, QImage.Format.Format_RGBX8888)
        return self._image

    def _colorize(self, v: np.ndarray, stops: list[QColor]) -> None:
        deep, mid, light, cloud = (np.array([c.redF(), c.greenF(), c.blueF()], dtype=np.float32) for c in stops)
        v = v[..., None]
        low = deep + (mid - deep) * (v / 0.34)
        middle = mid + (light - mid) * ((v - 0.34) / 0.34)
        high = light + (cloud - light) * ((v - 0.68) / 0.32)
        rgb = np.where(v < 0.34, low, np.where(v < 0.68, middle, high))
        self._rgb[..., :3] = np.clip(rgb * 255 + 0.5, 0, 255).astype(np.uint8)
