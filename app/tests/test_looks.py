"""Palettes (classic, executive, shuffle) and themes (clouds, spiral)."""

import pytest

from agent_orbs import look
from agent_orbs.clouds import djb2_seed
from agent_orbs.spiral import Vortex
from test_dictation import flush, manager  # noqa: F401  (the fixture)
from test_manager import write_session


@pytest.fixture(autouse=True)
def default_looks(manager):
    yield
    manager.set_palette("classic")  # the config file outlives a test
    manager.set_theme("clouds")


def three(manager):
    for sid in ("a", "b"):
        write_session(sid)
    manager._poll()
    flush()
    return list(manager.orbs.values())


def test_the_executive_set_pairs_one_to_one_with_the_classic_set():
    assert len(look.EXECUTIVE) == len(look.CLASSIC) == 12
    assert look.counterpart("blue", "executive") == "midnight-navy"
    assert look.counterpart("midnight-navy", "classic") == "blue"
    assert look.counterpart("oxblood", "executive") == "oxblood"


def test_switching_palette_moves_every_orb_and_keeps_them_distinct(manager):
    orbs = three(manager)
    before = {orb.sid: orb.color_name for orb in orbs}
    manager.set_palette("executive")
    after = {orb.sid: orb.color_name for orb in orbs}
    assert all(name in look.EXECUTIVE for name in after.values())
    assert len(set(after.values())) == len(orbs)
    assert manager.state.get("a")["color"] == after["a"]
    manager.set_palette("classic")
    assert {orb.sid: orb.color_name for orb in orbs} == before
    write_session("c")  # a new orb takes a colour from the set in use
    manager.set_palette("executive")
    manager._poll()
    flush()
    assert manager.orbs["c"].color_name in look.EXECUTIVE


def test_shuffle_gives_every_orb_another_colour_all_different(manager):
    orbs = three(manager)
    before = [orb.color_name for orb in orbs]
    manager.shuffle_colours()
    after = [orb.color_name for orb in orbs]
    assert len(set(after)) == len(orbs)
    assert all(a != b for a, b in zip(before, after))


def test_themes_clouds_spiral_and_random_per_orb(manager):
    orbs = three(manager)
    assert all(orb.theme == "clouds" for orb in orbs)
    manager.set_theme("spiral")
    assert all(orb.theme == "spiral" for orb in orbs)
    orbs[0].grab()  # it draws
    manager.set_theme("random")
    picks = {orb.sid: orb.theme for orb in orbs}
    manager.set_theme("random")
    assert {orb.sid: orb.theme for orb in orbs} == picks  # stable per orb
    for sid in ("x1", "x2", "x3", "x4", "x5", "x6"):
        assert manager._theme_for(sid) in ("clouds", "spiral")
    assert {manager._theme_for(f"s{i}") for i in range(40)} == {"clouds", "spiral"}


def test_the_spiral_texture():
    seed, h = djb2_seed("abc")
    image = Vortex(seed, h).render(1.0, 2.0, 1.3, look.palette("charcoal"))
    assert (image.width(), image.height()) == (72, 72)
