"""A tiny mixer: plays speech and chimes, fades out on stop.

The output stream opens when something plays and closes after a few quiet
seconds, so the app does not hold the audio device open all day.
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
        self.tag = tag
        self.done = False

    @property
    def progress(self) -> float:
        return self.pos / max(1, len(self.samples))


class Player:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._voices: list[Voice] = []
        self._finished: list[Voice] = []
        self._stream = None  # a sounddevice OutputStream while sound plays
        self._quiet_since = time.monotonic()

    # called from the Qt thread -------------------------------------------
    def play(self, samples: np.ndarray, gain: float = 1.0, tag: str = "") -> Voice:
        voice = Voice(samples, gain, tag)
        with self._lock:
            self._voices.append(voice)
        self._ensure_stream()
        return voice

    def fade_out(self, voice: Voice, seconds: float = 0.5) -> None:
        with self._lock:
            if voice in self._voices:
                voice.fade_step = voice.gain / max(1, int(RATE * seconds))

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
                chunk = voice.samples[voice.pos : voice.pos + frames]
                n = len(chunk)
                if voice.fade_step:
                    ramp = voice.gain - voice.fade_step * np.arange(1, n + 1, dtype=np.float32)
                    np.clip(ramp, 0, None, out=ramp)
                    mix[:n] += chunk * ramp
                    voice.gain = float(ramp[-1]) if n else 0.0
                    if voice.gain <= 0:
                        voice.done = True
                else:
                    mix[:n] += chunk * voice.gain
                voice.pos += n
                if voice.pos >= len(voice.samples):
                    voice.done = True
            ended = [v for v in self._voices if v.done]
            if ended:
                self._voices = [v for v in self._voices if not v.done]
                self._finished.extend(ended)
        np.clip(mix, -1.0, 1.0, out=mix)
        outdata[:, 0] = mix
