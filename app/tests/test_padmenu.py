"""The controller menu, driven with fake presses: pick, listen, talk."""

import time

from PySide6.QtCore import QPointF

from agent_orbs import native
from agent_orbs.app import MENU_IDLE_S
from agent_orbs.pad import DOUBLE_S, Pad, Taps
from test_dictation import FakeDictation, flush, manager  # noqa: F401  (the fixture)
from test_manager import write_session
from test_pad import FakeXInput


def test_taps_tell_single_from_double():
    t = Taps()
    assert t.press(0.0) is None
    assert t.due(DOUBLE_S - 0.01) is None
    assert t.due(DOUBLE_S + 0.01) == "single"
    assert t.press(1.0) is None
    assert t.press(1.0 + DOUBLE_S - 0.05) == "double"
    assert t.due(5.0) is None


def setup(manager):
    """Three orbs left to right: d1 (from the fixture), a, b; b has a new answer."""
    write_session("a", working=False)
    write_session("b", working=False, replyId="t1", spoken={"turnId": "t1", "text": "Done."})
    manager._poll()
    flush()
    for i, sid in enumerate(("d1", "a", "b")):
        manager.orbs[sid].move_center(QPointF(100 + 100 * i, 500))
    for sid, active in (("d1", 100.0), ("a", 300.0), ("b", 200.0)):  # a was active last
        manager.state.set(sid, active=active)
    x = FakeXInput()
    manager.pad = Pad(backend=x)
    manager.pad.poll(0.0)
    return x


def test_a_press_opens_the_menu_on_the_new_answer_and_presses_move_on(manager):
    setup(manager)
    assert manager.orbs["b"].mode == "ready"
    manager._on_pad("press", 0, 10.0)
    assert manager.pad_menu.is_open and manager.pad_sel == "b"
    assert [row.sid for row in manager.pad_menu.rows] == ["a", "b", "d1"]  # most recently active first
    manager._pad_menu_tick(10.0 + DOUBLE_S + 0.1)  # the opening press doesn't move
    assert manager.pad_sel == "b"
    manager.state.set("d1", active=999.0)  # activity while the menu is open: no reshuffle
    manager._on_pad("press", 0, 11.0)
    manager._pad_menu_tick(11.0 + DOUBLE_S + 0.1)
    assert manager.pad_sel == "d1" and [row.sid for row in manager.pad_menu.rows] == ["a", "b", "d1"]
    manager._on_pad("press", 0, 12.0)
    manager._pad_menu_tick(12.0 + DOUBLE_S + 0.1)
    assert manager.pad_sel == "a"  # wraps around
    manager._pad_menu_tick(12.0 + MENU_IDLE_S + 0.5)
    assert not manager.pad_menu.is_open  # closes by itself


def test_a_double_press_plays_the_selected_orb_and_a_press_stops_it(manager):
    setup(manager)
    manager._on_pad("press", 0, 10.0)
    manager._on_pad("press", 0, 10.2)  # double: listen to b at once
    flush()
    assert not manager.pad_menu.is_open
    assert "b" in manager.voices and manager.orbs["b"].mode == "playing"
    manager._on_pad("press", 0, 12.0)  # while it plays: stop
    assert "b" in manager.player.faded


def test_a_hold_talks_to_the_selected_orb_and_game_clicks_dont_cancel(manager, monkeypatch):
    x = setup(manager)
    manager._on_pad("press", 0, 10.0)
    manager._on_pad("hold", 0, 11.0)
    d = manager.dictation
    assert d is not None and d.sid == "b" and d.by_pad and not manager.pad_menu.is_open
    assert x.motors and x.motors[0][1] > 0  # one buzz: listening
    FakeDictation.last.on_started()
    flush()
    clicks = iter([False, True])
    monkeypatch.setattr(native, "left_button_down", lambda: next(clicks, True))
    manager._check_click_away()
    manager._check_click_away()  # a click in the game
    assert manager.dictation is d
    manager._on_pad("press", 0, 12.0)  # and a press sends, as before
    assert d.phase == "transcribing"


def test_a_hold_while_an_answer_plays_answers_that_orb(manager):
    setup(manager)
    manager._on_pad("press", 0, 10.0)
    manager._on_pad("press", 0, 10.2)
    flush()
    assert "b" in manager.voices
    manager._on_pad("hold", 0, 12.0)
    assert manager.dictation is not None and manager.dictation.sid == "b"


def test_no_orbs_no_menu(manager):
    for orb in list(manager.orbs.values()):
        orb.close()
    manager.orbs.clear()
    manager._on_pad("press", 0, time.monotonic())
    assert not manager.pad_menu.is_open


def test_activity_is_a_prompt_a_reply_or_a_question_not_a_heartbeat(manager):
    manager.state.set("d1", active=1.0)
    write_session("d1", working=False, heartbeat=123)  # only the heartbeat: no activity
    manager._poll()
    assert manager.state.get("d1")["active"] == 1.0
    write_session("d1", working=True, lastPrompt="Next step")
    manager._poll()
    assert manager.state.get("d1")["active"] > 1.0


def test_a_hold_with_nothing_open_answers_the_orb_heard_last(manager):
    x = setup(manager)
    manager.state.set("a", listened=50.0)
    manager.state.set("b", listened=80.0)  # heard last, though "a" was active since
    manager._on_pad("hold", 0, 10.0)
    d = manager.dictation
    assert d is not None and d.sid == "b" and d.by_pad
    assert x.motors and x.motors[0][1] > 0  # one buzz: listening
    menu = manager.pad_menu
    assert menu.isVisible() and not menu.is_open  # a flash, not a menu to drive
    assert [row.sid for row in menu.rows] == ["b"] and menu.rows[0].mode == "listening"
    FakeDictation.last.on_started()
    flush()
    manager._on_pad("press", 0, 10.5)  # a press still sends
    assert d.phase == "transcribing"
    menu.tick(menu.FLASH_S + 0.1)
    assert menu.target == 0.0  # the name fades


def test_a_hold_with_nothing_heard_yet_opens_the_menu(manager):
    setup(manager)
    manager._on_pad("hold", 0, 10.0)
    assert manager.dictation is None and manager.pad_menu.is_open


def test_hearing_an_answer_marks_its_orb(manager):
    setup(manager)
    manager._on_pad("press", 0, 10.0)
    manager._on_pad("press", 0, 10.2)  # double: listen to b
    flush()
    assert manager._last_heard() == "b"
