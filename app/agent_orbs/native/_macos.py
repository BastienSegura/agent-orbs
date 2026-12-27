"""macOS, through PyObjC: an accessory app (no Dock icon) whose windows are
non-activating panels above other windows on every Space, click-through,
hidden from screen capture on request."""

from __future__ import annotations

import logging

log = logging.getLogger("orbs.native")

CAN_HIDE_FROM_CAPTURE = True
CAN_TRACK_BUTTON = True

try:
    import objc
    from AppKit import (
        NSApplication,
        NSApplicationActivateIgnoringOtherApps,
        NSApplicationActivationPolicyAccessory,
        NSApplicationActivationPolicyRegular,
        NSEvent,
        NSRunningApplication,
        NSStatusWindowLevel,
        NSWorkspace,
    )
except ImportError:  # PyObjC missing: Qt alone (the orbs may take focus)
    objc = None
    log.warning("PyObjC is not installed: orbs may take focus and won't follow you across Spaces")

NONACTIVATING_PANEL = 1 << 7  # NSWindowStyleMaskNonactivatingPanel
CAN_JOIN_ALL_SPACES = 1 << 0
STATIONARY = 1 << 4
IGNORES_CYCLE = 1 << 6
FULL_SCREEN_AUXILIARY = 1 << 8
SHARING_NONE, SHARING_READ_ONLY = 0, 1


def _window(widget):
    if objc is None:
        return None
    try:
        view = objc.objc_object(c_void_p=int(widget.winId()))
        return view.window()
    except Exception:  # noqa: BLE001 - a missing native window is not fatal
        log.exception("no native window")
        return None


def prepare(app) -> None:
    if objc is not None:
        NSApplication.sharedApplication().setActivationPolicy_(NSApplicationActivationPolicyAccessory)


def setup_window(widget, private: bool) -> None:
    window = _window(widget)
    if window is None:
        return
    try:
        if window.isKindOfClass_(objc.lookUpClass("NSPanel")):
            window.setStyleMask_(window.styleMask() | NONACTIVATING_PANEL)
            window.setBecomesKeyOnlyIfNeeded_(True)
            window.setFloatingPanel_(True)
        window.setHidesOnDeactivate_(False)
        window.setCollectionBehavior_(CAN_JOIN_ALL_SPACES | STATIONARY | IGNORES_CYCLE | FULL_SCREEN_AUXILIARY)
        window.setLevel_(NSStatusWindowLevel)
        window.setSharingType_(SHARING_NONE if private else SHARING_READ_ONLY)
    except Exception:  # noqa: BLE001
        log.exception("could not set up the native window")


def set_click_through(widget, on: bool) -> None:
    window = _window(widget)
    if window is not None:
        window.setIgnoresMouseEvents_(bool(on))


def keep_on_top(widget) -> None:
    window = _window(widget)
    if window is not None and window.level() != NSStatusWindowLevel:
        window.setLevel_(NSStatusWindowLevel)


def stack_on_top(widgets) -> None:
    """Ours on top, the first above the rest, in one pass: each window goes right under the one before it, so
    none ever passes over another for a moment (raising each to the top in turn made an orb flash over the
    card every 3 s, 27/12/2026)."""
    for widget in reversed(list(widgets)):  # the lowest first, the top one last
        keep_on_top(widget)


def set_capture_excluded(widget, on: bool) -> None:
    window = _window(widget)
    if window is not None:
        window.setSharingType_(SHARING_NONE if on else SHARING_READ_ONLY)


def left_button_down() -> bool | None:
    if objc is None:
        return None
    return bool(NSEvent.pressedMouseButtons() & 1)


def bring_forward(pids: list[int], app: str) -> bool:
    """The nearest regular app among pids (the agent, then its ancestors:
    the terminal), else the running app named."""
    if objc is None:
        return False
    target = None
    for pid in pids:
        running = NSRunningApplication.runningApplicationWithProcessIdentifier_(pid)
        if running is not None and running.activationPolicy() == NSApplicationActivationPolicyRegular:
            target = running
            break
    if target is None and app:
        for running in NSWorkspace.sharedWorkspace().runningApplications():
            if (running.localizedName() or "").lower() == app.lower():
                target = running
                break
    return bool(target and target.activateWithOptions_(NSApplicationActivateIgnoringOtherApps))


def foreground_window() -> int:
    """The front app's process id."""
    if objc is None:
        return 0
    front = NSWorkspace.sharedWorkspace().frontmostApplication()
    return int(front.processIdentifier()) if front is not None else 0


def activate(widget) -> None:
    if objc is not None:
        NSApplication.sharedApplication().activateIgnoringOtherApps_(True)
    widget.activateWindow()


def restore_foreground(handle: int) -> None:
    if objc is None or not handle:
        return
    running = NSRunningApplication.runningApplicationWithProcessIdentifier_(handle)
    if running is not None:
        running.activateWithOptions_(NSApplicationActivateIgnoringOtherApps)


def app_in_front(app: str) -> bool:
    return False  # unknown here: the app is left as it is


def minimize_app(app: str) -> bool:
    return False
