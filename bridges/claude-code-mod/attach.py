"""Gives one Claude Code session an orb, on request, by loading the mod into
that session only.

For Claude Code builds whose mod engine watches a per-session mods folder
(the plugin-authoring skill names it, e.g. ~/.claude/dev-mods/<session id>).
This links the mod into that folder (a junction on Windows, a symlink
elsewhere) and marks the session as joined. The mod loads when the agent's
turn ends, reads the joined file and shows the orb, starting the app if needed.

    python attach.py --mods-dir "<mods folder>" [--name "Release notes"]

Run it with the app's Python (setup prints its path).
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / "app"))

from agent_orbs import paths  # noqa: E402

SESSION_ID = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")


def link(target: Path, source: Path) -> None:
    if target.exists():
        return
    if sys.platform == "win32":  # a junction needs no special rights
        subprocess.run(["cmd", "/c", "mklink", "/J", str(target), str(source)], check=True, capture_output=True)
    else:
        os.symlink(source, target, target_is_directory=True)


def main() -> int:
    parser = argparse.ArgumentParser(description="Load the orb mod into one Claude Code session.")
    parser.add_argument("--mods-dir", required=True, help="the session's mods folder (its name is the session id)")
    parser.add_argument("--name", default="", help="a name for the orb")
    args = parser.parse_args()

    mods = Path(args.mods_dir)
    sid = mods.name
    if not SESSION_ID.match(sid):
        raise SystemExit(f"Not a session mods folder (its name should be the session id): {mods}")
    mods.mkdir(parents=True, exist_ok=True)
    target = mods / "agent-orbs"
    link(target, HERE)
    if not (target / ".claude-plugin" / "plugin.json").exists():
        raise SystemExit(f"Could not link the mod into {mods}")

    paths.JOINED.mkdir(parents=True, exist_ok=True)
    record = {"id": sid, "name": args.name.strip(), "cwd": os.getcwd(), "at": int(time.time() * 1000)}
    (paths.JOINED / f"{sid}.json").write_text(json.dumps(record), encoding="utf-8")
    print(f"Orb attached to session {sid}. It appears when this turn ends.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
