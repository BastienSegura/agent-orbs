"""The reply box: a small panel above an orb to read its answer silently and
type a reply, without leaving the app you were in for long.

Double-click an orb (or "Type reply…" in its menu). The panel shows the
latest spoken answer as selectable text and a multi-line input: Enter sends,
Shift+Enter starts a new line, Escape closes. Closing gives the keyboard back
to the app you were in; what you typed stays as a draft for that orb.
Unlike every other orb window, this one takes the keyboard focus.
"""

from __future__ import annotations

from typing import TYPE_CHECKING

from PySide6.QtCore import QEvent, QObject, QPointF, QRectF, Qt, QTimer
from PySide6.QtGui import QColor, QFont, QGuiApplication, QPainter, QPen, QTextOption
from PySide6.QtWidgets import QLabel, QPlainTextEdit, QVBoxLayout, QWidget

from . import native
from .orb import _font

if TYPE_CHECKING:
    from .app import Manager
    from .orb import Orb

FLAGS = Qt.WindowType.FramelessWindowHint | Qt.WindowType.WindowStaysOnTopHint | Qt.WindowType.Tool


def _real_screen() -> bool:
    """Not under the tests' offscreen screen, where the desktop's own windows
    must be left alone."""
    return QGuiApplication.platformName() != "offscreen"


class ReplyBox(QWidget):
    SHADOW = 26  # room around the panel for its shadow
    WIDTH = 360.0
    PAD = 14
    RADIUS = 14.0
    SUMMARY_MAX = 150  # px; longer answers scroll
    INPUT_MIN, INPUT_MAX = 58, 150

    def __init__(self, manager: "Manager") -> None:
        super().__init__(None, FLAGS)
        self.manager = manager
        self.sid = ""
        self.previous = 0  # the window that had the keyboard before, to give it back
        self.orb: Orb | None = None
        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground)
        self.setWindowTitle("Reply")

        self.title = QLabel()
        self.title.setFont(_font(12.5, QFont.Weight.DemiBold))
        self.title.setStyleSheet("color: #1d1d1f; background: transparent;")
        self.status = QLabel()
        self.status.setFont(_font(11.5, QFont.Weight.Medium))
        self.status.setStyleSheet("color: #737885; background: transparent;")
        self.summary = QPlainTextEdit()
        self.summary.setReadOnly(True)
        self.summary.setTextInteractionFlags(
            Qt.TextInteractionFlag.TextSelectableByMouse | Qt.TextInteractionFlag.TextSelectableByKeyboard
        )
        self.summary.setFont(_font(12.5, QFont.Weight.Normal))
        self.summary.setFrameShape(QPlainTextEdit.Shape.NoFrame)
        self.summary.setFocusPolicy(Qt.FocusPolicy.ClickFocus)
        self.summary.setStyleSheet("QPlainTextEdit { color: #3a3a3c; background: transparent; }")
        self.summary.setWordWrapMode(QTextOption.WrapMode.WrapAtWordBoundaryOrAnywhere)
        self.summary.document().setDocumentMargin(0)  # in line with the title
        self.input = QPlainTextEdit()
        self.input.setFont(_font(13, QFont.Weight.Normal))
        self.input.setPlaceholderText("Reply…")
        self.input.setFrameShape(QPlainTextEdit.Shape.NoFrame)
        self.input.setStyleSheet(
            "QPlainTextEdit { color: #1d1d1f; background: #f1f1f4; border-radius: 9px; padding: 5px 7px; }"
        )
        self.input.installEventFilter(self)
        self.input.textChanged.connect(self._typed)
        self.hint = QLabel("Enter to send · Shift+Enter for a new line · Esc to close")
        self.hint.setFont(_font(10.5, QFont.Weight.Normal))
        self.hint.setStyleSheet("color: #8e8e93; background: transparent;")

        box = QVBoxLayout(self)
        m = self.SHADOW + self.PAD
        box.setContentsMargins(m, m - 3, m, m - 2)
        box.setSpacing(6)
        for widget in (self.title, self.status, self.summary, self.input, self.hint):
            box.addWidget(widget)
        self.setFixedWidth(int(self.WIDTH + 2 * self.SHADOW))

        self._draft_timer = QTimer(self)  # drafts are kept as you type, not on every key
        self._draft_timer.setSingleShot(True)
        self._draft_timer.setInterval(600)
        self._draft_timer.timeout.connect(self._keep_draft)
        self._closing = False

    # opening and closing -----------------------------------------------------
    def open_for(self, orb: "Orb", title: str, status: str, summary: str, draft: str) -> None:
        if self.isVisible() and self.sid and self.sid != orb.sid:
            self.close_box(restore=False)
        self.orb = orb
        self.sid = orb.sid
        self.title.setText(title)
        self.status.setText(status)
        self.status.setVisible(bool(status))
        self.summary.setPlainText(summary or "No answer yet.")
        self.summary.setVisible(True)
        self.input.blockSignals(True)
        self.input.setPlainText(draft)
        self.input.blockSignals(False)
        self._fit()
        if not self.isVisible() and _real_screen():
            self.previous = native.foreground_window()
        self._closing = False
        self.show()
        self.raise_()
        self.activateWindow()
        if _real_screen():
            native.activate(self)
        self.input.setFocus()
        cursor = self.input.textCursor()
        cursor.movePosition(cursor.MoveOperation.End)
        self.input.setTextCursor(cursor)

    def close_box(self, restore: bool = True) -> None:
        """Hide, keep the draft, and give the keyboard back to the app I was in."""
        if not self.isVisible() or self._closing:
            return
        self._closing = True
        self._keep_draft()
        self.hide()
        if restore and _real_screen():
            native.restore_foreground(self.previous)
        self.previous = 0
        self._closing = False

    def showEvent(self, event) -> None:
        super().showEvent(event)
        native.keep_on_top(self)
        native.set_capture_excluded(self, self.manager.private)

    def apply_private(self, private: bool) -> None:
        if self.isVisible():
            native.set_capture_excluded(self, private)

    def changeEvent(self, event) -> None:
        super().changeEvent(event)
        # a click in another app: that app keeps the keyboard, the box goes away
        if event.type() == QEvent.Type.ActivationChange and self.isVisible() and not self.isActiveWindow():
            QTimer.singleShot(0, self._left)

    def _left(self) -> None:
        if self.isVisible() and not self.isActiveWindow() and _real_screen():
            self.close_box(restore=False)

    # typing -----------------------------------------------------------------
    def eventFilter(self, watched: QObject, event: QEvent) -> bool:
        if watched is self.input and event.type() == QEvent.Type.KeyPress:
            key = event.key()
            if key in (Qt.Key.Key_Return, Qt.Key.Key_Enter):
                if event.modifiers() & Qt.KeyboardModifier.ShiftModifier:
                    return False  # a new line
                self.send()
                return True
            if key == Qt.Key.Key_Escape:
                self.close_box()
                return True
        return super().eventFilter(watched, event)

    def keyPressEvent(self, event) -> None:
        if event.key() == Qt.Key.Key_Escape:
            self.close_box()
            return
        super().keyPressEvent(event)

    def send(self) -> None:
        text = self.input.toPlainText().strip()
        if not text:
            return
        sid = self.sid
        self.input.blockSignals(True)
        self.input.clear()
        self.input.blockSignals(False)
        self.manager.reply_draft(sid, "")
        self.close_box()
        self.manager.reply_send(sid, text)

    def _typed(self) -> None:
        self._fit()
        self._draft_timer.start()

    def _keep_draft(self) -> None:
        self._draft_timer.stop()
        if self.sid:
            self.manager.reply_draft(self.sid, self.input.toPlainText())

    # layout -----------------------------------------------------------------
    def _fit(self) -> None:
        width = int(self.WIDTH - 2 * self.PAD) - 22  # less the text's own margins
        for edit, low, high in ((self.summary, 24, self.SUMMARY_MAX), (self.input, self.INPUT_MIN, self.INPUT_MAX)):
            text = edit.toPlainText() or "M"
            flags = int(Qt.TextFlag.TextWordWrap) | int(Qt.TextFlag.TextWrapAnywhere)
            need = edit.fontMetrics().boundingRect(0, 0, width, 100_000, flags, text).height()
            edit.setFixedHeight(int(max(low, min(high, need + 16))))
        self.adjustSize()
        self._place()

    def _place(self) -> None:
        orb = self.orb
        if orb is None:
            return
        center = orb.center_global()
        r = orb.radius_now
        screen = QGuiApplication.screenAt(center.toPoint()) or QGuiApplication.primaryScreen()
        geo = screen.availableGeometry()
        box_h = self.height() - 2 * self.SHADOW
        top = center.y() - r - 14 - box_h
        if top < geo.top() + 12:
            top = center.y() + r + 14
        left = center.x() - self.WIDTH / 2
        left = max(geo.left() + 12, min(left, geo.right() - 12 - self.WIDTH))
        self.move(int(round(left - self.SHADOW)), int(round(top - self.SHADOW)))

    def paintEvent(self, _event) -> None:
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        box = QRectF(self.SHADOW, self.SHADOW, self.width() - 2 * self.SHADOW, self.height() - 2 * self.SHADOW)
        p.setPen(Qt.PenStyle.NoPen)
        for i in range(9, 0, -1):  # the card's soft shadow
            grow = i * 2.0
            p.setBrush(QColor(0, 0, 0, int(255 * 0.18 / 9 * (1 - i / 10))))
            p.drawRoundedRect(box.adjusted(-grow, -grow + 5, grow, grow + 5), self.RADIUS + grow, self.RADIUS + grow)
        p.setBrush(QColor.fromRgbF(0.99, 0.99, 0.99, 0.98))
        p.setPen(QPen(QColor(0, 0, 0, int(255 * 0.09)), 1.0))
        p.drawRoundedRect(box.adjusted(0.5, 0.5, -0.5, -0.5), self.RADIUS, self.RADIUS)
        if self.summary.isVisible():  # a hairline between the answer and the input
            y = self.input.geometry().top() - 4
            p.setPen(QPen(QColor(0, 0, 0, int(255 * 0.07)), 1.0))
            p.drawLine(QPointF(box.left() + self.PAD, y), QPointF(box.right() - self.PAD, y))
        p.end()
