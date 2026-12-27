"""The bar under an orb (Bastien, 27/12/2026): play, name and microphone on hover; the answer's live waves while
it plays, with pause; my voice's waves while I talk, with cancel, Queue and send."""

import json

import numpy as np
from PySide6.QtCore import QPointF

from agent_orbs import audio, paths
from agent_orbs.orb import OrbBar

from test_dictation import FakeDictation, flush, manager  # noqa: F401  (the fixture: a fake microphone)
from test_manager import write_session


def bar_tick(m, n=6):
    for _ in range(n):
        m._tick_tags(0.1)


def test_hover_opens_the_bar_and_crossing_to_it_keeps_it(manager):
    orb = manager.orbs["d1"]
    bar_tick(manager)
    assert "d1" not in manager.tags  # names off, nothing hovered: nothing under it
    orb.hovered = True
    bar_tick(manager)
    bar = manager.tags["d1"]
    assert bar.mode == "hover" and bar.isVisible()
    orb.hovered = False  # the mouse leaves the orb for its bar
    bar.hovered = True
    manager._bar_until["d1"] = 0
    bar_tick(manager)
    assert bar.mode == "hover"
    bar.hovered = False
    manager._bar_until["d1"] = 0
    bar_tick(manager, 20)
    assert not bar.isVisible()

    manager.set_names(True)  # with names on, the bar closes back into the name
    orb.hovered = True
    bar_tick(manager)
    orb.hovered = False
    manager._bar_until["d1"] = 0
    bar_tick(manager)
    assert bar.mode == "name" and bar.isVisible()
    manager.set_names(False)  # the app's own setting: back as it was for the other tests


def test_play_pause_resume_and_stop_from_the_bar(manager):
    write_session("d1", working=False, replyId="t1", replyText="Done.", spoken={"turnId": "t1", "text": "Done, sir."})
    manager._poll()
    flush()
    orb = manager.orbs["d1"]
    assert orb.mode == "ready"
    orb.hovered = True
    bar_tick(manager)
    bar = manager.tags["d1"]
    state = manager._bar_state("d1", orb, "hover")
    assert state["can_play"] and state["fresh"]

    manager.bar_action("d1", "play")  # no click delay: it plays at once
    assert "d1" in manager.voices and orb.mode == "playing"
    bar_tick(manager)
    assert bar.mode == "playing"

    manager.bar_action("d1", "pause")
    assert manager.voices["d1"].paused and orb.mode == "idle"
    bar_tick(manager)
    assert bar.mode == "playing" and manager._bar_state("d1", orb, "playing")["paused"]
    manager.orb_clicked(orb)  # a click on the orb goes on
    assert not manager.voices["d1"].paused and orb.mode == "playing"
    manager.orb_clicked(orb)  # and a second one stops, as before
    manager._tick()
    assert "d1" not in manager.voices


def test_a_working_orb_offers_no_play(manager):
    write_session("d1", working=True)
    manager._poll()
    orb = manager.orbs["d1"]
    assert not manager._bar_state("d1", orb, "hover")["can_play"]
    manager.bar_action("d1", "play")
    assert "d1" not in manager.voices


def test_the_microphone_send_and_cancel(manager):
    orb = manager.orbs["d1"]
    manager.bar_action("d1", "mic")
    assert manager.dictation is not None and manager.dictation.sid == "d1"
    bar_tick(manager)
    assert manager.tags["d1"].mode == "recording"
    manager.bar_action("d1", "cancel")
    assert manager.dictation is None and FakeDictation.last.cancelled

    manager.bar_action("d1", "mic")
    FakeDictation.last.on_started()
    flush()
    manager.bar_action("d1", "send")
    assert FakeDictation.last.finished and manager.dictation.phase == "transcribing"
    bar_tick(manager)
    assert manager.tags["d1"].mode == "transcribing"
    FakeDictation.last.on_final("Hello there.", 1.0)
    flush()
    inbox = json.loads((paths.INBOX / "d1.json").read_text(encoding="utf-8"))
    assert inbox["text"] == "Hello there."


def test_queue_keeps_what_i_said_for_the_next_prompt(manager):
    write_session("d1", working=False, notes=True)
    manager._poll()
    manager.bar_action("d1", "mic")
    FakeDictation.last.on_started()
    flush()
    manager.bar_action("d1", "queue")
    FakeDictation.last.on_final("Also check the docs.", 1.0)
    flush()
    notes = [json.loads(p.read_text(encoding="utf-8")) for p in (paths.NOTES / "d1").glob("*.json")]
    assert any(n["text"] == "Also check the docs." and n.get("queued") for n in notes)
    assert not (paths.INBOX / "d1.json").exists()  # no answer starts
    for p in (paths.NOTES / "d1").glob("*.json"):
        p.unlink()


def test_its_own_buttons_are_not_a_click_away(manager, monkeypatch):
    from agent_orbs import app as orbs_app

    orb = manager.orbs["d1"]
    manager.bar_action("d1", "mic")
    bar_tick(manager)
    bar = manager.tags["d1"]
    on_bar = QPointF(bar.x() + bar.SHADOW + bar.box_w / 2, bar.y() + bar.SHADOW + bar.box_h / 2)
    monkeypatch.setattr(orbs_app.QCursor, "pos", staticmethod(lambda: on_bar.toPoint()))
    monkeypatch.setattr(orbs_app.native, "left_button_down", lambda: True)
    manager._button_was_down = False
    manager._check_click_away()
    assert manager.dictation is not None  # Queue, send or cancel will act on it
    far = QPointF(5, 5)
    monkeypatch.setattr(orbs_app.QCursor, "pos", staticmethod(lambda: far.toPoint()))
    manager._button_was_down = False
    manager._check_click_away()
    assert manager.dictation is None  # anywhere else still cancels


def test_the_bar_draws_every_mode(manager):
    write_session("d1", working=False, replyId="t1", replyText="Done.", spoken={"turnId": "t1", "text": "Done."})
    manager._poll()
    flush()
    orb = manager.orbs["d1"]
    bar = OrbBar(manager, orb)
    hits = {"name": set(), "hover": {"play", "mic"}, "playing": {"pause", "mic"},
            "recording": {"cancel", "queue", "send"}, "transcribing": set()}
    for mode in OrbBar.MODES:
        state = {"title": "Agent orbs", "accent": manager._bar_accent(orb), "can_play": True, "fresh": True,
                 "levels": [0.2, 0.9, 0.4]}
        for _ in range(5):
            bar.tick(0.1, mode, state)
        image = bar.grab()  # drawn, its buttons where a click finds them
        assert not image.isNull() and bar.mode == mode
        assert set(bar.hits) == hits[mode]
    bar.close()


def test_pause_holds_the_voice():
    p = audio.Player(wake=0.0)
    voice = audio.Voice(np.ones(1000, dtype=np.float32), 1.0, "x")
    p._voices.append(voice)
    out = np.zeros((100, 1), dtype=np.float32)
    p._callback(out, 100, None, None)
    assert voice.pos == 100
    p.pause(voice, True)
    p._callback(out, 100, None, None)
    assert voice.pos == 100
    p.fade_out(voice)  # paused: it simply ends
    p._callback(out, 100, None, None)
    assert voice.done and voice not in p._voices


def test_hovering_the_name_opens_the_bar(manager):
    manager.set_names(True)
    bar_tick(manager)
    bar = manager.tags["d1"]
    assert bar.mode == "name"
    middle = QPointF(bar.x() + bar.SHADOW + bar.box_w / 2, bar.y() + bar.SHADOW + bar.box_h / 2)
    assert bar.contains_global(middle)  # the name counts as the bar's place
    bar.hovered = True
    bar_tick(manager, 1)
    assert bar.mode == "hover"
    manager.set_names(False)


def test_the_microphone_while_an_answer_plays_stops_it_and_listens(manager):
    write_session("d1", working=False, replyId="t1", replyText="Done.", spoken={"turnId": "t1", "text": "Done, sir."})
    manager._poll()
    flush()
    manager.bar_action("d1", "play")
    assert "d1" in manager.voices
    assert manager._bar_state("d1", manager.orbs["d1"], "playing")["can_talk"]
    manager.bar_action("d1", "mic")
    assert manager.dictation is not None and manager.dictation.sid == "d1"
    assert "d1" in manager.player.faded  # the answer fades out as I start
    bar_tick(manager)
    assert manager.tags["d1"].mode == "recording"
    manager.cancel_dictation()


def test_the_card_while_i_talk_shows_my_newest_words_and_no_hint(manager):
    orb = manager.orbs["d1"]
    manager.begin_dictation(orb)
    FakeDictation.last.on_started()
    flush()
    words = " ".join(f"word{i}" for i in range(120))
    manager.dictation.partial = words
    manager._update_card(0.0)
    card = manager.card
    title, status, _grey, live, _body = card.content
    assert status == "" and live == words  # no "Listening · Click to send"
    assert "·" not in title  # no folder after the name
    assert len(card.layout_["live"][2]) == 3 and card.layout_["live"][4]  # the newest three lines, older cut
    assert card.f_live.italic()
    manager.set_card(status=True, lines=0, folder=True)
    card.content = ()
    manager._update_card(0.0)
    title, status, _grey, _live, _body = card.content
    assert status.startswith("Listening") and "live" not in card.layout_ and "·" in title
    manager.set_card(status=False, lines=3, folder=False)
    manager.cancel_dictation()


def test_ours_are_stacked_card_over_bars_over_orbs(manager, monkeypatch):
    from agent_orbs import app as orbs_app

    stacks = []
    monkeypatch.setattr(orbs_app.native, "stack_on_top", lambda widgets: stacks.append(list(widgets)))
    orb = manager.orbs["d1"]
    orb.hovered = True
    bar_tick(manager)
    manager.card.show_for(orb, "Test")
    manager._keep_on_top()
    order = stacks[-1]
    assert order.index(manager.card) < order.index(manager.tags["d1"]) < order.index(orb)


def test_card_settings_by_voice(manager):
    result = manager.phone_settings("d1", {"liveLines": "all", "listenStatus": "on", "cardFolder": True})
    assert set(result["applied"]) == {"liveLines", "listenStatus", "cardFolder"}
    assert result["settings"]["liveLines"] == manager.LIVE_ALL
    manager.phone_settings("d1", {"liveLines": 3, "listenStatus": False, "cardFolder": False})
    assert manager.live_lines == 3 and not manager.listen_status and not manager.card_folder


def test_the_bar_keeps_one_size_in_every_state(manager):
    orb = manager.orbs["d1"]
    bar = OrbBar(manager, orb)
    sizes = {mode: bar._target(mode, "A rather long orb name, for the test") for mode in OrbBar.MODES if mode != "name"}
    assert len(set(sizes.values())) == 1  # no jump when play starts, nor when I talk
    assert bar._target("name", "Steve")[0] < OrbBar.BAR_FIXED_W  # the name alone stays small
    bar.close()


def test_the_waves_while_an_answer_plays_are_live(manager):
    """Only what has been heard, newest at the right: not the whole answer laid out (27/12/2026)."""
    from agent_orbs.speech import RATE

    voice = audio.Voice(np.concatenate([np.full(RATE, 0.5), np.full(RATE, 0.05)]).astype(np.float32), 1.0, "x")
    assert manager._play_levels(voice) == []  # nothing heard yet
    voice.pos = RATE // 2
    levels = manager._play_levels(voice)
    assert len(levels) == 10 and levels[-1] == 1.0  # half a second: ten blocks, all loud
    voice.pos = 2 * RATE
    levels = manager._play_levels(voice)
    assert len(levels) == 40 and levels[-1] < 0.2 < levels[0]  # the quiet second at the right, newest
