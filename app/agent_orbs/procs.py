"""Processes: which agent ran a bridge command, whether it still runs, and
its ancestors (the terminal or app that shows it)."""

from __future__ import annotations

import re

import psutil

# Between an agent and the command it runs there may be a shell, uv, or a
# virtual environment's Python launcher; none of them is the agent.
_GO_BETWEEN = re.compile(
    r"^(sh|bash|zsh|dash|fish|ksh|mksh|tcsh|csh|nu|env|cmd|powershell|pwsh|conhost|uv|uvx|py|python[\d.]*w?)(\.exe)?$",
    re.IGNORECASE,
)


def agent_process() -> tuple[int, float] | None:
    """(pid, start time) of the nearest ancestor that is not a go-between."""
    try:
        proc = psutil.Process().parent()
        while proc is not None and _GO_BETWEEN.match(proc.name()):
            proc = proc.parent()
        return (proc.pid, proc.create_time()) if proc is not None else None
    except psutil.Error:
        return None


def alive(pid: int, started: float | None = None) -> bool:
    """The process still runs (and is the same one, when its start time is known)."""
    try:
        proc = psutil.Process(pid)
        return started is None or abs(proc.create_time() - started) < 1.0
    except psutil.Error:
        return False


def lineage(pid: int | None) -> list[int]:
    """pid, then its ancestors, nearest first."""
    if not pid:
        return []
    try:
        proc = psutil.Process(pid)
        return [proc.pid, *(p.pid for p in proc.parents())]
    except psutil.Error:
        return []
