"""The controller menu: every orb in a column at the right edge of the screen,
to pick one with the Xbox button while a game runs.

Nearly transparent (a faint panel, white text with a soft shadow) so the game
stays visible. It never takes the mouse, the keyboard or focus; the Manager
decides what each press does and hands this window the rows to draw.
"""

from __future__ import annotations

import math
from typing import TYPE_CHECKING, NamedTuple

from PySide6.QtCore import QPointF, QRectF, Qt
from PySide6.QtGui import QColor, QFont, QFontMetricsF, QGuiApplication, QPainter, QPen, QRadialGradient
from PySide6.QtWidgets import QWidget

from . import native
from .orb import WINDOW_FLAGS, _ease, _font

if TYPE_CHECKING:
    from .app import Manager

STATE_TEXT = {
    "working": "working",
    "ready": "new answer",
    "playing": "playing",
    "listening": "listening",
    "transcribing": "sending",
}


class Row(NamedTuple):
    sid: str
    title: str
    mode: str
    stops: list  # the orb's palette, as QColor


class PadMenu(QWidget):
    FLASH_S = 2.0  # a flashed row (the orb I now talk to) stays this long
    WIDTH = 300.0
    ROW_H = 40.0
    PAD = 10.0
    MARGIN = 28.0  # from the screen's right edge

    def __init__(self, manager: "Manager") -> None:
        super().__init__(None, WINDOW_FLAGS | Qt.WindowType.WindowTransparentForInput)
        self.manager = manager
        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground)
        self.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating)
        self.setAttribute(Qt.WidgetAttribute.WA_MacAlwaysShowToolWindow)
        self.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents)
        self.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        self.f_title = _font(14, QFont.Weight.Medium)
        self.f_title_sel = _font(14, QFont.Weight.DemiBold)
        self.f_state = _font(11.5, QFont.Weight.Normal)
        self.rows: list[Row] = []
        self.selected = ""
        self.level = 0.0  # fade, 0..1
        self.target = 0.0
        self.sel_y = 0.0  # the highlight glides from row to row
        self.flash_left = 0.0  # > 0: a single row shown a moment, not a menu to drive
        self.setFixedSize(int(self.WIDTH), 10)

    @property
    def is_open(self) -> bool:
        """A menu the controller drives; a flash doesn't count."""
        return self.target > 0 and self.flash_left <= 0

    def showEvent(self, event) -> None:
        super().showEvent(event)
        native.setup_window(self, self.manager.private)
        native.set_click_through(self, True)

    def apply_private(self, private: bool) -> None:
        if self.isVisible():
            native.set_capture_excluded(self, private)

    # what to show ----------------------------------------------------------
    def open(self, rows: list[Row], selected: str) -> None:
        self.flash_left = 0.0
        self.set_rows(rows, selected, glide=False)
        self.target = 1.0
        if not self.isVisible():
            self.level = 0.0
            self.show()
        native.keep_on_top(self)

    def flash(self, rows: list[Row], selected: str, seconds: float = FLASH_S) -> None:
        """Show these rows a moment, then fade: which orb now hears me."""
        self.open(rows, selected)
        self.flash_left = seconds

    def close_soft(self) -> None:
        self.target = 0.0
        self.flash_left = 0.0

    def set_rows(self, rows: list[Row], selected: str, glide: bool = True) -> None:
        self.rows = rows
        self.selected = selected
        height = int(math.ceil(len(rows) * self.ROW_H + 2 * self.PAD))
        if self.height() != height:
            self.setFixedSize(int(self.WIDTH), max(10, height))
        if not glide:
            self.sel_y = self._row_top(self._index())
        self._place()

    def _index(self) -> int:
        for i, row in enumerate(self.rows):
            if row.sid == self.selected:
                return i
        return 0

    def _row_top(self, index: int) -> float:
        return self.PAD + index * self.ROW_H

    # animation -------------------------------------------------------------
    def tick(self, dt: float) -> None:
        if not self.isVisible():
            return
        if self.flash_left > 0:
            self.flash_left -= dt
            if self.flash_left <= 0:
                self.flash_left = 0.0
                self.target = 0.0
        self.level = _ease(self.level, self.target, 14, dt)
        if self.target == 0 and self.level < 0.02:
            self.level = 0.0
            self.hide()
            return
        self.sel_y = _ease(self.sel_y, self._row_top(self._index()), 18, dt)
        self.update()

    def _place(self) -> None:
        screen = QGuiApplication.primaryScreen()
        if screen is None:
            return
        geo = screen.geometry()
        left = geo.right() - self.MARGIN - self.width()
        top = geo.top() + (geo.height() - self.height()) / 2
        self.move(int(round(left)), int(round(top)))

    # drawing ---------------------------------------------------------------
    def paintEvent(self, _event) -> None:
        if not self.rows:
            return
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        p.setRenderHint(QPainter.RenderHint.TextAntialiasing)
        p.setOpacity(self.level)
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(QColor(10, 12, 20, int(255 * 0.36)))  # a faint panel, the game shows through
        p.drawRoundedRect(QRectF(0, 0, self.width(), self.height()), 16, 16)
        p.setBrush(QColor(255, 255, 255, int(255 * 0.13)))  # the selection, gliding
        p.drawRoundedRect(QRectF(5, self.sel_y + 2, self.width() - 10, self.ROW_H - 4), 11, 11)

        tm = QFontMetricsF(self.f_title)
        sm = QFontMetricsF(self.f_state)
        for i, row in enumerate(self.rows):
            top = self._row_top(i)
            chosen = row.sid == self.selected
            cy = top + self.ROW_H / 2
            cx = self.PAD + 16
            self._dot(p, QPointF(cx, cy), 10.5 if chosen else 8.0, row, chosen)
            x = cx + 20
            state = STATE_TEXT.get(row.mode, "")
            state_w = sm.horizontalAdvance(state) + 4 if state else 0
            title_w = self.width() - x - self.PAD - 6 - state_w
            title = tm.elidedText(row.title, Qt.TextElideMode.ElideRight, title_w)
            baseline = cy + tm.ascent() / 2 - tm.descent() / 2
            self._text(p, QPointF(x, baseline), title, self.f_title_sel if chosen else self.f_title,
                       QColor(255, 255, 255, 255 if chosen else 200))
            if state:
                # a new answer stands out in the orb's own light tint
                color = QColor(row.stops[2]) if row.mode == "ready" else QColor(255, 255, 255, 160)
                sx = self.width() - self.PAD - 4 - sm.horizontalAdvance(state)
                self._text(p, QPointF(sx, cy + sm.ascent() / 2 - sm.descent() / 2), state, self.f_state, color)
        p.end()

    def _dot(self, p: QPainter, center: QPointF, r: float, row: Row, chosen: bool) -> None:
        deep, mid, light, _white = (QColor(c) for c in row.stops[:4])
        glow = QRadialGradient(center, r * 1.9)
        g = QColor(mid)
        g.setAlphaF(0.55 if chosen else 0.35)
        glow.setColorAt(0.0, g)
        g.setAlphaF(0.0)
        glow.setColorAt(1.0, g)
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(glow)
        p.drawEllipse(center, r * 1.9, r * 1.9)
        body = QRadialGradient(QPointF(center.x() - r * 0.35, center.y() - r * 0.4), r * 1.4)
        body.setColorAt(0.0, light)
        body.setColorAt(0.45, mid)
        body.setColorAt(1.0, deep)
        p.setBrush(body)
        p.drawEllipse(center, r, r)
        if chosen:
            p.setBrush(Qt.BrushStyle.NoBrush)
            p.setPen(QPen(QColor(255, 255, 255, 220), 1.6))
            p.drawEllipse(center, r + 4, r + 4)
            p.setPen(Qt.PenStyle.NoPen)

    @staticmethod
    def _text(p: QPainter, at: QPointF, text: str, font: QFont, color: QColor) -> None:
        """White text with a soft dark shadow, readable over any game."""
        p.setFont(font)
        for dx, dy, alpha in ((0, 1.5, 0.55), (1, 1, 0.25), (-1, 1, 0.25), (0, 0, 0.2)):
            p.setPen(QColor(0, 0, 0, int(255 * alpha)))
            p.drawText(at + QPointF(dx, dy), text)
        p.setPen(color)
        p.drawText(at, text)
