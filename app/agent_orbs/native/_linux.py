"""Linux, under X11 (Wayland sessions run the app through XWayland, see
prepare_env): Qt's own flags keep the orbs on top and unfocused; the left
button is read with XQueryPointer; windows are brought forward with
xdotool or wmctrl when installed. Screen-capture exclusion does not exist."""

from __future__ import annotations

import ctypes
import ctypes.util
import logging
import os
import shutil
import subprocess

log = logging.getLogger("orbs.native")

CAN_HIDE_FROM_CAPTURE = False
CAN_TRACK_BUTTON = True
BUTTON1_MASK = 1 << 8


def prepare_env() -> None:
    """Before Qt starts: Wayland gives windows neither a global cursor nor
    'always on top', so the app uses XWayland when it can."""
    if os.environ.get("WAYLAND_DISPLAY") and os.environ.get("DISPLAY"):
        os.environ.setdefault("QT_QPA_PLATFORM", "xcb")


class _X11:
    def __init__(self) -> None:
        self.lib = None
        self.display = None
        name = ctypes.util.find_library("X11")
        if not name or not os.environ.get("DISPLAY"):
            return
        try:
            lib = ctypes.CDLL(name)
            lib.XOpenDisplay.restype = ctypes.c_void_p
            lib.XOpenDisplay.argtypes = [ctypes.c_char_p]
            lib.XDefaultRootWindow.restype = ctypes.c_ulong
            lib.XDefaultRootWindow.argtypes = [ctypes.c_void_p]
            lib.XQueryPointer.argtypes = [
                ctypes.c_void_p, ctypes.c_ulong,
                ctypes.POINTER(ctypes.c_ulong), ctypes.POINTER(ctypes.c_ulong),
                ctypes.POINTER(ctypes.c_int), ctypes.POINTER(ctypes.c_int),
                ctypes.POINTER(ctypes.c_int), ctypes.POINTER(ctypes.c_int),
                ctypes.POINTER(ctypes.c_uint),
            ]
            self.display = lib.XOpenDisplay(None)
            self.lib = lib if self.display else None
        except OSError:
            log.warning("libX11 unavailable: clicking elsewhere won't cancel dictation")

    def button_down(self) -> bool | None:
        if not self.lib:
            return None
        root = self.lib.XDefaultRootWindow(self.display)
        r, c = ctypes.c_ulong(), ctypes.c_ulong()
        rx, ry, wx, wy = ctypes.c_int(), ctypes.c_int(), ctypes.c_int(), ctypes.c_int()
        mask = ctypes.c_uint()
        ok = self.lib.XQueryPointer(
            self.display, root, ctypes.byref(r), ctypes.byref(c),
            ctypes.byref(rx), ctypes.byref(ry), ctypes.byref(wx), ctypes.byref(wy), ctypes.byref(mask),
        )
        return bool(mask.value & BUTTON1_MASK) if ok else None


_x11: _X11 | None = None


def prepare(app) -> None:
    global _x11
    if app.platformName() == "xcb":
        _x11 = _X11()


def setup_window(widget, private: bool) -> None:
    pass


def set_click_through(widget, on: bool) -> None:
    pass  # the transparent margin around an orb stays clickable


def keep_on_top(widget) -> None:
    widget.raise_()


def stack_on_top(widgets) -> None:
    """Ours on top, the first above the rest, in one pass: each window goes right under the one before it, so
    none ever passes over another for a moment (raising each to the top in turn made an orb flash over the
    card every 3 s, 27/12/2026)."""
    for widget in reversed(list(widgets)):  # the lowest first, the top one last
        keep_on_top(widget)


def set_capture_excluded(widget, on: bool) -> None:
    pass


def left_button_down() -> bool | None:
    return _x11.button_down() if _x11 else None


def bring_forward(pids: list[int], app: str) -> bool:
    if shutil.which("xdotool"):
        for pid in pids:
            found = subprocess.run(
                ["xdotool", "search", "--onlyvisible", "--pid", str(pid)], capture_output=True, text=True, timeout=5
            )
            windows = found.stdout.split()
            if windows:
                return subprocess.run(["xdotool", "windowactivate", windows[-1]], timeout=5).returncode == 0
    if app and shutil.which("wmctrl"):
        return subprocess.run(["wmctrl", "-x", "-a", app], timeout=5).returncode == 0
    return False


def foreground_window() -> int:
    return 0


def activate(widget) -> None:
    widget.activateWindow()


def restore_foreground(handle: int) -> None:
    pass  # the window manager decides


def app_in_front(app: str) -> bool:
    return False  # unknown here: the app is left as it is


def minimize_app(app: str) -> bool:
    return False
