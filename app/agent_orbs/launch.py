"""Starts the orb app if it isn't running, detached from the caller.

Bridges run this (the `launch` command of launch.json) when a session joins;
it returns at once. Standard library only (and psutil for --agent-file).

    python -m agent_orbs.launch                     start the app if needed
    python -m agent_orbs.launch --agent-file PATH   write the caller's agent
        process to PATH as {"pid", "started"} (pythonw has no stdout)
"""

from __future__ import annotations

import json
import subprocess
import sys
import time

from . import paths

ALIVE_MS = 8_000  # the app writes app-alive every few seconds
RELAUNCH_MS = 20_000  # don't start it twice while it is still starting


def _read_ms(path) -> int:
    try:
        return int(path.read_text(encoding="utf-8").strip() or 0)
    except (OSError, ValueError):
        return 0


def app_command() -> tuple[list[str], str]:
    """The app's command line and folder: launch.json, else this Python."""
    try:
        data = json.loads(paths.LAUNCH.read_text(encoding="utf-8"))
        return [str(a) for a in data["app"]], str(data.get("cwd") or paths.REPO / "app")
    except (OSError, ValueError, KeyError, TypeError):
        python = sys.executable
        if sys.platform == "win32" and python.lower().endswith("python.exe"):
            python = python[: -len("python.exe")] + "pythonw.exe"
        return [python, "-m", "agent_orbs"], str(paths.REPO / "app")


def spawn_detached(command: list[str], cwd: str) -> None:
    quiet = {"stdin": subprocess.DEVNULL, "stdout": subprocess.DEVNULL, "stderr": subprocess.DEVNULL}
    if sys.platform == "win32":
        flags = subprocess.DETACHED_PROCESS | subprocess.CREATE_NEW_PROCESS_GROUP | subprocess.CREATE_NO_WINDOW
        try:  # outlive the agent's job object when it allows it
            subprocess.Popen(command, cwd=cwd, creationflags=flags | subprocess.CREATE_BREAKAWAY_FROM_JOB, **quiet)
        except OSError:
            subprocess.Popen(command, cwd=cwd, creationflags=flags, **quiet)
    else:
        subprocess.Popen(command, cwd=cwd, start_new_session=True, **quiet)


def ensure_app(extra: list[str] | None = None) -> bool:
    """True when the app was started now (with `extra` arguments)."""
    now = int(time.time() * 1000)
    if now - _read_ms(paths.ALIVE) < ALIVE_MS or now - _read_ms(paths.LAUNCHED) < RELAUNCH_MS:
        return False
    paths.ROOT.mkdir(parents=True, exist_ok=True)
    paths.LAUNCHED.write_text(str(now), encoding="utf-8")
    command, cwd = app_command()
    spawn_detached(command + (extra or []), cwd)  # it inherits AGENT_ORBS_HOME, if set
    return True


if __name__ == "__main__":
    if "--agent-file" in sys.argv:  # for bridges that can't see their own process: who ran me
        from pathlib import Path

        from .procs import agent_process

        found = agent_process()
        target = Path(sys.argv[sys.argv.index("--agent-file") + 1])
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(json.dumps({"pid": found[0], "started": found[1]} if found else {}), encoding="utf-8")
    else:
        ensure_app()
