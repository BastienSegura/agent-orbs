"""The phone web app's server: pairing, the orb list, voice, typed text and photos."""

import json
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

import numpy as np
import pytest

from agent_orbs import paths, phone, wake
from agent_orbs.phone import Pairing, PhoneServer, transcribe_long
from agent_orbs.stt import RATE
from test_dictation import flush, manager  # noqa: F401  (the fixture)
from test_manager import write_session


@pytest.fixture()
def server(manager, monkeypatch, tmp_path):
    monkeypatch.setattr(phone, "TOKENS", tmp_path / "phone.json")
    monkeypatch.setattr(phone, "tailscale_login", lambda: "")  # never the real Tailscale
    srv = PhoneServer(manager, 0)
    srv.pairing = Pairing(tmp_path / "phone.json")
    assert srv.start()
    manager.phone = srv
    yield srv
    srv.stop()
    manager.phone = None


def ask(srv, method, path, body=None, token=None, kind="application/json", host=None, headers=None, page=True,
        local=False):
    """A request from another thread, while this one runs the Qt side's jobs. As the phone's come, through
    tailscale serve (which adds X-Forwarded-For); local: straight from a program on this computer."""
    box = {}

    def go():
        req = urllib.request.Request(f"http://127.0.0.1:{srv.port}{path}", data=body, method=method)
        req.add_header("Content-Type", kind)
        if page:
            req.add_header("X-Orbs", "1")
        if not local:
            req.add_header("X-Forwarded-For", "100.64.0.2")
        for key, value in (headers or {}).items():
            req.add_header(key, value)
        if token:
            req.add_header("Authorization", f"Bearer {token}")
        if host:
            req.add_header("Host", host)
        try:
            with urllib.request.urlopen(req, timeout=20) as res:
                box["status"], box["body"], box["type"] = res.status, res.read(), res.headers.get("Content-Type")
        except urllib.error.HTTPError as err:
            box["status"], box["body"], box["type"] = err.code, err.read(), err.headers.get("Content-Type")

    thread = threading.Thread(target=go)
    thread.start()
    while thread.is_alive():
        srv.run_jobs()
        flush()
        thread.join(0.01)
    return box["status"], box["body"], box["type"]


def paired(srv):
    code = srv.pairing.new_code()
    status, body, _ = ask(srv, "POST", "/api/pair", json.dumps({"code": code}).encode())
    assert status == 200
    return json.loads(body)["token"]


def test_pairing_a_code_once_and_the_api_needs_the_token(server):
    assert ask(server, "GET", "/api/orbs")[0] == 401
    code = server.pairing.new_code()
    assert ask(server, "POST", "/api/pair", json.dumps({"code": "000000" if code != "000000" else "111111"}).encode())[0] == 403
    token = paired(server)
    assert ask(server, "GET", "/api/orbs", token=token)[0] == 200
    assert ask(server, "GET", "/api/orbs", token="forged")[0] == 401
    assert ask(server, "POST", "/api/pair", json.dumps({"code": code}).encode())[0] == 403  # used up


def test_five_wrong_codes_end_the_code(server):
    code = server.pairing.new_code()
    wrong = "123456" if code != "123456" else "654321"
    for _ in range(5):
        ask(server, "POST", "/api/pair", json.dumps({"code": wrong}).encode())
    assert ask(server, "POST", "/api/pair", json.dumps({"code": code}).encode())[0] == 403


def test_other_host_names_are_refused(server):
    token = paired(server)
    assert ask(server, "GET", "/api/orbs", token=token, host="evil.example")[0] == 403
    assert ask(server, "GET", "/api/orbs", token=token, host="laptop.tail1234.ts.net")[0] == 200


def test_the_page_its_manifest_and_icon(server):
    status, body, kind = ask(server, "GET", "/")
    assert status == 200 and b"<title>Orbs</title>" in body and kind.startswith("text/html")
    assert ask(server, "GET", "/manifest.webmanifest")[0] == 200
    status, body, kind = ask(server, "GET", "/icon-192.png")
    assert status == 200 and body[:4] == b"\x89PNG"


def test_the_orb_list(server, manager):
    write_session("p1", title="WoW add-ons", working=False, notes=True, replyId="t1",
                  spoken={"turnId": "t1", "text": "The bags are sorted."})
    manager._poll()
    flush()
    token = paired(server)
    orbs = json.loads(ask(server, "GET", "/api/orbs", token=token)[1])["orbs"]
    mine = next(o for o in orbs if o["id"] == "p1")
    assert mine["title"] == "WoW add-ons" and mine["state"] == "new" and mine["summary"] == "The bags are sorted."
    assert len(mine["colors"]) == 4 and mine["colors"][0].startswith("#")
    assert isinstance(mine["active"], int)


def test_audio_is_made_on_demand_then_played_and_heard(server, manager):
    write_session("p1", working=False, notes=True, replyId="t1", spoken={"turnId": "t1", "text": "Done."})
    manager._poll()
    flush()
    token = paired(server)
    item = manager.item_for(manager.folder.sessions["p1"])
    manager.audio.pop("p1", None)
    status, _body, _ = ask(server, "GET", "/api/orbs/p1/audio", token=token)
    assert status == 202  # being made
    manager.audio.setdefault("p1", {})[item.render_key] = np.zeros(2400, dtype=np.float32)
    status, body, kind = ask(server, "GET", "/api/orbs/p1/audio", token=token)
    assert status == 200 and kind == "audio/wav" and body[:4] == b"RIFF"
    assert manager.state.get("p1")["heard"] == "t1"


def test_speech_and_text_go_like_dictation(server, manager, monkeypatch):
    write_session("p1", working=False, notes=True)
    manager._poll()
    flush()
    (paths.INBOX / "p1.json").unlink(missing_ok=True)
    manager.clear_notes("p1")
    token = paired(server)
    monkeypatch.setattr(manager.transcriber, "text", lambda audio: "check the dollar orb bank")
    silence = np.zeros(RATE, dtype=np.int16).tobytes()
    status, body, _ = ask(server, "POST", "/api/orbs/p1/say", silence, token=token, kind="application/octet-stream")
    assert json.loads(body)["result"] == "empty" and not (paths.INBOX / "p1.json").exists()  # never "Yeah."
    pcm = (np.sin(np.linspace(0, 3000, RATE)) * 8000).astype(np.int16).tobytes()
    status, body, _ = ask(server, "POST", "/api/orbs/p1/say", pcm, token=token, kind="application/octet-stream")
    data = json.loads(body)
    assert status == 200 and data == {"result": "sent", "text": "check the $orb bank", "noteId": ""}
    assert "check the $orb bank" in (paths.INBOX / "p1.json").read_text(encoding="utf-8")
    (paths.INBOX / "p1.json").unlink()
    write_session("p1", working=True, notes=True)  # it works now: a note
    manager._poll()
    status, body, _ = ask(server, "POST", "/api/orbs/p1/text", json.dumps({"text": "and the reagents"}).encode(),
                          token=token)
    assert json.loads(body)["result"] == "note" and manager.note_count("p1") == 1


def test_a_voice_message_is_traced_where_it_ended_and_kept(server, manager, monkeypatch, caplog):
    write_session("p2", working=False, notes=True)
    manager._poll()
    flush()
    token = paired(server)
    monkeypatch.setattr(manager.transcriber, "text", lambda audio: "take the bags")
    t = np.arange(RATE * 3) / RATE  # 2 s of voice, then 1 s of nothing
    voice = np.where(t < 2, np.sin(2 * np.pi * 220 * t) * 8000, 0).astype(np.int16).tobytes()
    with caplog.at_level("INFO", logger="orbs.phone"):
        status, body, _ = ask(server, "POST", "/api/orbs/p2/say?end=released", voice, token=token,
                              kind="application/octet-stream")
    assert status == 200 and json.loads(body)["text"] == "take the bags"
    line = next(r.getMessage() for r in caplog.records if "phone speech for p2" in r.getMessage())
    assert "ended by released" in line and "voice 0.0-2.0 s" in line and "silent tail 1.0 s" in line and "3 words" in line
    kept = sorted((paths.LOGS / "phone-audio").glob("*-p2.wav"))
    assert kept and kept[-1].stat().st_size > RATE * 2 * 3
    from agent_orbs.phone import voice_profile
    assert voice_profile(np.zeros(RATE, dtype=np.float32)) == "no voice"
    (paths.INBOX / "p2.json").unlink(missing_ok=True)


def test_a_photo_waits_for_the_next_prompt(server, manager):
    write_session("p1", working=False, notes=True)
    manager._poll()
    flush()
    manager.clear_notes("p1")
    token = paired(server)
    status, body, _ = ask(server, "POST", "/api/orbs/p1/photo", b"\xff\xd8\xff fake jpeg", token=token, kind="image/jpeg")
    assert status == 200
    (_path, item), = manager.staged("p1")
    assert item["kind"] == "file" and item["image"] and item["path"].endswith(".jpg")


def test_long_speech_is_read_in_pieces_cut_at_pauses():
    voice = np.sin(np.linspace(0, 4000, RATE * 20)).astype(np.float32) * 0.3
    pause = np.zeros(RATE, dtype=np.float32)
    audio = np.concatenate([voice, voice, pause, voice, voice, pause, voice, voice])  # 2 min 2 s
    pieces = []

    def read(chunk):
        pieces.append(len(chunk) / RATE)
        return f"part{len(pieces)}"

    assert transcribe_long(read, audio) == "part1 part2 part3"
    assert all(p <= 60 for p in pieces) and abs(sum(pieces) - len(audio) / RATE) < 0.01


def test_through_tailscale_the_owner_needs_no_pairing(server):
    server.owners = {"me@example.com"}
    ts = "laptop.tail1234.ts.net"
    assert ask(server, "GET", "/api/orbs", host=ts, headers={"Tailscale-User-Login": "me@example.com"})[0] == 200
    assert ask(server, "GET", "/api/orbs", host=ts, headers={"Tailscale-User-Login": "someone@else.com"})[0] == 401
    # the identity only counts through Tailscale's own name
    assert ask(server, "GET", "/api/orbs", host="localhost", headers={"Tailscale-User-Login": "me@example.com"})[0] == 401


def test_the_owner_is_asked_again_until_tailscale_answers(manager, monkeypatch, tmp_path):
    # at Windows login the orbs start before Tailscale is up
    answers = iter(["", "", "me@example.com"])
    monkeypatch.setattr(phone, "tailscale_login", lambda: next(answers))
    srv = PhoneServer(manager, 0)
    srv.pairing = Pairing(tmp_path / "phone.json")
    waits = []
    monkeypatch.setattr(srv._stopping, "wait", lambda seconds: waits.append(seconds))
    srv._find_owner()
    assert srv.owners == {"me@example.com"} and waits == [5, 5]


def test_other_sites_in_the_same_browser_are_refused(server):
    token = paired(server)
    assert ask(server, "GET", "/api/orbs", token=token, page=False)[0] == 403  # no X-Orbs header
    assert ask(server, "GET", "/api/orbs", token=token, headers={"Origin": "https://evil.example"})[0] == 403
    assert ask(server, "GET", "/api/orbs", token=token, headers={"Sec-Fetch-Site": "cross-site"})[0] == 403
    assert ask(server, "GET", "/api/orbs", token=token, headers={"Origin": "http://127.0.0.1"})[0] == 200
    text = json.dumps({"text": "rm everything"}).encode()
    assert ask(server, "POST", "/api/orbs/x/text", text, token=token, kind="text/plain", page=False)[0] == 403


def test_waiting_for_a_change_and_the_android_app(server, manager, monkeypatch, tmp_path):
    token = paired(server)
    first = json.loads(ask(server, "GET", "/api/orbs", token=token)[1])
    assert first["sig"] and first["apk"] is False
    started = time.monotonic()
    again = json.loads(ask(server, "GET", f"/api/orbs?wait={first['sig']}&timeout=1.5", token=token)[1])
    assert again["sig"] == first["sig"] and time.monotonic() - started >= 1.4  # nothing changed: it waited
    write_session("w1", title="A new orb")
    manager._poll()
    changed = json.loads(ask(server, "GET", f"/api/orbs?wait={first['sig']}", token=token)[1])
    assert changed["sig"] != first["sig"] and any(o["id"] == "w1" for o in changed["orbs"])
    apk = tmp_path / "orbs.apk"
    monkeypatch.setattr(phone, "APK", apk)
    assert ask(server, "GET", "/orbs.apk")[0] == 404
    apk.write_bytes(b"PK fake apk")
    status, body, kind = ask(server, "GET", "/orbs.apk")
    assert status == 200 and body == b"PK fake apk" and kind == "application/vnd.android.package-archive"
    version = tmp_path / "orbs-version.json"
    monkeypatch.setattr(phone, "APK_VERSION", version)
    version.write_text(json.dumps({"version": 3, "name": "0.3"}), encoding="utf-8")
    assert json.loads(ask(server, "GET", "/api/orbs", token=token)[1])["app"] == {"version": 3, "name": "0.3"}


def test_the_history_of_an_orb_and_an_older_answer_s_voice(server, manager):
    for f in (paths.HISTORY / "h1.json",):
        f.unlink(missing_ok=True)
    token = paired(server)
    write_session("h1", working=False, lastPrompt="Sort the bags", replyId="t1", replyText="Sorted.",
                  spoken={"turnId": "t1", "text": "The bags are sorted, sir."})
    manager._poll()
    write_session("h1", working=False, lastPrompt="And the bank?", replyId="t2", replyText="The bank too.",
                  spoken={"turnId": "t2", "text": "The bank is sorted too."})
    manager._poll()
    manager._poll()  # nothing new: no duplicate
    manager._history_seen.clear()  # as after a restart, with the next turn already running
    write_session("h1", working=True, lastPrompt="And the attic?", replyId="t2", replyText="The bank too.",
                  spoken={"turnId": "t2", "text": "The bank is sorted too."})
    manager._poll()
    items = json.loads(ask(server, "GET", "/api/orbs/h1/history", token=token)[1])["items"]
    assert [(i["id"], i["prompt"], i["spoken"]) for i in items] == [
        ("t1", "Sort the bags", "The bags are sorted, sir."), ("t2", "And the bank?", "The bank is sorted too.")]
    latest = json.loads(ask(server, "GET", "/api/orbs/h1/history?limit=1", token=token)[1])
    assert [i["id"] for i in latest["items"]] == ["t2"] and latest["total"] == 2 and latest["before"] == items[0]["at"]
    every = json.loads(ask(server, "GET", "/api/orbs/h1/history?limit=10", token=token)[1])
    assert len(every["items"]) == 2 and every["before"] == 0
    status, _body, _ = ask(server, "GET", "/api/orbs/h1/history/t1/audio", token=token)
    assert status == 202  # the older answer's voice is being made
    old = manager._item("replay", "The bags are sorted, sir.")
    manager.audio.setdefault("h1", {})[old.render_key] = np.zeros(2400, dtype=np.float32)
    status, body, _ = ask(server, "GET", "/api/orbs/h1/history/t1/audio", token=token)
    assert status == 200 and body[:4] == b"RIFF"
    assert manager.state.get("h1").get("heard") != "t1"  # an old answer doesn't change what is new


def test_the_next_turn_s_spoken_version_never_replaces_the_last_answer_s(server, manager):
    """While the next turn runs, its orb_say comes before its reply: the file then
    names the last answer (t2) with the next turn's spoken version (t3). The last
    answer keeps its own, in the history and in what the orb says meanwhile."""
    (paths.HISTORY / "n1.json").unlink(missing_ok=True)
    token = paired(server)
    write_session("n1", working=False, lastPrompt="And the bank?", replyId="t2", replyText="The bank is done. " * 80,
                  spoken={"turnId": "t2", "text": "The bank is sorted too."})
    manager._poll()
    write_session("n1", working=True, lastPrompt="And the attic?", replyId="t2", replyText="The bank is done. " * 80,
                  spoken={"turnId": "t3", "text": "The attic is next, sir."})
    manager._poll()
    item = manager.item_for(manager.folder.sessions["n1"])
    assert item.key == "t2" and item.text == "The bank is sorted too."  # not the written reply cut short
    write_session("n1", working=False, lastPrompt="And the attic?", replyId="t3", replyText="The attic is clear.",
                  spoken={"turnId": "t3", "text": "The attic is next, sir."})
    manager._poll()
    items = json.loads(ask(server, "GET", "/api/orbs/n1/history", token=token)[1])["items"]
    assert [(i["id"], i["spoken"]) for i in items] == [("t2", "The bank is sorted too."), ("t3", "The attic is next, sir.")]


def test_a_turn_i_did_not_start_shows_no_message_of_mine(server, manager):
    """A task's notice or a timer can start a turn: the session's last prompt is
    still the one already answered. That answer has no message of mine, and
    while such a turn runs the phone shows none either."""
    for f in ("p1", "p2"):
        (paths.HISTORY / f"{f}.json").unlink(missing_ok=True)
    token = paired(server)
    # a bridge that says when each prompt came
    write_session("p1", working=False, lastPrompt="Screenshots every 30 s", promptAt=1000, replyId="t1",
                  replyText="Running.", spoken={"turnId": "t1", "text": "It's running, sir."})
    manager._poll()
    write_session("p1", working=True, lastPrompt="Screenshots every 30 s", promptAt=1000, replyId="t1",
                  replyText="Running.", spoken={"turnId": "t1", "text": "It's running, sir."})
    manager._poll()
    orb = next(o for o in json.loads(ask(server, "GET", "/api/orbs", token=token)[1])["orbs"] if o["id"] == "p1")
    assert orb["lastPrompt"] == ""  # working, but not on a new message of mine
    write_session("p1", working=False, lastPrompt="Screenshots every 30 s", promptAt=1000, replyId="t2",
                  replyText="Sent.", spoken={"turnId": "t2", "text": "The first one went out, sir."})
    manager._poll()
    write_session("p1", working=False, lastPrompt="Screenshots every 30 s", promptAt=1000, replyId="t3",
                  replyText="Sent again.", spoken={"turnId": "t3", "text": "The second one went out, sir."})
    manager._poll()
    write_session("p1", working=True, lastPrompt="Screenshots every 30 s", promptAt=2000, replyId="t3",
                  replyText="Sent again.", spoken={"turnId": "t3", "text": "The second one went out, sir."})
    manager._poll()
    orb = next(o for o in json.loads(ask(server, "GET", "/api/orbs", token=token)[1])["orbs"] if o["id"] == "p1")
    assert orb["lastPrompt"] == "Screenshots every 30 s"  # the same words, sent again: a new message
    write_session("p1", working=False, lastPrompt="Screenshots every 30 s", promptAt=2000, replyId="t4",
                  replyText="Again.", spoken={"turnId": "t4", "text": "Done again, sir."})
    manager._poll()
    items = json.loads(ask(server, "GET", "/api/orbs/p1/history", token=token)[1])["items"]
    assert [(i["id"], i["prompt"]) for i in items] == [
        ("t1", "Screenshots every 30 s"), ("t2", ""), ("t3", ""), ("t4", "Screenshots every 30 s")]
    # a bridge that doesn't: by the words
    write_session("p2", working=False, lastPrompt="Watch the build", replyId="u1", replyText="Watching.",
                  spoken={"turnId": "u1", "text": "Watching it, sir."})
    manager._poll()
    write_session("p2", working=False, lastPrompt="Watch the build", replyId="u2", replyText="It passed.",
                  spoken={"turnId": "u2", "text": "It passed, sir."})
    manager._poll()
    write_session("p2", working=False, lastPrompt="Watch the build", replyId="u2", replyText="It passed.",
                  spoken={"turnId": "u2", "text": "The build passed, sir."})  # its spoken version, later
    manager._poll()
    items = json.loads(ask(server, "GET", "/api/orbs/p2/history", token=token)[1])["items"]
    assert [(i["id"], i["prompt"]) for i in items] == [("u1", "Watch the build"), ("u2", "")]


def test_a_bridge_that_keeps_each_answer_s_prompt_is_believed(server, manager):
    """The Claude Code mod says which prompt each answer had, turn by turn: no
    guessing from the last prompt, even when the next turn already runs."""
    (paths.HISTORY / "q1.json").unlink(missing_ok=True)
    token = paired(server)

    def orb():
        return next(o for o in json.loads(ask(server, "GET", "/api/orbs", token=token)[1])["orbs"] if o["id"] == "q1")

    def state(**kw):
        write_session("q1", promptsPerTurn=True, **kw)
        manager._poll()

    state(working=True, lastPrompt="Do A", turnPrompt={"text": "Do A", "at": 1000}, replyPrompt=None)
    assert orb()["lastPrompt"] == "Do A" and orb()["promptAt"] == 1000
    state(working=False, lastPrompt="Do A", turnPrompt=None, replyPrompt={"text": "Do A", "at": 1000},
          replyId="t1", replyText="A done.", spoken={"turnId": "t1", "text": "A is done, sir."})
    assert orb()["lastPrompt"] == ""
    # a task's notice starts a turn: no prompt of mine
    state(working=True, lastPrompt="Do A", turnPrompt=None, replyPrompt={"text": "Do A", "at": 1000},
          replyId="t1", replyText="A done.", spoken={"turnId": "t1", "text": "A is done, sir."})
    assert orb()["lastPrompt"] == ""
    state(working=False, lastPrompt="Do A", turnPrompt=None, replyPrompt=None,
          replyId="t2", replyText="The task ended.", spoken={"turnId": "t2", "text": "The task ended, sir."})
    # the answer to B is first seen while C already runs: it still gets B
    state(working=True, lastPrompt="Do C", turnPrompt={"text": "Do C", "at": 3000},
          replyPrompt={"text": "Do B", "at": 2000}, replyId="t3", replyText="B done.",
          spoken={"turnId": "t3", "text": "B is done, sir."})
    assert orb()["lastPrompt"] == "Do C"
    items = json.loads(ask(server, "GET", "/api/orbs/q1/history", token=token)[1])["items"]
    assert [(i["id"], i["prompt"], i.get("promptAt")) for i in items] == [
        ("t1", "Do A", 1000), ("t2", "", None), ("t3", "Do B", 2000)]


def test_sleeping_orbs_are_listed_woken_and_removed(server, manager, tmp_path, monkeypatch):
    """An orb whose thread is closed sleeps: the page lists it, Wake reopens its
    thread in the Claude app (by the app's own record), Remove forgets it."""
    token = paired(server)
    records = tmp_path / "claude-code-sessions"
    (records / "acct" / "org").mkdir(parents=True)
    (records / "acct" / "org" / "local_x1.json").write_text(json.dumps(
        {"sessionId": "local_x1", "cliSessionId": "z1", "title": "Thread one", "isArchived": False,
         "lastActivityAt": 5}), encoding="utf-8")
    monkeypatch.setattr(wake, "claude_data_roots", lambda: [records])
    opened = []
    manager.waker.opener = opened.append
    paths.JOINED.mkdir(parents=True, exist_ok=True)
    (paths.JOINED / "z1.json").write_text(json.dumps({"id": "z1", "cwd": "C:\\work\\proj"}), encoding="utf-8")
    (paths.JOINED / "z2.json").write_text(json.dumps({"id": "z2", "cwd": "C:\\work\\other"}), encoding="utf-8")
    manager._threads_at = -1e9
    asleep = {o["id"]: o for o in json.loads(ask(server, "GET", "/api/orbs", token=token)[1])["asleep"]}
    assert asleep["z1"]["title"] == "Thread one" and asleep["z1"]["wake"] and not asleep["z1"]["waking"]
    assert asleep["z2"]["title"] == "other" and not asleep["z2"]["wake"]  # no thread of the Claude app
    assert json.loads(ask(server, "POST", "/api/orbs/z1/wake", token=token)[1])["result"] == "waking"
    assert opened == ["local_x1"]
    asleep = {o["id"]: o for o in json.loads(ask(server, "GET", "/api/orbs", token=token)[1])["asleep"]}
    assert asleep["z1"]["waking"]
    assert json.loads(ask(server, "POST", "/api/wake-all", token=token)[1])["count"] == 0  # z1 wakes already
    assert json.loads(ask(server, "POST", "/api/orbs/z2/wake", token=token)[1])["result"] == "no link"
    assert json.loads(ask(server, "POST", "/api/orbs/z2/forget", token=token)[1])["result"] == "removed"
    assert not (paths.JOINED / "z2.json").exists()
    (paths.JOINED / "z1.json").unlink()


def test_notices_added_to_a_prompt_are_not_shown(manager):
    text = "<system-reminder>\nThe session finished a turn.\n</system-reminder>\nAnd the bank?\n<task-notification>x</task-notification>"
    assert manager.clean_prompt(text) == "And the bank?"
    assert manager.clean_prompt("<system-reminder>only this</system-reminder>") == ""
    # a prompt kept truncated loses its closing tag: the notice still goes
    assert manager.clean_prompt("<system-reminder>\nLinked sessions now (status, no") == ""
    assert manager.clean_prompt("Ship it.\n<system-reminder>\nLinked sess") == "Ship it."


def test_a_crash_report_from_the_phone_is_kept_in_the_logs(server):
    token = paired(server)
    report = "Orbs 0.8 (8) on SM-G780G, Android 13\njava.lang.IllegalStateException: boom".encode()
    status, body, _ = ask(server, "POST", "/api/crash", report, token=token, kind="text/plain")
    assert status == 200 and json.loads(body)["result"] == "kept"
    assert "IllegalStateException: boom" in (paths.LOGS / "phone-crashes.log").read_text(encoding="utf-8")
    assert ask(server, "POST", "/api/crash", report, kind="text/plain")[0] == 401  # only from a known phone


def test_the_phone_app_says_when_it_starts_and_why_it_last_stopped(server):
    token = paired(server)
    text = "started 0.14 (was 0.13)\nstopped 22:14:03: user requested (stop dev.agentorbs.phone due to installPackageLI)"
    status, body, _ = ask(server, "POST", "/api/phone-log", text.encode(), token=token, kind="text/plain")
    assert status == 200 and json.loads(body)["result"] == "kept"
    assert "installPackageLI" in (paths.LOGS / "phone.log").read_text(encoding="utf-8")
    assert ask(server, "POST", "/api/phone-log", b"x", kind="text/plain")[0] == 401  # only from a known phone


def test_the_phone_fetches_a_voice_ahead_then_says_it_was_heard(server, manager):
    write_session("v1", working=False, notes=True, replyId="t1", spoken={"turnId": "t1", "text": "Ready, sir."})
    manager._poll()
    flush()
    token = paired(server)
    orb = next(o for o in json.loads(ask(server, "GET", "/api/orbs", token=token)[1])["orbs"] if o["id"] == "v1")
    item = manager.item_for(manager.folder.sessions["v1"])
    assert orb["voice"] == manager.voice_id(item.render_key)
    manager.audio.setdefault("v1", {})[item.render_key] = np.zeros(2400, dtype=np.float32)
    status, body, _ = ask(server, "GET", "/api/orbs/v1/audio?prefetch=1", token=token)
    assert status == 200 and body[:4] == b"RIFF"
    assert manager.state.get("v1").get("heard") != "t1"  # fetched ahead: not heard yet
    assert json.loads(ask(server, "POST", "/api/orbs/v1/heard", json.dumps({"voice": "old"}).encode(),
                          token=token)[1])["result"] == "stale"
    assert json.loads(ask(server, "POST", "/api/orbs/v1/heard", json.dumps({"voice": orb["voice"]}).encode(),
                          token=token)[1])["result"] == "heard"
    assert manager.state.get("v1")["heard"] == "t1"


def test_opening_a_chat_on_the_phone_reads_the_answer(server, manager):
    write_session("r1", working=False, replyId="t1", spoken={"turnId": "t1", "text": "Done, sir."})
    manager._poll()
    flush()
    token = paired(server)
    orb = next(o for o in json.loads(ask(server, "GET", "/api/orbs", token=token)[1])["orbs"] if o["id"] == "r1")
    assert orb["state"] == "new"
    assert json.loads(ask(server, "POST", "/api/orbs/r1/read", json.dumps({"voice": "older"}).encode(),
                          token=token)[1])["result"] == "stale"  # a newer answer stays new
    assert json.loads(ask(server, "POST", "/api/orbs/r1/read", json.dumps({"voice": orb["voice"]}).encode(),
                          token=token)[1])["result"] == "read"
    orb = next(o for o in json.loads(ask(server, "GET", "/api/orbs", token=token)[1])["orbs"] if o["id"] == "r1")
    assert orb["state"] == "idle"  # read counts as heard, everywhere
    assert "listened" not in manager.state.get("r1")  # but the Xbox button's "heard last" stays as it was


def test_the_phone_profile_renames_recolours_and_clears_notes(server, manager):
    write_session("p1", working=False, replyId="t1", spoken={"turnId": "t1", "text": "Done, sir."})
    manager._poll()
    flush()
    token = paired(server)

    def orb():
        return next(o for o in json.loads(ask(server, "GET", "/api/orbs", token=token)[1])["orbs"] if o["id"] == "p1")

    def post(what, value):
        return json.loads(ask(server, "POST", f"/api/orbs/p1/{what}", json.dumps(value).encode(), token=token)[1])["result"]

    assert orb()["name"] == ""
    assert post("rename", {"name": "  Budget   review "}) == "renamed"
    assert orb()["title"] == "Budget review" and orb()["name"] == "Budget review"
    palettes = json.loads(ask(server, "GET", "/api/palettes", token=token)[1])["palettes"]
    assert len(palettes) == 12 and all(len(p["colors"]) == 4 for p in palettes)
    other = next(p for p in palettes if p["name"] != orb()["palette"])
    assert post("colour", {"colour": other["name"]}) == "set"
    assert orb()["palette"] == other["name"] and manager.state.get("p1")["color"] == other["name"]
    assert post("colour", {"colour": "plaid"}) == "unknown"
    assert post("look", {"look": "spiral"}) == "set"
    assert orb()["theme"] == "spiral" and manager.orbs["p1"].theme == "spiral"
    assert post("look", {"look": "space"}) == "set"  # its own world, as its second roll gives it
    world = orb()["theme"]
    assert world == manager._world_for("p1") and manager.orbs["p1"].world is not None
    assert post("look", {"look": "space:saturn/day-side"}) == "set"
    assert post("look", {"look": "space"}) == "set"  # already a world: it stays that one
    assert orb()["theme"] == "space:saturn/day-side" and manager.state.get("p1")["look"] == "space:saturn/day-side"
    from agent_orbs import look, space
    assert [c.upper() for c in orb()["colors"]] == list(space.ACCENTS["saturn/day-side"])  # the world's own colour
    assert post("look", {"look": "clouds"}) == "set"
    assert [c.upper() for c in orb()["colors"]] == [c.upper() for c in look.PALETTES[orb()["palette"]]]  # its own again
    assert post("look", {"look": "space:saturn/day-side"}) == "set"
    manager.set_theme("clouds")  # the Theme menu leaves a look chosen for one orb
    assert orb()["theme"] == "space:saturn/day-side"
    assert post("look", {"look": "space:pluto"}) == "unknown"
    (paths.NOTES / "p1").mkdir(parents=True, exist_ok=True)
    (paths.NOTES / "p1" / "1.json").write_text("{}", encoding="utf-8")
    assert post("clear-notes", {}) == "cleared"
    assert not list((paths.NOTES / "p1").glob("*.json"))
    assert post("rename", {"name": ""}) == "renamed"  # empty: the session's own title again
    assert orb()["name"] == ""


def send_artifact(sid, aid, name, data, at=None, caption=""):
    """As the mod's orb_send leaves it: the file, then its description."""
    paths.ARTIFACTS.mkdir(parents=True, exist_ok=True)
    stored = f"{aid}{Path(name).suffix}"
    (paths.ARTIFACTS / stored).write_bytes(data)
    meta = {"id": aid, "sid": sid, "title": "Old title", "name": name, "file": stored, "caption": caption,
            "size": len(data), "at": at if at is not None else int(time.time() * 1000), "source": "C:/x/" + name}
    (paths.ARTIFACTS / f"{aid}.json").write_text(json.dumps(meta), encoding="utf-8")


def test_artifacts_reach_the_phone_with_ranges_and_previews(server, manager):
    from PySide6.QtGui import QColor, QImage

    write_session("a1", working=False, replyId="t1", spoken={"turnId": "t1", "text": "Here it is, sir."})
    manager._poll()
    flush()
    token = paired(server)
    song = bytes(range(256)) * 40  # 10 240 bytes
    send_artifact("a1", "1000-aaaaaa", "theme.mp3", song, at=int(time.time() * 1000) - 5000, caption="The theme")
    image = QImage(400, 300, QImage.Format.Format_RGB32)
    image.fill(QColor("#3366ff"))
    png = paths.ARTIFACTS / "chart-source.png"
    image.save(str(png))
    send_artifact("a1", "2000-bbbbbb", "chart.png", png.read_bytes())
    send_artifact("gone-orb", "3000-cccccc", "notes.md", b"# Hello", at=1000)  # an orb gone, long ago

    orb = next(o for o in json.loads(ask(server, "GET", "/api/orbs", token=token)[1])["orbs"] if o["id"] == "a1")
    assert orb["artifact"]["id"] == "2000-bbbbbb" and orb["artifact"]["kind"] == "image"
    listed = json.loads(ask(server, "GET", "/api/artifacts?orb=a1", token=token)[1])["artifacts"]
    assert [a["id"] for a in listed] == ["2000-bbbbbb", "1000-aaaaaa"]
    assert listed[1]["kind"] == "audio" and listed[1]["caption"] == "The theme" and "path" not in listed[1]
    assert listed[1]["kept"] == str(paths.ARTIFACTS / Path(listed[1]["kept"]).name)  # where the laptop keeps it
    everyone = json.loads(ask(server, "GET", "/api/artifacts", token=token)[1])["artifacts"]
    gone = next(a for a in everyone if a["id"] == "3000-cccccc")
    assert gone["title"] == "Old title" and gone["kind"] == "text"

    status, body, kind = ask(server, "GET", "/api/artifacts/1000-aaaaaa/file", token=token)
    assert status == 200 and body == song and kind == "audio/mpeg"
    status, body, _ = ask(server, "GET", "/api/artifacts/1000-aaaaaa/file", token=token, headers={"Range": "bytes=100-199"})
    assert status == 206 and body == song[100:200]
    status, body, _ = ask(server, "GET", "/api/artifacts/1000-aaaaaa/file", token=token, headers={"Range": "bytes=-16"})
    assert status == 206 and body == song[-16:]
    assert ask(server, "GET", "/api/artifacts/1000-aaaaaa/file", token=token, headers={"Range": "bytes=99999-"})[0] == 416
    status, body, kind = ask(server, "GET", "/api/artifacts/2000-bbbbbb/thumb", token=token)
    assert status == 200 and kind == "image/jpeg" and body[:2] == b"\xff\xd8"
    assert ask(server, "GET", "/api/artifacts/1000-aaaaaa/thumb", token=token)[0] == 404  # no preview of a song
    assert ask(server, "GET", "/api/artifacts/..%2Fconfig/file", token=token)[0] == 404
    assert ask(server, "GET", "/api/artifacts/2000-bbbbbb/file")[0] == 401  # only for a known phone

    manager.artifacts.clean()  # older than 30 days: gone
    assert manager.artifacts.get("3000-cccccc") is None and not (paths.ARTIFACTS / "3000-cccccc.md").exists()
    assert manager.artifacts.get("2000-bbbbbb") is not None


def test_made_voices_are_kept_on_disk_across_restarts(manager):
    write_session("k1", working=False, replyId="t1", spoken={"turnId": "t1", "text": "Kept, sir."})
    manager._poll()
    flush()
    item = manager.item_for(manager.folder.sessions["k1"])
    voice = (np.sin(np.linspace(0, 100, 4800)) * 0.5).astype(np.float32)
    manager.in_flight.pop("k1", None)
    manager._on_speech("k1", item.render_key, voice, "Ming")
    assert manager._voice_file(item.render_key).exists()
    manager.audio.clear()  # as after a restart
    manager.in_flight.clear()
    rendered = []
    manager.speaker.render = lambda *a: rendered.append(a)
    manager._ensure_audio("k1", item)
    flush()
    assert not rendered and item.render_key in manager.audio["k1"]  # loaded, not made again
    assert np.allclose(manager.audio["k1"][item.render_key], voice, atol=1e-3)


def test_a_working_orb_tells_the_phone_its_step(manager):
    doing = {"step": "Test on the emulator", "number": 3, "steps": 4, "action": "Bump the app and build it",
             "plan": [{"text": "Read the code", "state": "done"}, {"text": "Write it", "state": "done"},
                      {"text": "Test on the emulator", "state": "now"}, {"text": "Publish", "state": "todo"}]}
    write_session("s1", working=True, lastPrompt="Do it", doing=doing)
    manager._poll()
    orb = next(o for o in manager.phone_orbs() if o["id"] == "s1")
    assert orb["state"] == "working" and orb["doing"] == doing
    write_session("s1", working=False, replyId="t1", replyText="Done.", spoken={"turnId": "t1", "text": "Done."},
                  doing=None)
    manager._poll()
    assert next(o for o in manager.phone_orbs() if o["id"] == "s1")["doing"] is None


def test_a_new_answer_tells_the_phone_when_its_voice_is_ready(manager):
    write_session("v1", working=False, replyId="t1", replyText="Done.", spoken={"turnId": "t1", "text": "Done."})
    manager.speaker.render = lambda *a: None  # its voice still being made
    manager._poll()
    orb = next(o for o in manager.phone_orbs() if o["id"] == "v1")
    assert orb["state"] == "new" and orb["voiceReady"] is False  # the phone keeps it "at work" meanwhile
    item = manager.item_for(manager.folder.sessions["v1"])
    manager._on_speech("v1", item.render_key, (np.sin(np.linspace(0, 100, 4800)) * 0.5).astype(np.float32), "Ming")
    assert next(o for o in manager.phone_orbs() if o["id"] == "v1")["voiceReady"] is True


def test_answers_carry_their_voice_length_and_wave(manager):
    write_session("s1", working=False, replyId="t1", replyText="Done, sir.", spoken={"turnId": "t1", "text": "Done, sir."})
    manager._poll()
    item = manager._item("t1", "Done, sir.", "s1")  # in the orb's own voice (one at random since 26/12/2026)
    voice = (np.sin(np.linspace(0, 900, 24000 * 2)) * np.linspace(0, 1, 24000 * 2)).astype(np.float32)
    manager._keep_voice(item.render_key, voice)
    entry = next(e for e in manager.phone_history("s1") if e["id"] == "t1")
    assert 1900 <= entry["voiceMs"] <= 2100 and len(entry["peaks"]) == 36 and max(entry["peaks"]) == 100
    assert entry["peaks"][0] < entry["peaks"][-1]  # louder towards its end, like the voice


def test_a_queued_message_waits_for_the_next_prompt_even_when_idle(manager):
    write_session("s1", working=False, notes=True, replyId="t1", replyText="Done.",
                  spoken={"turnId": "t1", "text": "Done."})
    manager._poll()
    assert manager.phone_deliver("s1", "Also check the colours", 4.0, keep=True) == "note"
    notes = [item for _p, item in manager.staged("s1")]
    assert notes == [{"kind": "said", "text": "Also check the colours", "queued": True, "at": notes[0]["at"]}]
    assert not (paths.INBOX / "s1.json").exists()  # nothing sent: no turn starts


def test_a_sleeping_orb_is_woken_by_a_message_and_gets_it_once_back(manager, monkeypatch):
    (paths.JOINED / "z1.json").write_text('{"id": "z1"}', encoding="utf-8")  # joined, no session: asleep
    (paths.INBOX / "z1.json").unlink(missing_ok=True)
    woken = []
    monkeypatch.setattr(manager, "phone_wake", lambda sid: woken.append(sid) or "waking")
    assert manager.phone_deliver("z1", "Are you there?", 2.0) == "waking" and woken == ["z1"]
    assert manager.phone_deliver("z1", "One more thing.", 0.0) == "waking"
    assert manager.phone_deliver("z1", "Keep this for later.", 0.0, keep=True) == "note"  # queued: nothing to wake
    assert [i["text"] for _p, i in manager.staged("z1")] == ["Keep this for later."]
    write_session("z1", working=False, notes=True)  # its thread is back
    manager._poll()
    sent = json.loads((paths.INBOX / "z1.json").read_text(encoding="utf-8"))
    assert sent["text"] == "Are you there?\n\nOne more thing."


def _thread_record(tmp_path, monkeypatch, local, sid):
    records = tmp_path / "claude-code-sessions"
    (records / "acct" / "org").mkdir(parents=True, exist_ok=True)
    (records / "acct" / "org" / f"{local}.json").write_text(json.dumps(
        {"sessionId": local, "cliSessionId": sid, "title": "Sleeper", "isArchived": False, "lastActivityAt": 5}),
        encoding="utf-8")
    monkeypatch.setattr(wake, "claude_data_roots", lambda: [records])


def test_a_message_for_a_sleeping_orb_is_passed_on_through_an_awake_orb(manager, tmp_path, monkeypatch):
    """Reopening a thread only starts it while the Claude app's window stays on it: with nobody at the
    computer it never does. An awake orb's bridge passes the message on instead (the app's session tools
    start the thread to answer it); what comes meanwhile goes once the orb is back."""
    _thread_record(tmp_path, monkeypatch, "local_x9", "z9")
    opened = []
    manager.waker.opener = opened.append
    write_session("h1", working=False, notes=True, relays=True, app="Claude")  # awake, can pass messages on
    (paths.JOINED / "z9.json").write_text('{"id": "z9"}', encoding="utf-8")  # asleep
    (paths.SESSIONS / "z9.json").unlink(missing_ok=True)
    manager._poll()
    assert manager.phone_deliver("z9", "Who should I answer next?", 0.0) == "waking"
    asked = json.loads((paths.RELAY / "h1.json").read_text(encoding="utf-8"))
    assert asked["to"] == "local_x9" and asked["text"] == "Who should I answer next?" and not opened
    assert manager.phone_deliver("z9", "One more thing.", 0.0) == "waking"  # while it wakes: once it is back
    (paths.RELAY / "h1.json").unlink()  # the bridge takes it and passes it on
    (paths.RELAY / "h1.done.json").write_text(json.dumps({"id": asked["id"], "ok": True, "said": "delivered"}),
                                              encoding="utf-8")
    manager._poll()
    assert not manager._relays and not (paths.RELAY / "h1.done.json").exists() and not opened
    write_session("z9", working=True, notes=True)  # its thread started on it
    manager._poll()
    sent = json.loads((paths.INBOX / "z9.json").read_text(encoding="utf-8"))
    assert sent["text"] == "One more thing."  # the first one went through the other orb, not again
    for sid in ("h1", "z9"):
        (paths.SESSIONS / f"{sid}.json").unlink(missing_ok=True)
        (paths.JOINED / f"{sid}.json").unlink(missing_ok=True)
    (paths.INBOX / "z9.json").unlink(missing_ok=True)


def test_a_message_nobody_passes_on_reopens_the_thread_and_is_never_lost(manager, tmp_path, monkeypatch):
    _thread_record(tmp_path, monkeypatch, "local_x8", "z8")
    opened = []
    manager.waker.opener = opened.append
    write_session("h2", working=False, notes=True, relays=True, app="Claude")
    (paths.JOINED / "z8.json").write_text('{"id": "z8"}', encoding="utf-8")
    manager._poll()
    assert manager.phone_deliver("z8", "Still there?", 0.0) == "waking"
    manager._relays["z8"]["since"] -= 20  # that orb's bridge never took it
    manager._poll()
    assert not (paths.RELAY / "h2.json").exists() and opened == ["local_x8"]  # its thread reopened instead
    texts, since = manager._after_wake["z8"]
    manager._after_wake["z8"] = (texts, since - 200)  # and it never came back
    manager._poll()
    assert [i["text"] for _p, i in manager.staged("z8")] == ["Still there?"]  # kept for its next prompt
    manager.clear_notes("z8")
    for sid in ("h2", "z8"):
        (paths.SESSIONS / f"{sid}.json").unlink(missing_ok=True)
        (paths.JOINED / f"{sid}.json").unlink(missing_ok=True)


def test_the_claude_app_goes_back_down_once_the_woken_orbs_are_back():
    minimized = []
    waker = wake.Waker(opener=lambda local: None, in_front=lambda: False, minimize=lambda: minimized.append(1) or True)
    waker.wake("a", "local_a")
    waker.wake("b", "local_b")
    assert not waker.settle({"a"}) and not minimized  # b is still waking: the window stays on it
    assert waker.settle({"a", "b"}) and minimized == [1]
    assert not waker.settle({"a", "b"})  # once
    front = wake.Waker(opener=lambda local: None, in_front=lambda: True, minimize=lambda: minimized.append(2) or True)
    front.wake("c", "local_c")
    assert not front.settle({"c"}) and minimized == [1]  # it was in front already: left as it is


def test_a_sleeping_orb_s_answers_play_from_the_kept_voices(manager):
    (paths.JOINED / "z2.json").write_text('{"id": "z2"}', encoding="utf-8")
    paths.HISTORY.mkdir(parents=True, exist_ok=True)
    (paths.HISTORY / "z2.json").write_text(json.dumps({"items": [
        {"id": "t9", "at": 1, "prompt": "", "spoken": "All done, sir.", "reply": "All done, sir."}]}), encoding="utf-8")
    manager._keep_voice(manager._item("t9", "All done, sir.").render_key, np.zeros(2400, dtype=np.float32))
    state, wav = manager.phone_audio("z2", "t9")
    assert state == "ready" and wav[:4] == b"RIFF"
    assert manager.phone_audio("z2", "")[0] == "ready"  # its last answer


def test_any_file_from_the_phone_waits_for_the_next_prompt_under_its_name(server, manager):
    write_session("f1", working=False, notes=True)
    manager._poll()
    token = paired(server)
    status, body, _ = ask(server, "POST", "/api/orbs/f1/file?name=my%20notes.txt", b"hello, orb", token=token,
                          kind="text/plain")
    assert status == 200 and json.loads(body)["result"] == "attached"
    (note,) = [item for _p, item in manager.staged("f1")]
    assert note["kind"] == "file" and note["path"].endswith("my notes.txt") and not note["image"]
    assert Path(note["path"]).read_bytes() == b"hello, orb"


def _jpeg_with_orientation(value):
    """A tiny JPEG head with an EXIF Orientation tag, as a phone camera writes it (little-endian TIFF)."""
    import struct

    tiff = b"II*\0" + struct.pack("<I", 8) + struct.pack("<H", 1) + struct.pack("<HHIHH", 0x0112, 3, 1, value, 0) \
        + struct.pack("<I", 0)
    app1 = b"Exif\0\0" + tiff
    return b"\xff\xd8\xff\xe1" + struct.pack(">H", len(app1) + 2) + app1 + b"\xff\xda\0\x02 rest"


def test_the_phone_learns_how_a_sent_photo_stands_upright(server, manager):
    from agent_orbs import uploads

    write_session("t1", working=False, notes=True)
    manager._poll()
    token = paired(server)
    sent_at = int(time.time() * 1000)
    status, _body, _ = ask(server, "POST", "/api/orbs/t1/file?name=20270101_210552.jpg", _jpeg_with_orientation(6),
                           token=token, kind="image/jpeg")
    assert status == 200
    status, body, _ = ask(server, "GET", f"/api/orbs/t1/turn?name=20270101_210552.jpg&at={sent_at}", token=token)
    assert status == 200 and json.loads(body) == {"orientation": 6}
    status, body, _ = ask(server, "GET", f"/api/orbs/t1/turn?name=other.jpg&at={sent_at}", token=token)
    assert json.loads(body) == {"orientation": 0}
    assert uploads.orientation(Path(__file__)) == 0


def test_a_video_comes_with_its_frames_and_what_is_said_in_it(tmp_path):
    from agent_orbs import uploads

    tool = uploads.ffmpeg()
    if tool is None:
        pytest.skip("no FFmpeg here")
    import subprocess

    video = tmp_path / "screen.mp4"
    subprocess.run([tool, "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc=size=320x640:rate=10",
                    "-f", "lavfi", "-i", "sine=frequency=300", "-t", "3", "-pix_fmt", "yuv420p", str(video)], check=True)
    heard = []
    note = uploads.describe(video, "video/mp4", lambda audio: heard.append(len(audio)) or "look at the list")
    assert note["video"] and note["kind"] == "file"
    assert "its frames, one every 1 s (3)" in note["line"] and len(list((tmp_path / "screen.mp4-frames").glob("*.jpg"))) == 3
    assert 'what is said in it: "look at the list"' in note["line"] and heard and heard[0] > 16000 * 2


def test_a_new_orb_asked_from_the_phone_is_started_by_an_awake_orb(server, manager, tmp_path, monkeypatch):
    """The Claude app starts sessions only from one of its own: an awake orb's bridge gets the
    request, starts the session and reports back; the phone hears how it went."""
    token = paired(server)
    records = tmp_path / "claude-code-sessions"
    (records / "acct" / "org").mkdir(parents=True)
    other = tmp_path / "other"
    other.mkdir()
    (records / "acct" / "org" / "local_y1.json").write_text(json.dumps(
        {"sessionId": "local_y1", "cwd": str(other), "lastActivityAt": 5000}), encoding="utf-8")
    (records / "acct" / "org" / "local_y2.json").write_text(json.dumps(  # the Claude app's own scratch folder
        {"sessionId": "local_y2", "cwd": str(tmp_path / "Claude-Data" / "scratch"), "lastActivityAt": 9000}),
        encoding="utf-8")
    monkeypatch.setattr(wake, "claude_data_roots", lambda: [records])
    work = tmp_path / "proj"
    work.mkdir()
    (paths.JOINED / "h2.json").write_text(json.dumps({"id": "h2", "cwd": str(work)}), encoding="utf-8")
    folders = json.loads(ask(server, "GET", "/api/folders", token=token)[1])["folders"]
    assert {"path": str(work), "name": "proj"} in folders and {"path": str(other), "name": "other"} in folders
    assert not any("Claude-Data" in f["path"] for f in folders)
    # no awake orb can start one, and none sleeps with a thread to reopen
    (paths.JOINED / "h2.json").unlink()
    manager._threads_at = -1e9
    body = json.dumps({"folder": str(work), "name": "Taxes", "text": "Sort my receipts"}).encode()
    assert json.loads(ask(server, "POST", "/api/orbs/new", body, token=token)[1])["result"] == "no host"
    write_session("h1", working=False, notes=True, app="Claude", starts=True)
    manager._poll()

    def bridge():  # the awake orb's bridge: takes the request, starts the session, reports back
        request = paths.REQUESTS / "h1.json"
        for _ in range(200):
            if request.exists():
                asked = json.loads(request.read_text(encoding="utf-8"))
                assert asked["folder"] == str(work) and asked["name"] == "Taxes" and asked["text"] == "Sort my receipts"
                request.unlink()
                (paths.REQUESTS / "h1.done.json").write_text(json.dumps({"id": asked["id"], "ok": True}), encoding="utf-8")
                return
            time.sleep(0.05)

    threading.Thread(target=bridge).start()
    assert json.loads(ask(server, "POST", "/api/orbs/new", body, token=token)[1])["result"] == "started"
    missing = json.dumps({"folder": str(tmp_path / "nowhere")}).encode()
    assert json.loads(ask(server, "POST", "/api/orbs/new", missing, token=token)[1])["result"] == "no folder"


def test_two_quick_sends_to_an_idle_orb_both_go(manager):
    """The bridge looks every second: a second message before it did joins the first, none is lost."""
    write_session("q1", working=False, notes=True)
    manager._poll()
    (paths.INBOX / "q1.json").unlink(missing_ok=True)
    assert manager.phone_deliver("q1", "First thing.", 0.0) == "sent"
    assert manager.phone_deliver("q1", "Second thing.", 0.0) == "sent"
    sent = json.loads((paths.INBOX / "q1.json").read_text(encoding="utf-8"))
    assert sent["text"] == "First thing.\n\nSecond thing."


def test_an_orb_id_never_reaches_outside_its_folders(server):
    token = paired(server)
    paths.JOINED.mkdir(parents=True, exist_ok=True)
    (paths.JOINED / "keep.json").write_text("{}", encoding="utf-8")
    for path in ("/api/orbs/..%2Fjoined/forget", "/api/orbs/..%2F..%2Fx/history", "/api/orbs/a%2Fb/text"):
        method = "GET" if path.endswith("history") else "POST"
        assert ask(server, method, path, b"{}", token=token)[0] == 404
    assert (paths.JOINED / "keep.json").exists()
    (paths.JOINED / "keep.json").unlink()


def test_nothing_is_read_before_the_caller_is_known(server):
    # no token: refused before the body is read, whatever its size
    assert ask(server, "POST", "/api/orbs/x/text", json.dumps({"text": "hi"}).encode())[0] == 401


def test_a_second_new_orb_through_the_same_orb_waits_its_turn(manager, tmp_path):
    write_session("h9", working=False, notes=True, app="Claude", starts=True)
    manager._poll()
    work = tmp_path / "w"
    work.mkdir()
    first = manager.phone_new_orb(str(work), "One", "")
    assert first["result"] == "asked" and first["host"] == "h9"
    assert manager.phone_new_orb(str(work), "Two", "")["result"] == "busy"  # the first one's request isn't overwritten
    asked = json.loads((paths.REQUESTS / "h9.json").read_text(encoding="utf-8"))
    assert asked["name"] == "One" and asked["at"] > 0
    (paths.REQUESTS / "h9.json").unlink()


def test_a_queued_note_can_be_removed_from_the_phone(server, manager):
    """Each thing queued from the phone comes back with its note's id; its card's ✕ removes it."""
    token = paired(server)
    write_session("r1", working=True, notes=True)
    manager._poll()
    reply = json.loads(ask(server, "POST", "/api/orbs/r1/text", json.dumps({"text": "Also this"}).encode(), token=token)[1])
    assert reply["result"] == "note" and reply["noteId"]
    assert [i["text"] for _p, i in manager.staged("r1")] == ["Also this"]
    gone = f"/api/orbs/r1/queued/{reply['noteId']}/remove"
    assert json.loads(ask(server, "POST", gone, b"{}", token=token)[1])["result"] == "removed"
    assert manager.staged("r1") == []
    assert json.loads(ask(server, "POST", gone, b"{}", token=token)[1])["result"] == "gone"
    bad = "/api/orbs/r1/queued/..%2F..%2Fconfig/remove"
    assert ask(server, "POST", bad, b"{}", token=token)[0] in (200, 404)
    assert json.loads(ask(server, "POST", "/api/orbs/r1/queued/nope/remove", b"{}", token=token)[1])["result"] == "gone"


def test_while_i_talk_to_an_orb_its_answer_waits_for_me_but_a_tap_plays_at_once(manager):
    write_session("h1", working=False, replyId="t1", replyText="Done.", spoken={"turnId": "t1", "text": "Done."})
    manager._poll()
    item = manager.item_for(manager.folder.sessions["h1"])
    manager._on_speech("h1", item.render_key, (np.sin(np.linspace(0, 100, 4800)) * 0.5).astype(np.float32), "Ming")
    assert manager.phone_audio("h1", "", False)[0] == "ready"
    assert manager.phone_hold("h1", 4) == {"result": "held", "seconds": 4.0}
    assert manager.phone_audio("h1", "", False) == ("pending", None)  # auto speak fetching ahead: after me
    assert manager.phone_audio("h1", "", True)[0] == "ready"  # a tap: at once
    assert manager.hold("h1", 60) <= 15.0  # never more than 15 s ahead
    manager._auto_play("h1", "t1")  # the laptop's auto speak waits too
    time.sleep(1.0)
    flush()
    assert "h1" not in manager.auto_playing
    manager.holds["h1"] = 0.0  # the hold has passed
    assert manager.phone_audio("h1", "", False)[0] == "ready"


def test_the_hold_route_takes_seconds(server, manager):
    token = paired(server)
    write_session("h2", working=False)
    manager._poll()
    status, body, _ = ask(server, "POST", "/api/orbs/h2/hold", json.dumps({"seconds": 3}).encode(), token)
    assert status == 200 and json.loads(body)["result"] == "held" and 0 < manager.held_for("h2") <= 3.0
    assert ask(server, "POST", "/api/orbs/h2/hold", b'{"seconds": "soon"}', token)[0] == 400


def test_an_agent_changes_an_orb_by_voice_without_its_menu(server, manager):
    write_session("v9", working=False)
    token = None  # an agent on this computer: straight to 127.0.0.1, no pairing
    assert ask(server, "GET", "/api/orbs/v9/settings")[0] in (401, 403)  # through tailscale serve: not without it
    manager._poll()
    status, body, _ = ask(server, "POST", "/api/orbs/v9/settings",
                          json.dumps({"fx": {"radio": 80, "cave": 40}, "light": True, "size": 90, "keepCard": 99,
                                      "echo": 3}).encode(), token, local=True)
    result = json.loads(body)
    assert status == 200 and result["result"] == "set" and result["refused"] == ["echo"]
    assert manager.effect("v9") == "radio:80+cave:40" and manager.light_voice("v9")
    assert result["settings"]["size"] == 92 and result["settings"]["keepCard"] == 30  # the nearest, the most
    status, body, _ = ask(server, "GET", "/api/orbs/v9/settings", None, token, local=True)
    assert json.loads(body)["fx"] == {"radio": 80, "cave": 40}
    assert ask(server, "POST", "/api/orbs/v9/settings", b'{"fx": {"cave": 0}, "light": "off"}', token, local=True)[0] == 200
    assert manager.effect("v9") == "radio:80" and not manager.light_voice("v9")
    assert ask(server, "POST", "/api/orbs/nobody/settings", b'{"light": true}', token, local=True)[0] == 404
    assert ask(server, "POST", "/api/orbs/v9/settings", b'[1, 2]', token, local=True)[0] == 400
    assert ask(server, "POST", "/api/orbs/v9/settings", b'{"light": true}', local=True, page=False,
               kind="text/plain")[0] in (401, 403)  # another site in a browser can't send the page's header


def test_an_agent_gives_its_orb_another_voice_on_the_spot(server, manager):
    write_session("v8", working=False)
    manager._poll()
    pool = manager.config.voice_pool
    assert manager.orb_voice("v8") in pool  # a favourite at random when the orb appeared, kept
    before = manager._item("t1", "Good evening.", "v8")
    status, body, _ = ask(server, "POST", "/api/orbs/v8/settings", b'{"voice": "bf_emma"}', None, local=True)
    result = json.loads(body)
    assert status == 200 and result["applied"] == ["voice"] and result["settings"]["voice"] == "bf_emma"
    item = manager._item("t1", "Good evening.", "v8")
    assert item.voice == "bf_emma" and item.render_key != before.render_key  # made again in the new voice
    status, body, _ = ask(server, "POST", "/api/orbs/v8/settings", b'{"voice": "george; rm"}', None, local=True)
    assert json.loads(body)["refused"] == ["voice"] and manager.orb_voice("v8") == "bf_emma"
    ask(server, "POST", "/api/orbs/v8/settings", b'{"voice": ""}', None, local=True)
    assert manager.orb_voice("v8") == "" and manager.state.get("v8").get("voice") == "usual"
    usual = manager._item("t1", "Good evening.", "v8")
    assert usual.voice == "" and usual.render_key != item.render_key
    manager._remove("v8")
    manager._poll()  # the orb back after the app's restart: the usual voices stay, no random one
    assert manager.orb_voice("v8") == ""
    ask(server, "POST", "/api/orbs/v8/settings", b'{"voice": "random"}', None, local=True)
    assert manager.orb_voice("v8") in pool


def test_every_orb_session_is_told_how_to_change_its_orb():
    from agent_orbs.bridge import common

    text = common.instructions().replace("{orb}", "abc-123")
    assert "/api/orbs/abc-123/settings" in text and '{"fx":{"cave":40}}' in text
