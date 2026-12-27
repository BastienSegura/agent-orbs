"""Name tags kept under the orbs, and orbs grey while their agent works (Bastien, 27/12/2026)."""

import time

from PySide6.QtGui import QColor, QImage

from agent_orbs import look

from test_manager import manager, write_session  # noqa: F401  (the fixture)


def settle(m, orb, seconds=2.0):
    for _ in range(int(seconds / 0.1)):
        orb.tick(0.1, time.monotonic())
        m._tick_tags(0.1)


def test_an_orb_is_grey_while_its_agent_works_and_in_colour_once_it_answered(manager):
    write_session("g1", working=True, lastPrompt="Do the thing")
    manager._poll()
    orb = manager.orbs["g1"]
    assert orb.busy
    settle(manager, orb)
    assert orb.grey_mix > 0.95
    orb.grab()  # it draws, grey, with its arc

    write_session("g1", working=False, replyId="t1", replyText="Done.", spoken={"turnId": "t1", "text": "Done."})
    manager._poll()
    assert not orb.busy
    settle(manager, orb)
    assert orb.grey_mix < 0.05


def test_waiting_on_me_is_not_working_so_the_orb_keeps_its_colour(manager):
    write_session("g2", working=True, waiting={"what": "question", "question": "Which one?"})
    manager._poll()
    orb = manager.orbs["g2"]
    assert not orb.busy
    settle(manager, orb)
    assert orb.grey_mix < 0.05


def test_grey_while_working_can_be_turned_off(manager):
    manager.set_grey_working(False)
    write_session("g3", working=True, lastPrompt="Do the thing")
    manager._poll()
    orb = manager.orbs["g3"]
    settle(manager, orb)
    assert orb.grey_mix < 0.05
    manager.set_grey_working(True)
    settle(manager, orb)
    assert orb.grey_mix > 0.95


def test_a_world_is_drained_of_colour_its_transparency_kept():
    image = QImage(2, 1, QImage.Format.Format_ARGB32_Premultiplied)
    image.setPixelColor(0, 0, QColor(255, 120, 0, 255))
    image.setPixelColor(1, 0, QColor(0, 0, 255, 128))
    grey = look.greyed(image, 1.0)
    a, b = grey.pixelColor(0, 0), grey.pixelColor(1, 0)
    assert a.red() == a.green() == a.blue() and a.alpha() == 255
    assert abs(b.red() - b.green()) <= 1 and abs(b.green() - b.blue()) <= 1 and abs(b.alpha() - 128) <= 1
    assert look.greyed(image, 0.0).pixelColor(0, 0) == image.pixelColor(0, 0)
    c = look.desaturate(QColor("#47B8FF"), 1.0)
    assert c.red() == c.green() == c.blue()


def test_names_are_kept_under_every_orb_when_asked(manager):
    write_session("n1", working=False, title="Release notes")
    write_session("n2", working=False, title="Agent orbs")
    manager._poll()
    one, two = manager.orbs["n1"], manager.orbs["n2"]
    settle(manager, one)
    assert not manager.tags  # off by default: the name is on the card only

    manager.set_names(True)
    settle(manager, one)
    assert set(manager.tags) == {"n1", "n2"}
    tag = manager.tags["n1"]
    assert tag.isVisible() and tag.text == "Release notes" and tag.level > 0.9
    assert tag.y() > one.center_global().y()  # under the orb
    tag.grab()

    manager.rename("n1", "Notes")
    settle(manager, one)
    assert tag.text == "Notes"

    manager.card.show_for(one, "Notes")  # its card carries the name: the tag steps aside
    manager.card.level = 1.0
    settle(manager, one, 1.0)
    assert not tag.isVisible()
    assert manager.tags["n2"].isVisible()

    manager.set_names(False)
    settle(manager, two)
    assert not any(t.isVisible() for t in manager.tags.values())


def test_a_tag_goes_with_its_orb(manager):
    manager.set_names(True)
    write_session("n3", working=False, title="Gone soon")
    manager._poll()
    settle(manager, manager.orbs["n3"])
    assert "n3" in manager.tags
    manager._remove("n3")
    for _ in range(30):
        manager._tick_tags(0.1)
    assert "n3" not in manager.tags


def test_an_agent_turns_both_on_and_off_for_every_orb(manager):
    write_session("a1", working=False)
    manager._poll()
    result = manager.phone_settings("a1", {"names": "on", "greyWorking": False})
    assert set(result["applied"]) == {"names", "greyWorking"} and not result["refused"]
    assert result["settings"]["names"] is True and result["settings"]["greyWorking"] is False
    assert manager.show_names and not manager.grey_working
    assert manager.config.data["names"] is True  # kept across restarts
    manager.phone_settings("a1", {"names": False, "greyWorking": "on"})
    assert not manager.show_names and manager.grey_working


def test_a_tag_stays_under_an_orb_near_the_bottom_edge(manager):
    from PySide6.QtCore import QPointF
    from PySide6.QtGui import QGuiApplication

    manager.set_names(True)
    write_session("e1", working=False, title="Edge")
    manager._poll()
    orb = manager.orbs["e1"]
    geo = QGuiApplication.primaryScreen().geometry()
    r = orb.draw_d / 2
    for gap_below in (r + 12, r + 4):  # short of room for the tag, then as close as an orb is kept to the edge
        orb.move_center(QPointF(geo.center().x(), geo.bottom() - gap_below))
        settle(manager, orb, 0.5)
        tag = manager.tags["e1"]
        assert tag.y() + tag.SHADOW > orb.center_global().y()  # still under the orb
        assert tag.y() + tag.SHADOW + tag.box_h <= geo.bottom()
    orb.move_center(QPointF(geo.center().x(), geo.bottom() - 2))  # half off the screen: above it
    settle(manager, orb, 0.5)
    assert manager.tags["e1"].y() + manager.tags["e1"].SHADOW + manager.tags["e1"].box_h < orb.center_global().y()
