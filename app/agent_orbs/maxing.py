"""Orb maxing: fill the screen with fake orbs, just for the picture.

No session, no voice, nothing saved: a separate process with its own orbs
in every colour, size and state. Click any orb to end it (it also ends by
itself after a few minutes). Drag them around for fun.

  uv run python -m agent_orbs.maxing [--size 64] [--minutes 5] [--max 220]
"""

from __future__ import annotations

import argparse
import math
import random
import sys
import time
import uuid

from PySide6.QtCore import QPointF, QTimer
from PySide6.QtGui import QGuiApplication
from PySide6.QtWidgets import QApplication

from . import look
from .orb import Orb

MODES = ["idle"] * 6 + ["working"] * 3 + ["ready"] * 2 + ["playing", "listening"]


class Stage:
    """Just enough of the manager for orbs that lead nowhere."""

    private = False
    menu_open = None
    dictation = None

    def __init__(self, app: QApplication) -> None:
        self.app = app

    def orb_clicked(self, orb: Orb) -> None:
        self.app.quit()

    def show_menu(self, orb: Orb, pos) -> None:
        self.app.quit()

    def orb_moved(self, orb: Orb) -> None:
        pass

    def begin_dictation(self, orb: Orb) -> None:
        orb.holding = False

    def dictation_dragged(self, orb: Orb, distance: float) -> None:
        pass

    def dictation_released(self, orb: Orb) -> None:
        pass

    def send_dictation(self) -> None:
        pass

    def cancel_dictation(self) -> None:
        pass


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--size", type=int, default=64, help="orb diameter in points")
    parser.add_argument("--minutes", type=float, default=5.0)
    parser.add_argument("--max", type=int, default=220, help="most orbs to show")
    args = parser.parse_args()

    app = QApplication(sys.argv)
    stage = Stage(app)
    geo = QGuiApplication.primaryScreen().geometry()
    step = args.size * 1.18
    row_h = step * math.sqrt(3) / 2  # honeycomb rows
    centres: list[QPointF] = []
    y = geo.top() + args.size * 0.62
    row = 0
    while y < geo.bottom() - args.size * 0.3:
        x = geo.left() + args.size * 0.62 + (step / 2 if row % 2 else 0)
        while x < geo.right() - args.size * 0.3:
            centres.append(QPointF(x, y))
            x += step
        y += row_h
        row += 1
    random.shuffle(centres)
    centres = centres[: args.max]

    orbs: list[Orb] = []
    stride = max(1, len(centres) // 25)  # keep the crowd moving: clouds every few frames
    for i, centre in enumerate(centres):
        size = random.choice([args.size] * 5 + [round(args.size * 0.82), round(args.size * 1.12)])
        orb = Orb(stage, uuid.uuid4().hex, random.choice(look.COLORS), size)
        orb.sky_stride = stride
        orb._sky_count = i  # spread the work across frames
        orb.mode = random.choice(MODES)
        orb.move_center(centre)
        orb.show()
        if orb.mode == "ready":
            orb.arrive()
        orbs.append(orb)

    last = [time.monotonic()]

    def tick() -> None:
        now = time.monotonic()
        dt = min(0.1, now - last[0])
        last[0] = now
        for orb in orbs:
            orb.tick(dt, now)

    timer = QTimer()
    timer.timeout.connect(tick)
    timer.start(22)
    QTimer.singleShot(int(args.minutes * 60_000), app.quit)
    print(f"{len(orbs)} orbs; click any of them to end", flush=True)
    return app.exec()


if __name__ == "__main__":
    sys.exit(main())
