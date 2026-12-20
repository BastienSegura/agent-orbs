"""Waking a sleeping orb: reopening its thread in the Claude desktop app.

An orb sleeps when its session is closed (the Claude app quit or restarted,
or left a thread idle): its joined/<id>.json stays, its sessions/<id>.json
goes. The Claude app keeps a record of each of its threads, with the agent's
session id (`cliSessionId`) and its own id (`local_…`); opening
claude://claude.ai/epitaxy/<that id> reopens the thread, its session starts
again and the orb comes back by itself (about ten seconds).
"""

from __future__ import annotations

import json
import os
import sys
import time
from pathlib import Path

LINK = "claude://claude.ai/epitaxy/{}"


def claude_data_roots() -> list[Path]:
    """Where the Claude desktop app keeps its threads' records."""
    local = Path(os.environ.get("LOCALAPPDATA") or Path.home() / "AppData" / "Local")
    roaming = Path(os.environ.get("APPDATA") or Path.home() / "AppData" / "Roaming")
    roots = [*sorted(local.glob("Claude-Data/claude_*")), roaming / "Claude", Path.home() / "Library" / "Application Support" / "Claude"]
    return [r / "claude-code-sessions" for r in roots if (r / "claude-code-sessions").is_dir()]


def threads(roots: list[Path] | None = None) -> dict[str, dict]:
    """The Claude app's threads, by the agent's session id: {local, title, archived, activity}."""
    found: dict[str, dict] = {}
    for root in claude_data_roots() if roots is None else roots:
        for record in root.glob("*/*/local_*.json"):
            try:
                data = json.loads(record.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                continue
            local = data.get("sessionId") or record.stem
            entry = {
                "local": str(local),
                "title": str(data.get("title") or ""),
                "archived": bool(data.get("isArchived")),
                "activity": int(data.get("lastActivityAt") or 0),
            }
            for key in ("cliSessionId", "lastAssistantCliSessionId"):
                cli = data.get(key)
                if isinstance(cli, str) and cli and entry["activity"] >= found.get(cli, {}).get("activity", -1):
                    found[cli] = entry
    return found


def folders(roots: list[Path] | None = None) -> list[tuple[float, str]]:
    """The folders the Claude app's sessions worked in, with when each was last active (epoch s);
    its own scratch folders left out: where a new session may start."""
    found: dict[str, tuple[float, str]] = {}
    for root in claude_data_roots() if roots is None else roots:
        for record in root.glob("*/*/local_*.json"):
            try:
                data = json.loads(record.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                continue
            cwd = str(data.get("cwd") or data.get("originCwd") or "").strip()
            if not cwd or "claude-data" in cwd.lower().replace("/", "\\") or data.get("isArchived"):
                continue
            key = os.path.normcase(os.path.normpath(cwd))
            active = float(data.get("lastActivityAt") or 0) / 1000
            if active >= found.get(key, (-1.0, ""))[0]:
                found[key] = (active, cwd)
    return list(found.values())


def open_thread(local: str) -> None:
    """Asks the Claude app to open that thread (it starts if it isn't running)."""
    url = LINK.format(local)
    if sys.platform == "win32":
        os.startfile(url)  # noqa: S606 - the app's own link, built from its own record
    else:
        import subprocess

        subprocess.Popen(["open" if sys.platform == "darwin" else "xdg-open", url])


class Waker:
    """Wakes orbs one at a time: each opened thread brings the Claude app's
    window to it, so several at once would fight over it."""

    GAP_S = 6.0

    def __init__(self, opener=open_thread) -> None:
        self.opener = opener
        self.asked: dict[str, float] = {}  # orb -> when its wake was asked (shown as "waking")

    def waking(self, sid: str, within_s: float = 90.0) -> bool:
        return time.time() - self.asked.get(sid, 0) < within_s

    def wake(self, sid: str, local: str) -> None:
        self.asked[sid] = time.time()
        self.opener(local)
