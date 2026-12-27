"""Palettes and motion constants for the orbs: see docs/look.md."""

from __future__ import annotations

import numpy as np
from PySide6.QtGui import QColor, QImage

# name: (deep, mid, light, cloud)
CLASSIC: dict[str, tuple[str, str, str, str]] = {
    "blue": ("#0D7DFF", "#47B8FF", "#BDEDFF", "#FAFCFA"),
    "teal": ("#0DA88A", "#40D9B2", "#BDF7E6", "#F7FFFA"),
    "orange": ("#F07529", "#FFB057", "#FFE6BD", "#FFFCF5"),
    "indigo": ("#5C54F0", "#948CFF", "#D6D6FF", "#FAFAFF"),
    "pink": ("#E6457A", "#FF85AD", "#FFD1E3", "#FFFAFC"),
    "cyan": ("#0A94C7", "#38CFEB", "#B8F5FC", "#F7FFFF"),
    "gold": ("#DBA305", "#FFD438", "#FFF2AD", "#FFFCED"),
    "lime": ("#61AD0F", "#99DE42", "#DEFAAD", "#FAFFF0"),
    "purple": ("#9E38D6", "#CC7AFF", "#EDD1FF", "#FCF7FF"),
    "emerald": ("#1A9E38", "#4CD166", "#C2F5C7", "#F5FFF5"),
    "magenta": ("#CC29B2", "#F06BDD", "#FCCCF5", "#FFF7FC"),
    "red": ("#D6241F", "#FA6152", "#FFC7BD", "#FFF7F5"),
}
# Executive: twelve muted, darker tones (the palette menu), matched one to one
# with the classic ones (blue: midnight navy), so switching keeps orbs distinct.
EXECUTIVE: dict[str, tuple[str, str, str, str]] = {
    "midnight-navy": ("#0E1A33", "#22365F", "#5D78A8", "#CBD7EC"),
    "deep-teal": ("#0B2A2A", "#1B4B4A", "#5A8D8A", "#CFE4E1"),
    "bronze": ("#3B2710", "#6B4A22", "#A98252", "#EADCC3"),
    "dusk": ("#1D1A3A", "#38336B", "#7570A9", "#D8D5EC"),
    "mulberry": ("#38102A", "#5E2145", "#9A5B7E", "#EBD0DE"),
    "slate-blue": ("#1C2836", "#394B61", "#7B8FA7", "#D6DFE9"),
    "cognac": ("#3A1F0D", "#6A3B1C", "#A8724A", "#EED9C5"),
    "olive": ("#2A2C12", "#4B4E25", "#8B8D5D", "#E1E1CA"),
    "aubergine": ("#29112F", "#492352", "#83608B", "#E0D0E4"),
    "forest-green": ("#0E2A1B", "#1F4A33", "#5E8B6D", "#CFE1D3"),
    "charcoal": ("#1D1F22", "#3A3D42", "#7A7F88", "#DADDE1"),
    "oxblood": ("#3A0D12", "#5E1A22", "#9B4B53", "#E9CBCE"),
}
PALETTES: dict[str, tuple[str, str, str, str]] = {**CLASSIC, **EXECUTIVE}
PALETTE_SETS: dict[str, list[str]] = {"classic": list(CLASSIC), "executive": list(EXECUTIVE)}
COLORS: list[str] = list(CLASSIC)
PACKS = ("clouds", "spiral", "space")
THEMES = (*PACKS, "random")  # random: per orb, a pack (all as likely), then within space a world (space.VARIANTS)
CORAL_STOPS = ("#EB3D6B", "#FF758F", "#FFCCD6", "#FFF7FA")
CORAL_GLOW = QColor("#FF708A")
CORAL_SHADOW = QColor("#E03861")
LISTEN_MIX = 0.78  # while listening, each stop moves this far toward coral
SIZES = (56, 72, 92, 116)
DEFAULT_SIZE = 72

# per state: spiral spin, cloud drift, warp, wobble, swell (base, amp, freq), breath (base, amp, freq),
# glow alpha (base, amp of p), glow radius (x R)
STATES: dict[str, dict[str, float]] = {
    "idle": dict(spin=0.3, drift=0.24, warp=1.25, wobble=0.048, sw0=0.70, sw1=0.30, swf=0.85,
                 br0=1.0, br1=0.028, brf=0.70, ga0=0.30, ga1=0.12, gr=1.46),
    "working": dict(spin=0.75, drift=0.30, warp=1.32, wobble=0.052, sw0=0.72, sw1=0.28, swf=1.05,
                    br0=1.0, br1=0.030, brf=0.85, ga0=0.34, ga1=0.14, gr=1.48),
    "ready": dict(spin=0.45, drift=0.26, warp=1.28, wobble=0.050, sw0=0.72, sw1=0.28, swf=0.95,
                  br0=1.0, br1=0.028, brf=0.80, ga0=0.28, ga1=0.10, gr=1.44),
    "playing": dict(spin=1.05, drift=0.38, warp=1.42, wobble=0.068, sw0=0.76, sw1=0.24, swf=1.45,
                    br0=1.0, br1=0.042, brf=1.30, ga0=0.48, ga1=0.20, gr=1.60),
    "listening": dict(spin=1.15, drift=0.34, warp=1.38, wobble=0.060, sw0=0.74, sw1=0.26, swf=1.80,
                      br0=1.06, br1=0.040, brf=1.70, ga0=0.56, ga1=0.22, gr=1.66),
}
STATES["transcribing"] = STATES["working"]


def palette(name: str) -> list[QColor]:
    return [QColor(c) for c in PALETTES.get(name, PALETTES["blue"])]


def colors(palette_set: str) -> list[str]:
    return PALETTE_SETS.get(palette_set, PALETTE_SETS["classic"])


def counterpart(name: str, palette_set: str) -> str:
    """The colour at the same place in another set: blue <-> midnight navy, ..."""
    target = colors(palette_set)
    if name in target:
        return name
    for names in PALETTE_SETS.values():
        if name in names:
            return target[names.index(name) % len(target)]
    return target[0]


def mix(a: QColor, b: QColor, t: float) -> QColor:
    """a blended towards b by t (0 = a, 1 = b)."""
    return QColor.fromRgbF(
        a.redF() + (b.redF() - a.redF()) * t,
        a.greenF() + (b.greenF() - a.greenF()) * t,
        a.blueF() + (b.blueF() - a.blueF()) * t,
        1.0,
    )


def grey(c: QColor) -> QColor:
    """The colour's own lightness, as a grey (Rec. 709 weights)."""
    v = 0.2126 * c.redF() + 0.7152 * c.greenF() + 0.0722 * c.blueF()
    return QColor.fromRgbF(v, v, v, 1.0)


def desaturate(c: QColor, t: float) -> QColor:
    """c drained of its colour by t (0 = as it is, 1 = grey)."""
    return mix(c, grey(c), t) if t > 0 else c


def greyed(image: QImage, t: float) -> QImage:
    """An image drained of its colour by t, its transparency kept: a world while its agent works.
    Premultiplied pixels stay premultiplied, since a grey of them is the grey of the colour times its alpha."""
    img = image.convertToFormat(QImage.Format.Format_ARGB32_Premultiplied)
    w, h, line = img.width(), img.height(), img.bytesPerLine()
    px = np.frombuffer(img.constBits(), np.uint8, count=h * line).reshape(h, line)[:, : w * 4]
    px = px.reshape(h, w, 4).astype(np.float32)  # B, G, R, A in memory
    v = 0.0722 * px[..., 0] + 0.7152 * px[..., 1] + 0.2126 * px[..., 2]
    px[..., :3] += (v[..., None] - px[..., :3]) * min(1.0, max(0.0, t))
    out = np.clip(px + 0.5, 0, 255).astype(np.uint8)
    return QImage(out.tobytes(), w, h, w * 4, QImage.Format.Format_ARGB32_Premultiplied).copy()


def window_side(diameter: float) -> int:
    """diameter + 2 x max(28, 0.48 x diameter): 112, 142 and 182 pt."""
    return int(round(diameter + 2 * max(28.0, 0.48 * diameter)))
