"""The game controller's Xbox button, as a remote for the orbs (Windows).

Games never see this button, so it is safe to press while playing. A short
press and a hold are told apart, and the controller can rumble to confirm an
action without looking at the screen.

The documented XInputGetState leaves the Xbox button out; XInputGetStateEx
(ordinal 100 of the XInput DLL) reports it, as Steam and SDL have read it for
years. Windows' Game Bar also opens on this button unless its setting is off
(Settings, Gaming, Game Bar). Elsewhere, or without XInput, the pad is silent.
"""

from __future__ import annotations

import ctypes
import logging
import sys
from ctypes import wintypes

log = logging.getLogger("orbs.pad")

GUIDE = 0x0400  # the Xbox button's bit
HOLD_S = 0.5  # well short of the ~6 s hold that turns a wireless controller off
DOUBLE_S = 0.4  # a second press within this (release to release) makes a double press
RESCAN_S = 2.0  # how often empty slots are checked: reading one is slow
SLOTS = range(4)
STRENGTH = (18000, 36000)  # low and high frequency motors, out of 65535
PATTERNS = {  # (seconds from the start, motors on)
    "listening": [(0.0, True), (0.15, False)],
    "sent": [(0.0, True), (0.12, False), (0.24, True), (0.36, False)],
    "cancelled": [(0.0, True), (0.45, False)],
}


class Gesture:
    """A short press (on release) or a hold (as soon as it lasts HOLD_S)."""

    def __init__(self, hold_s: float = HOLD_S) -> None:
        self.hold_s = hold_s
        self._down_at: float | None = None
        self._held = False

    def update(self, down: bool, now: float) -> str | None:
        if down:
            if self._down_at is None:
                self._down_at, self._held = now, False
            elif not self._held and now - self._down_at >= self.hold_s:
                self._held = True
                return "hold"
            return None
        if self._down_at is None:
            return None
        held, self._down_at = self._held, None
        return None if held else "press"


class Taps:
    """Single or double press, from the presses Gesture reports: a press waits
    DOUBLE_S for a second one before it counts as single (see due)."""

    def __init__(self, window: float = DOUBLE_S) -> None:
        self.window = window
        self._first: float | None = None

    def press(self, now: float) -> str | None:
        if self._first is not None and now - self._first <= self.window:
            self._first = None
            return "double"
        self._first = now
        return None

    def due(self, now: float) -> str | None:
        if self._first is not None and now - self._first > self.window:
            self._first = None
            return "single"
        return None

    def reset(self) -> None:
        self._first = None


class _Gamepad(ctypes.Structure):
    _fields_ = [
        ("wButtons", wintypes.WORD),
        ("bLeftTrigger", ctypes.c_ubyte),
        ("bRightTrigger", ctypes.c_ubyte),
        ("sThumbLX", ctypes.c_short),
        ("sThumbLY", ctypes.c_short),
        ("sThumbRX", ctypes.c_short),
        ("sThumbRY", ctypes.c_short),
    ]


class _StateEx(ctypes.Structure):  # XINPUT_STATE and the padding the Ex call also writes
    _fields_ = [("dwPacketNumber", wintypes.DWORD), ("Gamepad", _Gamepad), ("dwPadding", wintypes.DWORD)]


class _Vibration(ctypes.Structure):
    _fields_ = [("wLeftMotorSpeed", wintypes.WORD), ("wRightMotorSpeed", wintypes.WORD)]


class XInput:
    """The Xbox button and the motors of the controllers XInput sees."""

    def __init__(self) -> None:
        if sys.platform != "win32":
            raise OSError("XInput is Windows only")
        dll = None
        for name in ("xinput1_4.dll", "xinput1_3.dll"):
            try:
                dll = ctypes.WinDLL(name)
                break
            except OSError:
                continue
        if dll is None:
            raise OSError("no XInput DLL")
        try:
            self._get = dll[100]  # XInputGetStateEx
        except AttributeError as exc:
            raise OSError("this XInput has no XInputGetStateEx") from exc
        self._get.argtypes = [wintypes.DWORD, ctypes.POINTER(_StateEx)]
        self._get.restype = wintypes.DWORD
        self._set = dll.XInputSetState
        self._set.argtypes = [wintypes.DWORD, ctypes.POINTER(_Vibration)]
        self._set.restype = wintypes.DWORD

    def guide(self, slot: int) -> bool | None:
        """Whether the Xbox button is down; None when no controller is there."""
        state = _StateEx()
        if self._get(slot, ctypes.byref(state)) != 0:
            return None
        return bool(state.Gamepad.wButtons & GUIDE)

    def rumble(self, slot: int, low: int, high: int) -> None:
        self._set(slot, ctypes.byref(_Vibration(low, high)))


class Pad:
    """Polled from the app's frame timer: returns ("press" | "hold", slot) events."""

    def __init__(self, enabled: bool = True, backend=None) -> None:
        self._x = backend
        if self._x is None and enabled:
            try:
                self._x = XInput()
            except OSError as exc:
                log.info("controller not used: %s", exc)
        self._slots: list[int] = []
        self._scan_at = 0.0
        self._gestures = {slot: Gesture() for slot in SLOTS}
        self._steps: list[tuple[float, int, bool]] = []  # rumble: (when, slot, motors on)

    @property
    def connected(self) -> bool:
        return bool(self._slots)

    def poll(self, now: float) -> list[tuple[str, int]]:
        if self._x is None:
            return []
        if now >= self._scan_at:
            self._scan_at = now + RESCAN_S
            found = [slot for slot in SLOTS if slot in self._slots or self._x.guide(slot) is not None]
            for slot in set(found) - set(self._slots):
                log.info("controller %d connected", slot)
            self._slots = found
        events = []
        for slot in list(self._slots):
            down = self._x.guide(slot)
            if down is None:
                log.info("controller %d disconnected", slot)
                self._slots.remove(slot)
                self._gestures[slot] = Gesture()
                continue
            kind = self._gestures[slot].update(down, now)
            if kind:
                events.append((kind, slot))
        self._run_steps(now)
        return events

    def rumble(self, slot: int, pattern: str, now: float) -> None:
        """Replaces any pattern still running; every pattern ends with the motors off."""
        if self._x is None:
            return
        if self._steps and self._steps[0][1] != slot:
            self._x.rumble(self._steps[0][1], 0, 0)
        self._steps = [(now + at, slot, on) for at, on in PATTERNS[pattern]]
        self._run_steps(now)

    def stop(self) -> None:
        """Motors off, for the app's exit."""
        if self._x is not None:
            for slot in self._slots:
                self._x.rumble(slot, 0, 0)
        self._steps = []

    def _run_steps(self, now: float) -> None:
        while self._steps and self._steps[0][0] <= now:
            _, slot, on = self._steps.pop(0)
            self._x.rumble(slot, *(STRENGTH if on else (0, 0)))
