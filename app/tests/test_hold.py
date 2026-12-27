"""A click plays, a hold listens: the hold is long enough, longer on an answer not yet heard,
and a timer that runs out late never turns a click into listening (Bastien, 27/12/2026)."""

from PySide6.QtCore import QPoint, QPointF, Qt
from PySide6.QtTest import QTest

from agent_orbs import native
from agent_orbs import orb as orb_module

from test_manager import flush, manager, write_session  # noqa: F401  (the fixture)


def press(orb):
    orb.move_center(QPointF(400, 400))
    QTest.mousePress(orb, Qt.MouseButton.LeftButton, Qt.KeyboardModifier.NoModifier,
                     QPoint(orb.width() // 2, orb.height() // 2))


def test_a_press_waits_longer_on_an_answer_not_yet_heard(manager):
    write_session("h1", working=False)
    write_session("h2", working=False, replyId="t1", replyText="Done.", spoken={"turnId": "t1", "text": "Done."})
    manager._poll()
    flush()
    idle, ready = manager.orbs["h1"], manager.orbs["h2"]
    assert ready.mode == "ready" and idle.mode == "idle"
    for orb, wait in ((idle, 500), (ready, 800)):
        press(orb)
        assert orb.hold_timer.isActive() and orb.hold_timer.interval() == wait
        QTest.mouseRelease(orb, Qt.MouseButton.LeftButton, Qt.KeyboardModifier.NoModifier,
                           QPoint(orb.width() // 2, orb.height() // 2))
        assert not orb.hold_timer.isActive() and manager.dictation is None


def test_a_timer_run_out_after_the_button_was_let_go_is_still_a_click(manager, monkeypatch):
    started = []
    monkeypatch.setattr(manager, "begin_dictation", lambda orb: started.append(orb.sid))
    write_session("h3", working=False)
    manager._poll()
    orb = manager.orbs["h3"]
    orb.pressed = True
    monkeypatch.setattr(orb_module.native, "left_button_down", lambda: False)
    orb._hold_fired()  # late, behind a busy frame: the release is on its way
    assert not started and not orb.holding
    monkeypatch.setattr(orb_module.native, "left_button_down", lambda: True)
    orb._hold_fired()  # really held
    assert started == ["h3"] and orb.holding
    monkeypatch.setattr(orb_module.native, "left_button_down", lambda: None)  # unknown here: trust the timer
    orb.holding = False
    orb._hold_fired()
    assert started == ["h3", "h3"]
    assert native.left_button_down is not None


def test_an_agent_sets_the_hold_for_every_orb(manager):
    write_session("h4", working=False)
    manager._poll()
    result = manager.phone_settings("h4", {"hold": 700})
    assert result["applied"] == ["hold"] and result["settings"]["hold"] == 700
    press(manager.orbs["h4"])
    assert manager.orbs["h4"].hold_timer.interval() == 700
    manager.phone_settings("h4", {"hold": 5000})
    assert manager.hold_base == 1500  # kept within reason
    assert manager.phone_settings("h4", {"hold": "long"})["refused"] == ["hold"]
