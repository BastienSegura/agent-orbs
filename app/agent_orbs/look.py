"""Palettes and motion constants for the orbs: see docs/look.md."""

from __future__ import annotations

from PySide6.QtGui import QColor

# name: (deep, mid, light, cloud)
PALETTES: dict[str, tuple[str, str, str, str]] = {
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
COLORS: list[str] = list(PALETTES)
CORAL_STOPS = ("#EB3D6B", "#FF758F", "#FFCCD6", "#FFF7FA")
CORAL_GLOW = QColor("#FF708A")
CORAL_SHADOW = QColor("#E03861")
LISTEN_MIX = 0.78  # while listening, each stop moves this far toward coral
SIZES = (56, 72, 92, 116)
DEFAULT_SIZE = 72

# per state: cloud drift, warp, wobble, swell (base, amp, freq), breath (base, amp, freq),
# glow alpha (base, amp of p), glow radius (x R)
STATES: dict[str, dict[str, float]] = {
    "idle": dict(drift=0.24, warp=1.25, wobble=0.048, sw0=0.70, sw1=0.30, swf=0.85,
                 br0=1.0, br1=0.028, brf=0.70, ga0=0.30, ga1=0.12, gr=1.46),
    "working": dict(drift=0.30, warp=1.32, wobble=0.052, sw0=0.72, sw1=0.28, swf=1.05,
                    br0=1.0, br1=0.030, brf=0.85, ga0=0.34, ga1=0.14, gr=1.48),
    "ready": dict(drift=0.26, warp=1.28, wobble=0.050, sw0=0.72, sw1=0.28, swf=0.95,
                  br0=1.0, br1=0.028, brf=0.80, ga0=0.28, ga1=0.10, gr=1.44),
    "playing": dict(drift=0.38, warp=1.42, wobble=0.068, sw0=0.76, sw1=0.24, swf=1.45,
                    br0=1.0, br1=0.042, brf=1.30, ga0=0.48, ga1=0.20, gr=1.60),
    "listening": dict(drift=0.34, warp=1.38, wobble=0.060, sw0=0.74, sw1=0.26, swf=1.80,
                      br0=1.06, br1=0.040, brf=1.70, ga0=0.56, ga1=0.22, gr=1.66),
}
STATES["transcribing"] = STATES["working"]


def palette(name: str) -> list[QColor]:
    return [QColor(c) for c in PALETTES.get(name, PALETTES["blue"])]


def mix(a: QColor, b: QColor, t: float) -> QColor:
    """a blended towards b by t (0 = a, 1 = b)."""
    return QColor.fromRgbF(
        a.redF() + (b.redF() - a.redF()) * t,
        a.greenF() + (b.greenF() - a.greenF()) * t,
        a.blueF() + (b.blueF() - a.blueF()) * t,
        1.0,
    )


def window_side(diameter: float) -> int:
    """diameter + 2 x max(28, 0.48 x diameter): 112, 142 and 182 pt."""
    return int(round(diameter + 2 * max(28.0, 0.48 * diameter)))
