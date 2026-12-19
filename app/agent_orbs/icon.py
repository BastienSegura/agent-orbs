"""The app icon: one blue orb drawn as the orbs are (glow, droplet, clouds) on a night backdrop.

The orb web page uses it as its home-screen icon. The Android app's icon is made from it:

    python -m agent_orbs.icon ../android/app/src/main/res

writes the orb alone (the launcher adds the backdrop and the shape) as
drawable-nodpi/ic_launcher_foreground.png; drawable/ic_launcher_background.xml
holds the same backdrop as BACKDROP.
"""

from __future__ import annotations

import math
import sys
from pathlib import Path

from PySide6.QtCore import QBuffer, QByteArray, QIODevice, QPointF, QRectF, Qt
from PySide6.QtGui import QColor, QImage, QPainter, QRadialGradient

from . import look
from .clouds import Sky
from .orb import BLACK, droplet

PALETTE = "blue"
SEED = 1.17  # a white cloud cap at the top, which reads as an orb even when small
CLOUD_T = 3.0
BACKDROP = ("#1B2130", "#0B0D12")  # centre (a little above the middle), edge
ANDROID_SIZE = 432  # 108 dp at 4x
ANDROID_RADIUS = 100 / 432  # the orb within the 108 dp layer (the launcher shows the middle 72 dp)
_ANGLES = [2 * math.pi * i / 160 for i in range(160)]


def _alpha(colour: QColor, a: float) -> QColor:
    colour = QColor(colour)
    colour.setAlphaF(max(0.0, min(1.0, a)))
    return colour


def backdrop(painter: QPainter, size: int) -> None:
    g = QRadialGradient(QPointF(size * 0.5, size * 0.42), size * 0.72)
    g.setColorAt(0.0, QColor(BACKDROP[0]))
    g.setColorAt(1.0, QColor(BACKDROP[1]))
    painter.fillRect(0, 0, size, size, g)


def draw_orb(painter: QPainter, cx: float, cy: float, R: float) -> None:
    """The orb at rest, as the laptop draws it (see Orb.paintEvent), with finer clouds."""
    deep, mid, light, cloud = look.palette(PALETTE)
    painter.save()
    painter.translate(cx, cy)
    painter.setPen(Qt.PenStyle.NoPen)
    glow_r, glow_alpha = 1.38 * R, 0.45
    start = min(0.95, 0.62 * R / glow_r)
    g = QRadialGradient(QPointF(0, 0), glow_r)
    for loc, k in ((0.0, 1.0), (0.46, 1.0), (0.78, 0.26), (1.0, 0.0)):
        g.setColorAt(start + loc * (1 - start), _alpha(mid, glow_alpha * k))
    g.setColorAt(0.0, _alpha(mid, glow_alpha))
    painter.setBrush(g)
    painter.drawEllipse(QPointF(0, 0), glow_r, glow_r)
    k = R / 36  # the laptop's shadow is in points, for an orb 72 points wide
    shade = look.mix(deep, BLACK, 0.65)
    sh = QRadialGradient(QPointF(0, 2.5 * k), R + 9 * k)
    inner = max(0.0, (R - 4.5 * k) / (R + 9 * k))
    sh.setColorAt(0.0, _alpha(shade, 0.24))
    sh.setColorAt(inner, _alpha(shade, 0.24))
    sh.setColorAt(1.0, _alpha(shade, 0.0))
    painter.setBrush(sh)
    painter.drawEllipse(QPointF(0, 2.5 * k), R + 9 * k, R + 9 * k)
    path = droplet(R, 0.040, 1.3, SEED, _ANGLES)
    painter.setBrush(mid)
    painter.drawPath(path)
    grid = max(72, min(288, int(R * 2.2)))
    sky = Sky(SEED, False, grid).render(CLOUD_T, 1.25, [deep, mid, light, cloud]).copy()
    painter.setClipPath(path)
    side = R * 1.08
    painter.drawImage(QRectF(-side, -side, 2 * side, 2 * side), sky)
    painter.restore()


def image(size: int, radius: float, with_backdrop: bool = True) -> QImage:
    """The icon, size pixels square, the orb's radius a share of the size."""
    picture = QImage(size, size, QImage.Format.Format_ARGB32_Premultiplied)
    picture.fill(Qt.GlobalColor.transparent)
    painter = QPainter(picture)
    painter.setRenderHint(QPainter.RenderHint.Antialiasing)
    painter.setRenderHint(QPainter.RenderHint.SmoothPixmapTransform)
    if with_backdrop:
        backdrop(painter, size)
    draw_orb(painter, size / 2, size / 2, radius * size)
    painter.end()
    return picture


def png(size: int) -> bytes:
    """The orb web page's home-screen icon: square, backdrop included."""
    data = QByteArray()
    buffer = QBuffer(data)
    buffer.open(QIODevice.OpenModeFlag.WriteOnly)
    image(size, 0.29).save(buffer, "PNG")
    return bytes(data.data())


def main(argv: list[str]) -> int:
    from PySide6.QtGui import QGuiApplication

    _app = QGuiApplication.instance() or QGuiApplication(["agent-orbs-icon"])
    res = Path(argv[0] if argv else "../android/app/src/main/res")
    out = res / "drawable-nodpi" / "ic_launcher_foreground.png"
    out.parent.mkdir(parents=True, exist_ok=True)
    image(ANDROID_SIZE, ANDROID_RADIUS, with_backdrop=False).save(str(out), "PNG")
    print(f"wrote {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
