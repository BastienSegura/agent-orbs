"""A minimal MCP server (stdio) with one tool, `orb_say`: the agent hands
its orb the spoken version of its answer. Used with the hook bridge.

    python -m agent_orbs.bridge.mcp

The session is the `session` argument the orb instructions give the agent;
failing that, the session whose agent process started this server.
"""

from __future__ import annotations

import json
import sys

from . import common
from .common import is_joined, load_session, locked, save_session

VERSION = "0.1.0"

TOOL_SPEC = {
    "name": common.TOOL,
    "title": "Orb",
    "description": (
        "Hands the floating orb a short spoken version of your final answer (1-3 plain sentences, written for "
        "the ear). The orb plays it only when the user clicks. Call it once per turn, as your last step before "
        "the written reply, only in a session whose orb instructions ask for it."
    ),
    "inputSchema": {
        "type": "object",
        "properties": {
            "text": {"type": "string", "description": "The spoken version: plain words, no markdown, paths, code, URLs or IDs."},
            "title": {"type": "string", "description": "2-5 words naming the session's topic; on the first call or when the topic changes."},
            "session": {"type": "string", "description": "This session's orb id, as the orb instructions give it."},
        },
        "required": ["text"],
        "additionalProperties": False,
    },
    "annotations": {"readOnlyHint": True, "openWorldHint": False},
}


def find_session(given: str) -> str | None:
    if given and is_joined(given):
        return given
    from .. import procs

    me = procs.agent_process()
    if me is None:
        return None
    for path in common.paths.SESSIONS.glob("*.json"):
        state = common.read_json(path) or {}
        if state.get("pid") == me[0] and is_joined(path.stem):
            return path.stem
    return None


def orb_say(args: dict) -> str:
    text = str(args.get("text") or "").strip()
    if not text:
        return "Nothing was sent: the spoken text was empty."
    sid = find_session(str(args.get("session") or "").strip())
    if sid is None:
        return "This session has no orb right now; nothing was sent."
    with locked(sid):
        state = load_session(sid)
        bridge = state.setdefault("bridge", {})
        title = str(args.get("title") or "").strip()[:60]
        if title:
            bridge["modelTitle"] = title
            state["title"] = common.joined_name(sid) or title
        state["spoken"] = {"turnId": bridge.get("turnId") or "pending", "text": text[:1200]}
        save_session(sid, state)
    return "Handed to the orb. It plays only when the user clicks it; nothing has been heard yet."


def answer(message: dict) -> dict | None:
    method = message.get("method")
    if "id" not in message:  # a notification
        return None
    reply: dict = {"jsonrpc": "2.0", "id": message["id"]}
    params = message.get("params") or {}
    if method == "initialize":
        reply["result"] = {
            "protocolVersion": params.get("protocolVersion") or "2025-06-18",
            "capabilities": {"tools": {"listChanged": False}},
            "serverInfo": {"name": "agent-orbs", "version": VERSION},
        }
    elif method == "tools/list":
        reply["result"] = {"tools": [TOOL_SPEC]}
    elif method == "tools/call":
        if params.get("name") != common.TOOL:
            reply["error"] = {"code": -32602, "message": f"Unknown tool: {params.get('name')}"}
        else:
            try:
                text = orb_say(params.get("arguments") or {})
                reply["result"] = {"content": [{"type": "text", "text": text}], "isError": False}
            except Exception as exc:  # noqa: BLE001
                reply["result"] = {"content": [{"type": "text", "text": f"The orb could not take it: {exc}"}], "isError": True}
    elif method == "ping":
        reply["result"] = {}
    else:
        reply["error"] = {"code": -32601, "message": f"Method not found: {method}"}
    return reply


def main() -> int:
    stdin = sys.stdin.buffer
    out = sys.stdout.buffer
    for raw in stdin:
        try:
            message = json.loads(raw.decode("utf-8"))
        except ValueError:
            continue
        if not isinstance(message, dict):
            continue
        reply = answer(message)
        if reply is not None:
            out.write(json.dumps(reply, ensure_ascii=False).encode("utf-8") + b"\n")
            out.flush()
    return 0


if __name__ == "__main__":
    sys.exit(main())
