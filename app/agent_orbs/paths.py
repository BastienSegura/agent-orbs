"""Where the orb app and the agent bridges exchange files.

One data folder per user, the same for every agent (see docs/protocol.md):

- Windows: %LOCALAPPDATA%\\AgentOrbs
- macOS:   ~/Library/Application Support/AgentOrbs
- Linux:   $XDG_DATA_HOME/agent-orbs (~/.local/share/agent-orbs)
- or AGENT_ORBS_HOME, if set

Inside it:

- joined/<id>.json     a session that wants an orb ($orb); removed by $orb off
                       or by "Remove orb"
- sessions/<id>.json   written by a bridge: one file per followed session
- inbox/<id>.json      dictated text for a session: written by the app,
                       picked up (deleted) and submitted by the bridge;
                       inbox/<id>.failed.json if the bridge could not submit it
- notes/<id>/<t>.json  what goes in front of my next prompt: what I said while
                       the session worked, and files, images, links or text I
                       dropped on the orb; written by the app, taken by the bridge
- attachments/<id>/    images dropped or pasted without a file of their own
- requests/<id>.json   a new session asked for from the phone, for that awake
                       orb's bridge to start (in the Claude app); its outcome
                       comes back in requests/<id>.done.json
- history/<id>.json    the orb's recent exchanges (prompt, spoken answer, reply),
                       written by the app, for the phone's conversation view
- voice-cache/         the voices already made, kept ten days: a restart
                       doesn't make them again
- app-state.json       written by the app: colour, size, place, heard reply
- config.json          voice profile, shared by the app and the bridges
- app-alive            the app's heartbeat (epoch ms), read by the bridges
- launch.json          how a bridge starts the app (written by setup)
- models/              speech models
- logs/                diagnostics
"""

from __future__ import annotations

import os
import sys
from pathlib import Path


def data_root() -> Path:
    override = os.environ.get("AGENT_ORBS_HOME")
    if override:
        return Path(override)
    if sys.platform == "win32":
        return Path(os.environ.get("LOCALAPPDATA") or Path.home() / "AppData" / "Local") / "AgentOrbs"
    if sys.platform == "darwin":
        return Path.home() / "Library" / "Application Support" / "AgentOrbs"
    return Path(os.environ.get("XDG_DATA_HOME") or Path.home() / ".local" / "share") / "agent-orbs"


def venv_python(venv: Path, windowed: bool = False) -> Path:
    if sys.platform == "win32":
        return venv / "Scripts" / ("pythonw.exe" if windowed else "python.exe")
    return venv / "bin" / "python"


REPO = Path(__file__).resolve().parents[2]
ROOT = data_root()
SESSIONS = ROOT / "sessions"
JOINED = ROOT / "joined"
INBOX = ROOT / "inbox"
NOTES = ROOT / "notes"
ATTACHMENTS = ROOT / "attachments"
REQUESTS = ROOT / "requests"  # new sessions asked for from the phone, for one orb's bridge to start
RELAY = ROOT / "relay"  # messages for sleeping orbs, for one awake orb's bridge to pass on to their thread
HISTORY = ROOT / "history"
SAID = ROOT / "said"  # my laptop dictations' recordings, per orb: the phone shows them as voice messages
ARTIFACTS = ROOT / "artifacts"  # files orbs sent to the phone (artifacts.py)
VOICE_CACHE = ROOT / "voice-cache"
MODELS = ROOT / "models"
LOGS = ROOT / "logs"
APP_STATE = ROOT / "app-state.json"
CONFIG = ROOT / "config.json"
ALIVE = ROOT / "app-alive"
LAUNCH = ROOT / "launch.json"
LAUNCHED = ROOT / "app-launched"  # when a bridge last started the app (epoch ms)
LOCK = ROOT / "app.lock"
VOICES = ROOT / "voices"  # <voice>-ref.wav + <voice>-ref.txt: a cloned voice's anchor
MING = ROOT / "ming"  # Ming 3.0 TTS: .venv (PyTorch CUDA), repo (code), model
MING_PYTHON = venv_python(MING / ".venv")
MING_REPO = MING / "repo"
MING_MODEL = MING / "model"
MING_WORKER = REPO / "voice" / "ming_worker.py"


def ensure() -> None:
    for folder in (ROOT, SESSIONS, JOINED, INBOX, NOTES, MODELS, LOGS, VOICES):
        folder.mkdir(parents=True, exist_ok=True)
