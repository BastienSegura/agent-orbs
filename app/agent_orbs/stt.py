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
import wave
from typing import Callable, NamedTuple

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
HEARD_WITHIN_S = 1.0  # voice this far from every word read was not read
SKIPPED_S = 0.8  # this much voice not read: Parakeet skipped some, read it again
# A microphone stream that sends only exact zeros is dead (26/12/2026: the Atlas Air headset, on
# some opens, gave a whole dictation of zeros; opening it again worked). Every good recording
# starts with about 0.5-0.8 s of zeros while the headset wakes, and its noise gate gives zeros in
# pauses too, so only a stream with nothing but zeros this long after opening is opened again.
DEAD_MIC_S = 1.2
DEAD_MIC_AGAIN_S = 2.0  # after a reopen: a little longer, for someone who waits before speaking
DEAD_MIC_REOPENS = 8
# "Zero" means below one step of 16-bit sound: a dead stream on Windows still carries specks
# around 1e-7 from the audio engine (26/12/2026: no reopen happened while the kept 16-bit
# recording was all zeros).
SILENT_BELOW = 1 / 32767
STRETCH_VOICE_S = 0.5  # a stretch with less unread voice than this is not read on its own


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


def voiced(audio: np.ndarray) -> np.ndarray:
    """For each 50 ms of the recording, whether it is louder than its quiet background."""
    frame = RATE // 20
    count = len(audio) // frame
    if count == 0:
        return np.zeros(0, dtype=bool)
    rms = np.sqrt(np.mean(audio[: count * frame].astype(np.float64).reshape(count, frame) ** 2, axis=1))
    return rms > max(0.006, float(np.percentile(rms, 20)) * 3)


def unheard(audio: np.ndarray, stamps: list[float]) -> tuple[float, float]:
    """Seconds of voice with no word read within HEARD_WITHIN_S, and where the first starts."""
    loud = voiced(audio)
    if not loud.any():
        return 0.0, 0.0
    times = (np.arange(len(loud)) + 0.5) / 20
    if stamps:
        words = np.sort(np.asarray(stamps, dtype=np.float64))
        i = np.searchsorted(words, times)
        before, after = words[np.maximum(i - 1, 0)], words[np.minimum(i, len(words) - 1)]
        distance = np.minimum(np.abs(times - before), np.abs(times - after))
        missed = loud & (distance > HEARD_WITHIN_S)
    else:
        missed = loud
    where = np.flatnonzero(missed)
    return float(len(where)) / 20, float(times[where[0]]) if len(where) else 0.0


def unread_stretches(audio: np.ndarray, stamps: list[float], tokens: list[str]) -> list[tuple[int, int]]:
    """The stretches of voice no word was read in (samples from, to), at least STRETCH_VOICE_S
    of voice each, cut so each can be read on its own: in the quiet around it, or, when it
    follows the last word read closely (the voice may run on from it), from that word's start."""
    loud = voiced(audio)
    if not loud.any():
        return []
    times = (np.arange(len(loud)) + 0.5) / 20
    words = np.asarray(stamps, dtype=np.float64)
    if len(words):
        i = np.searchsorted(words, times)
        before, after = words[np.maximum(i - 1, 0)], words[np.minimum(i, len(words) - 1)]
        missed = loud & (np.minimum(np.abs(times - before), np.abs(times - after)) > HEARD_WITHIN_S)
    else:
        missed = loud.copy()
    runs: list[list[int]] = []  # frames, joined when less than a second apart
    for f in np.flatnonzero(missed):
        if runs and f - runs[-1][-1] <= 20:
            runs[-1].append(f)
        else:
            runs.append([f])
    out = []
    end_s = len(audio) / RATE
    for run in runs:
        if len(run) / 20 < STRETCH_VOICE_S:
            continue
        a, b = run[0], run[-1]
        earlier = np.flatnonzero(words < times[a])
        later = np.flatnonzero(words > times[b])
        prev = float(words[earlier[-1]]) if len(earlier) else -1.0
        nxt = float(words[later[0]]) if len(later) else end_s + 1.0
        floor = max(0, int((prev + 0.3) * 20)) if prev >= 0 else 0
        ceil = min(len(loud) - 1, int((nxt - 0.15) * 20))
        while a > floor and loud[a - 1]:  # back to the quiet before this voice
            a -= 1
        while b < ceil and loud[b + 1]:  # on to the quiet after it
            b += 1
        start = max(floor / 20, a / 20 - 0.25)
        if len(earlier) and len(tokens) == len(words) and a / 20 - prev < 2.0:
            w = earlier[-1]
            while w > 0 and not tokens[w].startswith(" "):
                w -= 1
            start = max(0.0, float(words[w]) - 0.12)
        stop = min(ceil / 20 + 0.05, (b + 1) / 20 + 0.3, end_s)
        if stop > start:
            out.append((int(start * RATE), int(stop * RATE)))
    return out


_FILLERS = {"um", "uh", "mm", "hmm", "mmhmm", "mm-hmm", "uh-huh", "ah", "oh", "okay", "ok", "yeah", "yes", "no", "so"}


def content_words(text: str) -> int:
    """Words that are not fillers: a stretch of noise read on its own gives "Um", "Mm-hmm." or "Okay."."""
    return sum(1 for w in text.split() if re.sub(r"[^\w'-]", "", w.lower()) not in _FILLERS | {""})


def replace_span(tokens: list[str], stamps: list[float], lo: float, hi: float) -> tuple[str, str, str]:
    """The reading's text before lo (seconds), from lo to hi, and after."""
    first = next((k for k, s in enumerate(stamps) if s >= lo), len(tokens))
    last = next((k for k, s in enumerate(stamps) if s >= hi), len(tokens))
    return "".join(tokens[:first]), "".join(tokens[first:last]), "".join(tokens[last:])


def keep_in_front(had: str, piece: str) -> str:
    """The piece, with the words it replaces that it lost at its start put back in front of it:
    a word right at the edge of what is read is often dropped."""
    h, p = had.split(), piece.split()
    norm = [re.sub(r"[^\w'-]", "", w.lower()) for w in h]
    start = [re.sub(r"[^\w'-]", "", w.lower()) for w in p[: len(h)]]
    for k in range(len(h), 0, -1):  # the piece starts with the last k words it replaces
        if start[:k] == norm[-k:]:
            return " ".join(h[:-k] + p)
    return " ".join(h + p)


def join_pieces(tokens: list[str], stamps: list[float], pieces: list[tuple[float, float, str]]) -> str:
    """The reading's text, each stretch read on its own (from, to seconds, its words) in place
    of what the reading had there."""
    out: list[str] = []
    k = 0
    for lo, hi, piece in sorted(pieces):
        while k < len(tokens) and stamps[k] < lo:
            out.append(tokens[k])
            k += 1
        while k < len(tokens) and stamps[k] < hi:
            k += 1
        out.append(f" {piece} ")
    out.extend(tokens[k:])
    return re.sub(r"\s+", " ", "".join(out)).strip()


KEEP_RECORDINGS = 40  # the last dictations and voice messages, kept to trace one cut short


def keep_recording(audio: np.ndarray, label: str) -> None:
    """The last KEEP_RECORDINGS recordings, as WAV in logs/phone-audio (label: the orb, or "laptop")."""
    folder = paths.LOGS / "phone-audio"
    try:
        folder.mkdir(parents=True, exist_ok=True)
        name = f"{time.strftime('%Y%m%d-%H%M%S')}-{label}.wav"
        with wave.open(str(folder / name), "wb") as out:
            out.setnchannels(1)
            out.setsampwidth(2)
            out.setframerate(RATE)
            out.writeframes((np.clip(audio, -1, 1) * 32767).astype("<i2").tobytes())
        for old in sorted(folder.glob("*.wav"))[:-KEEP_RECORDINGS]:
            old.unlink(missing_ok=True)
    except OSError:
        log.warning("recording not kept")


class Reading(NamedTuple):
    text: str
    stamps: list[float]  # when each token starts, in seconds
    tokens: list[str]  # pieces of words; one that starts with a space starts a word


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
                self._model = onnx_asr.load_model(MODEL_NAME, MODEL_DIR, quantization="int8").with_timestamps()
                log.info("Parakeet loaded in %.1f s", time.monotonic() - started)

    def read(self, audio: np.ndarray) -> Reading:
        """One plain reading: the words, when each of their pieces starts (seconds), the pieces."""
        if len(audio) < RATE * 0.3:
            return Reading("", [], [])
        self.load()
        with self._lock:
            result = self._model.recognize(audio.astype(np.float32), sample_rate=RATE)
        return Reading(result.text.strip(), list(result.timestamps or []), list(result.tokens or []))

    def quick(self, audio: np.ndarray) -> str:
        """A plain reading, for the words shown while you are still talking."""
        return self.read(audio).text

    def text(self, audio: np.ndarray) -> str:
        """The whole recording, with nothing you said left out.

        Parakeet sometimes stops reading after a pause and drops what follows (19/12/2026:
        the last 20 words of a 26-second message, the last sentence of a 57-second one), and
        whether it does turns on tiny details of the sound. So each stretch of voice with no
        word read near it is read again on its own, and what it says is put back where it was
        said. When that hears nothing, the whole recording is read again slightly changed,
        and a reading that hears clearly more is kept."""
        first = self.read(audio)
        missed, at = unheard(audio, first.stamps)
        if missed < SKIPPED_S:
            return first.text
        pieces = []
        for lo, hi in unread_stretches(audio, first.stamps, first.tokens):
            had = replace_span(first.tokens, first.stamps, lo / RATE, hi / RATE)[1].strip()
            words = keep_in_front(had, self.read(audio[lo:hi]).text)
            if content_words(words) >= content_words(had) + 3:  # it heard clearly more there
                pieces.append((lo / RATE, hi / RATE, words))
        if pieces:
            text = join_pieces(first.tokens, first.stamps, pieces)
            how = f"{len(pieces)} stretch(es) read alone"
        else:
            text, how = self._fuller(audio, first, missed), "read again whole"
        log.info("Parakeet left %.1f s of voice unread from %.1f s; %s: %d words instead of %d",
                 missed, at, how, len(text.split()), len(first.text.split()))
        return text

    def _fuller(self, audio: np.ndarray, first: Reading, missed: float) -> str:
        """The recording read again slightly changed: a reading that skipped loses whole
        sentences, one that hears noise as a word gains one or two, so only a clearly fuller
        reading wins. Not for long recordings: each reading of a minute takes seconds."""
        if len(audio) > RATE * 40:
            return first.text
        best, best_missed, words = first.text, missed, len(first.text.split())
        for changed in (np.clip(audio * 1.25, -1, 1), audio * 0.8,
                        audio + np.random.default_rng(7).normal(0, 1 / 32768, len(audio)).astype(np.float32)):
            other = self.read(changed)
            other_missed, _ = unheard(audio, other.stamps)
            if other_missed <= best_missed - 0.5 and len(other.text.split()) >= words + 3:
                best, best_missed = other.text, other_missed
            if best_missed < SKIPPED_S:
                break
        return best


class Recorder:
    def __init__(self) -> None:
        self._chunks: list[np.ndarray] = []
        self._lock = threading.Lock()
        self._stream = None  # a sounddevice InputStream while listening
        self.started = threading.Event()
        self.heard = False  # a sample other than zero since the stream opened
        self.opened_at = 0.0
        self.reopens = 0
        self._levels: list[float] = []  # each 50 ms block's loudness (RMS), for the bar's live waves

    def start(self) -> None:
        self._stream = sounddevice().InputStream(
            samplerate=RATE, channels=1, dtype="float32", blocksize=int(RATE * 0.05), callback=self._callback
        )
        self.opened_at = time.monotonic()
        self._stream.start()

    def _callback(self, indata, _frames, _time, _status) -> None:
        samples = indata[:, 0].copy()
        level = float(np.sqrt(np.mean(samples * samples))) if len(samples) else 0.0
        with self._lock:
            self._levels.append(level)
            if len(self._levels) > 400:
                del self._levels[:-200]
            self._chunks.append(samples)
            if not self.heard and np.any(np.abs(samples) >= SILENT_BELOW):
                self.heard = True
        self.started.set()

    def revive(self, now: float | None = None) -> bool:
        """A stream that has sent nothing but zeros for too long is closed and opened
        again (its zeros dropped). True when it was reopened."""
        now = time.monotonic() if now is None else now
        wait = DEAD_MIC_S if self.reopens == 0 else DEAD_MIC_AGAIN_S
        with self._lock:
            if self.heard or self.reopens >= DEAD_MIC_REOPENS or now - self.opened_at < wait:
                return False
        self.stop()
        with self._lock:
            self._chunks = []
        self.reopens += 1
        self.start()
        return True

    def levels(self, n: int) -> list[float]:
        """The loudness of the last n blocks of 50 ms, the newest last."""
        with self._lock:
            return list(self._levels[-n:])

    def only_zeros(self) -> bool:
        """Nothing but exact zeros came: a dead microphone, not someone quiet."""
        with self._lock:
            return not self.heard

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
        self.audio: np.ndarray | None = None  # the whole recording, once read: kept with what it became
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
                if self.recorder.revive():
                    log.info("microphone sent only zeros: opened again (%d)", self.recorder.reopens)
                    continue
                self.on_partial(self._live_text(self.recorder.audio()))
            self.recorder.stop()
            if self._state == "cancelled":
                return
            audio = self.recorder.audio()
            seconds = len(audio) / RATE
            if self.recorder.only_zeros() and self.recorder.reopens > 0:
                keep_recording(audio, "laptop")
                log.info("microphone sent only zeros after %d reopen(s)", self.recorder.reopens)
                self.on_error("The microphone sent only silence: say it again")
                return
            if seconds <= CLEAN_PASS_MAX_S:
                text = self.transcriber.text(audio)
            else:
                text = self._live_text(audio)
            keep_recording(audio, "laptop")
            self.audio = audio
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
        live = self.transcriber.quick(tail)
        return f"{self._settled} {live}".strip()
