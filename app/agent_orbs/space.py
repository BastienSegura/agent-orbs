"""The space look: each orb a little world (a sun, a moon, an eclipse, a black hole, Saturn, Jupiter, the Earth),
chosen with Bastien in December 2026 from animated mocks (24 variants kept, VARIANTS below).

A world is drawn with numpy at a fixed small size (its body 72 pixels across, like the clouds' 72 x 72 sky) and
enlarged: soft, the same old-screen grain as the other looks. Each frame samples maps made once (value noise on
the sphere): they are made in a worker thread and kept in the data folder, so the orb shows a plain ball in the
world's colour for the few seconds of the very first start. The phone draws the same worlds from the same maps
(exported by android/space_maps.py).

An orb's theme string is "space:<design>/<variant>", e.g. "space:moon/blood-crescent".
"""

from __future__ import annotations

import logging
import math
import threading
from functools import lru_cache
from pathlib import Path

import numpy as np
from PySide6.QtGui import QColor, QImage

log = logging.getLogger(__name__)

PX = 72  # the body's diameter in pixels, whatever the orb's size
MAPS_VERSION = 1  # bump when a map's recipe changes (the kept files are then made again)

# noise ---------------------------------------------------------------------------------------------------------
_rng = np.random.RandomState(1234)
_P = np.concatenate([_rng.permutation(256)] * 2)
_V = _rng.rand(256).astype(np.float32)


def _fade(t):
    return t * t * t * (t * (t * 6 - 15) + 10)


def vnoise3(x, y, z):
    xi, yi, zi = np.floor(x).astype(np.int64), np.floor(y).astype(np.int64), np.floor(z).astype(np.int64)
    u, v, w = _fade(x - xi), _fade(y - yi), _fade(z - zi)
    xi &= 255
    yi &= 255
    zi &= 255
    x1, y1, z1 = (xi + 1) & 255, (yi + 1) & 255, (zi + 1) & 255

    def h(a, b, c):
        return _V[_P[_P[_P[a] + b] + c] & 255]

    a = h(xi, yi, zi) + (h(x1, yi, zi) - h(xi, yi, zi)) * u
    b = h(xi, y1, zi) + (h(x1, y1, zi) - h(xi, y1, zi)) * u
    c = h(xi, yi, z1) + (h(x1, yi, z1) - h(xi, yi, z1)) * u
    d = h(xi, y1, z1) + (h(x1, y1, z1) - h(xi, y1, z1)) * u
    e = a + (b - a) * v
    f = c + (d - c) * v
    return e + (f - e) * w


def fbm3(x, y, z, octaves=5):
    total = np.zeros_like(x, dtype=np.float32)
    amp, norm = 1.0, 0.0
    for _ in range(octaves):
        total += amp * vnoise3(x, y, z)
        norm += amp
        amp *= 0.5
        x, y, z = x * 2 + 17.3, y * 2 + 9.1, z * 2 + 3.7
    return total / norm


def sphere_map(fn, w=512, h=256):
    """An equirectangular map of fn(x, y, z, lon, lat) on the unit sphere (seamless)."""
    lon = (np.arange(w) + 0.5) / w * 2 * math.pi - math.pi
    lat = math.pi / 2 - (np.arange(h) + 0.5) / h * math.pi
    LON, LAT = np.meshgrid(lon, lat)
    x = (np.cos(LAT) * np.sin(LON)).astype(np.float32)
    y = np.sin(LAT).astype(np.float32)
    z = (np.cos(LAT) * np.cos(LON)).astype(np.float32)
    return np.asarray(fn(x, y, z, LON, LAT), np.float32)


def smoothstep(a, b, x):
    t = np.clip((x - a) / (b - a), 0, 1)
    return t * t * (3 - 2 * t)


def lut(stops, n=256):
    """A colour ramp: stops [(at, '#hex'), ...] -> (n, 3) floats."""
    xs = np.linspace(0, 1, n)
    ats = [s[0] for s in stops]
    cols = [np.array([QColor(s[1]).redF(), QColor(s[1]).greenF(), QColor(s[1]).blueF()]) for s in stops]
    out = np.zeros((n, 3), np.float32)
    for i, x in enumerate(xs):
        k = int(np.searchsorted(ats, x))
        if k <= 0:
            out[i] = cols[0]
        elif k >= len(ats):
            out[i] = cols[-1]
        else:
            t = (x - ats[k - 1]) / max(1e-6, ats[k] - ats[k - 1])
            out[i] = cols[k - 1] * (1 - t) + cols[k] * t
    return out


def ramp(table, v):
    return table[np.clip((v * (len(table) - 1)).astype(np.int64), 0, len(table) - 1)]


def sample(mp, lon, lat):
    """Bilinear sample of an equirectangular map (h, w[, c]) at lon, lat."""
    h, w = mp.shape[:2]
    fx = ((lon + math.pi) / (2 * math.pi) % 1.0) * w - 0.5
    fy = (math.pi / 2 - lat) / math.pi * h - 0.5
    x0 = np.floor(fx).astype(np.int64)
    y0 = np.clip(np.floor(fy).astype(np.int64), 0, h - 1)
    tx = (fx - x0).astype(np.float32)
    ty = np.clip(fy - y0, 0, 1).astype(np.float32)
    x0 %= w
    x1 = (x0 + 1) % w
    y1 = np.clip(y0 + 1, 0, h - 1)
    if mp.ndim == 3:
        tx, ty = tx[..., None], ty[..., None]
    a = mp[y0, x0] * (1 - tx) + mp[y0, x1] * tx
    b = mp[y1, x0] * (1 - tx) + mp[y1, x1] * tx
    return a * (1 - ty) + b * ty


def polar_sample(mp, angle, r01):
    n_a, n_r = mp.shape
    ia = ((angle % (2 * math.pi)) / (2 * math.pi) * n_a).astype(np.int64) % n_a
    ir = np.clip((r01 * (n_r - 1)).astype(np.int64), 0, n_r - 1)
    return mp[ia, ir]


def to_qimage(rgba):
    """An (h, w, 4) float array 0..1, straight alpha, as a premultiplied QImage."""
    a = np.clip(rgba[..., 3:4], 0, 1)
    rgb = np.clip(rgba[..., :3], 0, 1) * a
    out = np.empty(rgba.shape[:2] + (4,), np.uint8)
    out[..., 0] = (rgb[..., 2] * 255).astype(np.uint8)
    out[..., 1] = (rgb[..., 1] * 255).astype(np.uint8)
    out[..., 2] = (rgb[..., 0] * 255).astype(np.uint8)
    out[..., 3] = (a[..., 0] * 255).astype(np.uint8)
    h, w = out.shape[:2]
    return QImage(out.tobytes(), w, h, w * 4, QImage.Format.Format_ARGB32_Premultiplied).copy()


class Disc:
    """A sphere's visible disc, d px across: per pixel its normal (nx, ny, nz) and an edge alpha."""

    def __init__(self, d):
        c = (np.arange(d) + 0.5) / d * 2 - 1
        X, Y = np.meshgrid(c, c)
        rr = X * X + Y * Y
        self.alpha = np.clip((1 - np.sqrt(rr)) * d / 2 + 0.5, 0, 1).astype(np.float32)
        self.nx, self.ny = X.astype(np.float32), (-Y).astype(np.float32)
        self.nz = np.sqrt(np.clip(1 - rr, 0, 1)).astype(np.float32)

    def lonlat(self, spin, tilt=0.0):
        """Longitude and latitude under each pixel, the globe turned by spin about an axis tilted by tilt."""
        ct, st = math.cos(tilt), math.sin(tilt)
        y = self.ny * ct + self.nz * st
        z = -self.ny * st + self.nz * ct
        return np.arctan2(self.nx, z) + spin, np.arcsin(np.clip(y, -1, 1))


@lru_cache(maxsize=8)
def disc(d):
    return Disc(d)


@lru_cache(maxsize=8)
def grid(n, extent):
    """A square of n px covering -extent..extent (units of R): x right, y down, rho, angle."""
    c = ((np.arange(n) + 0.5) / n * 2 - 1) * extent
    X, Y = np.meshgrid(c, c)
    return (X.astype(np.float32), Y.astype(np.float32), np.sqrt(X * X + Y * Y).astype(np.float32),
            np.arctan2(Y, X).astype(np.float32))


def lambert(dc, L):
    L = np.array(L, np.float32)
    L /= np.linalg.norm(L)
    return np.clip(dc.nx * L[0] + dc.ny * L[1] + dc.nz * L[2], 0, 1)


# the maps ------------------------------------------------------------------------------------------------------
def _sun(freq):
    def f(seed):
        return lambda x, y, z, lon, lat: (0.65 * fbm3(x * freq + seed, y * freq, z * freq, 5)
                                          + 0.35 * fbm3(x * freq * 3.1, y * freq * 3.1 + seed, z * freq * 3.1, 3))
    return np.stack([sphere_map(f(0.0)), sphere_map(f(41.0))], -1)


def _moon():
    rnd = np.random.RandomState(9)
    centres = rnd.normal(size=(140, 3))
    centres /= np.linalg.norm(centres, axis=1, keepdims=True)
    radii = np.exp(rnd.uniform(np.log(0.025), np.log(0.20), 140))

    def f(x, y, z, lon, lat):
        v = 0.62 + 0.22 * (fbm3(x * 4, y * 4, z * 4, 5) - 0.5)
        v = v - 0.20 * smoothstep(0.50, 0.60, fbm3(x * 1.3 + 5, y * 1.3, z * 1.3, 4))
        for (cx, cy, cz), r in zip(centres, radii):
            dist = np.arccos(np.clip(x * cx + y * cy + z * cz, -1, 1)) / r
            v = v - 0.16 * np.clip(1 - dist, 0, 1) ** 0.7 + 0.10 * np.exp(-((dist - 1.0) / 0.16) ** 2)
        return np.clip(v, 0, 1)
    return sphere_map(f)


def _corona(seed):
    """Streamers: noise in (angle, radius), stretched along the radius (512 angles x 160 radii)."""
    ang = np.linspace(0, 2 * math.pi, 512, endpoint=False)
    rad = np.linspace(0, 1, 160)
    A, Rr = np.meshgrid(ang, rad, indexing="ij")
    v = fbm3((np.cos(A) * 2.2).astype(np.float32) + seed, (np.sin(A) * 2.2).astype(np.float32),
             (Rr * 0.9).astype(np.float32), 4)
    return np.clip((v - 0.35) / 0.4, 0, 1).astype(np.float32)


def _streaks():
    ang = np.linspace(0, 2 * math.pi, 1024, endpoint=False)
    rad = np.linspace(0, 1, 200)
    A, Rr = np.meshgrid(ang, rad, indexing="ij")
    v = fbm3((np.cos(A) * 9).astype(np.float32) + 1.0, (np.sin(A) * 9).astype(np.float32),
             (Rr * 22).astype(np.float32), 4)
    return np.clip((v - 0.3) / 0.45, 0, 1).astype(np.float32)


def _jupiter(turb):
    table = lut([(0.0, "#9A6A45"), (0.25, "#C29A70"), (0.45, "#E6CFAE"), (0.6, "#F0E2C8"), (0.78, "#CFA77C"),
                 (1.0, "#A8774E")])

    def f(x, y, z, lon, lat):
        n = fbm3(x * 2.5 + 3.0, y * 6, z * 2.5, 5) - 0.5
        swirl = fbm3(x * 7, y * 14 + 3.0, z * 7, 3) - 0.5
        band = 0.5 + 0.33 * np.sin(lat * 9 + turb * 2.2 * n + 0.6 * swirl) + 0.17 * np.sin(lat * 21 + turb * 1.5 * n)
        col = ramp(table, band)
        dl = np.angle(np.exp(1j * (lon - 0.9)))  # the great red spot
        e = np.sqrt((dl / 0.42) ** 2 + ((lat + 0.36) / 0.17) ** 2)
        spot = np.clip(1 - e, 0, 1) ** 0.6
        red = np.array([0.80, 0.30, 0.17], np.float32) * (0.9 + 0.4 * swirl[..., None])
        col = col * (1 - spot[..., None]) + red * spot[..., None]
        return np.clip(col + np.exp(-((e - 1.05) / 0.12) ** 2)[..., None] * 0.25, 0, 1)
    return sphere_map(f)


def _saturn():
    table = lut([(0.0, "#C9A86A"), (0.3, "#E6CF9C"), (0.5, "#F1E2BC"), (0.7, "#D8B985"), (1.0, "#BE9A5E")])

    def f(x, y, z, lon, lat):
        return ramp(table, 0.5 + 0.5 * np.sin(lat * 10 + 1.4 * (fbm3(x * 2 + 4, y * 8, z * 2, 4) - 0.5)))
    return sphere_map(f)


def _earth():
    """Six channels: surface colour (3), land, city lights, clouds."""
    ocean = lut([(0.0, "#061B3D"), (0.8, "#0E3E7A"), (1.0, "#2A79B8")])

    def surface(x, y, z, lon, lat):
        e = fbm3(x * 1.7 + 2, y * 1.7, z * 1.7, 6)
        dry = fbm3(x * 3 + 8, y * 3, z * 3, 3)
        land = smoothstep(0.545, 0.56, e)
        o = ramp(ocean, np.clip((e - 0.30) / 0.24, 0, 1))
        aridity = np.clip((dry - 0.45) * 3 + (1 - np.abs(np.abs(lat) - 0.42) * 3) * 0.4, 0, 1)
        lc = (np.array([0.20, 0.42, 0.18], np.float32) * (1 - aridity[..., None])
              + np.array([0.72, 0.62, 0.40], np.float32) * aridity[..., None])
        hill = smoothstep(0.62, 0.72, e)[..., None]
        lc = lc * (1 - hill) + np.array([0.45, 0.40, 0.33], np.float32) * hill
        col = o * (1 - land[..., None]) + lc * land[..., None]
        ice = smoothstep(1.12, 1.25, np.abs(lat) + 0.1 * (dry - 0.5))
        col = col * (1 - ice[..., None]) + np.array([0.92, 0.95, 0.98], np.float32) * ice[..., None]
        lights = land * smoothstep(0.68, 0.78, fbm3(x * 30, y * 30, z * 30, 2)) * (1 - ice) * (1 - aridity * 0.8) * 0.8
        clouds = smoothstep(0.56, 0.72, fbm3(x * 2.6 + 30, y * 4.0, z * 2.6, 6)) * 0.9
        return np.concatenate([col, land[..., None], lights[..., None], clouds[..., None]], -1)
    return sphere_map(surface)


RECIPES = {
    "sun-2.6": lambda: _sun(2.6),
    "sun-2.2": lambda: _sun(2.2),
    "moon": _moon,
    "corona": lambda: _corona(0.0),
    "corona-red": lambda: _corona(7.0),
    "streaks": _streaks,
    "jupiter-1.0": lambda: _jupiter(1.0),
    "jupiter-2.4": lambda: _jupiter(2.4),
    "saturn": _saturn,
    "earth": _earth,
}

_MAPS: dict[str, np.ndarray] = {}
_LOCK = threading.Lock()
_ASKED: set[str] = set()
cache_dir: Path | None = None  # set by the app: maps kept between starts


def make(name: str) -> np.ndarray:
    """A map, from the kept file or made now (slow: seconds)."""
    path = cache_dir / f"{name}.v{MAPS_VERSION}.npy" if cache_dir else None
    if path is not None and path.exists():
        try:
            return np.load(path)
        except (OSError, ValueError):
            pass
    made = RECIPES[name]().astype(np.float32)
    if path is not None:
        try:
            path.parent.mkdir(parents=True, exist_ok=True)
            tmp = path.with_name(path.stem + ".tmp.npy")
            np.save(tmp, made)
            tmp.replace(path)
        except OSError:
            log.warning("space map %s not kept", name)
    return made


def get(name: str) -> np.ndarray | None:
    """The map if ready, else None (it is then made in a worker)."""
    found = _MAPS.get(name)
    if found is not None:
        return found
    with _LOCK:
        if name in _ASKED:
            return None
        _ASKED.add(name)

    def work():
        try:
            _MAPS[name] = make(name)
        except Exception:  # noqa: BLE001 - a broken map leaves the plain ball
            log.exception("space map %s", name)

    threading.Thread(target=work, name=f"space-{name}", daemon=True).start()
    return None


# the worlds ----------------------------------------------------------------------------------------------------
class World:
    """What the orb needs: the halo (colour, strength, reach), the body's radius in R (shadow, placeholder), and
    image(t): the world drawn on a square covering -extent..extent R, or None while its maps are made."""

    glow = "#888888"
    # its accent: deep, mid, light, pale, as a palette's four stops, for what carries an orb's colour beside
    # the orb itself (the phone's waves, its notification, the pad's menu): a sun orange, a grey moon grey
    accent = ("#3A3D42", "#7A7F88", "#C9CDD4", "#F1F2F4")
    glow_alpha = 0.0  # as tuned in the mocks; drawn at 60 % (Bastien found the first halos too strong)
    reach = 1.5
    body = 1.0
    extent = 1.0

    def halo_alpha(self, t: float) -> float:
        return self.glow_alpha * 0.6

    def halo_radius(self) -> float:
        """In world radii: half as wide as the mocks' (Bastien, twice: less halo, more world)."""
        return self.body * (1.0 + (self.reach - 1.0) * 0.5)

    def scale(self) -> float:
        """How much larger than the orb's own radius a world is drawn: 10 % (the room its halo gave up),
        less for an eclipse, whose corona already reaches the edge of the orb's window."""
        return max(1.0, min(1.1, 1.8 / self.extent))

    def image(self, t: float) -> QImage | None:
        raise NotImplementedError


class Sun(World):
    reach = 1.7

    def __init__(self, colours, freq, mode, glow, glow_alpha=0.5):
        self.table, self.freq, self.mode, self.glow, self.glow_alpha = lut(colours), freq, mode, glow, glow_alpha

    def halo_alpha(self, t):
        return self.glow_alpha * 0.6 * (0.85 + 0.15 * math.sin(t * 1.7))

    def image(self, t):
        mp = get(f"sun-{self.freq}")
        if mp is None:
            return None
        dc = disc(PX)
        lon, lat = dc.lonlat(t * 0.06, 0.25)
        w = 0.5 + 0.5 * math.sin(t * 0.5)
        v = sample(mp[..., 0], lon + t * 0.025, lat) * w + sample(mp[..., 1], lon - t * 0.018, lat) * (1 - w)
        v = np.clip((v - 0.30) / 0.42, 0, 1)
        limb = 0.42 + 0.58 * dc.nz ** 0.55
        if self.mode == "giant":  # big, slow cells
            col = ramp(self.table, v * 0.78 + 0.18 * limb) * limb[..., None]
        else:  # a setting sun: warmer at the top, deeper at the foot, crossed by drifting haze
            base = 0.30 + 0.45 * (dc.ny + 1) / 2 + 0.12 * (v - 0.5) + 0.18 * limb
            col = ramp(self.table, np.clip(base, 0, 1)) * (0.55 + 0.45 * limb)[..., None]
            haze = np.zeros_like(v)
            for k, (y0, wid, speed) in enumerate(((-0.35, 0.05, 0.020), (-0.05, 0.035, 0.015), (0.3, 0.06, 0.012),
                                                 (0.55, 0.04, 0.018))):
                yk = ((y0 - t * speed + 1) % 2) - 1
                wave = 0.02 * np.sin(dc.nx * 5 + t * 0.4 + k)
                haze += np.exp(-((dc.ny - yk - wave) / wid) ** 2) * (0.5 + 0.5 * np.sin(dc.nx * 2.5 + k * 1.7 + t * 0.1))
            haze = np.clip(haze, 0, 1)
            col = col * (1 - 0.22 * haze)[..., None] + np.array([0.42, 0.12, 0.18], np.float32) * (0.12 * haze)[..., None]
        return to_qimage(np.concatenate([col, dc.alpha[..., None]], -1))


class Moon(World):
    reach = 1.55
    SHINE = np.array([0x9F / 255, 0xB2 / 255, 0xD9 / 255], np.float32)  # earthshine on the dark side

    def __init__(self, tint, light, ambient, glow="#C9D2E3", glow_alpha=0.30):
        self.tint, self.light, self.ambient = np.array(tint, np.float32), light, ambient
        self.glow, self.glow_alpha = glow, glow_alpha

    def halo_alpha(self, t):
        return self.glow_alpha * 0.6 * (0.9 + 0.1 * math.sin(t))

    def image(self, t):
        mp = get("moon")
        if mp is None:
            return None
        dc = disc(PX)
        lon, lat = dc.lonlat(0.4 + t * 0.05, 0.1)
        v = sample(mp, lon, lat)
        lit = lambert(dc, self.light)
        lit = smoothstep(0.0, 0.25, lit) * (0.35 + 0.65 * lit)
        col = v[..., None] * (self.tint * lit[..., None] + self.SHINE * self.ambient)
        return to_qimage(np.concatenate([col, dc.alpha[..., None]], -1))


class Eclipse(World):
    """The moon's dark disc is the orb, the corona its aura (no halo of its own)."""

    extent = 1.85

    def __init__(self, colours, kind, glow):
        self.table, self.kind, self.glow = lut(colours), kind, glow

    def image(self, t):
        mp = get("corona-red" if self.kind == "red" else "corona")
        if mp is None:
            return None
        n = int(PX * self.extent)
        X, Y, r, ang = grid(n, self.extent)
        r01 = np.clip((r - 1) / 0.85, 0, 1)
        s = 0.5 * polar_sample(mp, ang + t * 0.03, r01) + 0.5 * polar_sample(mp, -ang + 1.3 - t * 0.02, r01)
        fall = np.exp(-np.clip(r - 1.0, 0, None) / (0.22 + 0.42 * s))
        v = np.clip(fall * (0.55 + 0.85 * s) * (0.93 + 0.07 * math.sin(t * 1.4)), 0, 1)
        chromo = np.exp(-((r - 1.0) / 0.018) ** 2) * 0.9
        v = np.clip(v + chromo * 0.6, 0, 1)
        col = ramp(self.table, v) + np.array([1.0, 0.35, 0.45], np.float32) * (chromo * 0.4)[..., None]
        a = np.clip(v * 1.25, 0, 1)
        moon = r < 1.0
        shade = 0.018 + 0.03 * np.clip(1 - r, 0, 1) ** 0.5  # a faint earthshine: the moon reads as a ball
        col = np.where(moon[..., None], np.stack([shade, shade, shade * 1.25], -1), col)
        a = np.where(moon, 1.0, a)
        if self.kind == "diamond":
            ba = -0.75 + 0.05 * math.sin(t * 0.3)
            pulse = 0.75 + 0.25 * math.sin(t * 2.2)
            dx, dy = X - math.cos(ba), Y - math.sin(ba)
            spot = np.exp(-(dx * dx + dy * dy) / (0.006 * pulse)) * 1.2
            rot = t * 0.15
            ux = dx * math.cos(rot) + dy * math.sin(rot)
            uy = -dx * math.sin(rot) + dy * math.cos(rot)
            rays = (np.exp(-np.abs(uy) / 0.008) * np.exp(-np.abs(ux) / (0.3 * pulse))
                    + np.exp(-np.abs(ux) / 0.008) * np.exp(-np.abs(uy) / (0.3 * pulse)))
            glint = np.clip(spot + rays * 0.8, 0, 1.5)
            col = col + glint[..., None]
            a = np.clip(a + glint, 0, 1)
        fade = 1 - smoothstep(self.extent * 0.8, self.extent, r)  # the corona dies out before the edge
        return to_qimage(np.concatenate([np.clip(col, 0, 1), (a * fade)[..., None]], -1))


class BlackHole(World):
    """The shadow is most of the orb, the disc and its bent light around it (no halo of its own)."""

    extent = 1.5
    body = 0.58
    glow = "#E2701F"
    FIRE = [(0, "#000000"), (0.3, "#5A1606"), (0.6, "#E2701F"), (0.85, "#FFD29A"), (1, "#FFFFFF")]

    def __init__(self, face_on, incline=0.24):
        self.face_on, self.incline, self.table = face_on, incline, lut(self.FIRE)

    def image(self, t):
        mp = get("streaks")
        if mp is None:
            return None
        n = int(PX * self.extent)
        X, Y, rho, ang = grid(n, self.extent)
        rsh, rin, rout = 0.58, 0.84, 1.46
        u, v = X, Y / (1.0 if self.face_on else self.incline)
        rd = np.sqrt(u * u + v * v)
        phd = np.arctan2(v, u)
        omega = 0.55 * (np.clip(rd, rin, rout) / rin) ** -1.5
        twist = 1.6 * np.log(np.clip(rd, 0.05, None)) if self.face_on else 0.0
        st = polar_sample(mp, phd - omega * t + twist, np.clip((rd - rin) / (rout - rin), 0, 1))
        prof = smoothstep(rin, rin + 0.12, rd) * (1 - smoothstep(rout - 0.45, rout, rd)) * (rin / np.clip(rd, rin, None)) ** 1.1
        doppler = 1.0 if self.face_on else (1 + 0.55 * np.cos(phd + math.pi))
        disk = np.clip(prof * (0.35 + 0.85 * st) * doppler, 0, 1.4)
        front = (v > 0) if not self.face_on else np.zeros_like(rho, bool)
        disk_back = np.where(front | (rho < rsh * 1.04), 0.0, disk)
        disk_front = np.where(front, disk, 0.0)
        lens = np.zeros_like(rho)
        if not self.face_on:  # the far side, bent up over the shadow (and faintly under it)
            lr = np.clip((rho - rsh * 1.15) / 0.5, 0, 1)
            lens = (np.exp(-((rho - rsh * 1.42) / 0.16) ** 2) * smoothstep(0.05, -0.35, Y)
                    * (0.45 + 0.7 * polar_sample(mp, ang - t * 0.6, lr)) * 0.95)
            lens += np.exp(-((rho - rsh * 1.16) / 0.06) ** 2) * smoothstep(-0.05, 0.3, Y) * 0.5
        ring = np.exp(-((rho - rsh * 1.03) / 0.018) ** 2) * 1.1
        shadow = rho < rsh
        light = np.maximum(np.where(shadow, 0.0, np.clip(disk_back + lens + ring, 0, 1.3)), disk_front)
        col = ramp(self.table, np.clip(light / 1.2, 0, 1))
        a = np.clip(light * 1.6, 0, 1)
        dark = shadow & (disk_front < 0.02)
        col = np.where(dark[..., None], np.zeros(3, np.float32), col)
        a = np.where(dark, 1.0, a)
        return to_qimage(np.concatenate([np.clip(col, 0, 1), a[..., None]], -1))


def ring_profile(r):
    """Saturn's rings, drawn closer to the planet than they are (it gets more of the orb)."""
    c = smoothstep(1.14, 1.18, r) * (1 - smoothstep(1.30, 1.32, r)) * 0.35
    b = smoothstep(1.32, 1.35, r) * (1 - smoothstep(1.57, 1.59, r)) * (0.85 + 0.15 * np.sin(r * 70))
    a = smoothstep(1.63, 1.65, r) * (1 - smoothstep(1.79, 1.81, r)) * (0.65 + 0.1 * np.sin(r * 100))
    return np.clip(c + b + a, 0, 1)


class Saturn(World):
    glow = "#E2C48A"
    glow_alpha = 0.30
    reach = 1.5
    body = 0.78  # the planet, in orb radii; the rings reach 1.85 planet radii
    RINGS = 1.85

    def __init__(self, light, opening=0.40, tilt=-0.32):
        self.light, self.opening, self.tilt = light, opening, tilt
        self.extent = self.body * self.RINGS
        self._still = None

    def _geometry(self):
        """Everything that doesn't move: the rings' shape and shading, the planet's light and coordinates."""
        ext = self.RINGS
        n = int(PX * self.body * ext)
        X, Y, rho, ang = grid(n, ext)
        ct, st = math.cos(self.tilt), math.sin(self.tilt)
        xr, yr = X * ct + Y * st, -X * st + Y * ct
        v = yr / self.opening
        rr = np.sqrt(xr * xr + v * v)
        L = np.array(self.light, np.float32)
        L /= np.linalg.norm(L)
        z = np.sqrt(np.clip(1 - rho * rho, 0, 1))
        lit = np.clip(X * L[0] + (-Y) * L[1] + z * L[2], 0, 1)
        light = (0.04 + 0.96 * smoothstep(0.0, 0.3, lit) * (0.6 + 0.4 * lit)) * (0.75 + 0.25 * z)
        ring_rgb = np.array([0.93, 0.85, 0.68], np.float32) * (0.35 + 0.65 * max(0.15, float(abs(L[0]) * 0.6 + max(0.0, L[2]) * 0.8)))
        shade = np.ones_like(rho)
        sdx, sdy = float(L[0]), -float(L[1])  # the sun's direction on the screen
        norm = math.hypot(sdx, sdy)
        if norm > 0.05:  # the planet's shadow on the rings, away from the sun
            sdx, sdy = sdx / norm, sdy / norm
            strength = 0.7 * float(np.clip(1 - L[2], 0, 1))
            shade = np.where((np.abs(X * sdy - Y * sdx) < 1.0) & (X * sdx + Y * sdy < 0) & (rho > 0.98), 1 - strength, 1.0)
        planet = rho < 1.02
        return dict(rr=rr, ring=ring_profile(rr) * 0.95, front=v > 0, lon=np.arctan2(xr, z)[planet],
                    lat=np.arcsin(np.clip(-yr, -1, 1))[planet], planet=planet, light=light[planet, None],
                    pa=np.clip((1.0 - rho) * n / (2 * ext) + 0.5, 0, 1), ring_rgb=ring_rgb * shade[..., None])

    def image(self, t):
        mp = get("saturn")
        if mp is None:
            return None
        if self._still is None:
            self._still = self._geometry()
        g = self._still
        ring = g["ring"] * (0.92 + 0.08 * np.sin(g["rr"] * 40 - t * 0.6))
        pc = np.zeros(g["rr"].shape + (3,), np.float32)
        pc[g["planet"]] = sample(mp, g["lon"] + t * 0.1, g["lat"]) * g["light"]
        back, front = ring * ~g["front"], ring * g["front"]
        pa = g["pa"]
        # painted back to front, premultiplied: the far rings, the planet, the near rings
        cpre = g["ring_rgb"] * back[..., None]
        cpre = pc * pa[..., None] + cpre * (1 - pa)[..., None]
        a = pa + back * (1 - pa)
        cpre = g["ring_rgb"] * front[..., None] + cpre * (1 - front)[..., None]
        a = front + a * (1 - front)
        return to_qimage(np.concatenate([np.clip(cpre / np.maximum(a, 1e-4)[..., None], 0, 1), a[..., None]], -1))


class Jupiter(World):
    glow = "#D9A46B"
    glow_alpha = 0.30
    reach = 1.5

    def __init__(self, turb=1.0, light=(0.35, 0.25, 1.0)):
        self.turb, self.light = turb, light

    def image(self, t):
        mp = get(f"jupiter-{self.turb}")
        if mp is None:
            return None
        dc = disc(PX)
        lon, lat = dc.lonlat(t * 0.16, 0.05)
        col = sample(mp, lon, lat)
        lit = lambert(dc, self.light)
        col = col * (0.06 + 0.94 * smoothstep(0.0, 0.35, lit) * (0.55 + 0.45 * lit))[..., None] * (0.7 + 0.3 * dc.nz)[..., None]
        return to_qimage(np.concatenate([np.clip(col, 0, 1), dc.alpha[..., None]], -1))


class Earth(World):
    glow = "#5FA8FF"
    reach = 1.45

    def __init__(self, light=(0.45, 0.3, 1.0), lights=False, sunrise=False):
        self.light, self.lights, self.sunrise = light, lights, sunrise
        self.glow_alpha = 0.18 if lights else 0.30

    def image(self, t):
        mp = get("earth")
        if mp is None:
            return None
        dc = disc(PX)
        lon, lat = dc.lonlat(t * 0.12, 0.35)
        s = sample(mp[..., :5], lon, lat)
        col, lights = s[..., :3], s[..., 4]
        L = np.array(self.light, np.float32)
        L /= np.linalg.norm(L)
        raw = dc.nx * L[0] + dc.ny * L[1] + dc.nz * L[2]
        lit = np.clip(raw, 0, 1)
        day = smoothstep(-0.02, 0.22, lit)
        col = col * ((0.08 if self.lights else 0.04) + 0.96 * day * (0.55 + 0.45 * lit))[..., None]
        c = sample(mp[..., 5], lon + t * 0.03, lat)
        col = col * (1 - c[..., None]) + (0.05 + 0.95 * day)[..., None] * c[..., None]
        if self.lights:
            col = col + np.array([1.0, 0.78, 0.38], np.float32) * (lights * (1 - smoothstep(0.0, 0.15, lit)) * 1.3)[..., None]
        atm = (1 - dc.nz) ** 2.5
        col = col + np.array([0.35, 0.6, 1.0], np.float32) * (atm * (0.15 + 0.85 * day) * 0.75)[..., None]
        if self.sunrise:  # the terminator, warm
            band = np.exp(-((raw - 0.03) / 0.13) ** 2)
            col = col + np.array([1.0, 0.45, 0.15], np.float32) * (band * (0.12 + 0.88 * atm))[..., None] * 0.55
        return to_qimage(np.concatenate([np.clip(col, 0, 1), dc.alpha[..., None]], -1))


SUNSET = [(0, "#3A0D06"), (0.35, "#7E1E0C"), (0.65, "#C24A16"), (0.88, "#E07A2C"), (1, "#F2A055")]
GIANT = [(0, "#2A0504"), (0.4, "#6E140C"), (0.75, "#B8361C"), (1, "#E98A55")]
DUSK = [(0, "#24060A"), (0.35, "#5E1210"), (0.65, "#A8301A"), (0.88, "#D2602C"), (1, "#E8915A")]
CORONA = [(0, "#000000"), (0.3, "#3B2C1A"), (0.6, "#C9A877"), (0.85, "#F7E8C8"), (1, "#FFFFFF")]
RED_CORONA = [(0, "#000000"), (0.35, "#3A0A04"), (0.65, "#B23A10"), (0.9, "#F2873A"), (1, "#FFD2A0")]
CRESCENT = (-0.9, 0.12, -0.6)

# Bastien's choice of 20/12/2026: every variant he kept (an orb's second roll lands on one of them, all as likely)
VARIANTS: dict[str, World] = {
    "sun/sunset": Sun(SUNSET, 2.6, "sunset", "#C8501A", 0.50),
    "sun/red-giant": Sun(GIANT, 2.2, "giant", "#A82A1C", 0.55),
    "sun/dusk": Sun(DUSK, 2.6, "sunset", "#A8301A", 0.50),
    "sun/red-sunset": Sun(GIANT, 2.6, "sunset", "#A82A1C", 0.50),
    "moon/crescent": Moon((0.95, 0.95, 0.97), CRESCENT, 0.10, glow_alpha=0.16),
    "moon/blood-moon": Moon((0.80, 0.30, 0.18), (0.62, 0.18, 0.76), 0.05, "#B3361E", 0.35),
    "moon/blood-crescent": Moon((0.85, 0.32, 0.20), CRESCENT, 0.08, "#B3361E", 0.22),
    "moon/half-moon": Moon((0.93, 0.93, 0.96), (1.0, 0.1, 0.05), 0.06, glow_alpha=0.20),
    "eclipse/total": Eclipse(CORONA, "total", "#F3D9A4"),
    "eclipse/diamond-ring": Eclipse(CORONA, "diamond", "#F3D9A4"),
    "eclipse/red-corona": Eclipse(RED_CORONA, "red", "#C2481A"),
    "black-hole/accretion-disk": BlackHole(face_on=False),
    "black-hole/from-above": BlackHole(face_on=True),
    "saturn/night-side": Saturn((0.9, 0.25, -0.35)),
    "saturn/half-lit": Saturn((1.0, 0.2, 0.05)),
    "saturn/day-side": Saturn((0.3, 0.3, 1.0)),
    "jupiter/storms": Jupiter(turb=2.4),
    "jupiter/crescent": Jupiter(light=(0.95, 0.2, -0.25)),
    "jupiter/stormy-crescent": Jupiter(turb=2.4, light=(0.95, 0.2, -0.25)),
    "jupiter/half-lit-storms": Jupiter(turb=2.4, light=(1.0, 0.15, 0.05)),
    "earth/blue-marble": Earth(),
    "earth/night-lights": Earth((-0.9, 0.1, 0.1), lights=True),
    "earth/sunrise": Earth((0.75, 0.25, 0.1), sunrise=True),
    "earth/twilight": Earth((0.95, 0.15, -0.1), lights=True, sunrise=True),
}
NAMES = list(VARIANTS)

GREY_MOON = ("#4A4E55", "#7C8088", "#C9CDD4", "#F1F2F4")
BLOOD_MOON = ("#4A120A", "#B3361E", "#E08A70", "#F8DDD4")
CORONA_GOLD = ("#3B2C1A", "#B8955E", "#F3D9A4", "#FCF5E6")
FIRE_ACCENT = ("#5A1606", "#E2701F", "#FFD29A", "#FFF4E4")
JUPITER_ACCENT = ("#6B4A30", "#B98A5E", "#E6CFAE", "#F8EFE3")
EARTH_ACCENT = ("#0E3E7A", "#2A79B8", "#8CC4F0", "#E8F4FD")
ACCENTS = {  # each world's colours, from its own (the phone's Space.java has none: the laptop sends them)
    "sun/sunset": ("#7E1E0C", "#C8501A", "#F2A055", "#FDE6CF"),
    "sun/red-giant": ("#6E140C", "#B8361C", "#E98A55", "#FBDCCB"),
    "sun/dusk": ("#5E1210", "#A8301A", "#E8915A", "#F9DECF"),
    "sun/red-sunset": ("#6E140C", "#A82A1C", "#E98A55", "#FBDCCB"),
    "moon/crescent": GREY_MOON,
    "moon/blood-moon": BLOOD_MOON,
    "moon/blood-crescent": BLOOD_MOON,
    "moon/half-moon": GREY_MOON,
    "eclipse/total": CORONA_GOLD,
    "eclipse/diamond-ring": CORONA_GOLD,
    "eclipse/red-corona": ("#3A0A04", "#B23A10", "#F2873A", "#FDE2CC"),
    "black-hole/accretion-disk": FIRE_ACCENT,
    "black-hole/from-above": FIRE_ACCENT,
    "saturn/night-side": ("#6B5530", "#C9A86A", "#E6CF9C", "#F9F1DF"),
    "saturn/half-lit": ("#6B5530", "#C9A86A", "#E6CF9C", "#F9F1DF"),
    "saturn/day-side": ("#6B5530", "#C9A86A", "#E6CF9C", "#F9F1DF"),
    "jupiter/storms": JUPITER_ACCENT,
    "jupiter/crescent": JUPITER_ACCENT,
    "jupiter/stormy-crescent": JUPITER_ACCENT,
    "jupiter/half-lit-storms": JUPITER_ACCENT,
    "earth/blue-marble": EARTH_ACCENT,
    "earth/night-lights": EARTH_ACCENT,
    "earth/sunrise": EARTH_ACCENT,
    "earth/twilight": EARTH_ACCENT,
}
for _name, _world in VARIANTS.items():
    _world.accent = ACCENTS[_name]


def world(theme: str) -> World | None:
    """The world of a theme string "space:<design>/<variant>" (None for any other theme)."""
    if not theme.startswith("space:"):
        return None
    return VARIANTS.get(theme[6:])
