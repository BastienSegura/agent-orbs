"""Windows: no activation, click-through, capture exclusion, staying on top,
the physical left button, and bringing an agent's window forward."""

from __future__ import annotations

import ctypes
import logging
import os
from ctypes import wintypes

log = logging.getLogger("orbs.native")

CAN_HIDE_FROM_CAPTURE = True
CAN_TRACK_BUTTON = True

user32 = ctypes.WinDLL("user32", use_last_error=True)
kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)

GWL_EXSTYLE = -20
WS_EX_TRANSPARENT = 0x00000020
WS_EX_TOOLWINDOW = 0x00000080
WS_EX_LAYERED = 0x00080000
WS_EX_NOACTIVATE = 0x08000000
WS_EX_APPWINDOW = 0x00040000

HWND_TOPMOST = wintypes.HWND(-1)
SWP_NOSIZE = 0x0001
SWP_NOMOVE = 0x0002
SWP_NOACTIVATE = 0x0010
SWP_NOOWNERZORDER = 0x0200

WDA_NONE = 0x0
WDA_EXCLUDEFROMCAPTURE = 0x11

SW_RESTORE = 9
SW_MINIMIZE = 6  # minimized, and the window behind it takes the front
GW_OWNER = 4
PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
VK_LBUTTON = 0x01

user32.GetWindowLongPtrW.restype = ctypes.c_ssize_t
user32.GetWindowLongPtrW.argtypes = [wintypes.HWND, ctypes.c_int]
user32.SetWindowLongPtrW.restype = ctypes.c_ssize_t
user32.SetWindowLongPtrW.argtypes = [wintypes.HWND, ctypes.c_int, ctypes.c_ssize_t]
user32.SetWindowPos.argtypes = [
    wintypes.HWND, wintypes.HWND, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_uint,
]
user32.SetWindowDisplayAffinity.argtypes = [wintypes.HWND, wintypes.DWORD]
user32.SetForegroundWindow.argtypes = [wintypes.HWND]
user32.GetForegroundWindow.restype = wintypes.HWND
user32.IsWindow.argtypes = [wintypes.HWND]
user32.BringWindowToTop.argtypes = [wintypes.HWND]
user32.AttachThreadInput.argtypes = [wintypes.DWORD, wintypes.DWORD, wintypes.BOOL]
kernel32.GetCurrentThreadId.restype = wintypes.DWORD
user32.IsWindowVisible.argtypes = [wintypes.HWND]
user32.IsIconic.argtypes = [wintypes.HWND]
user32.ShowWindow.argtypes = [wintypes.HWND, ctypes.c_int]
user32.GetWindow.argtypes = [wintypes.HWND, ctypes.c_uint]
user32.GetWindow.restype = wintypes.HWND
user32.GetWindowTextLengthW.argtypes = [wintypes.HWND]
user32.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
user32.GetAsyncKeyState.argtypes = [ctypes.c_int]
user32.GetAsyncKeyState.restype = ctypes.c_short
kernel32.OpenProcess.restype = wintypes.HANDLE
kernel32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
kernel32.QueryFullProcessImageNameW.argtypes = [
    wintypes.HANDLE, wintypes.DWORD, wintypes.LPWSTR, ctypes.POINTER(wintypes.DWORD),
]
kernel32.CloseHandle.argtypes = [wintypes.HANDLE]

EnumWindowsProc = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)


def _hwnd(widget) -> int:
    return int(widget.winId())


def _set_exstyle(hwnd: int, add: int = 0, remove: int = 0) -> None:
    old = user32.GetWindowLongPtrW(hwnd, GWL_EXSTYLE)
    new = (old | add) & ~remove
    if new != old:
        user32.SetWindowLongPtrW(hwnd, GWL_EXSTYLE, new)


def prepare(app) -> None:
    pass


def setup_window(widget, private: bool) -> None:
    """Never activated by a click, no taskbar button, on top."""
    hwnd = _hwnd(widget)
    _set_exstyle(hwnd, add=WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW, remove=WS_EX_APPWINDOW)
    keep_on_top(widget)
    set_capture_excluded(widget, private)


def set_click_through(widget, on: bool) -> None:
    if on:
        _set_exstyle(_hwnd(widget), add=WS_EX_TRANSPARENT | WS_EX_LAYERED)
    else:
        _set_exstyle(_hwnd(widget), remove=WS_EX_TRANSPARENT)


def keep_on_top(widget) -> None:
    user32.SetWindowPos(
        _hwnd(widget), HWND_TOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_NOOWNERZORDER
    )


def stack_on_top(widgets) -> None:
    """Ours on top, the first above the rest, in one pass: each window goes right under the one before it, so
    none ever passes over another for a moment (raising each to the top in turn made an orb flash over the
    card every 3 s, 27/12/2026)."""
    above = HWND_TOPMOST
    for widget in widgets:
        hwnd = _hwnd(widget)
        user32.SetWindowPos(hwnd, above, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_NOOWNERZORDER)
        above = hwnd


def set_capture_excluded(widget, on: bool) -> None:
    if not user32.SetWindowDisplayAffinity(_hwnd(widget), WDA_EXCLUDEFROMCAPTURE if on else WDA_NONE):
        log.warning("SetWindowDisplayAffinity failed: %s", ctypes.get_last_error())


def left_button_down() -> bool | None:
    """The physical left button, wherever the cursor is (no hook needed)."""
    return bool(user32.GetAsyncKeyState(VK_LBUTTON) & 0x8000)


def _image_name(pid: int) -> str:
    handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
    if not handle:
        return ""
    try:
        size = wintypes.DWORD(1024)
        buf = ctypes.create_unicode_buffer(size.value)
        if kernel32.QueryFullProcessImageNameW(handle, 0, buf, ctypes.byref(size)):
            return os.path.basename(buf.value).lower()
        return ""
    finally:
        kernel32.CloseHandle(handle)


def _top_windows() -> list[tuple[int, int]]:
    """(hwnd, pid) of the visible, titled, unowned top-level windows, front to back."""
    found: list[tuple[int, int]] = []

    def visit(hwnd, _lparam):
        if user32.IsWindowVisible(hwnd) and not user32.GetWindow(hwnd, GW_OWNER) and user32.GetWindowTextLengthW(hwnd):
            pid = wintypes.DWORD()
            user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
            found.append((hwnd, pid.value))
        return True

    user32.EnumWindows(EnumWindowsProc(visit), 0)
    return found


def bring_forward(pids: list[int], app: str) -> bool:
    """The window of the nearest process in pids (the agent, then its
    ancestors: the terminal), else the first window of the app named."""
    windows = _top_windows()
    hwnd = 0
    for pid in pids:
        hwnd = next((h for h, p in windows if p == pid), 0)
        if hwnd:
            break
    if not hwnd and app:
        exe = app.lower() if app.lower().endswith(".exe") else f"{app.lower()}.exe"
        hwnd = next((h for h, p in windows if _image_name(p) == exe), 0)
    if not hwnd:
        return False
    if user32.IsIconic(hwnd):
        user32.ShowWindow(hwnd, SW_RESTORE)
    ok = bool(user32.SetForegroundWindow(hwnd))
    if not ok:
        log.warning("SetForegroundWindow refused")
    return ok


def foreground_window() -> int:
    return int(user32.GetForegroundWindow() or 0)


def _app_windows(app: str) -> list[int]:
    exe = app.lower() if app.lower().endswith(".exe") else f"{app.lower()}.exe"
    return [h for h, p in _top_windows() if _image_name(p) == exe]


def app_in_front(app: str) -> bool:
    front = foreground_window()
    return bool(front) and front in _app_windows(app)


def minimize_app(app: str) -> bool:
    """The app's windows minimized (the one behind takes the front); False if none was open."""
    done = False
    for hwnd in _app_windows(app):
        if not user32.IsIconic(hwnd):
            user32.ShowWindow(hwnd, SW_MINIMIZE)
            done = True
    return done


def activate(widget) -> None:
    """The keyboard for one of our windows. Windows lets the app that got the
    last click do it; else borrow the front window's input queue a moment."""
    hwnd = _hwnd(widget)
    if user32.SetForegroundWindow(hwnd):
        return
    front = user32.GetForegroundWindow()
    theirs = user32.GetWindowThreadProcessId(front, None) if front else 0
    ours = kernel32.GetCurrentThreadId()
    if theirs and theirs != ours and user32.AttachThreadInput(ours, theirs, True):
        try:
            user32.BringWindowToTop(hwnd)
            if not user32.SetForegroundWindow(hwnd):
                log.warning("the reply box could not take the keyboard")
        finally:
            user32.AttachThreadInput(ours, theirs, False)


def restore_foreground(handle: int) -> None:
    if handle and user32.IsWindow(handle):
        user32.SetForegroundWindow(handle)
