"""The hook bridge: agents that run a command on their lifecycle events
(Codex, Claude Code) report a session's state to its orb through this.

    python -m agent_orbs.bridge.hook codex        < event JSON on stdin
    python -m agent_orbs.bridge.hook claude-code  < event JSON on stdin

Events used: SessionStart, UserPromptSubmit, PreToolUse (questions and
plans), PermissionRequest, PostToolUse, Notification, Stop, Interrupt,
PreCompact/PostCompact, SessionEnd. Only UserPromptSubmit answers (with
the orb instructions as additional context); every other event is silent,
and a session without an orb costs one file check.

The spoken version comes through the MCP server (bridge/mcp.py). Dictated
text goes through the clipboard: these agents take no prompt from outside.
"""

from __future__ import annotations

import json
import sys
import uuid
from pathlib import Path

from . import common
from .common import is_joined, load_session, locked, now_ms, save_session

def _identity(state: dict, agent: str, sid: str, cwd: str) -> dict:
    from .. import procs  # psutil: only for sessions with an orb

    found = procs.agent_process()
    bridge = state.setdefault("bridge", {})
    state.update(
        {
            "id": sid,
            "agent": agent,
            "title": common.joined_name(sid) or bridge.get("modelTitle", ""),
            "folder": common.folder_name(cwd) or state.get("folder", ""),
            "cwd": cwd or state.get("cwd", ""),
            "dictation": "clipboard",  # these agents take no prompt from outside
        }
    )
    if found:
        state["pid"], state["pidStarted"] = found
    for key, empty in (("working", False), ("waiting", None), ("lastPrompt", ""), ("replyId", None),
                       ("replyText", ""), ("spoken", None)):
        state.setdefault(key, empty)
    return state


def _session_line(sid: str) -> str:
    return f'When you call `{common.TOOL}`, pass `session: "{sid}"` (this session\'s orb).'


def last_reply_from_transcript(path: str) -> str:
    """The final reply of the last turn in a Claude Code transcript: the text
    the assistant wrote after its last tool call."""
    reply: list[str] = []
    try:
        lines = Path(path).read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError:
        return ""
    for line in lines[-400:]:
        try:
            entry = json.loads(line)
        except ValueError:
            continue
        message = entry.get("message") if isinstance(entry, dict) else None
        content = message.get("content") if isinstance(message, dict) else None
        if entry.get("type") == "user":
            if isinstance(content, str) or (
                isinstance(content, list) and any(isinstance(c, dict) and c.get("type") == "text" for c in content)
            ):
                reply = []  # a new prompt
        elif entry.get("type") == "assistant" and isinstance(content, list):
            for block in content:
                if not isinstance(block, dict):
                    continue
                if block.get("type") == "tool_use":
                    reply = []
                elif block.get("type") == "text" and str(block.get("text", "")).strip():
                    reply.append(str(block["text"]).strip())
    return "\n\n".join(reply)


def on_prompt(agent: str, sid: str, cwd: str, data: dict) -> dict | None:
    prompt = str(data.get("prompt") or "")
    orb = common.parse_orb(prompt)
    if orb and orb["leave"]:
        if is_joined(sid):
            common.leave(sid)
            note = f"The user removed this session's orb ($orb off). Acknowledge in one short line; don't call `{common.TOOL}` any more."
            return {"hookSpecificOutput": {"hookEventName": "UserPromptSubmit", "additionalContext": note}}
        return None
    if orb:
        common.join(sid, orb["name"], cwd)
    if not is_joined(sid):
        return None
    with locked(sid):
        state = _identity(load_session(sid), agent, sid, cwd)
        bridge = state["bridge"]
        state.update(working=True, waiting=None)
        if not orb:
            state["lastPrompt"] = prompt.strip()[:600]
        bridge["turnId"] = str(data.get("turn_id") or uuid.uuid4().hex)
        if bridge.get("instructed") and not orb:
            note = f"{common.REMINDER} {_session_line(sid)}"
        else:
            note = f"{common.instructions().replace('{orb}', sid)}\n\n{_session_line(sid)}"
            if orb:
                note += "\n\nThe user has just given this session an orb ($orb). Acknowledge it in one short line."
        bridge["instructed"] = True
        state["heartbeat"] = 0
        save_session(sid, state)
    from ..launch import ensure_app

    ensure_app()
    return {"hookSpecificOutput": {"hookEventName": "UserPromptSubmit", "additionalContext": note}}


def on_event(agent: str, event: str, sid: str, cwd: str, data: dict) -> None:
    if event == "SessionEnd":
        common.session_path(sid).unlink(missing_ok=True)  # the orb comes back if it is resumed
        return
    with locked(sid):
        state = _identity(load_session(sid), agent, sid, cwd)
        bridge = state["bridge"]
        tool = str(data.get("tool_name") or "")
        args = data.get("tool_input") if isinstance(data.get("tool_input"), dict) else {}
        if event == "SessionStart":
            if data.get("source") in ("compact", "clear"):
                bridge["instructed"] = False
        elif event in ("PreCompact", "PostCompact"):
            bridge["instructed"] = False
        elif event == "PreToolUse" and tool in ("AskUserQuestion", "ExitPlanMode"):
            state["waiting"] = common.describe_ask(tool, args, now_ms())
        elif event == "PermissionRequest":
            state["waiting"] = {"what": "permission prompt", "since": now_ms(), "detail": common.tool_detail(tool, args)}
        elif event == "PostToolUse":
            state["waiting"] = None
        elif event == "Notification":
            kind = str(data.get("notification_type") or "")
            if kind == "permission_prompt" and not state.get("waiting"):
                state["waiting"] = {"what": "permission prompt", "since": now_ms(), "detail": ""}
            elif kind == "elicitation_dialog" and not state.get("waiting"):
                state["waiting"] = {"what": "input needed", "since": now_ms()}
            elif kind == "idle_prompt":
                state.update(working=False, waiting=None)
        elif event == "Interrupt":
            state.update(working=False, waiting=None)
        elif event == "Stop":
            turn = bridge.get("turnId") or str(data.get("turn_id") or uuid.uuid4().hex)
            text = str(data.get("last_assistant_message") or "")
            if not text and data.get("transcript_path"):
                text = last_reply_from_transcript(str(data["transcript_path"]))
            state.update(working=False, waiting=None, replyId=turn, replyText=text[:12_000])
            spoken = state.get("spoken")
            if isinstance(spoken, dict) and spoken.get("turnId") == "pending":
                spoken["turnId"] = turn
        save_session(sid, state)
    if event == "SessionStart":
        from ..launch import ensure_app

        ensure_app()


def handle(agent: str, data: dict) -> dict | None:
    event = str(data.get("hook_event_name") or "")
    sid = str(data.get("session_id") or "")
    cwd = str(data.get("cwd") or "")
    if not sid:
        return None
    if event == "UserPromptSubmit":
        return on_prompt(agent, sid, cwd, data)
    if is_joined(sid):
        on_event(agent, event, sid, cwd, data)
    return None


def main(argv: list[str]) -> int:
    agent = argv[1] if len(argv) > 1 else "agent"
    try:
        data = json.loads(sys.stdin.buffer.read().decode("utf-8") or "{}")
    except ValueError:
        return 0
    try:
        answer = handle(agent, data if isinstance(data, dict) else {})
    except Exception as exc:  # noqa: BLE001 - never block the agent over an orb
        print(f"agent-orbs: {exc}", file=sys.stderr)
        return 0
    if answer:
        sys.stdout.write(json.dumps(answer))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
