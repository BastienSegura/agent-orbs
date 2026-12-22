"""What every bridge shares: the orb instructions, `$orb` parsing, and the
session files of docs/protocol.md. Standard library only, so a hook starts
fast."""

from __future__ import annotations

import contextlib
import json
import os
import re
import time
from pathlib import Path
from typing import Any, Iterator

from .. import paths

TOOL = "orb_say"

COMMON = f"""# Agent orb (spoken answers)

The user follows this session through a floating orb on their screen. When they click it, it reads aloud a short spoken version of your answer.

At the end of every turn, as your last step before the final written reply, call the `{TOOL}` tool once with that spoken version:
- 1 to 3 short sentences of plain spoken English, written for the ear.
- No markdown, lists, file paths, code, URLs, commit hashes or other IDs: name things in words instead ("the orb notes", "the last commit").
- Lead with the outcome. When the user must decide something, end with one short question.
- On your first call, also pass `title`: 1 to 3 words naming the project or general area this session works on (like "WoW add-ons" or "Agent orbs"), not the task of the moment. Pass it again only if the session moves to another project.
The written reply stays complete and unchanged. Never play audio yourself: the orb plays only when the user clicks it.

Prompts the user speaks to the orb (on the laptop or the phone) reach you as speech transcriptions, and so do the "I also said" notes before a prompt. A word or sentence may be misheard: if something reads oddly or could mean two things, ask before acting on it ("Did you mean …?"), rather than guessing.

The user may ask, often by voice, to change this orb itself: its radio or cave effect (0 to 100 %), the light voice, auto speak, its size, colour or name. Do it at once, without asking them to open its menu: `curl -s -X POST -H "X-Orbs: 1" -H "Content-Type: application/json" http://127.0.0.1:8787/api/orbs/{{orb}}/settings -d '{{"fx":{{"cave":40}}}}'` (GET the same address reads them; every key is in the agent-orbs README, "Changing an orb by voice")."""

STYLES = {
    "butler": """Speaking style for the spoken version: a calm, very polite British butler.
- The fact or outcome first, in one short sentence; no lead-in, recap or method.
- A status update is a few words; a closing is one to three short sentences; the rest stays written.
- Composed, never chatty or enthusiastic: "Certainly.", "Done.", "I'm afraid the pipeline failed.", "If I may, ...".
- Flag a risk, or something the user must know but did not ask, once: "One caution: auto merge is on."
- A decision becomes one short closing question: "Shall I post it?"
- Say "sir" at most once per line.
Examples: "Done, sir. The three prompts are open, each in its own block." / "The review is back, sir. Nothing is blocking, with one caution on the delivery step. Shall I draft the comment?\"""",
    "standard": """Speaking style for the spoken version: a friendly colleague. Plain and direct, outcome first, then the one thing that matters next; up to five short sentences when the answer needs them.""",
}

REMINDER = f"(Orb on: end this turn with one `{TOOL}` call holding the spoken version, in the style given earlier.)"


def read_json(path: Path) -> Any | None:
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None


def write_json(path: Path, value: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(f"{path.name}.{os.getpid()}.tmp")
    try:
        tmp.write_text(json.dumps(value, ensure_ascii=False, indent=1), encoding="utf-8")
        for attempt in range(5):
            try:
                os.replace(tmp, path)
                return
            except PermissionError:  # Windows: someone has the file open for a moment
                if attempt == 4:
                    raise
                time.sleep(0.05 * (attempt + 1))
    finally:
        tmp.unlink(missing_ok=True)  # never leave a temp file behind


def now_ms() -> int:
    return int(time.time() * 1000)


# ------------------------------------------------------------ instructions


def profile_name() -> str:
    config = read_json(paths.CONFIG) or {}
    name = config.get("profile") if isinstance(config, dict) else None
    return name if isinstance(name, str) and name else "butler"


def styles() -> dict[str, str]:
    """The built-in styles, and any profile in config.json with its own `style`."""
    found = dict(STYLES)
    config = read_json(paths.CONFIG) or {}
    for name, profile in (config.get("profiles") or {}).items() if isinstance(config, dict) else ():
        if isinstance(profile, dict) and isinstance(profile.get("style"), str) and profile["style"].strip():
            found[name] = profile["style"].strip()
    return found


def instructions(profile: str | None = None) -> str:
    known = styles()
    return f"{COMMON}\n\n{known.get(profile or profile_name(), known['butler'])}"


def write_instructions() -> None:
    """instructions.json, read by the bridges that are not written in Python."""
    write_json(
        paths.ROOT / "instructions.json",
        {"profiles": {name: instructions(name) for name in styles()}, "reminder": REMINDER, "tool": TOOL},
    )


# ------------------------------------------------------------ $orb


def parse_orb(raw: str) -> dict | None:
    """`$orb`, `$orb Some name` (the whole prompt), `$orb "Some name"` (anywhere)
    or `$orb off`; "dollar orb" when dictated. None when the prompt has none."""
    text = re.sub(r"\bdollar\s+orb\b", "$orb", raw, flags=re.IGNORECASE)
    if not re.search(r"(^|\s)\$orb\b", text, re.IGNORECASE):
        return None
    if re.search(r"(^|\s)\$orb\s+off\b", text, re.IGNORECASE):
        return {"leave": True, "name": ""}
    quoted = re.search(r"\$orb\s+[\"“']([^\"”'\n]{1,40})[\"”']", text, re.IGNORECASE)
    if quoted:
        return {"leave": False, "name": quoted.group(1).strip()}
    whole = re.fullmatch(r"\$orb(?:\s+(.+?))?[.!]?", text.strip(), re.IGNORECASE | re.DOTALL)
    rest = (whole.group(1) or "").strip() if whole else ""
    words = rest.split()
    is_name = 0 < len(words) <= 4 and "\n" not in rest and len(rest) <= 40
    return {"leave": False, "name": rest if is_name else ""}


# ------------------------------------------------------------ what a session waits on


def tool_detail(tool: str, args: dict) -> str:
    """What a tool call is about, for a permission prompt: a few plain words."""

    def text(key: str) -> str:
        value = args.get(key)
        return value.strip() if isinstance(value, str) else ""

    lowered = tool.lower()
    if lowered in ("bash", "powershell", "shell", "exec_command", "local_shell") or "command" in args:
        what = text("description")
        if what:
            return f"run a command: {what[0].lower()}{what[1:]}"
        command = args.get("command")
        if isinstance(command, list):
            command = " ".join(str(c) for c in command)
        first = str(command or "").strip().split()
        return f"run {first[0]}" if first else "run a command"
    if lowered in ("edit", "write", "notebookedit", "apply_patch", "multiedit"):
        name = Path(text("file_path") or text("notebook_path") or text("path")).name
        return f"edit {name}" if name else "edit files"
    if lowered in ("webfetch", "web_fetch"):
        host = re.sub(r"^[a-z]+://", "", text("url"), flags=re.IGNORECASE).split("/")[0]
        return f"open a page on {host}" if host else "open a web page"
    if lowered in ("websearch", "web_search"):
        return "search the web"
    return f"use {tool.split('__')[-1].replace('_', ' ')}"


def describe_ask(tool: str, args: dict, since: int) -> dict:
    """A question or a plan put to the user."""
    if tool == "ExitPlanMode":
        return {"what": "plan", "since": since, "question": "Shall I go ahead with the plan?"}
    questions = args.get("questions") if isinstance(args.get("questions"), list) else []
    first = questions[0] if questions and isinstance(questions[0], dict) else {}
    options = [str(o.get("label", "")) for o in first.get("options") or [] if isinstance(o, dict) and o.get("label")]
    question = str(first.get("question") or "").strip()
    if len(questions) > 1:
        question += f" (and {len(questions) - 1} more)"
    return {"what": "question", "since": since, "question": question, "options": options}


# ------------------------------------------------------------ session files


def session_path(sid: str) -> Path:
    return paths.SESSIONS / f"{sid}.json"


def joined_path(sid: str) -> Path:
    return paths.JOINED / f"{sid}.json"


def is_joined(sid: str) -> bool:
    return joined_path(sid).exists()


@contextlib.contextmanager
def locked(sid: str, timeout: float = 2.0) -> Iterator[None]:
    """One writer at a time for a session's file (hooks may run side by side)."""
    lock = paths.SESSIONS / f"{sid}.lock"
    lock.parent.mkdir(parents=True, exist_ok=True)
    deadline = time.monotonic() + timeout
    fd = None
    while fd is None:
        try:
            fd = os.open(lock, os.O_CREAT | os.O_EXCL | os.O_WRONLY)
        except FileExistsError:
            try:
                if time.time() - lock.stat().st_mtime > 10:  # left by a crashed writer
                    lock.unlink(missing_ok=True)
                    continue
            except OSError:
                pass
            if time.monotonic() > deadline:
                break  # better a rare lost update than a stuck agent
            time.sleep(0.02)
    try:
        yield
    finally:
        if fd is not None:
            os.close(fd)
            lock.unlink(missing_ok=True)


def load_session(sid: str) -> dict:
    data = read_json(session_path(sid))
    return data if isinstance(data, dict) else {}


def save_session(sid: str, state: dict) -> None:
    write_json(session_path(sid), state)


def folder_name(cwd: str) -> str:
    return Path(cwd.rstrip("/\\")).name if cwd else ""


def join(sid: str, name: str, cwd: str) -> None:
    record = read_json(joined_path(sid)) or {}
    write_json(joined_path(sid), {"id": sid, "name": name or record.get("name", ""), "cwd": cwd, "at": now_ms()})


def leave(sid: str) -> None:
    for path in (joined_path(sid), session_path(sid)):
        path.unlink(missing_ok=True)


def joined_name(sid: str) -> str:
    record = read_json(joined_path(sid)) or {}
    return str(record.get("name") or "")
