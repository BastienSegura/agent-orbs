"""Hold-to-talk with a fake microphone and transcriber."""

import json
import time

import numpy as np
import pytest
from PySide6.QtGui import QGuiApplication
from PySide6.QtWidgets import QApplication

from agent_orbs import app as orbs_app
from agent_orbs import paths, stt
from test_manager import FakePlayer, FakeSpeaker, write_session


class FakeDictation:
    last = None

    def __init__(self, transcriber, on_started, on_partial, on_final, on_error):
        self.on_started, self.on_partial, self.on_final, self.on_error = on_started, on_partial, on_final, on_error
        self.finished = self.cancelled = False
        FakeDictation.last = self

    def finish(self):
        self.finished = True

    def cancel(self):
        self.cancelled = True


@pytest.fixture()
def manager(monkeypatch):
    QApplication.instance() or QApplication([])
    paths.ensure()
    for folder in (paths.SESSIONS, paths.JOINED, paths.INBOX):
        for f in folder.glob("*.json"):
            f.unlink()
    paths.APP_STATE.unlink(missing_ok=True)
    monkeypatch.setattr(orbs_app, "Player", FakePlayer)
    monkeypatch.setattr(orbs_app, "Speaker", FakeSpeaker)
    monkeypatch.setattr(orbs_app, "Dictation", FakeDictation)
    monkeypatch.setattr(orbs_app.Transcriber, "available", staticmethod(lambda: True))
    m = orbs_app.Manager()
    write_session("d1", working=False)
    m._poll()
    yield m
    for orb in list(m.orbs.values()):
        orb.close()


def flush():
    QApplication.processEvents()


def test_hold_listen_click_send_delivers_to_the_inbox(manager):
    orb = manager.orbs["d1"]
    manager.begin_dictation(orb)
    fake = FakeDictation.last
    assert orb.mode == "listening"
    assert manager.dictation.phase == "starting"

    fake.on_started()
    fake.on_partial("hello wor")
    flush()
    assert manager.dictation.phase == "listening"
    assert manager.dictation.partial == "hello wor"

    # no chime while the microphone is on
    write_session("d1", working=False, replyId="t5", spoken={"turnId": "t5", "text": "Done."})
    manager._poll()
    assert "chime" not in manager.player.played

    manager.send_dictation()
    assert fake.finished and manager.dictation.phase == "transcribing" and orb.rendering

    fake.on_final("Hello world.", 2.0)
    flush()
    assert manager.dictation is None and not orb.rendering
    inbox = paths.INBOX / "d1.json"
    assert inbox.exists() and '"Hello world."' in inbox.read_text(encoding="utf-8")
    assert "Hello world." in (paths.LOGS / "transcripts.log").read_text(encoding="utf-8")

    inbox.unlink()  # the bridge picked it up
    manager._check_deliveries()
    assert manager.notes["d1"].text == "Sent"


def test_undelivered_text_goes_to_the_clipboard(manager):
    manager._deliver("d1", "Please check the backlog.")
    sid = "d1"
    delivery_id, text, _ = manager.deliveries[sid]
    manager.deliveries[sid] = (delivery_id, text, time.monotonic() - 1)
    manager._check_deliveries()
    assert QGuiApplication.clipboard().text() == "Please check the backlog."
    assert "alert" in manager.player.played
    assert not (paths.INBOX / "d1.json").exists()
    assert "clipboard" in manager.notes["d1"].text


def test_a_bridge_without_an_inbox_gets_the_clipboard(manager, monkeypatch):
    from agent_orbs import native

    opened = []
    monkeypatch.setattr(native, "bring_forward", lambda pids, app: opened.append((pids, app)) or True)
    write_session("d1", working=False, dictation="clipboard", app="Terminal")
    manager._poll()
    manager._deliver("d1", "Run the tests, please.")
    assert QGuiApplication.clipboard().text() == "Run the tests, please."
    assert not (paths.INBOX / "d1.json").exists() and "d1" not in manager.deliveries
    assert opened == [([], "Terminal")]
    assert manager.notes["d1"].text.startswith("Copied")
    assert "alert" not in manager.player.played


def test_drag_away_then_release_cancels(manager):
    orb = manager.orbs["d1"]
    manager.begin_dictation(orb)
    fake = FakeDictation.last
    manager.dictation_dragged(orb, 80)
    assert manager.dictation.cancel_armed
    manager.dictation_dragged(orb, 20)
    assert not manager.dictation.cancel_armed
    manager.dictation_dragged(orb, 75)
    manager.dictation_released(orb)
    assert manager.dictation is None and fake.cancelled
    assert orb.mode == "idle"


def test_click_elsewhere_cancels_but_not_the_holding_press(manager, monkeypatch):
    from PySide6.QtCore import QPointF

    from agent_orbs import native

    orb = manager.orbs["d1"]
    orb.move_center(QPointF(3000, 3000))  # far from the cursor
    state = {"down": True}
    monkeypatch.setattr(native, "left_button_down", lambda: state["down"])
    manager._button_was_down = True  # the press that started the hold
    orb.holding = True
    manager.begin_dictation(orb)
    manager._check_click_away()
    assert manager.dictation is not None  # still the same press
    state["down"] = False
    orb.holding = False
    manager._check_click_away()  # released: keeps listening
    assert manager.dictation is not None
    state["down"] = True
    manager._check_click_away()  # a new click elsewhere
    assert manager.dictation is None and FakeDictation.last.cancelled
    assert manager.notes["d1"].text == "Cancelled"


def test_release_nearby_keeps_listening(manager):
    orb = manager.orbs["d1"]
    manager.begin_dictation(orb)
    manager.dictation_dragged(orb, 10)
    manager.dictation_released(orb)
    assert manager.dictation is not None


def test_empty_transcript_sends_nothing(manager):
    orb = manager.orbs["d1"]
    manager.begin_dictation(orb)
    FakeDictation.last.on_final("", 0.4)
    flush()
    assert not (paths.INBOX / "d1.json").exists()
    assert manager.notes["d1"].text == "Nothing heard"


def test_normalize_spoken_shortcuts():
    assert stt.normalize("Dollar orb Life backlog") == "$orb Life backlog"
    assert stt.normalize("Dollar Orb, please check.") == "$orb, please check."
    assert stt.normalize("please dollar talk off") == "please $talk off"


def _voice_then_pause_then_voice():
    rate = stt.RATE
    loud = 0.2 * np.sin(np.linspace(0, 1200, rate * 2))
    return np.concatenate([loud, np.zeros(rate * 2), loud]).astype(np.float32)  # voice 0-2 s and 4-6 s


def test_unheard_finds_voice_no_word_was_read_in():
    audio = _voice_then_pause_then_voice()
    missed, at = stt.unheard(audio, [0.2, 0.8, 1.5])  # only the first stretch was read
    assert 1.5 <= missed <= 2.0 and 4.0 <= at <= 4.2
    assert stt.unheard(audio, [0.2, 0.8, 1.5, 4.3, 5.0, 5.7])[0] == 0.0
    assert stt.unheard(np.zeros(stt.RATE * 3, dtype=np.float32), []) == (0.0, 0.0)


def _reading(text, stamps):
    return stt.Reading(text, stamps, [" " + w for w in text.split()])


def test_a_skipped_stretch_is_read_on_its_own_and_put_back(monkeypatch):
    audio = _voice_then_pause_then_voice()
    t = stt.Transcriber()
    calls = []

    def read(a):
        calls.append(len(a))
        if len(a) == len(audio):  # the whole recording: everything after the pause skipped
            return _reading("one two three", [0.2, 0.8, 1.5])
        return _reading("four five six", [0.3, 0.9, 1.5])  # the stretch after the pause, alone

    monkeypatch.setattr(t, "read", read)
    assert t.text(audio) == "one two three four five six"
    assert len(calls) == 2 and calls[1] < stt.RATE * 3


def test_a_stretch_that_only_hears_noise_is_not_taken(monkeypatch):
    audio = _voice_then_pause_then_voice()
    t = stt.Transcriber()
    calls = []

    def read(a):
        calls.append(len(a))
        if len(a) == len(audio):  # the whole recording, changed or not
            return _reading("one two three", [0.2, 0.8, 1.5])
        return _reading("Um okay.", [0.4, 1.0])

    monkeypatch.setattr(t, "read", read)
    assert t.text(audio) == "one two three"
    assert len(calls) == 1 + 1 + 3  # the stretch alone, then three changed copies of the whole


def test_a_whole_reading_is_not_read_again(monkeypatch):
    audio = _voice_then_pause_then_voice()
    t = stt.Transcriber()
    calls = []
    monkeypatch.setattr(t, "read", lambda a: calls.append(a) or _reading("one two three four", [0.5, 1.5, 4.5, 5.5]))
    assert t.text(audio) == "one two three four" and len(calls) == 1


def test_words_read_again_replace_what_the_reading_had_there():
    tokens, stamps = [" in", " one", " go", "."], [20.0, 20.3, 20.6, 20.8]
    assert stt.join_pieces(tokens, stamps, [(20.5, 25.0, "go. Okay, I trust you.")]) == "in one go. Okay, I trust you."
    assert stt.replace_span(tokens, stamps, 20.5, 25.0) == (" in one", " go.", "")
    # a word right at the edge is often lost: what it replaces is kept in front
    assert stt.keep_in_front("go.", "Okay. I trust you.") == "go. Okay. I trust you."
    assert stt.keep_in_front("one go.", "go. Okay.") == "one go. Okay."
    assert stt.keep_in_front("", "Okay.") == "Okay."
    assert stt.content_words("Um, okay. Mm-hmm.") == 0 and stt.content_words("But I think so.") == 3


def test_find_pause():
    rate = stt.RATE
    loud = 0.2 * np.sin(np.linspace(0, 2000, rate * 7))
    audio = np.concatenate([loud, np.zeros(rate), loud]).astype(np.float32)
    cut = stt.find_pause(audio, not_before=rate * 6)
    assert cut is not None and rate * 7 <= cut <= rate * 8


def test_xbox_button_press_sends_and_hold_cancels(manager):
    from agent_orbs.pad import Pad
    from test_pad import FakeXInput

    x = FakeXInput()
    manager.pad = Pad(backend=x)
    manager.pad.poll(0.0)
    manager._on_pad("press", 0, 1.0)  # no dictation: the menu opens (tests/test_padmenu.py)
    assert manager.pad_menu.is_open and x.motors == []
    manager._pad_close()

    orb = manager.orbs["d1"]
    manager.begin_dictation(orb)
    FakeDictation.last.on_started()
    flush()
    manager._update_card(time.monotonic())
    manager._on_pad("press", 0, 2.0)
    assert FakeDictation.last.finished and manager.dictation.phase == "transcribing"
    assert x.motors and x.motors[0][1] > 0  # it buzzes
    sent = len(x.motors)
    manager._on_pad("press", 0, 3.0)  # already transcribing: nothing more
    assert len(x.motors) == sent

    FakeDictation.last.on_final("Hello.", 1.0)
    flush()
    manager.begin_dictation(orb)
    before = len(x.motors)  # the app's own frames may have finished the first pattern
    manager._on_pad("hold", 0, 4.0)
    assert manager.dictation is None and FakeDictation.last.cancelled
    assert x.motors[before][1] > 0  # the long buzz starts


def test_what_i_say_to_a_working_session_waits_as_a_note(manager):
    manager.clear_notes("d1")
    write_session("d1", working=True, notes=True)
    manager._poll()
    session = manager.folder.sessions["d1"]
    manager._deliver("d1", "Also check the map frame.")
    assert not (paths.INBOX / "d1.json").exists()
    notes = list((paths.NOTES / "d1").glob("*.json"))
    assert len(notes) == 1 and json.loads(notes[0].read_text(encoding="utf-8"))["text"] == "Also check the map frame."
    assert manager._card_status(session) == "1 note for your next prompt"
    manager._deliver("d1", "And the bags.")
    assert manager.note_count("d1") == 2
    manager.clear_notes("d1")
    assert manager.note_count("d1") == 0


def test_a_dictation_begun_while_it_works_stays_a_note_when_the_turn_ends_first(manager):
    """Bastien, 27/12/2026: speaking long, the turn ended before he sent, and his
    words went as a prompt; begun while it worked, they stay a note."""
    manager.clear_notes("d1")
    write_session("d1", working=True, notes=True)
    manager._poll()
    orb = manager.orbs["d1"]
    manager.begin_dictation(orb)
    fake = FakeDictation.last
    fake.on_started()
    flush()
    assert manager.dictation.as_note
    write_session("d1", working=False, notes=True)  # the turn ends while he still talks
    manager._poll()
    session = manager.folder.sessions["d1"]
    assert manager._takes_note(session) is False
    manager.send_dictation()
    fake.on_final("And the bags too.", 3.0)
    flush()
    assert not (paths.INBOX / "d1.json").exists()
    assert manager.note_count("d1") == 1
    manager.clear_notes("d1")
    # begun while it was idle: a prompt, as before
    manager.begin_dictation(orb)
    fake = FakeDictation.last
    fake.on_started()
    flush()
    assert not manager.dictation.as_note
    manager.send_dictation()
    fake.on_final("Go on.", 1.0)
    flush()
    assert (paths.INBOX / "d1.json").exists() and manager.note_count("d1") == 0
    (paths.INBOX / "d1.json").unlink()


def test_an_idle_session_or_an_old_bridge_gets_the_prompt_at_once(manager):
    manager.clear_notes("d1")
    write_session("d1", working=False, notes=True)
    manager._poll()
    manager._deliver("d1", "Go ahead.")
    assert json.loads((paths.INBOX / "d1.json").read_text(encoding="utf-8"))["text"] == "Go ahead."
    (paths.INBOX / "d1.json").unlink()
    write_session("d1", working=True)  # a bridge without notes: as before
    manager._poll()
    manager._deliver("d1", "Stop there.")
    assert (paths.INBOX / "d1.json").exists() and manager.note_count("d1") == 0


class FakeInput:
    """A microphone stream: feed() is the device sending samples."""

    opened: list = []

    def __init__(self, samplerate, channels, dtype, blocksize, callback):
        self.callback = callback
        self.closed = False
        FakeInput.opened.append(self)

    def start(self):
        pass

    def stop(self):
        pass

    def close(self):
        self.closed = True

    def feed(self, value, n=800):
        self.callback(np.full((n, 1), value, dtype=np.float32), n, None, None)


def test_a_microphone_sending_only_zeros_is_opened_again(monkeypatch):
    from types import SimpleNamespace

    from agent_orbs import stt

    FakeInput.opened = []
    monkeypatch.setattr(stt, "sounddevice", lambda: SimpleNamespace(InputStream=FakeInput))
    recorder = stt.Recorder()
    recorder.start()
    dead = FakeInput.opened[-1]
    dead.feed(0.0)
    assert not recorder.revive(recorder.opened_at + 1.0)  # the headset may still be waking
    assert recorder.revive(recorder.opened_at + 1.3)
    assert dead.closed and len(FakeInput.opened) == 2 and recorder.reopens == 1
    assert not recorder.revive(recorder.opened_at + 1.5)  # a second chance waits longer
    alive = FakeInput.opened[-1]
    alive.feed(0.0)
    alive.feed(0.2)
    assert not recorder.revive(recorder.opened_at + 30)  # sound came: never reopened again
    assert not recorder.only_zeros()
    assert len(recorder.audio()) == 1600  # the dead stream's zeros dropped


def test_a_dead_microphone_is_reopened_a_few_times_at_most(monkeypatch):
    from types import SimpleNamespace

    from agent_orbs import stt

    FakeInput.opened = []
    monkeypatch.setattr(stt, "sounddevice", lambda: SimpleNamespace(InputStream=FakeInput))
    recorder = stt.Recorder()
    recorder.start()
    while recorder.revive(recorder.opened_at + 5):
        pass
    assert recorder.reopens == stt.DEAD_MIC_REOPENS and recorder.only_zeros()


def test_specks_of_a_dead_stream_count_as_silence(monkeypatch):
    from types import SimpleNamespace

    from agent_orbs import stt

    FakeInput.opened = []
    monkeypatch.setattr(stt, "sounddevice", lambda: SimpleNamespace(InputStream=FakeInput))
    recorder = stt.Recorder()
    recorder.start()
    FakeInput.opened[-1].feed(1e-7)  # what Windows sends from a dead headset microphone
    assert recorder.only_zeros()
    assert recorder.revive(recorder.opened_at + 1.3)
    FakeInput.opened[-1].feed(2 / 32767)  # the faintest real sound
    assert not recorder.only_zeros()
