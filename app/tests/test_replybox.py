"""The reply box: read the answer, type a reply, drafts per orb."""

from PySide6.QtCore import QPointF, Qt
from PySide6.QtTest import QTest

from agent_orbs import paths
from test_dictation import flush, manager  # noqa: F401  (the fixture)
from test_manager import write_session


def ready(manager, sid="r1", working=False, notes=True):
    for f in (paths.INBOX / f"{sid}.json",):
        f.unlink(missing_ok=True)
    manager.clear_notes(sid)
    write_session(sid, title="WoW add-ons", working=working, notes=notes, replyId="t1",
                  spoken={"turnId": "t1", "text": "The bags are sorted, sir."})
    manager._poll()
    flush()
    return manager.orbs[sid]


def test_a_double_click_opens_the_box_on_the_answer_and_skips_the_click(manager):
    orb = ready(manager)
    manager.orb_clicked(orb)  # the first click of the double: its playback waits
    assert orb.pending_play
    manager.orb_double_clicked(orb)
    box = manager.reply_box
    assert not orb.pending_play and box.isVisible() and box.sid == "r1"
    assert box.summary.toPlainText() == "The bags are sorted, sir."
    assert box.title.text() == "WoW add-ons"
    assert manager.state.get("r1")["heard"] == "t1"  # read counts as heard
    assert manager.orbs["r1"].mode != "ready"


def test_enter_sends_shift_enter_adds_a_line(manager):
    orb = ready(manager)
    manager.open_reply(orb)
    box = manager.reply_box
    QTest.keyClicks(box.input, "Sort them")
    QTest.keyClick(box.input, Qt.Key.Key_Return, Qt.KeyboardModifier.ShiftModifier)
    QTest.keyClicks(box.input, "by rarity")
    assert box.input.toPlainText() == "Sort them\nby rarity"
    QTest.keyClick(box.input, Qt.Key.Key_Return)
    assert not box.isVisible()
    inbox = (paths.INBOX / "r1.json").read_text(encoding="utf-8")
    assert "Sort them\\nby rarity" in inbox
    assert manager.state.get("r1").get("draft", "") == ""


def test_escape_keeps_the_draft_for_that_orb(manager):
    orb = ready(manager)
    manager.open_reply(orb)
    box = manager.reply_box
    QTest.keyClicks(box.input, "Half a thought")
    QTest.keyClick(box.input, Qt.Key.Key_Escape)
    assert not box.isVisible()
    assert manager.state.get("r1")["draft"] == "Half a thought"
    assert not (paths.INBOX / "r1.json").exists()
    manager.open_reply(orb)
    assert box.input.toPlainText() == "Half a thought"


def test_a_reply_to_a_working_session_waits_as_a_note(manager):
    orb = ready(manager, working=True)
    manager.open_reply(orb)
    box = manager.reply_box
    assert "note" in box.status.text()
    QTest.keyClicks(box.input, "Also the bank")
    QTest.keyClick(box.input, Qt.Key.Key_Return)
    assert manager.note_count("r1") == 1 and not (paths.INBOX / "r1.json").exists()


def test_the_card_makes_way_and_talking_closes_the_box(manager):
    orb = ready(manager)
    manager.open_reply(orb)
    orb.hovered = True
    manager._update_card(1000.0)
    assert manager.card.target_level == 0.0
    manager.begin_dictation(orb)
    assert not manager.reply_box.isVisible()


def test_a_real_double_click_on_the_orb(manager):
    orb = ready(manager)
    center = orb.mapFromGlobal(orb.center_global().toPoint())
    QTest.mouseDClick(orb, Qt.MouseButton.LeftButton, pos=center)
    flush()
    assert manager.reply_box.isVisible() and manager.dictation is None
