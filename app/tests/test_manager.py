"""The click flow with audio and speech stubbed: nothing reaches the speakers."""

import json
import time

import numpy as np
import pytest
from PySide6.QtWidgets import QApplication

from agent_orbs import app as orbs_app
from agent_orbs import paths


class FakeVoice:
    def __init__(self, tag):
        self.tag = tag
        self.done = False


class FakePlayer:
    def __init__(self, wake=0.65):
        self.played = []
        self.faded = []
        self.warmed = 0
        self._finished = []

    def warm(self):
        self.warmed += 1

    def play(self, samples, gain=1.0, tag=""):
        voice = FakeVoice(tag)
        self.played.append(tag)
        return voice

    def fade_out(self, voice, seconds=0.5):
        voice.done = True
        self.faded.append(voice.tag)
        self._finished.append(voice)

    def collect_finished(self):
        done, self._finished = self._finished, []
        return done


class FakeSpeaker:
    def __init__(self, on_done):
        self.on_done = on_done
        self.jobs = []

    def render(self, sid, key, text, profile, effect=""):
        self.jobs.append((sid, key, text))
        self.on_done(sid, key, np.zeros(2400, dtype=np.float32), "fake")


@pytest.fixture()
def manager(monkeypatch):
    QApplication.instance() or QApplication([])
    paths.ensure()
    for folder in (paths.SESSIONS, paths.JOINED):
        for f in folder.glob("*.json"):
            f.unlink()
    paths.APP_STATE.unlink(missing_ok=True)
    for f in paths.VOICE_CACHE.glob("*.npy"):  # an earlier test's rendered answer would play without a render
        f.unlink()
    monkeypatch.setattr(orbs_app, "Player", FakePlayer)
    monkeypatch.setattr(orbs_app, "Speaker", FakeSpeaker)
    m = orbs_app.Manager()
    yield m
    for orb in list(m.orbs.values()):
        orb.close()


def write_session(sid, **fields):
    now = int(time.time() * 1000)
    (paths.JOINED / f"{sid}.json").write_text(json.dumps({"id": sid}), encoding="utf-8")
    data = {"id": sid, "heartbeat": now, "title": "Test", "folder": "life", "dictation": "inbox", **fields}
    path = paths.SESSIONS / f"{sid}.json"
    path.write_text(json.dumps(data), encoding="utf-8")
    # make sure the poll sees a new mtime even within the same clock tick
    stamp = time.time() + len(json.dumps(data)) * 1e-6
    import os

    os.utime(path, (stamp, stamp))


def flush():
    QApplication.processEvents()


def test_working_then_ready_chimes_and_click_plays(manager):
    write_session("s1", working=True, lastPrompt="Do the thing")
    manager._poll()
    orb = manager.orbs["s1"]
    assert orb.mode == "working"
    manager.orb_clicked(orb)  # a working orb ignores clicks
    assert not orb.pending_play

    write_session("s1", working=False, replyId="t1", replyText="Done. Long written reply.",
                  spoken={"turnId": "t1", "text": "Done, sir."})
    manager._poll()
    flush()
    assert orb.mode == "ready"
    assert "chime" in manager.player.played  # arrival: chime
    assert any(text == "Done, sir." for _, _, text in manager.speaker.jobs)  # rendered silently, early

    manager.orb_clicked(orb)
    assert orb.pending_play
    manager._begin("s1", manager.item_for(manager.folder.sessions["s1"]))
    flush()
    assert orb.mode == "playing"
    assert manager.state.get("s1")["heard"] == "t1"
    assert manager.state.get("s1")["lastSpoken"] == "Done, sir."

    manager.orb_clicked(orb)  # second click: fade out and stop
    manager._tick()
    assert "s1" in manager.player.faded
    assert orb.mode == "idle"


def test_no_spoken_version_reads_the_cleaned_reply(manager):
    write_session("s2", working=False, replyId="t9", replyText="## Result\n\nAll **three** checks passed.")
    manager._poll()
    item = manager.item_for(manager.folder.sessions["s2"])
    assert item.text == "Result. All three checks passed."


def test_first_poll_does_not_chime(manager):
    write_session("s3", working=False, replyId="t2", spoken={"turnId": "t2", "text": "Ready."})
    manager.first_poll = True
    manager._poll()
    flush()  # the audio arrives after the first poll
    assert manager.orbs["s3"].mode == "ready"
    assert "chime" not in manager.player.played


def test_colors_are_unique_and_kept(manager):
    for sid in ("a", "b", "c"):
        write_session(sid, working=False)
    manager._poll()
    colors = [manager.orbs[s].color_name for s in ("a", "b", "c")]
    assert len(set(colors)) == 3
    assert manager.state.get("b")["color"] == colors[1]


def test_change_colour_picks_another_free_one(manager):
    for sid in ("a", "b"):
        write_session(sid, working=False)
    manager._poll()
    other = manager.orbs["b"].color_name
    before = manager.orbs["a"].color_name
    for _ in range(20):
        name = manager.change_colour(manager.orbs["a"])
        assert name not in (before, other)
        assert manager.state.get("a")["color"] == name
        before = name


def test_chime_choice_previews_and_off_is_silent(manager):
    assert manager.chime_name in ("breath", "bell", "drop", "off")
    manager.set_chime("drop")
    assert manager.config.data["chime"] == "drop" and manager.player.played[-1] == "chime"
    manager.set_chime("off")
    played = len(manager.player.played)
    manager._chime()
    assert len(manager.player.played) == played  # nothing plays
    manager.config.data["chime"] = True  # an older setting
    assert manager.chime_name == "breath"
    manager.set_chime("breath")  # leave the shared test settings as found


def test_waiting_session_asks_once(manager):
    write_session("w", working=False, waiting={"what": "permission prompt", "since": 5})
    manager._poll()
    item = manager.item_for(manager.folder.sessions["w"])
    assert item.key == "wait:5" and "approval" in item.text
    flush()
    assert manager.orbs["w"].mode == "ready"


def test_removed_join_removes_the_orb(manager):
    write_session("r", working=False)
    manager._poll()
    assert "r" in manager.orbs
    (paths.JOINED / "r.json").unlink()
    manager._poll()
    assert "r" not in manager.orbs


class SlowSpeaker(FakeSpeaker):
    """Holds the audio back until `finish` is called."""

    def render(self, sid, key, text, profile, effect=""):
        self.jobs.append((sid, key, text))

    def finish(self):
        for sid, key, _text in self.jobs:
            self.on_done(sid, key, np.zeros(2400, dtype=np.float32), "fake")


def test_no_chime_until_the_answer_can_be_heard(monkeypatch):
    QApplication.instance() or QApplication([])
    paths.ensure()
    for folder in (paths.SESSIONS, paths.JOINED):
        for f in folder.glob("*.json"):
            f.unlink()
    monkeypatch.setattr(orbs_app, "Player", FakePlayer)
    monkeypatch.setattr(orbs_app, "Speaker", SlowSpeaker)
    m = orbs_app.Manager()
    m.config.data["chime"] = "breath"
    try:
        write_session("slow", working=False, replyId="t7", spoken={"turnId": "t7", "text": "Ready, sir."})
        m._poll()
        flush()
        assert m.orbs["slow"].mode == "working"  # spinner while the voice renders
        assert "chime" not in m.player.played
        m.speaker.finish()
        flush()
        assert m.orbs["slow"].mode == "ready" and "chime" in m.player.played
    finally:
        for orb in list(m.orbs.values()):
            orb.close()


def test_auto_speak_plays_a_new_answer_and_keeps_the_card(manager):
    manager.config.data["chime"] = "breath"
    write_session("auto", working=False)
    manager._poll()
    manager.state.set("auto", autospeak=True, linger=10)
    timer = []  # the timer after the chime, held: on a busy machine it could fire within the flush
    manager._auto_start = lambda sid, key: timer.append((sid, key))
    write_session("auto", working=False, replyId="t3", spoken={"turnId": "t3", "text": "Done, sir."})
    manager._poll()
    flush()
    assert manager.orbs["auto"].mode == "ready" and "chime" in manager.player.played
    del manager._auto_start
    manager._auto_start("auto", "t3")  # what the timer does after the chime
    assert "auto" in manager.voices and "auto" in manager.auto_playing
    assert manager.state.get("auto")["heard"] == "t3"
    manager.player.fade_out(manager.voices["auto"])
    manager._tick()
    assert "auto" not in manager.voices
    assert manager.card_hold["auto"] > time.monotonic() + 8  # the card stays about 10 s


def test_auto_speak_waits_for_the_one_playing(manager):
    for sid in ("p1", "p2"):
        write_session(sid, working=False, replyId=f"r-{sid}", spoken={"turnId": f"r-{sid}", "text": "Hello."})
    manager._poll()
    flush()
    manager._auto_start("p1", "r-p1")
    manager._auto_play("p2", "r-p2")  # p1 is speaking: p2 waits its turn
    assert manager.auto_queue == [("p2", "r-p2")] and "p2" not in manager.voices


def test_card_stays_after_the_mouse_leaves(manager):
    write_session("hold", working=False)
    manager._poll()
    manager.set_linger(manager.orbs["hold"], 12)
    manager._hover_prev = {"hold"}  # it was hovered; now it isn't
    manager._track_hover(time.monotonic())
    assert 11 < manager.card_hold["hold"] - time.monotonic() <= 12
    manager.set_linger(manager.orbs["hold"], 0)
    manager.card_hold.clear()
    manager._hover_prev = {"hold"}
    manager._track_hover(time.monotonic())
    assert "hold" not in manager.card_hold  # off: it goes as before


def test_transparency_is_kept_per_orb(manager):
    write_session("glass", working=False)
    manager._poll()
    orb = manager.orbs["glass"]
    manager.set_opacity(orb, 0.4)
    assert orb.opacity == 0.4 and manager.state.get("glass")["opacity"] == 0.4
    manager.set_opacity(orb, 0.05)
    assert orb.opacity == 0.2  # never fully invisible


def test_rehome_keeps_orbs_on_a_screen(manager):
    from PySide6.QtCore import QPointF

    write_session("far", working=False)
    manager._poll()
    orb = manager.orbs["far"]
    orb.move_center(QPointF(50000, 50000))  # where an unplugged screen was
    manager._rehome()
    from PySide6.QtGui import QGuiApplication

    assert QGuiApplication.screenAt(orb.center_global().toPoint()) is not None


def test_a_question_mid_turn_is_ready_to_hear(manager):
    write_session("ask", working=True, lastPrompt="Do it",
                  waiting={"what": "question", "since": 42, "question": "Which colour do you prefer?",
                           "options": ["Teal", "Gold", "Red"]})
    manager._poll()
    flush()
    session = manager.folder.sessions["ask"]
    item = manager.item_for(session)
    assert item.key == "wait:42"
    assert "Which colour do you prefer?" in item.text and "Teal, Gold, or Red" in item.text
    assert manager.orbs["ask"].mode == "ready"  # no more spinner while it waits on me
    body = manager._card_body(manager.orbs["ask"], session, time.monotonic(), True)
    assert body.startswith("Which colour do you prefer?") and "• Gold" in body
    assert manager._card_status(session) == "Waiting for you"


def test_a_permission_says_what_it_is_for(manager):
    write_session("perm", working=True, waiting={"what": "permission prompt", "since": 7,
                                                 "detail": "run a command: restart the orb app"})
    manager._poll()
    text = manager.item_for(manager.folder.sessions["perm"]).text
    assert "approval to run a command: restart the orb app" in text


def test_a_press_in_the_margin_is_ignored(manager):
    from PySide6.QtCore import QPoint, QPointF, Qt
    from PySide6.QtTest import QTest

    write_session("m1", working=False)
    manager._poll()
    orb = manager.orbs["m1"]
    orb.move_center(QPointF(400, 400))
    QTest.mousePress(orb, Qt.MouseButton.LeftButton, Qt.KeyboardModifier.NoModifier, QPoint(2, 2))
    assert not orb.pressed
    middle = QPoint(orb.width() // 2, orb.height() // 2)
    QTest.mousePress(orb, Qt.MouseButton.LeftButton, Qt.KeyboardModifier.NoModifier, middle)
    assert orb.pressed
    QTest.mouseRelease(orb, Qt.MouseButton.LeftButton, Qt.KeyboardModifier.NoModifier, middle)


def test_a_press_wakes_the_sound_output_unless_the_orb_works(manager):
    from PySide6.QtCore import QPoint, QPointF, Qt
    from PySide6.QtTest import QTest

    write_session("w1", working=False, replyId="t1", spoken={"turnId": "t1", "text": "Done."})
    write_session("w2", working=True)
    manager._poll()
    for sid, warmed in (("w2", 0), ("w1", 1)):
        orb = manager.orbs[sid]
        orb.move_center(QPointF(400, 400))
        middle = QPoint(orb.width() // 2, orb.height() // 2)
        QTest.mousePress(orb, Qt.MouseButton.LeftButton, Qt.KeyboardModifier.NoModifier, middle)
        orb.hold_timer.stop()
        orb.pressed = False
        assert manager.player.warmed == warmed  # a working orb ignores clicks: no need


def test_a_name_the_user_gives_wins_over_the_session_title(manager):
    write_session("n1", title="Fixing the third bug in the map frame")
    manager._poll()
    assert manager._title("n1") == "Fixing the third bug in the map frame"
    manager.rename("n1", "  WoW   add-ons ")
    assert manager._title("n1") == "WoW add-ons"
    assert manager.state.get("n1")["name"] == "WoW add-ons"
    write_session("n1", title="Another task")  # the agent retitles: the user's name stays
    manager._poll()
    assert manager._title("n1") == "WoW add-ons"
    manager.rename("n1", "")
    assert manager._title("n1") == "Another task"


def test_a_voice_is_made_once_even_when_two_are_asked_for(manager):
    """A new answer's voice and the last answer's, asked for together, each made once: the
    second used to wipe the first's mark, and every refresh queued the first again."""
    class SlowSpeaker:
        def __init__(self):
            self.jobs = []

        def render(self, sid, key, text, profile, effect=""):
            self.jobs.append(key)  # finishes only when the test says so

    slow = SlowSpeaker()
    manager.speaker = slow
    a, b = manager._item("t2", "The new answer."), manager._item("t1", "The last one.")
    for _ in range(5):  # refreshes while both are being made
        manager._ensure_audio("s1", a)
        manager._ensure_audio("s1", b)
    assert slow.jobs == [a.render_key, b.render_key]
    manager._on_speech("s1", a.render_key, np.zeros(2400, dtype=np.float32), "fake")
    manager._ensure_audio("s1", a)
    manager._ensure_audio("s1", b)
    assert slow.jobs == [a.render_key, b.render_key]


def test_the_cave_keeps_the_voice_and_lets_its_echo_die_after_it():
    from agent_orbs.speech import RATE, apply_effect, cave, cave_response

    t = np.arange(RATE) / RATE
    voice = (0.3 * np.sin(2 * np.pi * 220 * t)).astype(np.float32)
    out = cave(voice)
    faint = apply_effect('cave:40', voice)
    def echo_share(a):  # the echo after the voice, against the voice itself
        return np.sqrt(np.mean(a[len(voice): len(voice) + RATE // 2] ** 2)) / np.sqrt(np.mean(a[: len(voice)] ** 2))
    assert echo_share(faint) < echo_share(out)  # the slider: a fainter echo
    assert out.dtype == np.float32 and np.isfinite(out).all()
    assert len(out) > len(voice) + RATE // 2  # the rock answers after the voice stops
    assert np.abs(out[len(voice) + RATE // 10: len(voice) + RATE // 5]).max() > 1e-3
    assert np.abs(out).max() <= 0.9  # leveled as every voice
    ir = cave_response()
    assert np.abs(ir[: int(0.02 * RATE)]).max() == 0  # 20 ms before the first echo
    spectrum, freqs = np.abs(np.fft.rfft(ir)), np.fft.rfftfreq(len(ir), 1 / RATE)
    assert spectrum[freqs > 8000].mean() < spectrum[freqs < 2000].mean() / 10  # the stone swallows the highs


def test_a_cave_orb_has_its_own_voice_and_the_others_keep_theirs(manager):
    plain = manager._item("t1", "Done, sir.", "s1")
    manager.set_effect("s1", "cave", True)
    deep = manager._item("t1", "Done, sir.", "s1")
    assert deep.effect == "cave:70" and deep.render_key != plain.render_key  # made again, the phone fetches it again
    assert manager._item("t1", "Done, sir.", "s2") == plain._replace()  # another orb: unchanged
    rendered = []
    manager.speaker.render = lambda *a: rendered.append(a)
    manager._ensure_audio("s1", deep)
    assert rendered and rendered[0][4] == "cave:70"
    manager.set_effect("s1", "cave", 40)  # the menu's slider: a fainter echo is another voice
    faint = manager._item("t1", "Done, sir.", "s1")
    assert faint.effect == "cave:40" and faint.render_key not in (plain.render_key, deep.render_key)
    manager.set_effect("s1", "cave", 0)
    assert manager._item("t1", "Done, sir.", "s1") == plain


def test_a_light_orb_is_voiced_by_the_light_voice_with_its_cave(manager):
    from agent_orbs.speech import LIGHT_PROFILE

    plain = manager._item("t1", "Done, sir.", "s1")
    manager.set_effect("s1", "cave", 50)
    manager.set_light("s1", True)
    light = manager._item("t1", "Done, sir.", "s1")
    assert light.light and light.effect == "cave:50" and light.render_key != plain.render_key
    rendered = []
    manager.speaker.render = lambda *a: rendered.append(a)
    manager._ensure_audio("s1", light)
    assert rendered[0][3] == LIGHT_PROFILE and rendered[0][4] == "cave:50"  # Kokoro, then the cave
    manager.set_light("s1", False)
    manager.set_effect("s1", "cave", 0)
    assert manager._item("t1", "Done, sir.", "s1") == plain


def test_the_radio_keeps_the_middle_of_the_voice_softly(manager):
    from agent_orbs.speech import RATE, radio

    t = np.arange(RATE * 2) / RATE
    voice = (0.2 * np.sin(2 * np.pi * 1000 * t) + 0.2 * np.sin(2 * np.pi * 7000 * t)).astype(np.float32)
    out = radio(voice, 1.0)
    assert len(out) == len(voice) and np.isfinite(out).all() and np.abs(out).max() <= 0.9
    spectrum, freqs = np.abs(np.fft.rfft(out)), np.fft.rfftfreq(len(out), 1 / RATE)
    near = lambda hz: spectrum[np.abs(freqs - hz) < 20].max()  # noqa: E731
    assert near(7000) < near(1000) / 20  # above 3400 Hz: gone, as through a small speaker
    assert abs(out[0]) < 0.01 and abs(out[-1]) < 0.05  # no click at either end
    manager.set_effect("s1", "radio", 50)
    assert manager._item("t1", "Done, sir.", "s1").effect == "radio:50"
    manager.set_effect("s1", "cave", 60)  # stacked: through the radio, then into the cave
    manager.set_effect("s1", "radio", 80)
    assert manager.effect("s1") == "radio:80+cave:60"
    manager.set_effect("s1", "radio", 0)
    assert manager.effect("s1") == "cave:60"
    manager.set_effect("s1", "cave", 0)
    assert manager.effect("s1") == ""
    manager.state.set("s2", sound="radio", strength=50, cave=50)  # as kept before the stack
    assert manager.effect("s2") == "radio:50"


def test_stacked_effects_play_in_turn():
    from agent_orbs.speech import RATE, apply_effect, cave, radio

    voice = (0.2 * np.sin(2 * np.pi * 440 * np.arange(RATE) / RATE)).astype(np.float32)
    assert np.allclose(apply_effect("radio:80+cave:60", voice), cave(radio(voice, 0.8), wet=0.6))
