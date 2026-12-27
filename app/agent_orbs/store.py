"""Reading the session files bridges write, and keeping the app's own state."""

from __future__ import annotations

import json
import logging
import os
import re
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from . import paths, procs

log = logging.getLogger("orbs.store")

STALE_AFTER_S = 150  # no heartbeat for this long: the session is gone

DEFAULT_CONFIG: dict[str, Any] = {
    "profile": "butler",
    "profiles": {
        "butler": {"voice": "george", "lang": "en-gb", "speed": 1.0},  # cloned from voices/george-ref.wav
        "standard": {"voice": "am_puck", "lang": "en-us", "speed": 1.1},
    },
    # Each orb gets one of these voices at random, kept (English Kokoro voices, on the processor, so they
    # stay themselves while a game holds the GPU); its agent can change it ("voice" setting). The owner's
    # favourites from a trial of all 28 (26/12/2026).
    "voices": ["af_heart", "af_nova", "af_sarah", "am_liam", "am_echo", "bm_daniel", "bm_lewis", "bm_george"],
    "chime": "breath",  # breath, bell, drop or off
    "private": False,
    "wake": 0.65,  # seconds a sleeping sound device gets before the first sound
    "theme": "clouds",  # clouds, spiral, or random (per orb)
    "palette": "classic",  # classic or executive
    "phone": {"enabled": False, "port": 8787},  # the phone web app (docs/phone.md)
    "controller": True,  # the Xbox button drives the orbs (Windows)
}


def read_json(path: Path) -> Any | None:
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return None
    except (OSError, ValueError) as exc:  # half-written file: try again next poll
        log.debug("unreadable %s: %s", path.name, exc)
        return None


def write_json(path: Path, value: Any) -> None:
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(json.dumps(value, ensure_ascii=False, indent=1), encoding="utf-8")
    os.replace(tmp, path)


@dataclass
class Session:
    """One followed agent session, as its bridge last described it."""

    id: str
    title: str = ""
    folder: str = ""
    working: bool = False
    agents: int = 0  # its agents still at work once the turn has ended (background subagents)
    waiting: str | None = None  # what it waits on: question, plan, permission prompt, input needed
    waiting_since: int = 0
    waiting_question: str = ""
    waiting_options: list = field(default_factory=list)
    waiting_detail: str = ""  # for a permission: what it wants to do
    last_prompt: str = ""
    prompt_at: int = 0  # when the user sent it (epoch ms); 0: the bridge doesn't say
    # the bridge keeps each answer's own prompt, turn by turn: then these are the truth
    prompts_per_turn: bool = False
    turn_prompt: str = ""  # what the running turn began with ("": not started by the user)
    turn_prompt_at: int = 0
    reply_prompt: str = ""  # the prompt of the answer in reply_id ("": a turn the user didn't start)
    reply_prompt_at: int = 0
    reply_id: str | None = None
    reply_text: str = ""
    spoken_id: str | None = None  # turn the spoken version belongs to
    spoken_text: str = ""
    heartbeat: int = 0  # epoch ms; 0: the bridge keeps no heartbeat
    doing: dict = field(default_factory=dict)  # while it works: the step under way, the last action
    agent: str = ""  # claude-code, codex, opencode, ...
    app: str = ""  # the app that shows the session, for "Open session"
    pid: int = 0  # the agent's process, when the bridge knows it
    pid_started: float | None = None
    dictation: str = "clipboard"  # inbox: the bridge submits dictated text
    keeps_notes: bool = False  # the bridge puts notes in front of the next prompt
    raw: dict = field(default_factory=dict)

    @classmethod
    def from_json(cls, data: dict) -> "Session":
        spoken = data.get("spoken") or {}
        waiting = data.get("waiting") or {}
        return cls(
            id=str(data.get("id", "")),
            title=str(data.get("title") or ""),
            folder=str(data.get("folder") or ""),
            working=bool(data.get("working")),
            agents=max(0, int(data.get("agents") or 0)),
            waiting=(waiting.get("what") or "input needed") if waiting else None,
            waiting_since=int(waiting.get("since") or 0) if waiting else 0,
            waiting_question=str(waiting.get("question") or "") if waiting else "",
            waiting_options=[str(o) for o in (waiting.get("options") or [])] if waiting else [],
            waiting_detail=str(waiting.get("detail") or "") if waiting else "",
            last_prompt=str(data.get("lastPrompt") or ""),
            prompt_at=int(data.get("promptAt") or 0),
            prompts_per_turn=data.get("promptsPerTurn") is True,
            turn_prompt=str((data.get("turnPrompt") or {}).get("text") or ""),
            turn_prompt_at=int((data.get("turnPrompt") or {}).get("at") or 0),
            reply_prompt=str((data.get("replyPrompt") or {}).get("text") or ""),
            reply_prompt_at=int((data.get("replyPrompt") or {}).get("at") or 0),
            reply_id=data.get("replyId"),
            reply_text=str(data.get("replyText") or ""),
            spoken_id=spoken.get("turnId"),
            spoken_text=str(spoken.get("text") or ""),
            heartbeat=int(data.get("heartbeat") or 0),
            doing=dict(data["doing"]) if isinstance(data.get("doing"), dict) else {},
            agent=str(data.get("agent") or ""),
            app=str(data.get("app") or ""),
            pid=int(data.get("pid") or 0),
            pid_started=float(data["pidStarted"]) if data.get("pidStarted") else None,
            dictation="inbox" if data.get("dictation") == "inbox" else "clipboard",
            keeps_notes=data.get("notes") is True,
            raw=data,
        )

    @property
    def is_stale(self) -> bool:
        """Gone without saying so: no heartbeat for a while, or its agent's
        process has ended."""
        if self.heartbeat and (time.time() * 1000 - self.heartbeat) > STALE_AFTER_S * 1000:
            return True
        return bool(self.pid) and not procs.alive(self.pid, self.pid_started)

    @property
    def display_title(self) -> str:
        return self.title or self.folder or "Agent session"


class SessionFolder:
    """Polls sessions\\*.json and reports what changed."""

    def __init__(self) -> None:
        self._mtimes: dict[str, float] = {}
        self.sessions: dict[str, Session] = {}

    def poll(self) -> tuple[list[Session], list[str]]:
        """Returns (sessions new or changed, ids gone)."""
        seen: set[str] = set()
        changed: list[Session] = []
        for path in paths.SESSIONS.glob("*.json"):
            sid = path.stem
            seen.add(sid)
            try:
                mtime = path.stat().st_mtime
            except OSError:
                continue
            if self._mtimes.get(sid) == mtime:
                continue
            data = read_json(path)
            if not isinstance(data, dict):
                continue
            self._mtimes[sid] = mtime
            session = Session.from_json(data)
            session.id = session.id or sid
            self.sessions[sid] = session
            changed.append(session)
        gone = [sid for sid in list(self.sessions) if sid not in seen]
        for sid in gone:
            self.sessions.pop(sid, None)
            self._mtimes.pop(sid, None)
        return changed, gone


class AppState:
    """Colour, size, place and heard reply per session; kept across restarts."""

    def __init__(self) -> None:
        data = read_json(paths.APP_STATE) or {}
        self.sessions: dict[str, dict] = data.get("sessions", {}) if isinstance(data, dict) else {}
        self._dirty = False

    def get(self, sid: str) -> dict:
        return self.sessions.setdefault(sid, {})

    def set(self, sid: str, **values: Any) -> None:
        entry = self.get(sid)
        for key, value in values.items():
            if entry.get(key) != value:
                entry[key] = value
                self._dirty = True

    def drop_positions(self) -> None:
        for entry in self.sessions.values():
            if entry.pop("pos", None) is not None:
                self._dirty = True

    def save(self, force: bool = False) -> None:
        if not (self._dirty or force):
            return
        # keep the file small: forget sessions unseen for 60 days
        cutoff = time.time() - 60 * 86400
        self.sessions = {k: v for k, v in self.sessions.items() if v.get("seen", time.time()) > cutoff}
        write_json(paths.APP_STATE, {"sessions": self.sessions})
        self._dirty = False


class Config:
    def __init__(self) -> None:
        data = read_json(paths.CONFIG)
        merged = json.loads(json.dumps(DEFAULT_CONFIG))
        if isinstance(data, dict):
            merged.update({k: v for k, v in data.items() if k != "profiles"})
            for name, prof in (data.get("profiles") or {}).items():
                merged["profiles"].setdefault(name, {}).update(prof)
        self.data = merged
        if data is None:
            self.save()

    @property
    def profile_name(self) -> str:
        name = self.data.get("profile", "butler")
        return name if name in self.data["profiles"] else "butler"

    @property
    def profile(self) -> dict:
        return self.data["profiles"][self.profile_name]

    @property
    def wake(self) -> float:
        """Seconds the sound device gets to wake before the first sound (0-2)."""
        try:
            return min(2.0, max(0.0, float(self.data.get("wake", 0.65))))
        except (TypeError, ValueError):
            return 0.65

    @property
    def voice_pool(self) -> list[str]:
        """The voices an orb may be given at random (config "voices"); empty: none, the usual voices."""
        pool = self.data.get("voices")
        if not isinstance(pool, list):
            return []
        return [v for v in pool if isinstance(v, str) and re.fullmatch(r"[ab][fm]_[a-z]+", v)]

    def set(self, key: str, value: Any) -> None:
        self.data[key] = value
        self.save()

    def save(self) -> None:
        write_json(paths.CONFIG, self.data)
