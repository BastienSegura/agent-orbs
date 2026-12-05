"""Hold-to-talk: microphone capture and local transcription with Parakeet.

While listening, the words on the card are refreshed about once a second.
Long dictations are cut at pauses so each refresh only re-reads the part
still being spoken. On send, a clean final pass reads the whole recording
again (up to 90 seconds; longer ones keep the pieces read at pauses).
"""

from __future__ import annotations

import logging
import re
import threading
import time
from typing import Callable

import numpy as np

from . import paths
from .audio import sounddevice

log = logging.getLogger("orbs.stt")

RATE = 16000
MODEL_NAME = "nemo-parakeet-tdt-0.6b-v3"
MODEL_DIR = paths.MODELS / "parakeet-tdt-0.6b-v3"
PARTIAL_EVERY_S = 0.8
SEGMENT_AFTER_S = 14.0  # past this, look for a pause to settle what was said
CLEAN_PASS_MAX_S = 90.0


def normalize(text: str) -> str:
    """Spoken shortcuts back to their written form: "dollar orb" -> "$orb"."""
    text = re.sub(
        r"\bdollar\s+(orb|talk|short|human|zoom)\b", lambda m: "$" + m.group(1).lower(), text, flags=re.IGNORECASE
    )
    return re.sub(r"\s{2,}", " ", text).strip()


def find_pause(audio: np.ndarray, not_before: int) -> int | None:
    """Sample index in the middle of the last half-second pause, or None."""
    frame = int(RATE * 0.03)
    n = len(audio) // frame
    if n < 20:
        return None
    rms = np.sqrt(np.mean(audio[: n * frame].reshape(n, frame) ** 2, axis=1))
    quiet = rms < max(0.004, 0.2 * float(np.percentile(rms, 90)))
    run = 0
    for i in range(n - 1, -1, -1):
        run = run + 1 if quiet[i] else 0
        if run >= 16:  # about half a second
            middle = (i + run // 2) * frame
            if middle >= not_before:
                return middle
            return None
    return None


class Transcriber:
    """Parakeet, loaded once and shared; one reading at a time."""

    def __init__(self) -> None:
        self._model = None
        self._lock = threading.Lock()

    @staticmethod
    def available() -> bool:
        return (MODEL_DIR / "encoder-model.int8.onnx").exists()

    def load(self) -> None:
        with self._lock:
            if self._model is None:
                import onnx_asr

                started = time.monotonic()
                self._model = onnx_asr.load_model(MODEL_NAME, MODEL_DIR, quantization="int8")
                log.info("Parakeet loaded in %.1f s", time.monotonic() - started)

    def text(self, audio: np.ndarray) -> str:
        if len(audio) < RATE * 0.3:
            return ""
        self.load()
        with self._lock:
            result = self._model.recognize(audio.astype(np.float32), sample_rate=RATE)
        return str(result).strip()


class Recorder:
    def __init__(self) -> None:
        self._chunks: list[np.ndarray] = []
        self._lock = threading.Lock()
        self._stream = None  # a sounddevice InputStream while listening
        self.started = threading.Event()

    def start(self) -> None:
        self._stream = sounddevice().InputStream(
            samplerate=RATE, channels=1, dtype="float32", blocksize=int(RATE * 0.05), callback=self._callback
        )
        self._stream.start()

    def _callback(self, indata, _frames, _time, _status) -> None:
        with self._lock:
            self._chunks.append(indata[:, 0].copy())
        self.started.set()

    def audio(self) -> np.ndarray:
        with self._lock:
            return np.concatenate(self._chunks) if self._chunks else np.zeros(0, dtype=np.float32)

    def stop(self) -> None:
        stream, self._stream = self._stream, None
        if stream is not None:
            try:
                stream.stop()
                stream.close()
            except Exception:
                log.exception("closing the microphone")


class Dictation:
    """One hold-to-talk run. Callbacks come from a worker thread."""

    def __init__(
        self,
        transcriber: Transcriber,
        on_started: Callable[[], None],
        on_partial: Callable[[str], None],
        on_final: Callable[[str, float], None],
        on_error: Callable[[str], None],
    ) -> None:
        self.transcriber = transcriber
        self.on_started = on_started
        self.on_partial = on_partial
        self.on_final = on_final
        self.on_error = on_error
        self.recorder = Recorder()
        self._state = "listening"  # listening -> finishing | cancelled
        self._wake = threading.Event()
        self._settled = ""  # text of the pieces already read at pauses
        self._settled_upto = 0
        threading.Thread(target=self._run, name="orb-dictation", daemon=True).start()

    def finish(self) -> None:
        self._state = "finishing"
        self._wake.set()

    def cancel(self) -> None:
        self._state = "cancelled"
        self._wake.set()

    def _run(self) -> None:
        try:
            self.recorder.start()
        except Exception as exc:
            log.exception("microphone")
            self.on_error(f"Microphone unavailable ({type(exc).__name__})")
            return
        if not self.recorder.started.wait(3):
            self.recorder.stop()
            self.on_error("The microphone sent no sound")
            return
        self.on_started()
        try:
            self.transcriber.load()
            while self._state == "listening":
                self._wake.wait(PARTIAL_EVERY_S)
                if self._state != "listening":
                    break
                self.on_partial(self._live_text(self.recorder.audio()))
            self.recorder.stop()
            if self._state == "cancelled":
                return
            audio = self.recorder.audio()
            seconds = len(audio) / RATE
            if seconds <= CLEAN_PASS_MAX_S:
                text = self.transcriber.text(audio)
            else:
                text = self._live_text(audio)
            self.on_final(normalize(text), seconds)
        except Exception as exc:
            log.exception("dictation")
            self.recorder.stop()
            self.on_error(f"Transcription failed ({type(exc).__name__})")

    def _live_text(self, audio: np.ndarray) -> str:
        tail = audio[self._settled_upto :]
        if len(tail) > RATE * SEGMENT_AFTER_S:
            cut = find_pause(tail, not_before=int(RATE * 6))
            if cut:
                piece = self.transcriber.text(tail[:cut])
                self._settled = f"{self._settled} {piece}".strip()
                self._settled_upto += cut
                tail = audio[self._settled_upto :]
        live = self.transcriber.text(tail)
        return f"{self._settled} {live}".strip()
