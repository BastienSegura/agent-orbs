"""Started by Windows at login: the orb app, then the wake page if orbs sleep.

    pythonw -m agent_orbs.login              what the login entry runs
    python -m agent_orbs.login --install     add that entry (Windows: HKCU Run)
    python -m agent_orbs.login --uninstall   remove it

The Claude desktop app is an MSIX package: what runs inside it (its sessions,
so the bridges, and an orb app they start) sees the package's own copy of
%LOCALAPPDATA%. Windows starts this outside it, so it points the orb app at
that same copy (Packages\\Claude_*\\LocalCache\\Local\\AgentOrbs): one data
folder, whoever started the app.
"""

from __future__ import annotations

import os
import sys
from pathlib import Path

RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
NAME = "Agent Orbs"


def packaged_data() -> Path | None:
    """The orb data folder the Claude app's sessions use, if they run packaged."""
    local = Path(os.environ.get("LOCALAPPDATA") or Path.home() / "AppData" / "Local")
    for folder in sorted(local.glob("Packages/Claude_*/LocalCache/Local/AgentOrbs")):
        if (folder / "joined").is_dir():
            return folder
    return None


def command() -> str:
    exe = Path(sys.executable)
    windowed = exe.with_name("pythonw.exe") if exe.name.lower() == "python.exe" else exe
    return f'"{windowed}" -m agent_orbs.login'


def install(on: bool) -> str:
    import winreg

    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_SET_VALUE) as key:
        if on:
            winreg.SetValueEx(key, NAME, 0, winreg.REG_SZ, command())
            return f"The orbs start at login: {command()}"
        try:
            winreg.DeleteValue(key, NAME)
        except FileNotFoundError:
            pass
        return "The orbs no longer start at login."


def main() -> int:
    if "--install" in sys.argv or "--uninstall" in sys.argv:
        print(install("--install" in sys.argv))
        return 0
    if not os.environ.get("AGENT_ORBS_HOME"):
        data = packaged_data()
        if data is not None:
            os.environ["AGENT_ORBS_HOME"] = str(data)  # before paths is imported
    from . import launch

    launch.ensure_app(extra=["--login"])  # already running (a session started it): nothing to do
    return 0


if __name__ == "__main__":
    sys.exit(main())
