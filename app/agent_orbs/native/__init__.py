"""What Qt does not cover, per operating system: windows that never take
focus, click-through, staying on top, hiding from screen capture, the
physical left button, and bringing an agent's window forward.

Each module offers the same names:

    CAN_HIDE_FROM_CAPTURE, CAN_TRACK_BUTTON
    prepare(app)                    once the QApplication exists
    setup_window(widget, private)   when a window is first shown
    set_click_through(widget, on)
    keep_on_top(widget)
    stack_on_top(widgets)              ours on top, the first above the rest, none passing over another
    set_capture_excluded(widget, on)
    left_button_down() -> bool | None   (None: unknown here)
    bring_forward(pids, app) -> bool
    foreground_window() -> int         the app in front now (0: unknown)
    activate(widget)                   give one of ours the keyboard (the reply box)
    restore_foreground(handle)         hand it back to what foreground_window gave
    app_in_front(app) -> bool          a window of that app (e.g. "Claude") is the one in front
    minimize_app(app) -> bool          its windows minimized (False: none, or not here)
"""

from __future__ import annotations

import sys

if sys.platform == "win32":
    from ._windows import *  # noqa: F403
elif sys.platform == "darwin":
    from ._macos import *  # noqa: F403
else:
    from ._linux import *  # noqa: F403


def prepare_env() -> None:
    """Before the QApplication is created."""
    if sys.platform.startswith("linux"):
        from ._linux import prepare_env as linux_env

        linux_env()
