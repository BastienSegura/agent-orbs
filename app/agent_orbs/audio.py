"""A tiny mixer: plays speech and chimes, fades out on stop.

The output stream opens when something plays and closes after a few quiet
seconds, so the app does not hold the audio device open all day.

A device that was asleep (a wireless headset, speakers in power saving) needs a
moment after the stream opens before anything is heard. Sound that starts
sooner waits in silence until then, so the first words aren't lost; pressing an
orb opens the stream early (warm), which uses the click delay for that wait.
"""

from __future__ import annotations

import itertools
import logging
import threading
import time

import numpy as np

from .speech import RATE

def sounddevice():
    """sounddevice, loaded when sound is first needed: without PortAudio the
    app still starts and says what is missing."""
    try:
        import sounddevice as sd
    except OSError as exc:
        raise RuntimeError("PortAudio is missing; install it (Debian or Ubuntu: sudo apt install libportaudio2)") from exc
    return sd


log = logging.getLogger("orbs.audio")


class Voice:
    _ids = itertools.count(1)

    def __init__(self, samples: np.ndarray, gain: float, tag: str) -> None:
        self.id = next(self._ids)
        self.samples = samples
        self.pos = 0
        self.gain = gain
        self.fade_step = 0.0  # per-sample gain change while fading out
        self.wait = 0  # samples of silence before it starts, while the device wakes
        self.tag = tag
        self.done = False
        self.paused = False  # held where it is (the bar's pause): no sound, no progress

    @property
    def progress(self) -> float:
        return self.pos / max(1, len(self.samples))


class Player:
    def __init__(self, wake: float = 0.65) -> None:
        self.wake = wake  # seconds the device gets to wake once the stream opens
        self._lock = threading.Lock()
        self._voices: list[Voice] = []
        self._finished: list[Voice] = []
        self._stream = None  # a sounddevice OutputStream while sound plays
        self._opened_at = 0.0
        self._quiet_since = time.monotonic()

    # called from the Qt thread -------------------------------------------
    def play(self, samples: np.ndarray, gain: float = 1.0, tag: str = "") -> Voice:
        voice = Voice(samples, gain, tag)
        self._ensure_stream()
        if self._stream is None:  # no audio output: it ends at once
            voice.done = True
            with self._lock:
                self._finished.append(voice)
            return voice
        voice.wait = self.wake_samples(time.monotonic())
        with self._lock:
            self._voices.append(voice)
        return voice

    def describe(self) -> str:
        """For the log: is a sound playing, is the output open."""
        with self._lock:
            playing = bool(self._voices)
        return f"sound {'playing' if playing else 'quiet'}, output {'open' if self._stream is not None else 'closed'}"

    def warm(self) -> None:
        """Open the output ahead of a likely sound, so the device can wake."""
        self._ensure_stream()
        self._quiet_since = time.monotonic()

    def wake_samples(self, now: float) -> int:
        """Silence a sound starting now waits for, until the device is awake."""
        return int(max(0.0, self._opened_at + self.wake - now) * RATE)

    def fade_out(self, voice: Voice, seconds: float = 0.5) -> None:
        with self._lock:
            if voice in self._voices:
                if voice.paused:  # silent already: it just ends
                    voice.done = True
                else:
                    voice.fade_step = voice.gain / max(1, int(RATE * seconds))

    def pause(self, voice: Voice, paused: bool) -> None:
        """Hold a voice where it is, or let it go on from there."""
        with self._lock:
            voice.paused = bool(paused) and not voice.done

    def seek(self, voice: Voice, fraction: float) -> None:
        """Move a voice to this share of its length (the bar's waves, clicked)."""
        with self._lock:
            voice.pos = int(max(0.0, min(0.999, fraction)) * len(voice.samples))

    def is_playing(self, voice: Voice | None) -> bool:
        return voice is not None and not voice.done

    def collect_finished(self) -> list[Voice]:
        """Voices that ended since the last call; also closes an idle stream."""
        with self._lock:
            done, self._finished = self._finished, []
            busy = bool(self._voices)
        if busy:
            self._quiet_since = time.monotonic()
        elif self._stream is not None and time.monotonic() - self._quiet_since > 4:
            self._close()
        return done

    # internals -----------------------------------------------------------
    def _ensure_stream(self) -> None:
        if self._stream is not None:
            return
        try:
            self._stream = sounddevice().OutputStream(
                samplerate=RATE, channels=1, dtype="float32", callback=self._callback, latency="low"
            )
            self._stream.start()
            self._opened_at = self._quiet_since = time.monotonic()
        except Exception:
            log.exception("could not open the audio output")
            self._stream = None
            with self._lock:
                for voice in self._voices:
                    voice.done = True
                self._finished.extend(self._voices)
                self._voices.clear()

    def _close(self) -> None:
        stream, self._stream = self._stream, None
        try:
            stream.stop()
            stream.close()
        except Exception:
            log.exception("closing the audio output")

    def _callback(self, outdata, frames, _time, status) -> None:
        mix = np.zeros(frames, dtype=np.float32)
        with self._lock:
            for voice in self._voices:
                if voice.paused:
                    continue
                skip = min(voice.wait, frames)  # still waiting for the device to wake
                voice.wait -= skip
                chunk = voice.samples[voice.pos : voice.pos + frames - skip]
                n = len(chunk)
                if voice.fade_step:
                    ramp = voice.gain - voice.fade_step * np.arange(1, n + 1, dtype=np.float32)
                    np.clip(ramp, 0, None, out=ramp)
                    mix[skip : skip + n] += chunk * ramp
                    voice.gain = float(ramp[-1]) if n else 0.0  # stopped while still waiting: ends at once
                    if voice.gain <= 0:
                        voice.done = True
                else:
                    mix[skip : skip + n] += chunk * voice.gain
                voice.pos += n
                if voice.pos >= len(voice.samples):
                    voice.done = True
            ended = [v for v in self._voices if v.done]
            if ended:
                self._voices = [v for v in self._voices if not v.done]
                self._finished.extend(ended)
        np.clip(mix, -1.0, 1.0, out=mix)
        outdata[:, 0] = mix
