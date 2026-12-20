"""The app icon: one blue orb drawn as the orbs are (glow, droplet, clouds).

The orb web page uses it, on a night backdrop, as its home-screen icon. The Android app's icon
is the orb filling the whole icon (whatever shape the launcher gives it):

    python -m agent_orbs.icon ../android/app/src/main/res

writes it as drawable-nodpi/ic_launcher_background.png (the foreground layer is empty).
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


def full_image(size: int) -> QImage:
    """The Android icon: the orb fills the whole icon, whatever shape the launcher cuts it to
    (circle, squircle): its sky edge to edge, shaded as a sphere around the middle, lit from the
    top left (the owner's wish, 20/12/2026: "my icon would be an orb")."""
    deep, mid, light, cloud = look.palette(PALETTE)
    picture = QImage(size, size, QImage.Format.Format_ARGB32_Premultiplied)
    picture.fill(mid)
    painter = QPainter(picture)
    painter.setRenderHint(QPainter.RenderHint.Antialiasing)
    painter.setRenderHint(QPainter.RenderHint.SmoothPixmapTransform)
    sky = Sky(SEED, False, 288).render(CLOUD_T, 1.25, [deep, mid, light, cloud]).copy()
    # the launcher shows the middle two thirds: the sky is sized so that part looks like the orb
    side = size * 0.86
    painter.drawImage(QRectF((size - side) / 2, (size - side) / 2 - size * 0.04, side, side), sky)
    painter.setPen(Qt.PenStyle.NoPen)
    c = size / 2
    vis = size / 3  # the visible radius (72 dp of 108)
    shade = look.mix(deep, BLACK, 0.55)
    edge = QRadialGradient(QPointF(c, c + vis * 0.08), vis * 1.42)
    edge.setColorAt(0.0, _alpha(shade, 0.0))
    edge.setColorAt(0.55, _alpha(shade, 0.0))
    edge.setColorAt(0.78, _alpha(shade, 0.32))
    edge.setColorAt(1.0, _alpha(shade, 0.62))
    painter.setBrush(edge)
    painter.drawRect(0, 0, size, size)
    shine = QRadialGradient(QPointF(c - vis * 0.38, c - vis * 0.42), vis * 0.75)
    shine.setColorAt(0.0, _alpha(QColor("#FFFFFF"), 0.22))
    shine.setColorAt(1.0, _alpha(QColor("#FFFFFF"), 0.0))
    painter.setBrush(shine)
    painter.drawRect(0, 0, size, size)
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
    out = res / "drawable-nodpi" / "ic_launcher_background.png"
    out.parent.mkdir(parents=True, exist_ok=True)
    full_image(ANDROID_SIZE).save(str(out), "PNG")  # the whole icon; the foreground layer is empty
    print(f"wrote {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
