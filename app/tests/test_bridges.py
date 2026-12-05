"""The hook bridge, the MCP server and connect, with the payloads Codex and
Claude Code send."""

import json

import pytest

from agent_orbs import launch, paths, procs
from agent_orbs.bridge import common, hook, mcp


@pytest.fixture(autouse=True)
def clean(monkeypatch):
    paths.ensure()
    for folder in (paths.SESSIONS, paths.JOINED, paths.INBOX):
        for f in folder.glob("*"):
            f.unlink()
    started = []
    monkeypatch.setattr(launch, "ensure_app", lambda: started.append(1) or True)
    yield started


def event(name, sid="s1", **fields):
    return {"hook_event_name": name, "session_id": sid, "cwd": "/work/agent-orbs", "transcript_path": "", **fields}


def session(sid="s1"):
    return json.loads((paths.SESSIONS / f"{sid}.json").read_text(encoding="utf-8"))


def test_parse_orb():
    assert common.parse_orb("fix the tests") is None
    assert common.parse_orb("$orb") == {"leave": False, "name": ""}
    assert common.parse_orb("$orb Life backlog") == {"leave": False, "name": "Life backlog"}
    assert common.parse_orb('please $orb "Release notes" and go') == {"leave": False, "name": "Release notes"}
    assert common.parse_orb("$orb please look at the failing build in the api") == {"leave": False, "name": ""}
    assert common.parse_orb("Dollar orb off.") == {"leave": True, "name": ""}


def test_a_session_without_an_orb_is_left_alone(clean):
    assert hook.handle("codex", event("UserPromptSubmit", prompt="hello")) is None
    hook.handle("codex", event("Stop", last_assistant_message="Hi."))
    assert not list(paths.SESSIONS.glob("*.json")) and not clean


def test_codex_turn_with_orb_say(clean):
    answer = hook.handle("codex", event("UserPromptSubmit", prompt="$orb Release", turn_id="t1"))
    context = answer["hookSpecificOutput"]["additionalContext"]
    assert "orb_say" in context and 'session: "s1"' in context and "just given this session an orb" in context
    assert clean == [1]
    state = session()
    assert state["working"] and state["title"] == "Release" and state["agent"] == "codex"
    assert state["dictation"] == "clipboard" and state["folder"] == "agent-orbs"
    assert state["pid"] == procs.agent_process()[0]

    reply = mcp.answer({"jsonrpc": "2.0", "id": 3, "method": "tools/call",
                        "params": {"name": "orb_say", "arguments": {"text": "Done, sir.", "session": "s1"}}})
    assert "Handed to the orb" in reply["result"]["content"][0]["text"]
    hook.handle("codex", event("Stop", turn_id="t1", last_assistant_message="All done.\n\n- three files"))
    state = session()
    assert not state["working"] and state["replyId"] == "t1"
    assert state["spoken"] == {"turnId": "t1", "text": "Done, sir."}
    assert state["replyText"].startswith("All done.")

    second = hook.handle("codex", event("UserPromptSubmit", prompt="and the docs?", turn_id="t2"))
    assert second["hookSpecificOutput"]["additionalContext"].startswith("(Orb on:")
    assert session()["lastPrompt"] == "and the docs?"


def test_codex_permission_then_tool_runs(clean):
    hook.handle("codex", event("UserPromptSubmit", prompt="$orb"))
    hook.handle("codex", event("PermissionRequest", tool_name="Bash", tool_input={"command": "git push origin main"}))
    assert session()["waiting"]["what"] == "permission prompt"
    assert session()["waiting"]["detail"] == "run git"
    hook.handle("codex", event("PostToolUse", tool_name="Bash", tool_input={}))
    assert session()["waiting"] is None and session()["working"]


def test_claude_question_and_transcript_reply(clean, tmp_path):
    transcript = tmp_path / "t.jsonl"
    lines = [
        {"type": "user", "message": {"role": "user", "content": "check the build"}},
        {"type": "assistant", "message": {"content": [{"type": "text", "text": "Looking."}, {"type": "tool_use", "name": "Bash"}]}},
        {"type": "user", "message": {"content": [{"type": "tool_result", "content": "ok"}]}},
        {"type": "assistant", "message": {"content": [{"type": "text", "text": "The build is green."}]}},
    ]
    transcript.write_text("\n".join(json.dumps(x) for x in lines), encoding="utf-8")
    hook.handle("claude-code", event("UserPromptSubmit", prompt="$orb"))
    ask = {"questions": [{"question": "Which branch?", "options": [{"label": "main"}, {"label": "dev"}]}]}
    hook.handle("claude-code", event("PreToolUse", tool_name="AskUserQuestion", tool_input=ask))
    assert session()["waiting"]["question"] == "Which branch?"
    assert session()["waiting"]["options"] == ["main", "dev"]
    hook.handle("claude-code", event("PostToolUse", tool_name="AskUserQuestion", tool_input=ask))
    hook.handle("claude-code", event("Stop", transcript_path=str(transcript)))
    state = session()
    assert state["replyText"] == "The build is green." and not state["working"]


def test_orb_say_finds_its_session_by_process(clean):
    hook.handle("claude-code", event("UserPromptSubmit", prompt="$orb"))
    text = mcp.orb_say({"text": "Certainly.", "title": "Build check"})
    assert "Handed" in text
    state = session()
    assert state["spoken"]["text"] == "Certainly." and state["title"] == "Build check"


def test_orb_off_and_session_end(clean):
    hook.handle("codex", event("UserPromptSubmit", prompt="$orb"))
    hook.handle("codex", event("SessionEnd"))
    assert not (paths.SESSIONS / "s1.json").exists() and (paths.JOINED / "s1.json").exists()
    answer = hook.handle("codex", event("UserPromptSubmit", prompt="$orb off"))
    assert "removed" in answer["hookSpecificOutput"]["additionalContext"]
    assert not (paths.JOINED / "s1.json").exists()
    assert "no orb" in mcp.orb_say({"text": "Hello.", "session": "s1"})


def test_mcp_handshake():
    init = mcp.answer({"jsonrpc": "2.0", "id": 0, "method": "initialize", "params": {"protocolVersion": "2025-06-18"}})
    assert init["result"]["serverInfo"]["name"] == "agent-orbs"
    assert mcp.answer({"jsonrpc": "2.0", "method": "notifications/initialized"}) is None
    tools = mcp.answer({"jsonrpc": "2.0", "id": 1, "method": "tools/list"})["result"]["tools"]
    assert [t["name"] for t in tools] == ["orb_say"]
    assert mcp.answer({"jsonrpc": "2.0", "id": 2, "method": "nope"})["error"]["code"] == -32601


def test_a_dead_agent_ends_its_session():
    from agent_orbs.store import Session

    assert not Session(id="x", pid=procs.agent_process()[0]).is_stale
    assert Session(id="x", pid=2**22 + 12345).is_stale  # no such process


def test_connect_codex_and_claude(tmp_path, monkeypatch):
    from agent_orbs import connect

    paths.LAUNCH.write_text(json.dumps({"hook": ["/opt/orbs/python", "-m", "agent_orbs.bridge.hook"]}), encoding="utf-8")
    monkeypatch.setenv("CODEX_HOME", str(tmp_path / "codex"))
    monkeypatch.setenv("CLAUDE_CONFIG_DIR", str(tmp_path / "claude"))
    monkeypatch.setattr(connect.shutil, "which", lambda name: None)
    config = tmp_path / "codex" / "config.toml"
    config.parent.mkdir()
    config.write_text('model = "gpt-5"\n', encoding="utf-8")
    connect.connect_codex(remove=False)
    connect.connect_codex(remove=False)  # twice: still one block
    text = config.read_text(encoding="utf-8")
    assert text.startswith('model = "gpt-5"') and text.count(connect.TOML_BEGIN) == 1
    assert "[[hooks.Stop]]" in text and "command = '/opt/orbs/python -m agent_orbs.bridge.hook codex'" in text
    try:
        import tomllib
    except ImportError:  # pragma: no cover
        tomllib = None
    if tomllib:
        parsed = tomllib.loads(text)
        assert parsed["mcp_servers"]["agent-orbs"]["args"] == ["-m", "agent_orbs.bridge.mcp"]
        assert parsed["hooks"]["Stop"][0]["hooks"][0]["type"] == "command"
    connect.connect_codex(remove=True)
    assert config.read_text(encoding="utf-8") == 'model = "gpt-5"\n'

    settings = tmp_path / "claude" / "settings.json"
    settings.parent.mkdir()
    settings.write_text(json.dumps({"hooks": {"Stop": [{"hooks": [{"type": "command", "command": "say done"}]}]}}), encoding="utf-8")
    connect.connect_claude(remove=False)
    connect.connect_claude(remove=False)
    hooks = json.loads(settings.read_text(encoding="utf-8"))["hooks"]
    assert len(hooks["Stop"]) == 2 and hooks["Stop"][0]["hooks"][0]["command"] == "say done"
    assert hooks["PreToolUse"][0]["matcher"] == "AskUserQuestion|ExitPlanMode"
    connect.connect_claude(remove=True)
    assert json.loads(settings.read_text(encoding="utf-8"))["hooks"] == {"Stop": [{"hooks": [{"type": "command", "command": "say done"}]}]}


def test_write_json_retries_and_never_leaves_a_temp_file(monkeypatch):
    target = paths.ROOT / "probe.json"
    real, calls = common.os.replace, []

    def flaky(src, dst):
        calls.append(1)
        if len(calls) == 1:  # a reader has the file open for a moment
            raise PermissionError("in use")
        real(src, dst)

    monkeypatch.setattr(common.time, "sleep", lambda s: None)
    monkeypatch.setattr(common.os, "replace", flaky)
    common.write_json(target, {"a": 1})
    assert json.loads(target.read_text(encoding="utf-8")) == {"a": 1} and len(calls) == 2

    monkeypatch.setattr(common.os, "replace", lambda src, dst: (_ for _ in ()).throw(PermissionError("in use")))
    with pytest.raises(PermissionError):
        common.write_json(target, {"a": 2})
    assert not list(paths.ROOT.glob("probe.json.*.tmp"))
    target.unlink()
