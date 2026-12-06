"""The mixer with a fake sound device: a sleeping device gets time to wake."""

from types import SimpleNamespace

import numpy as np
import pytest

from agent_orbs import audio
from agent_orbs.speech import RATE


class FakeStream:
    opened = 0

    def __init__(self, callback, **_):
        self.callback = callback
        FakeStream.opened += 1

    def start(self):
        pass

    def stop(self):
        pass

    def close(self):
        pass

    def pull(self, frames):
        out = np.zeros((frames, 1), dtype=np.float32)
        self.callback(out, frames, None, None)
        return out[:, 0]


class FakeSoundDevice:
    OutputStream = FakeStream


@pytest.fixture()
def player(monkeypatch):
    monkeypatch.setattr(audio, "sounddevice", lambda: FakeSoundDevice)
    clock = [100.0]
    monkeypatch.setattr(audio, "time", SimpleNamespace(monotonic=lambda: clock[0]))
    p = audio.Player(wake=0.5)
    p.clock = clock
    return p


def test_a_sound_on_a_fresh_output_waits_for_the_device(player):
    tone = np.ones(RATE // 10, dtype=np.float32)  # 0.1 s
    voice = player.play(tone)
    out = player._stream.pull(RATE)  # 1 s
    first = int(np.argmax(out > 0))
    assert first == RATE // 2  # 0.5 s of silence, then the sound, whole
    assert np.count_nonzero(out) == len(tone)
    assert voice.done


def test_a_press_spends_the_click_delay_waking_the_device(player):
    player.warm()
    player.clock[0] += 0.35  # the click delay
    player.play(np.ones(100, dtype=np.float32))
    out = player._stream.pull(RATE)
    assert int(np.argmax(out > 0)) == round(0.15 * RATE)  # only what is left of the wake time


def test_an_awake_output_plays_at_once(player):
    player.warm()
    player.clock[0] += 2
    player.play(np.ones(100, dtype=np.float32))
    assert player._stream.pull(200)[0] > 0
    opened = FakeStream.opened
    player.warm()  # already open: nothing reopens
    assert FakeStream.opened == opened


def test_stopping_during_the_wait_ends_it_at_once(player):
    voice = player.play(np.ones(RATE, dtype=np.float32))
    player.fade_out(voice, 0.5)
    out = player._stream.pull(256)
    assert voice.done and not out.any()


def test_a_warm_output_closes_after_a_few_quiet_seconds(player):
    player.warm()
    player.collect_finished()
    assert player._stream is not None  # just opened: kept for the click
    player.clock[0] += 5
    player.collect_finished()
    assert player._stream is None


def test_no_output_ends_the_sound_at_once(player, monkeypatch):
    def broken(**_):
        raise OSError("no device")

    monkeypatch.setattr(FakeSoundDevice, "OutputStream", broken)
    voice = player.play(np.ones(100, dtype=np.float32))
    assert voice.done and player.collect_finished() == [voice]
