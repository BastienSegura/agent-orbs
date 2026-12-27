"""The orb window and the hover card, drawn as outlined in docs/look.md."""

from __future__ import annotations

import math
import random
import time
from typing import TYPE_CHECKING

from PySide6.QtCore import QPoint, QPointF, QRectF, Qt, QTimer
from PySide6.QtGui import (
    QColor,
    QCursor,
    QFont,
    QFontDatabase,
    QFontMetricsF,
    QGuiApplication,
    QPainter,
    QPainterPath,
    QPen,
    QRadialGradient,
    QTextLayout,
)
from PySide6.QtWidgets import QWidget

from . import look, native, space
from .clouds import Sky, djb2_seed
from .spiral import Vortex

if TYPE_CHECKING:
    from .app import Manager

WINDOW_FLAGS = (
    Qt.WindowType.FramelessWindowHint
    | Qt.WindowType.WindowStaysOnTopHint
    | Qt.WindowType.Tool
    | Qt.WindowType.WindowDoesNotAcceptFocus
    | Qt.WindowType.NoDropShadowWindowHint
)

SEGMENTS = 80
_ANGLES = [2 * math.pi * i / SEGMENTS for i in range(SEGMENTS)]
BURST_S = 2.1
DROP_FLASH_S = 0.6
FLOURISH_S = 1.35
BLACK = QColor(0, 0, 0)


def droplet(radius: float, wob: float, phi: float, s: float, angles: list[float] = _ANGLES) -> QPainterPath:
    """The orb's outline: a circle that wobbles with its seed s and the time phi."""
    path = QPainterPath()
    for i, th in enumerate(angles):
        wave = (
            math.sin(2 * th + 0.42 * phi + s)
            + 0.60 * math.sin(3 * th - 0.30 * phi + 1.7 * s)
            + 0.28 * math.cos(4 * th + 0.22 * phi - 0.9 * s)
        )
        rr = radius * (1 + wob * 0.5 * wave)
        point = QPointF(rr * math.cos(th), -rr * math.sin(th))
        if i == 0:
            path.moveTo(point)
        else:
            path.lineTo(point)
    path.closeSubpath()
    return path


def _ease(current: float, target: float, rate: float, dt: float) -> float:
    return current + (target - current) * min(1.0, rate * dt)


def _with_alpha(c: QColor, alpha: float) -> QColor:
    c = QColor(c)
    c.setAlphaF(max(0.0, min(1.0, alpha)))
    return c


class Orb(QWidget):
    """One floating orb. `mode`: idle, working, ready, playing, listening, transcribing."""

    def __init__(self, manager: "Manager", sid: str, color_name: str, diameter: int) -> None:
        super().__init__(None, WINDOW_FLAGS)
        self.manager = manager
        self.sid = sid
        self.color_name = color_name
        self.stops = look.palette(color_name)
        self.old_stops: list[QColor] | None = None  # the colour being left
        self.colour_blend = 1.0
        self.diameter = float(diameter)
        self.draw_d = float(diameter)
        self.seed, h = djb2_seed(sid)
        self.rng = random.Random(h)
        self.broad = (h // 7) % 20 == 0  # one orb in 20 gets broad, softer clouds
        self.sky = Sky(self.seed, self.broad)
        self.vortex = Vortex(self.seed, h)
        self.theme = "clouds"  # or spiral, or space:<design>/<variant> (the theme menu)
        self.world: space.World | None = None  # the space theme's world
        self.space_t0 = (h % 1000) * 0.1  # each world at its own point of its turn
        self.spin_t = self.seed  # the spiral's phase: it turns at the state's spin speed
        self.sky_stride = 1  # recompute the clouds every frame (more only for crowds of orbs)
        self._sky_count = 0
        self._sky_image = None

        self.mode = "idle"
        self.busy = False  # its agent is working (not waiting on me, not just voicing its answer)
        self.grey_mix = 0.0  # eased: 1 is all grey but the working arc (Bastien, 27/12/2026)
        self.rendering = False  # audio being made, or speech being read: spinner
        self.pending_play = False
        self.born = time.monotonic()
        self.params = dict(look.STATES["idle"])
        self.cloud_t = 0.0
        self.ph_swell = self.ph_breath = self.ph_p = self.seed  # every sine also gets + seed
        self.listen_mix = 0.0
        self.hover = 0.0  # eased hover level, 0..1
        self.hovered = False
        self.hover_since = 0.0
        self.fade = 0.0
        self.opacity = 1.0  # the orb's own setting, 0.2 to 1; hovering shows it fully
        self.opacity_now = 1.0
        self.closing = False
        self.click_through: bool | None = None

        # ready: shiver on arrival, then bursts with ripples until heard
        self.shiver_start: float | None = None
        self.burst_start: float | None = None
        self.next_pulse = 0.0  # when the next burst starts while ready

        # working spinner: own speed and starting angle, from the session id
        self.spin_speed = 0.48 + 0.40 * ((h >> 8) % 1000) / 999.0
        self.spin_angle = ((h >> 18) % 360) * math.pi / 180
        self.spin_alpha = 0.0
        self.flourish_start: float | None = None
        self.next_flourish: float | None = None

        # input
        self.pressed = False
        self.dragging = False
        self.holding = False  # this press started a dictation
        self.press_global = QPointF()
        self.press_pos = QPoint()
        self.hold_timer = QTimer(self)
        self.hold_timer.setSingleShot(True)
        self.hold_timer.setInterval(300)
        self.hold_timer.timeout.connect(self._hold_fired)

        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground)
        self.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating)
        self.setAttribute(Qt.WidgetAttribute.WA_MacAlwaysShowToolWindow)
        self.setAttribute(Qt.WidgetAttribute.WA_NoSystemBackground)
        self.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        self.setAcceptDrops(True)
        self.drop_hover = False  # something being dragged over the orb
        self.drop_level = 0.0
        self.drop_flash: float | None = None  # when something was dropped
        self._resize_for(self.diameter)

    # geometry ---------------------------------------------------------------
    def _resize_for(self, diameter: float) -> None:
        center = self.center_global() if self.isVisible() else None
        side = look.window_side(diameter)
        self.setFixedSize(side, side)
        if center is not None:
            self.move_center(center)

    def center_global(self) -> QPointF:
        return QPointF(self.x() + self.width() / 2, self.y() + self.height() / 2)

    def move_center(self, center: QPointF) -> None:
        self.move(int(round(center.x() - self.width() / 2)), int(round(center.y() - self.height() / 2)))

    def contains(self, point: QPointF) -> bool:
        """Whether a screen point is on the orb (radius + 5 pt, as for clicks)."""
        center = self.center_global()
        return math.hypot(point.x() - center.x(), point.y() - center.y()) <= self.radius_now + 5

    def set_theme(self, theme: str) -> None:
        if theme != self.theme:
            self.theme = theme
            self.world = space.world(theme)
            self._sky_image = None

    def set_color(self, name: str) -> None:
        """A new palette, faded in over about 0.6 s."""
        self.old_stops = self._current_stops()
        self.colour_blend = 0.0
        self.color_name = name
        self.stops = look.palette(name)

    @property
    def colours(self) -> list[QColor]:
        """The four colours that stand for this orb elsewhere (the phone, the pad's menu): its palette's,
        or for a world, its own accent."""
        if self.world is not None:
            return [QColor(c) for c in self.world.accent]
        return list(self.stops)

    def _current_stops(self) -> list[QColor]:
        if self.old_stops is None or self.colour_blend >= 1.0:
            return self.stops
        k = 1 - (1 - self.colour_blend) ** 3
        return [look.mix(old, new, k) for old, new in zip(self.old_stops, self.stops)]

    def set_diameter(self, diameter: int) -> None:
        self.diameter = float(diameter)
        self._resize_for(max(self.diameter, self.draw_d))

    @property
    def scale_now(self) -> float:
        p = self.params
        s = self._surge(time.monotonic())
        breath = p["br0"] + p["br1"] * math.sin(self.ph_breath) + (0.042 * s if self.mode == "ready" else 0.0)
        return breath * (1 + 0.075 * self.hover)

    @property
    def radius_now(self) -> float:
        return self.draw_d / 2 * self.scale_now

    # native window ------------------------------------------------------------
    def showEvent(self, event) -> None:
        super().showEvent(event)
        native.setup_window(self, self.manager.private)
        self.click_through = None

    def apply_private(self, private: bool) -> None:
        if self.isVisible():
            native.set_capture_excluded(self, private)

    # ready ------------------------------------------------------------------
    def arrive(self) -> None:
        """A new answer: double shiver and the first burst at the same moment."""
        now = time.monotonic()
        self.shiver_start = now
        self.burst_start = now
        self.next_pulse = now + BURST_S + self.rng.uniform(3.2, 6.8)

    def quiet_ready(self) -> None:
        """Ready at start-up: bursts begin soon, without the arrival shiver."""
        self.next_pulse = time.monotonic() + 1.0

    def _surge(self, now: float) -> float:
        if self.burst_start is None:
            return 0.0
        progress = (now - self.burst_start) / BURST_S
        if not 0 <= progress <= 1:
            return 0.0
        return math.sin(math.pi * progress) ** 0.85

    def _shake(self, now: float) -> tuple[float, float]:
        if self.shiver_start is None:
            return 0.0, 0.0
        x = y = 0.0
        for beat in (0.0, 0.70):
            t = now - self.shiver_start - beat
            if 0 <= t <= 0.56:
                damp = math.exp(-5.2 * t)
                x += 5.5 * math.sin(36 * t) * damp
                y -= 2.4 * math.cos(27 * t) * damp  # the spec's y points up
        if now - self.shiver_start > 1.3:
            self.shiver_start = None
        return x, y

    def close_softly(self) -> None:
        self.closing = True

    # animation ---------------------------------------------------------------
    def tick(self, dt: float, now: float) -> None:
        self.fade = _ease(self.fade, 0.0 if self.closing else 1.0, 6, dt)
        if self.closing and self.fade < 0.02:
            self.close()
            self.deleteLater()
            return

        # motion parameters glide to the state's values; phases accumulate,
        # so a change of speed never jumps
        target = look.STATES.get(self.mode, look.STATES["idle"])
        for key, value in target.items():
            self.params[key] = _ease(self.params[key], value, 4, dt)
        p = self.params
        self.cloud_t += p["drift"] * dt
        self.spin_t += p["spin"] * dt
        self.ph_swell += p["swf"] * dt
        self.ph_breath += p["brf"] * dt
        self.ph_p += (1.5 if self.mode == "playing" else 1.1) * dt
        coral = 1.0 if self.mode in ("listening", "transcribing") else 0.0
        self.listen_mix = _ease(self.listen_mix, coral, 6, dt)
        # while its agent works the orb goes grey, so a coloured orb is one with something for me
        grey = self.busy and not coral and getattr(self.manager, "grey_working", True)
        self.grey_mix = _ease(self.grey_mix, 1.0 if grey else 0.0, 4, dt)
        if self.colour_blend < 1.0:
            self.colour_blend = min(1.0, self.colour_blend + dt / 0.6)
        self.draw_d = _ease(self.draw_d, self.diameter, 8, dt)
        if abs(self.draw_d - self.diameter) < 0.3 and self.width() != look.window_side(self.diameter):
            self.draw_d = self.diameter
            self._resize_for(self.diameter)

        # hover is read from the cursor: the window ignores the mouse outside the orb
        cursor = QPointF(QCursor.pos())
        center = self.center_global()
        dist = math.hypot(cursor.x() - center.x(), cursor.y() - center.y())
        r = self.radius_now
        was = self.hovered
        self.hovered = (dist <= r + 4 or self.pressed) and not self.closing
        if self.hovered and not was:
            self.hover_since = now
        self.hover = _ease(self.hover, 1.0 if self.hovered and not self.dragging else 0.0, 16, dt)
        # transparent at rest, solid again while the mouse is on it or it listens
        solid = self.hovered or self.mode in ("listening", "transcribing")
        self.opacity_now = _ease(self.opacity_now, 1.0 if solid else self.opacity, 8, dt)
        clickable = dist <= r + 5 or self.pressed or self.manager.menu_open == self.sid
        if (not clickable) != self.click_through and self.isVisible():
            native.set_click_through(self, not clickable)
            self.click_through = not clickable

        # ready: a burst every 3.2-6.8 s after the last one, until heard
        if self.mode == "ready" and now >= self.next_pulse and self.next_pulse:
            busy = self.burst_start is not None and now - self.burst_start < BURST_S
            if not busy:
                self.burst_start = now
                self.next_pulse = now + BURST_S + self.rng.uniform(3.2, 6.8)

        # spinner: working, transcribing or rendering audio
        spinning = self.mode in ("working", "transcribing") or self.rendering
        self.spin_alpha = _ease(self.spin_alpha, 1.0 if spinning else 0.0, 6, dt)
        speed = self.spin_speed
        if spinning:
            if self.next_flourish is None:
                self.next_flourish = now + self.rng.uniform(12, 26)
            elif self.flourish_start is None and now >= self.next_flourish:
                self.flourish_start = now
        else:
            self.next_flourish = None
        if self.flourish_start is not None:
            u = (now - self.flourish_start) / FLOURISH_S
            if u >= 1:
                self.flourish_start = None
                self.next_flourish = now + self.rng.uniform(14, 30)
            else:  # a raised-cosine boost: exactly one extra lap
                speed += (2 * math.pi / FLOURISH_S) * (1 - math.cos(2 * math.pi * u))
        self.spin_angle = (self.spin_angle + speed * dt) % (2 * math.pi)
        self.drop_level = _ease(self.drop_level, 1.0 if self.drop_hover else 0.0, 14, dt)
        if self.drop_flash is not None and now - self.drop_flash > DROP_FLASH_S:
            self.drop_flash = None
        self.update()

    # drawing ---------------------------------------------------------------
    def _droplet(self, radius: float, wob: float, phi: float) -> QPainterPath:
        return droplet(radius, wob, phi, self.seed)

    def paintEvent(self, _event) -> None:
        now = time.monotonic()
        phi = now - self.born
        p = self.params
        ready = self.mode == "ready"
        s = self._surge(now)
        pp = 0.5 + 0.5 * math.sin(self.ph_p)
        swell = p["sw0"] + p["sw1"] * math.sin(self.ph_swell)
        breath = p["br0"] + p["br1"] * math.sin(self.ph_breath) + (0.042 * s if ready else 0.0)
        scale = breath * (1 + 0.075 * self.hover)
        glow_alpha = min(0.88, p["ga0"] + p["ga1"] * pp + (0.42 * s if ready else 0.0))
        R = self.draw_d / 2
        glow_r = (p["gr"] + (0.30 * s if ready else 0.0)) * R

        mixed = self.listen_mix * look.LISTEN_MIX
        coral = [QColor(c) for c in look.CORAL_STOPS]
        deep, mid, light, cloud = (look.mix(c, k, mixed) for c, k in zip(self._current_stops(), coral))
        # mid stays in colour for the working arc and the ripples; the body, its clouds and glow go grey
        drain = self.grey_mix if self.grey_mix > 0.002 else 0.0
        body_stops = [look.desaturate(c, drain) for c in (deep, mid, light, cloud)]
        glow_color = look.mix(body_stops[1], look.CORAL_GLOW, self.listen_mix)
        shadow_base = look.mix(body_stops[0], look.CORAL_SHADOW, self.listen_mix)

        painter = QPainter(self)
        painter.setRenderHint(QPainter.RenderHint.Antialiasing)
        painter.setRenderHint(QPainter.RenderHint.SmoothPixmapTransform)
        painter.setOpacity(max(0.0, min(1.0, self.fade * self.opacity_now)))
        sx, sy = self._shake(now)
        painter.translate(self.width() / 2 + sx, self.height() / 2 + sy)
        painter.scale(scale, scale)
        painter.setPen(Qt.PenStyle.NoPen)

        world = self.world
        if world is None:
            # 1. glow: mid colour, from 0.62 R to the glow radius
            start = min(0.95, 0.62 * R / glow_r)
            g = QRadialGradient(QPointF(0, 0), glow_r)
            for loc, k in ((0.0, 1.0), (0.46, 1.0), (0.78, 0.26), (1.0, 0.0)):
                g.setColorAt(start + loc * (1 - start), _with_alpha(glow_color, glow_alpha * k))
            g.setColorAt(0.0, _with_alpha(glow_color, glow_alpha))
            painter.setBrush(g)
            painter.drawEllipse(QPointF(0, 0), glow_r, glow_r)
        else:
            # 1. a world: its own quiet halo, stronger with the state (as the glow), coral while listening
            world_t = self.space_t0 + phi
            Rw = R * world.scale()  # a world is drawn a little larger than a cloud orb, its halo narrower
            mid = look.mix(QColor(world.glow), coral[1], mixed)  # ripples and spinner in the world's colour
            strength = (p["ga0"] + p["ga1"] * pp) / 0.36
            alpha = world.halo_alpha(world_t) * strength + (0.30 * s if ready else 0.0) + 0.45 * self.listen_mix
            reach = world.halo_radius() * Rw
            reach += (max(reach, 1.75 * R) - reach) * self.listen_mix  # listening reaches past coronas and discs
            radius = reach * glow_r / (1.46 * R)
            colour = look.mix(look.desaturate(QColor(world.glow), drain), look.CORAL_GLOW, self.listen_mix)
            halo = QRadialGradient(QPointF(0, 0), radius)
            halo.setColorAt(0.0, _with_alpha(colour, min(0.88, alpha)))
            halo.setColorAt(0.6, _with_alpha(colour, min(0.88, alpha)))
            halo.setColorAt(1.0, _with_alpha(colour, 0.0))
            painter.setBrush(halo)
            painter.drawEllipse(QPointF(0, 0), radius, radius)

        # 2. ripples during a burst
        if self.burst_start is not None and 0 <= (now - self.burst_start) <= BURST_S:
            q = (now - self.burst_start) / BURST_S
            for begin, end, grow, peak in ((0.0, 0.82, 18.0, 0.76), (0.20, 1.0, 15.0, 0.48)):
                if begin <= q <= end:
                    l = (q - begin) / (end - begin)
                    radius = R + grow * (R / 28) * (1 - (1 - l) ** 2.2)
                    alpha = peak * min(1.0, l / 0.14) * (1 - l) ** 1.35
                    width = 1.9 - 0.7 * l
                    painter.setBrush(Qt.BrushStyle.NoBrush)
                    painter.setPen(QPen(_with_alpha(mid, alpha * 0.28), width + 5))  # its glow
                    painter.drawEllipse(QPointF(0, 0), radius, radius)
                    painter.setPen(QPen(_with_alpha(mid, alpha), width))
                    painter.drawEllipse(QPointF(0, 0), radius, radius)
            painter.setPen(Qt.PenStyle.NoPen)

        # 3. base: soft drop shadow 2.5 pt down, blur 9, then the mid colour
        body = Rw * world.body if world is not None else R
        shade = look.mix(shadow_base, BLACK, 0.65) if world is None else BLACK
        sh = QRadialGradient(QPointF(0, 2.5), body + 9)
        inner = max(0.0, (body - 4.5) / (body + 9))
        sh.setColorAt(0.0, _with_alpha(shade, 0.24))
        sh.setColorAt(inner, _with_alpha(shade, 0.24))
        sh.setColorAt(1.0, _with_alpha(shade, 0.0))
        painter.setBrush(sh)
        painter.drawEllipse(QPointF(0, 2.5), body + 9, body + 9)
        if world is None:
            wob = p["wobble"] * swell
            path = self._droplet(R, wob, phi)
            painter.setBrush(body_stops[1])
            painter.drawPath(path)

            # 4. clouds: the 72 x 72 sky, enlarged into a square 8% larger, clipped
            if self._sky_image is None or self._sky_count % self.sky_stride == 0:
                stops = body_stops
                if self.theme == "spiral":
                    self._sky_image = self.vortex.render(self.spin_t, self.cloud_t, p["warp"], stops)
                else:
                    self._sky_image = self.sky.render(self.cloud_t, p["warp"], stops)
            self._sky_count += 1
            image = self._sky_image
            painter.save()
            painter.setClipPath(path)
            side = R * 1.08
            painter.drawImage(QRectF(-side, -side, 2 * side, 2 * side), image)
            painter.restore()
        else:
            # 3-4. a world: a rigid ball (no wobble), drawn small and enlarged, unclipped (coronas, rings)
            path = QPainterPath()
            path.addEllipse(QPointF(0, 0), body, body)
            if self._sky_image is None or self._sky_count % self.sky_stride == 0:
                made = world.image(world_t)
                if made is not None:
                    self._sky_image = made
            self._sky_count += 1
            if self._sky_image is None:  # its maps are being made (the very first start): a plain ball
                ball = QRadialGradient(QPointF(-body * 0.35, -body * 0.4), body * 1.5)
                ball.setColorAt(0.0, look.desaturate(QColor(world.glow), drain).lighter(130))
                ball.setColorAt(1.0, look.desaturate(QColor(world.glow), drain).darker(320))
                painter.setBrush(ball)
                painter.drawPath(path)
            else:
                half = Rw * world.extent
                image = look.greyed(self._sky_image, drain) if drain else self._sky_image
                painter.drawImage(QRectF(-half, -half, 2 * half, 2 * half), image)

        # 5. spinner: a thin arc just outside, turning clockwise
        if self.spin_alpha > 0.01:
            span = 100.0
            if self.flourish_start is not None:
                u = min(1.0, (now - self.flourish_start) / FLOURISH_S)
                span += 90.0 * math.sin(math.pi * u)
            rect = QRectF(-(R + 3), -(R + 3), 2 * (R + 3), 2 * (R + 3))
            start_deg = -math.degrees(self.spin_angle)
            for width, alpha in ((2.2 + 4, 0.5 * 0.3), (2.2, 0.88)):
                pen = QPen(_with_alpha(mid, alpha * self.spin_alpha), width)
                pen.setCapStyle(Qt.PenCapStyle.RoundCap)
                painter.setPen(pen)
                painter.drawArc(rect, int(start_deg * 16), int(-span * 16))

        # 6. something dragged over: a white ring; dropped: a flash and a wave
        if self.drop_level > 0.01:
            for width, alpha in ((7.0, 0.22), (2.4, 0.92)):
                painter.setBrush(Qt.BrushStyle.NoBrush)
                painter.setPen(QPen(QColor(255, 255, 255, int(255 * alpha * self.drop_level)), width))
                painter.drawEllipse(QPointF(0, 0), R + 6, R + 6)
            painter.setPen(Qt.PenStyle.NoPen)
            painter.setBrush(QColor(255, 255, 255, int(255 * 0.16 * self.drop_level)))
            painter.drawPath(path)
        if self.drop_flash is not None:
            u = (now - self.drop_flash) / DROP_FLASH_S
            if 0 <= u <= 1:
                painter.setPen(Qt.PenStyle.NoPen)
                painter.setBrush(QColor(255, 255, 255, int(255 * 0.55 * (1 - u) ** 2)))
                painter.drawPath(path)
                painter.setBrush(Qt.BrushStyle.NoBrush)
                radius = R + 4 + 16 * (1 - (1 - u) ** 2) * (R / 28)
                painter.setPen(QPen(QColor(255, 255, 255, int(255 * 0.8 * (1 - u))), 2.0))
                painter.drawEllipse(QPointF(0, 0), radius, radius)
        painter.end()

    # mouse -----------------------------------------------------------------
    def _dictating_here(self) -> bool:
        d = self.manager.dictation
        return d is not None and d.sid == self.sid

    def _hold_fired(self) -> None:
        if self.pressed and not self.dragging and self.manager.dictation is None:
            # the timer can run out late, behind a busy frame: a button already let go is a click whose
            # release is still on its way, never a hold (Bastien, 27/12/2026: clicks often started listening)
            if native.left_button_down() is False:
                return
            self.holding = True
            self.manager.begin_dictation(self)

    def mousePressEvent(self, event) -> None:
        busy_elsewhere = self.manager.dictation is not None and not self._dictating_here()
        if not self.contains(event.globalPosition()):
            return  # the clear margin around the orb (where the system has no click-through)
        if event.button() == Qt.MouseButton.LeftButton:
            if busy_elsewhere:  # while the microphone is on, other orbs ignore clicks
                return
            self.pressed = True
            self.dragging = False
            self.press_global = event.globalPosition()
            self.press_pos = self.pos()
            if not self._dictating_here():
                self.manager.orb_pressed(self)  # it may wake the sound output, which takes a moment
                hold_ms = getattr(self.manager, "hold_ms", None)
                self.hold_timer.start(hold_ms(self) if hold_ms else self.hold_timer.interval())
        elif event.button() == Qt.MouseButton.RightButton:
            if self._dictating_here():
                self.manager.cancel_dictation()
            elif not busy_elsewhere:
                self.manager.show_menu(self, event.globalPosition().toPoint())

    # drag and drop: files, images, links or text, kept for the next prompt --------
    def _drop_ok(self, event) -> bool:
        mime = event.mimeData()
        return self.manager.can_stage(self.sid) and (mime.hasUrls() or mime.hasImage() or mime.hasText())

    def _copy(self, event) -> None:
        event.setDropAction(Qt.DropAction.CopyAction)  # never a move: the file stays where it is
        event.accept()

    def dragEnterEvent(self, event) -> None:
        if self._drop_ok(event):
            self.drop_hover = True
            self._copy(event)
        else:
            event.ignore()

    def dragMoveEvent(self, event) -> None:
        if self.drop_hover:
            self._copy(event)
        else:
            event.ignore()

    def dragLeaveEvent(self, event) -> None:
        self.drop_hover = False
        event.accept()

    def dropEvent(self, event) -> None:
        self.drop_hover = False
        if self.manager.stage(self.sid, event.mimeData()):
            self.drop_flash = time.monotonic()
            self._copy(event)
        else:
            event.ignore()

    def mouseDoubleClickEvent(self, event) -> None:
        """A double click opens the reply box (the first click's playback waits
        0.35 s, so it never starts)."""
        if (
            event.button() != Qt.MouseButton.LeftButton
            or not self.contains(event.globalPosition())
            or self.manager.dictation is not None
        ):
            self.mousePressEvent(event)
            return
        self.pressed = False  # its release is not a click
        self.hold_timer.stop()
        self.manager.orb_double_clicked(self)

    def mouseMoveEvent(self, event) -> None:
        if not self.pressed:
            return
        delta = event.globalPosition() - self.press_global
        distance = math.hypot(delta.x(), delta.y())
        if self.holding:  # dragging away arms the cancel; the orb stays put
            self.manager.dictation_dragged(self, distance)
            return
        if not self.dragging and distance > 5 and not self._dictating_here():
            self.dragging = True
            self.hold_timer.stop()
        if self.dragging:
            self.move(self.press_pos + delta.toPoint())

    def mouseReleaseEvent(self, event) -> None:
        if event.button() != Qt.MouseButton.LeftButton or not self.pressed:
            return
        self.pressed = False
        self.hold_timer.stop()
        if self.holding:  # end of the hold: keep listening, or cancel if dragged away
            self.holding = False
            self.manager.dictation_released(self)
        elif self._dictating_here():  # a click while listening sends
            self.manager.send_dictation()
        elif self.dragging:
            self.dragging = False
            self.manager.orb_moved(self)
        else:
            self.manager.orb_clicked(self)


def _font(px: float, weight: QFont.Weight) -> QFont:
    font = QFont(QFontDatabase.systemFont(QFontDatabase.SystemFont.GeneralFont).family())
    font.setPointSizeF(px * 0.75)  # the spec's points are logical pixels here
    font.setWeight(weight)
    return font


def _wrap(text: str, font: QFont, width: float) -> list[str]:
    layout = QTextLayout(text, font)
    layout.beginLayout()
    lines: list[str] = []
    while True:
        line = layout.createLine()
        if not line.isValid():
            break
        line.setLineWidth(width)
        lines.append(text[line.textStart() : line.textStart() + line.textLength()].rstrip())
    layout.endLayout()
    return lines


class Card(QWidget):
    """The white card above the orb. It never takes the mouse."""

    SHADOW = 26  # room around the box for its shadow
    PAD_X, PAD_Y = 12.0, 10.0
    CORAL = QColor("#E03861")
    GREY = QColor("#737885")
    MIC_ROOM = 14.0  # the live words leave room for a light microphone at their bottom right

    def __init__(self, manager: "Manager") -> None:
        super().__init__(None, WINDOW_FLAGS | Qt.WindowType.WindowTransparentForInput)
        self.manager = manager
        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground)
        self.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating)
        self.setAttribute(Qt.WidgetAttribute.WA_MacAlwaysShowToolWindow)
        self.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents)
        self.f_title = _font(12.5, QFont.Weight.DemiBold)
        self.f_status = _font(11.5, QFont.Weight.Medium)
        self.f_live = _font(12.5, QFont.Weight.Medium)
        self.f_live.setItalic(True)  # my words, spoken: italic, as a transcription is (27/12/2026)
        self.f_body = _font(12.5, QFont.Weight.Normal)
        self.content: tuple = ()
        self.orb: Orb | None = None
        self.level = 0.0  # visibility: the orb's hover level, or 1 when forced
        self.target_level = 0.0
        self.follow_hover = True
        self.box_w = self.box_h = 0.0
        self.anim_from = (0.0, 0.0)
        self.anim_to = (0.0, 0.0)
        self.anim_start = 0.0
        self.layout_: dict = {}
        self.setFixedSize(10, 10)

    def showEvent(self, event) -> None:
        super().showEvent(event)
        native.setup_window(self, self.manager.private)
        native.set_click_through(self, True)

    def apply_private(self, private: bool) -> None:
        if self.isVisible():
            native.set_capture_excluded(self, private)

    # what to show ----------------------------------------------------------
    def show_for(
        self,
        orb: Orb,
        title: str,
        status: str = "",
        status_grey: bool = False,
        live: str = "",
        body: str = "",
        follow_hover: bool = True,
    ) -> None:
        content = (title, status, status_grey, live.strip(), body.strip())
        if content != self.content or orb is not self.orb:
            self.content = content
            self.orb = orb
            self._relayout()
        self.follow_hover = follow_hover
        self.target_level = 1.0
        if not self.isVisible():
            self.level = 0.0
            self.box_w, self.box_h = self.anim_to
            self.anim_from = self.anim_to
            self.show()

    def hide_soft(self) -> None:
        self.target_level = 0.0

    def _relayout(self) -> None:
        title, status, _grey, live, body = self.content
        expanded = bool(live or body)
        tm = QFontMetricsF(self.f_title)
        sm = QFontMetricsF(self.f_status)
        if expanded:
            width = 336.0
        else:
            width = tm.horizontalAdvance(title) + 2 * self.PAD_X
            if status:
                width = max(width, 140.0, sm.horizontalAdvance(status) + 6.5 + 7 + 2 * self.PAD_X)
            width = max(72.0, min(300.0, width))
        inner = width - 2 * self.PAD_X
        y = self.PAD_Y
        lay: dict = {"expanded": expanded}
        lay["title"] = (y, tm.elidedText(title, Qt.TextElideMode.ElideRight, inner))
        y += tm.height()
        if status:
            y += 5
            lay["status"] = (y, sm.elidedText(status, Qt.TextElideMode.ElideRight, inner - 13.5))
            y += sm.height()
        wanted = getattr(self.manager, "live_lines", 99)
        if live and wanted:
            lm = QFontMetricsF(self.f_live)
            line_h = lm.height() + 2.8
            lines = _wrap(live, self.f_live, inner - 16 - self.MIC_ROOM)
            visible = max(1, min(wanted, int((320 - 16) // line_h)))
            cut = len(lines) > visible
            lines = lines[-visible:]  # always the newest words; the oldest shown fades when there were more
            box_h = len(lines) * line_h + 14
            y += 8
            lay["live"] = (y, box_h, lines, line_h, cut)
            y += box_h
        if body:
            bm = QFontMetricsF(self.f_body)
            line_h = bm.height() + 3.2
            lines = [line for para in body.split("\n") for line in (_wrap(para, self.f_body, inner) or [""])]
            visible = max(1, int(240 // line_h))
            if len(lines) > visible:
                lines = lines[:visible]
                lines[-1] = bm.elidedText(lines[-1] + " …", Qt.TextElideMode.ElideRight, inner)
            y += 9
            lay["divider"] = y
            y += 8
            lay["body"] = (y, lines, line_h)
            y += len(lines) * line_h
        y += self.PAD_Y
        self.layout_ = lay
        self.anim_from = (self.box_w or width, self.box_h or y)
        self.anim_to = (width, y)
        self.anim_start = time.monotonic()

    # animation -------------------------------------------------------------
    def tick(self, dt: float) -> None:
        if not self.isVisible():
            return
        if self.follow_hover and self.orb is not None and self.target_level > 0:
            self.level = self.orb.hover
        else:
            self.level = _ease(self.level, self.target_level, 12, dt)
        if self.target_level == 0 and self.level < 0.02:
            self.level = 0.0
            self.hide()
            return
        u = min(1.0, (time.monotonic() - self.anim_start) / 0.24)
        k = 1 - (1 - u) ** 3  # cubic ease-out
        self.box_w = self.anim_from[0] + (self.anim_to[0] - self.anim_from[0]) * k
        self.box_h = self.anim_from[1] + (self.anim_to[1] - self.anim_from[1]) * k
        self.body_alpha = max(0.0, min(1.0, (u - 0.15) / 0.85))
        side_w = int(math.ceil(self.box_w + 2 * self.SHADOW))
        side_h = int(math.ceil(self.box_h + 2 * self.SHADOW))
        if (self.width(), self.height()) != (side_w, side_h):
            self.setFixedSize(side_w, side_h)
        self._place()
        self.update()

    def _place(self) -> None:
        orb = self.orb
        if orb is None:
            return
        center = orb.center_global()
        r = orb.radius_now
        screen = QGuiApplication.screenAt(center.toPoint()) or QGuiApplication.primaryScreen()
        geo = screen.geometry()
        rise = 5 * (1 - self.level)
        top = center.y() - r - 14 - self.box_h + rise
        if top < geo.top() + 12:
            top = center.y() + r + 14 + rise
        left = center.x() - self.box_w / 2
        left = max(geo.left() + 12, min(left, geo.right() - 12 - self.box_w))
        self.move(int(round(left - self.SHADOW)), int(round(top - self.SHADOW)))

    def paintEvent(self, _event) -> None:
        if not self.layout_:
            return
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        p.setRenderHint(QPainter.RenderHint.TextAntialiasing)
        p.setOpacity(self.level)
        lay = self.layout_
        radius = 14.0 if lay["expanded"] else 11.0
        box = QRectF(self.SHADOW, self.SHADOW, self.box_w, self.box_h)
        p.setPen(Qt.PenStyle.NoPen)
        for i in range(9, 0, -1):  # soft shadow: blur 18, 5 pt down, black at 18%
            grow = i * 2.0
            p.setBrush(QColor(0, 0, 0, int(255 * 0.18 / 9 * (1 - i / 10))))
            p.drawRoundedRect(box.adjusted(-grow, -grow + 5, grow, grow + 5), radius + grow, radius + grow)
        p.setBrush(QColor.fromRgbF(0.99, 0.99, 0.99, 0.97))
        p.setPen(QPen(QColor(0, 0, 0, int(255 * 0.09)), 1.0))
        p.drawRoundedRect(box.adjusted(0.5, 0.5, -0.5, -0.5), radius, radius)
        p.setClipRect(box)
        p.translate(box.topLeft())
        inner = self.box_w - 2 * self.PAD_X
        x0 = self.PAD_X

        y, title = lay["title"]
        p.setFont(self.f_title)
        p.setPen(QColor("#1d1d1f"))
        tm = QFontMetricsF(self.f_title)
        p.drawText(QPointF(x0, y + tm.ascent()), title)
        _t, status, grey, _live, _body = self.content
        if "status" in lay:
            y, text = lay["status"]
            color = self.GREY if grey else self.CORAL
            sm = QFontMetricsF(self.f_status)
            p.setPen(Qt.PenStyle.NoPen)
            p.setBrush(color)
            p.drawEllipse(QPointF(x0 + 3.25, y + sm.height() / 2), 3.25, 3.25)
            p.setPen(color)
            p.setFont(self.f_status)
            p.drawText(QPointF(x0 + 6.5 + 7, y + sm.ascent()), text)
        alpha = getattr(self, "body_alpha", 1.0)
        if "live" in lay:
            y, box_h, lines, line_h, cut = lay["live"]
            p.save()
            p.setOpacity(self.level * alpha)
            live_box = QRectF(x0, y, inner, box_h)
            p.setPen(Qt.PenStyle.NoPen)
            p.setBrush(_with_alpha(self.CORAL, 0.08))
            p.drawRoundedRect(live_box, 8, 8)
            p.setPen(QColor("#1d1d1f"))
            p.setFont(self.f_live)
            lm = QFontMetricsF(self.f_live)
            for i, line in enumerate(lines):
                p.setOpacity(self.level * alpha * (0.45 if cut and i == 0 and len(lines) > 1 else 1.0))
                p.drawText(QPointF(x0 + 8, y + 7 + i * line_h + lm.ascent()), line)
            # a light microphone at the bottom right: my voice, being heard (27/12/2026)
            p.setOpacity(self.level * alpha)
            _icon(p, "mic", QPointF(x0 + inner - 11, y + box_h - 11), 11.0, _with_alpha(self.CORAL, 0.45))
            p.restore()
        if "body" in lay:
            p.save()
            p.setOpacity(self.level * alpha)
            p.setPen(QPen(QColor(0, 0, 0, int(255 * 0.08)), 1.0))
            p.drawLine(QPointF(x0, lay["divider"]), QPointF(x0 + inner, lay["divider"]))
            y, lines, line_h = lay["body"]
            p.setPen(QColor("#3a3a3c"))
            p.setFont(self.f_body)
            bm = QFontMetricsF(self.f_body)
            for i, line in enumerate(lines):
                p.drawText(QPointF(x0, y + i * line_h + bm.ascent()), line)
            p.restore()
        p.end()



def _icon(p: QPainter, kind: str, c: QPointF, s: float, colour: QColor) -> None:
    """The bar's icons, drawn: play, pause, mic, send, close."""
    p.save()
    p.translate(c)
    pen = QPen(colour, max(1.4, s * 0.12))
    pen.setCapStyle(Qt.PenCapStyle.RoundCap)
    pen.setJoinStyle(Qt.PenJoinStyle.RoundJoin)
    if kind == "play":
        path = QPainterPath()
        path.moveTo(-s * 0.2, -s * 0.36)
        path.lineTo(s * 0.44, 0)
        path.lineTo(-s * 0.2, s * 0.36)
        path.closeSubpath()
        p.setPen(QPen(colour, s * 0.1, Qt.PenStyle.SolidLine, Qt.PenCapStyle.RoundCap, Qt.PenJoinStyle.RoundJoin))
        p.setBrush(colour)
        p.drawPath(path)
    elif kind == "pause":
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(colour)
        for dx in (-s * 0.19, s * 0.19):
            p.drawRoundedRect(QRectF(dx - s * 0.1, -s * 0.34, s * 0.2, s * 0.68), s * 0.06, s * 0.06)
    elif kind == "mic":
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(colour)
        p.drawRoundedRect(QRectF(-s * 0.15, -s * 0.46, s * 0.3, s * 0.52), s * 0.15, s * 0.15)
        p.setBrush(Qt.BrushStyle.NoBrush)
        p.setPen(pen)
        p.drawArc(QRectF(-s * 0.29, -s * 0.3, s * 0.58, s * 0.52), 180 * 16, 180 * 16)
        p.drawLine(QPointF(0, s * 0.22), QPointF(0, s * 0.42))
    elif kind == "send":
        p.setPen(pen)
        p.drawLine(QPointF(0, s * 0.34), QPointF(0, -s * 0.32))
        p.drawLine(QPointF(-s * 0.26, -s * 0.06), QPointF(0, -s * 0.32))
        p.drawLine(QPointF(s * 0.26, -s * 0.06), QPointF(0, -s * 0.32))
    elif kind == "close":
        p.setPen(pen)
        p.drawLine(QPointF(-s * 0.24, -s * 0.24), QPointF(s * 0.24, s * 0.24))
        p.drawLine(QPointF(-s * 0.24, s * 0.24), QPointF(s * 0.24, -s * 0.24))
    p.restore()


class OrbBar(QWidget):
    """What sits under an orb (Bastien, 27/12/2026, from the phone app): its name while names are shown;
    on hover a bar with play, the name and the microphone; while an answer plays, its waves in the orb's
    colour (heard part full, a dot where it is; click to move); while I talk, my voice's waves in grey with
    cancel, Queue (kept for my next prompt) and send. It never takes the keyboard."""

    SHADOW = 10  # room around the pill for its shadow
    GAP = 6.0
    NAME_H, BAR_H = 22.0, 34.0
    PAD_X = 9.0  # the name alone
    PAD = 5.0  # a bar's edge to its buttons
    BTN_R = 12.0
    MAX_NAME = 150.0
    BAR_FIXED_W = 220.0  # every state of the bar the same size: no jump when play starts (27/12/2026)
    BAR_W, BAR_GAP = 2.4, 1.7
    INK = QColor("#1d1d1f")
    SOFT = QColor("#EEEFF2")
    GRAPHITE = QColor("#5F6368")  # my voice: one neutral grey for every orb, as a chat app draws it
    MODES = ("name", "hover", "playing", "recording", "transcribing")

    def __init__(self, manager: "Manager", orb: Orb) -> None:
        super().__init__(None, WINDOW_FLAGS)
        self.manager = manager
        self.orb = orb
        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground)
        self.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating)
        self.setAttribute(Qt.WidgetAttribute.WA_MacAlwaysShowToolWindow)
        self.setAttribute(Qt.WidgetAttribute.WA_NoSystemBackground)
        self.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        self.f_name = _font(11.5, QFont.Weight.DemiBold)
        self.f_bar = _font(12, QFont.Weight.DemiBold)
        self.text = ""
        self.mode: str | None = None
        self.state: dict = {}
        self.level = 0.0
        self.box_w = self.box_h = 0.0  # eased toward the mode's size
        self.target_w = self.target_h = 0.0
        self.content = 1.0  # the contents fade in after a change of mode
        self.hits: dict[str, QRectF] = {}  # in the window's coordinates, as last drawn
        self.hot: str | None = None  # what the cursor is on
        self.pressed_on: str | None = None
        self.hovered = False
        self.through: bool | None = None
        self.setFixedSize(10, 10)

    # window ------------------------------------------------------------------
    def showEvent(self, event) -> None:
        super().showEvent(event)
        native.setup_window(self, self.manager.private)
        self.through = None

    def apply_private(self, private: bool) -> None:
        if self.isVisible():
            native.set_capture_excluded(self, private)

    def contains_global(self, point) -> bool:
        """The cursor on the pill: a name too, so hovering the name opens the bar (27/12/2026)."""
        if not self.isVisible() or self.mode is None:
            return False
        local = QPointF(point) - QPointF(self.x(), self.y())
        return QRectF(self.SHADOW, self.SHADOW, self.box_w, self.box_h).contains(local)

    # size ------------------------------------------------------------------
    def _target(self, mode: str, text: str) -> tuple[float, float]:
        if mode == "name":
            fm = QFontMetricsF(self.f_name)
            shown = fm.elidedText(text, Qt.TextElideMode.ElideRight, self.MAX_NAME + 30 - 2 * self.PAD_X)
            return math.ceil(fm.horizontalAdvance(shown) + 2 * self.PAD_X), self.NAME_H
        return self.BAR_FIXED_W, self.BAR_H  # hover, playing, recording, transcribing: one size

    def tick(self, dt: float, mode: str | None, state: dict) -> None:
        text = str(state.get("title", self.text))
        self.state = state
        if mode is not None and (mode != self.mode or text != self.text):
            first = self.mode is None or not self.isVisible()
            self.target_w, self.target_h = self._target(mode, text)
            if first:
                self.box_w, self.box_h = self.target_w, self.target_h
            if mode != self.mode:
                self.content = 0.0 if not first else 1.0
            self.mode = mode
            self.text = text
        self.level = _ease(self.level, 1.0 if mode is not None and text else 0.0, 10, dt)
        if mode is None and self.level < 0.02:
            self.level = 0.0
            self.mode = None
            self.hovered = False
            if self.isVisible():
                self.hide()
            return
        k = min(1.0, 16 * dt)
        self.box_w += (self.target_w - self.box_w) * k
        self.box_h += (self.target_h - self.box_h) * k
        if abs(self.box_w - self.target_w) < 0.4 and abs(self.box_h - self.target_h) < 0.4:
            self.box_w, self.box_h = self.target_w, self.target_h
        self.content = min(1.0, self.content + dt / 0.18)
        side_w = int(math.ceil(max(self.box_w, self.target_w) + 2 * self.SHADOW))
        side_h = int(math.ceil(max(self.box_h, self.target_h) + 2 * self.SHADOW))
        if (self.width(), self.height()) != (side_w, side_h):
            self.setFixedSize(side_w, side_h)
        if not self.isVisible():
            self._place()
            self.show()
        self._place()
        through = self.mode in (None, "name")  # a name lets the mouse through; a bar takes clicks
        if through != self.through:
            native.set_click_through(self, through)
            self.through = through
        cursor = QPointF(QCursor.pos())
        self.hovered = self.contains_global(cursor)
        local = cursor - QPointF(self.x(), self.y())
        hot = next((name for name, rect in self.hits.items() if rect.contains(local)), None) if self.hovered else None
        if hot != self.hot:
            self.hot = hot
            self.setCursor(Qt.CursorShape.PointingHandCursor if hot else Qt.CursorShape.ArrowCursor)
        self.update()

    def _place(self) -> None:
        orb = self.orb
        center = orb.center_global()
        reach = orb.draw_d / 2 * (orb.world.scale() if orb.world is not None else 1.0)
        screen = QGuiApplication.screenAt(center.toPoint()) or QGuiApplication.primaryScreen()
        geo = screen.geometry()
        box_h = max(self.box_h, self.target_h)
        top = center.y() + reach + self.GAP
        lowest = geo.bottom() - 2 - box_h
        if top > lowest:  # an orb near the screen's bottom edge: tucked up over its rim, still under it
            top = lowest
            if top < center.y() + reach * 0.25:  # it would hide too much of the orb: above it instead
                top = center.y() - reach - self.GAP - box_h
        width = max(self.box_w, self.target_w)
        left = center.x() - width / 2
        left = max(geo.left() + 4, min(left, geo.right() - 4 - width))
        x, y = int(round(left - self.SHADOW)), int(round(top - self.SHADOW))
        if (self.x(), self.y()) != (x, y):
            self.move(x, y)

    # mouse -----------------------------------------------------------------
    def _hit(self, pos: QPointF) -> str | None:
        return next((name for name, rect in self.hits.items() if rect.contains(pos)), None)

    def mousePressEvent(self, event) -> None:
        if event.button() == Qt.MouseButton.LeftButton:
            self.pressed_on = self._hit(event.position())
        elif event.button() == Qt.MouseButton.RightButton and self.manager.dictation is None:
            self.manager.show_menu(self.orb, event.globalPosition().toPoint())

    def mouseReleaseEvent(self, event) -> None:
        if event.button() != Qt.MouseButton.LeftButton:
            return
        hit = self._hit(event.position())
        pressed, self.pressed_on = self.pressed_on, None
        if hit is None or hit != pressed:
            return
        fraction = None
        if hit == "wave":
            rect = self.hits["wave"]
            fraction = (event.position().x() - rect.left()) / max(1.0, rect.width())
        self.manager.bar_action(self.orb.sid, hit, fraction)

    # drawing ---------------------------------------------------------------
    def _pill(self, p: QPainter, box: QRectF) -> None:
        radius = box.height() / 2
        p.setPen(Qt.PenStyle.NoPen)
        for i in range(5, 0, -1):  # a soft shadow, as the card's but smaller
            grow = i * 1.6
            p.setBrush(QColor(0, 0, 0, int(255 * 0.16 / 5 * (1 - i / 6))))
            p.drawRoundedRect(box.adjusted(-grow, -grow + 2, grow, grow + 2), radius + grow, radius + grow)
        p.setBrush(QColor.fromRgbF(0.99, 0.99, 0.99, 0.96))
        p.setPen(QPen(QColor(0, 0, 0, int(255 * 0.09)), 1.0))
        p.drawRoundedRect(box.adjusted(0.5, 0.5, -0.5, -0.5), radius - 0.5, radius - 0.5)

    def _button(self, p: QPainter, name: str, c: QPointF, kind: str, fill: QColor, ink: QColor,
                enabled: bool = True) -> None:
        r = self.BTN_R
        if enabled:
            self.hits[name] = QRectF(c.x() - r - 2, c.y() - r - 2, 2 * r + 4, 2 * r + 4)
        if enabled and self.hot == name:
            fill = look.mix(fill, BLACK, 0.08)
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(fill)
        p.drawEllipse(c, r, r)
        p.save()
        if not enabled:
            p.setOpacity(p.opacity() * 0.35)
        _icon(p, kind, c + (QPointF(r * 0.04, 0) if kind == "play" else QPointF(0, 0)), r * 1.05, ink)
        p.restore()

    def _bars(self, p: QPainter, rect: QRectF, values: list[float], colour: QColor, rest: QColor | None = None,
              upto: float = 1.0, dot: bool = False, fade_left: bool = False) -> None:
        step = self.BAR_W + self.BAR_GAP
        n = len(values)
        if not n:
            return
        x0 = rect.right() - (n * step - self.BAR_GAP) if fade_left else rect.left()
        mid = rect.center().y()
        p.setPen(Qt.PenStyle.NoPen)
        for i, v in enumerate(values):
            h = max(self.BAR_W, min(1.0, v) * rect.height())
            c = QColor(colour if rest is None or (i + 0.5) / n <= upto else rest)
            if fade_left:
                c.setAlphaF(c.alphaF() * (0.35 + 0.65 * (i / max(1, n - 1)) ** 0.6))
            p.setBrush(c)
            p.drawRoundedRect(QRectF(x0 + i * step, mid - h / 2, self.BAR_W, h), self.BAR_W / 2, self.BAR_W / 2)
        if dot:
            p.setBrush(colour)
            p.drawEllipse(QPointF(x0 + max(0.0, min(1.0, upto)) * (n * step - self.BAR_GAP), mid), 4.2, 4.2)

    def paintEvent(self, _event) -> None:
        if self.mode is None or not self.text:
            return
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        p.setRenderHint(QPainter.RenderHint.TextAntialiasing)
        fade = self.level * self.orb.fade * (self.orb.opacity_now if self.mode == "name" else 1.0)
        p.setOpacity(max(0.0, min(1.0, fade)))
        box = QRectF(self.SHADOW, self.SHADOW, self.box_w, self.box_h)
        self._pill(p, box)
        p.setClipRect(box)
        p.setOpacity(p.opacity() * self.content)
        self.hits = {}
        st = self.state
        accent = QColor(st.get("accent") or self.GRAPHITE)
        cy = box.center().y()
        r = self.BTN_R
        left = QPointF(box.left() + self.PAD + r, cy)
        right = QPointF(box.right() - self.PAD - r, cy)
        if self.mode == "name":
            p.setFont(self.f_name)
            p.setPen(self.INK)
            fm = QFontMetricsF(self.f_name)
            shown = fm.elidedText(self.text, Qt.TextElideMode.ElideRight, box.width() - 2 * self.PAD_X)
            p.drawText(box, Qt.AlignmentFlag.AlignCenter, shown)
        elif self.mode == "hover":
            fresh = bool(st.get("fresh"))
            can_play = bool(st.get("can_play"))
            if fresh and can_play:
                self._button(p, "play", left, "play", accent, QColor("white"))
            else:
                self._button(p, "play", left, "play", self.SOFT, self.INK, enabled=can_play)
            self._button(p, "mic", right, "mic", self.SOFT, self.INK, enabled=bool(st.get("can_talk", True)))
            p.setFont(self.f_bar)
            p.setPen(self.INK)
            fm = QFontMetricsF(self.f_bar)
            area = QRectF(left.x() + r + 10, box.top(), right.x() - r - 10 - (left.x() + r + 10), box.height())
            p.drawText(area, Qt.AlignmentFlag.AlignVCenter | Qt.AlignmentFlag.AlignHCenter,
                       fm.elidedText(self.text, Qt.TextElideMode.ElideRight, area.width()))
        elif self.mode == "playing":
            paused = bool(st.get("paused"))
            self._button(p, "pause", left, "play" if paused else "pause", accent, QColor("white"))
            # the microphone: the answer stops and I answer at once, without hearing it all (27/12/2026)
            self._button(p, "mic", right, "mic", self.SOFT, self.INK, enabled=bool(st.get("can_talk", True)))
            area = QRectF(left.x() + r + 10, box.top() + 9, right.x() - r - 8 - (left.x() + r + 10), box.height() - 18)
            peaks = list(st.get("peaks") or [])
            if peaks:
                n = max(1, int((area.width() + self.BAR_GAP) // (self.BAR_W + self.BAR_GAP)))
                values = [peaks[min(len(peaks) - 1, int(i * len(peaks) / n))] for i in range(n)]
                self._bars(p, area, values, accent, rest=look.mix(accent, QColor("white"), 0.68),
                           upto=float(st.get("progress", 0.0)), dot=True)
                self.hits["wave"] = area.adjusted(0, -8, 0, 8)
        else:  # recording, transcribing
            live = self.mode == "recording"
            self._button(p, "cancel", left, "close", self.SOFT, self.INK, enabled=live)
            self._button(p, "send", right, "send", self.GRAPHITE, QColor("white"), enabled=live)
            fm = QFontMetricsF(self.f_bar)
            qw = fm.horizontalAdvance("Queue")
            queue = QRectF(right.x() - r - 8 - qw, box.top(), qw, box.height())
            can_queue = live and bool(st.get("can_queue", True))  # only where the bridge keeps notes
            p.save()
            if not can_queue:
                p.setOpacity(p.opacity() * 0.35)
            p.setFont(self.f_bar)
            p.setPen(look.mix(self.GRAPHITE, BLACK, 0.35) if self.hot == "queue" else self.GRAPHITE)
            p.drawText(queue, Qt.AlignmentFlag.AlignCenter, "Queue")
            p.restore()
            if can_queue:
                self.hits["queue"] = queue.adjusted(-4, 4, 4, -4)
            area = QRectF(left.x() + r + 8, box.top() + 9, queue.left() - 8 - (left.x() + r + 8), box.height() - 18)
            n = max(1, int((area.width() + self.BAR_GAP) // (self.BAR_W + self.BAR_GAP)))
            levels = list(st.get("levels") or [])[-n:]
            values = [0.0] * (n - len(levels)) + levels
            colour = QColor(self.GRAPHITE)
            if not live:
                colour.setAlphaF(0.45)
            self._bars(p, area, values, colour, fade_left=True)
        p.end()
