"""Drag and drop (or paste) onto an orb: files, images, links and text wait
for the next prompt, on the card and as chips in the reply box."""

from PySide6.QtCore import QMimeData, QPointF, Qt, QUrl
from PySide6.QtGui import QColor, QDragEnterEvent, QDropEvent, QImage
from PySide6.QtWidgets import QApplication

from agent_orbs import paths
from test_dictation import flush, manager  # noqa: F401  (the fixture)
from test_manager import write_session


def orb_for(manager, sid="s1", notes=True):
    manager.clear_notes(sid)
    write_session(sid, working=False, notes=notes)
    manager._poll()
    flush()
    return manager.orbs[sid]


def mime_files_and_link(tmp_path):
    shot = tmp_path / "shot.txt"
    shot.write_text("hello", encoding="utf-8")
    mime = QMimeData()
    mime.setUrls([QUrl.fromLocalFile(str(shot))])
    return mime, shot


def test_files_links_text_and_images_are_staged(manager, tmp_path):
    orb_for(manager)
    mime, shot = mime_files_and_link(tmp_path)
    assert manager.stage("s1", mime) == 1
    link = QMimeData()
    link.setUrls([QUrl("https://example.com/docs/page")])
    assert manager.stage("s1", link) == 1
    text = QMimeData()
    text.setText("Use the second option, not the first one we tried")
    assert manager.stage("s1", text) == 1
    image = QMimeData()
    picture = QImage(8, 8, QImage.Format.Format_RGB32)
    picture.fill(QColor("red"))
    image.setImageData(picture)
    assert manager.stage("s1", image) == 1
    items = [item for _p, item in manager.staged("s1")]
    kinds = [item["kind"] for item in items]
    assert kinds == ["file", "link", "text", "file"]
    assert items[0]["path"] == str(shot)
    assert items[3]["image"] and items[3]["path"].startswith(str(paths.ATTACHMENTS))
    labels = [manager.stage_label(item) for item in items]
    assert labels[:2] == ["shot.txt", "example.com/docs/page"] and labels[2].startswith("“Use the second")
    session = manager.folder.sessions["s1"]
    assert manager._card_status(session) == "4 attached for your next prompt"
    manager._keep_note("s1", "and hurry")
    assert manager._card_status(session) == "4 attached · 1 note for your next prompt"
    body = manager._card_body(manager.orbs["s1"], session, 0.0, False)
    assert body.startswith("• shot.txt\n• example.com/docs/page")


def test_a_bridge_without_notes_takes_no_drop(manager, tmp_path):
    orb_for(manager, "s2", notes=False)
    mime, _shot = mime_files_and_link(tmp_path)
    assert manager.stage("s2", mime) == 0 and manager.note_count("s2") == 0


def test_dropping_on_the_orb_highlights_copies_and_flashes(manager, tmp_path):
    orb = orb_for(manager)
    mime, _shot = mime_files_and_link(tmp_path)
    center = orb.rect().center()
    actions = Qt.DropAction.CopyAction | Qt.DropAction.MoveAction
    enter = QDragEnterEvent(center, actions, mime, Qt.MouseButton.LeftButton, Qt.KeyboardModifier.NoModifier)
    QApplication.sendEvent(orb, enter)
    assert enter.isAccepted() and orb.drop_hover and enter.dropAction() == Qt.DropAction.CopyAction
    drop = QDropEvent(QPointF(center), actions, mime, Qt.MouseButton.LeftButton, Qt.KeyboardModifier.NoModifier)
    QApplication.sendEvent(orb, drop)
    assert drop.isAccepted() and drop.dropAction() == Qt.DropAction.CopyAction  # the file is never moved
    assert not orb.drop_hover and orb.drop_flash is not None
    assert manager.note_count("s1") == 1
    orb.grab()  # it draws the flash


def test_chips_in_the_reply_box_and_pasting_files(manager, tmp_path):
    orb = orb_for(manager)
    mime, _shot = mime_files_and_link(tmp_path)
    manager.stage("s1", mime)
    manager.open_reply(orb)
    box = manager.reply_box
    assert [chip.text() for chip in box.chips.chips] == ["shot.txt  ×"]
    other = tmp_path / "notes.md"
    other.write_text("x", encoding="utf-8")
    pasted = QMimeData()
    pasted.setUrls([QUrl.fromLocalFile(str(other))])
    box.input.insertFromMimeData(pasted)  # a pasted file: a chip, not text
    assert box.input.toPlainText() == "" and len(box.chips.chips) == 2
    plain = QMimeData()
    plain.setText("just words")
    box.input.insertFromMimeData(plain)
    assert box.input.toPlainText() == "just words"
    box.chips.chips[0].click()  # its cross removes it
    assert manager.note_count("s1") == 1 and [c.text() for c in box.chips.chips] == ["notes.md  ×"]
