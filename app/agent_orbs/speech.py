"""Text for the ear, local text-to-speech and the chime."""

from __future__ import annotations

import json
import logging
import queue
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import wave
from pathlib import Path
from typing import Callable

import numpy as np

from . import paths

# no console window for the helper programs on Windows
NO_WINDOW = {"creationflags": subprocess.CREATE_NO_WINDOW} if sys.platform == "win32" else {}

log = logging.getLogger("orbs.speech")

RATE = 24000
FALLBACK_LIMIT = 780
REST_LINE = "The rest is in the written reply."

# ---------------------------------------------------------------- cleaning


_CODE_BLOCK = re.compile(r"```.*?```", re.S)
_LINK = re.compile(r"!?\[([^\]]*)\]\([^)]*\)")
_URL = re.compile(r"\bhttps?://\S+|\bwww\.\S+")
_INLINE_CODE = re.compile(r"`([^`]*)`")
_PATHLIKE = re.compile(r"(?:[A-Za-z]:)?(?:[\w.~-]+[\\/])+[\w.-]+")
_HEX_ID = re.compile(r"\b[0-9a-f]{7,40}\b")
_SENTENCE_END = re.compile(r"(?<=[.!?…])\s+")


def _inline_code(match: re.Match) -> str:
    inner = match.group(1)
    if len(inner) <= 24 and not re.search(r"[\\/{}();=<>]", inner):
        return inner
    return ""


def clean_for_speech(markdown: str) -> str:
    """Turns a written reply into plain sentences that read well aloud."""
    text = _CODE_BLOCK.sub(" ", markdown)
    lines: list[str] = []
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("|") or set(line) <= set("-=*_ |:"):
            continue
        line = re.sub(r"^#{1,6}\s*", "", line)
        line = re.sub(r"^(?:[-*+•]|\d+[.)])\s+", "", line)
        line = re.sub(r"^>\s*", "", line)
        line = _LINK.sub(r"\1", line)
        line = _URL.sub("", line)
        line = _INLINE_CODE.sub(_inline_code, line)
        line = _PATHLIKE.sub("", line)
        line = _HEX_ID.sub("", line)
        line = re.sub(r"(\*\*|__|\*|_|~~)(?=\S)(.+?)(?<=\S)\1", r"\2", line)
        line = re.sub(r"\s+([,.;:!?])", r"\1", line)
        line = re.sub(r"\(\s*\)", "", line)
        line = re.sub(r"\s{2,}", " ", line).strip(" -–—:")
        if not line:
            continue
        if line[-1] not in ".!?…:":
            line += "."
        elif line[-1] == ":":
            line = line[:-1] + "."
        lines.append(line)
    return " ".join(lines).strip()


def fallback_text(written_reply: str) -> str:
    """The cleaned written reply, cut at a sentence near 780 characters."""
    text = clean_for_speech(written_reply)
    if len(text) <= FALLBACK_LIMIT:
        return text
    cut = -1
    for match in _SENTENCE_END.finditer(text):
        if match.start() <= FALLBACK_LIMIT:
            cut = match.start()
        else:
            break
    if cut < 200:
        cut = text.rfind(" ", 0, FALLBACK_LIMIT)
        head = text[:cut].rstrip(",;: ") + "."
    else:
        head = text[:cut]
    return f"{head} {REST_LINE}"


def sentences(text: str) -> list[str]:
    """Splits into sentences; very long ones are split again at commas."""
    parts: list[str] = []
    for sentence in _SENTENCE_END.split(text.strip()):
        sentence = sentence.strip()
        if not sentence:
            continue
        while len(sentence) > 220:
            cut = max(sentence.rfind(", ", 0, 200), sentence.rfind("; ", 0, 200))
            if cut < 60:
                break
            parts.append(sentence[: cut + 1])
            sentence = sentence[cut + 2 :]
        parts.append(sentence)
    return parts


# ---------------------------------------------------------------- engines


class KokoroVoice:
    def __init__(self) -> None:
        from kokoro_onnx import Kokoro

        self.engine = Kokoro(
            str(paths.MODELS / "kokoro-v1.0.onnx"), str(paths.MODELS / "voices-v1.0.bin")
        )

    def say(self, sentence: str, profile: dict) -> np.ndarray:
        samples, rate = self.engine.create(
            sentence,
            voice=profile.get("voice", "bm_george"),
            speed=float(profile.get("speed", 1.0)),
            lang=profile.get("lang", "en-gb"),
        )
        if rate != RATE:
            samples = _resample(samples, rate, RATE)
        return samples.astype(np.float32)


class SystemVoice:
    """The system's own voice, used when Kokoro is unavailable: Windows
    speech, macOS say, or espeak-ng on Linux."""

    def say(self, sentence: str, profile: dict) -> np.ndarray:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "say.wav"
            src = Path(tmp) / "say.txt"
            src.write_text(sentence, encoding="utf-8")
            if sys.platform == "win32":
                script = (
                    "Add-Type -AssemblyName System.Speech;"
                    "$s = New-Object System.Speech.Synthesis.SpeechSynthesizer;"
                    f"$f = New-Object System.Speech.AudioFormat.SpeechAudioFormatInfo({RATE}, 16, 1);"
                    f"$s.SetOutputToWaveFile('{out}', $f);"
                    f"$s.Speak([IO.File]::ReadAllText('{src}'));$s.Dispose()"
                )
                command = ["powershell", "-NoProfile", "-NonInteractive", "-Command", script]
            elif sys.platform == "darwin":
                command = ["say", "-f", str(src), "-o", str(out), "--file-format=WAVE", f"--data-format=LEI16@{RATE}"]
            else:
                espeak = shutil.which("espeak-ng") or shutil.which("espeak")
                if not espeak:
                    raise RuntimeError("no system voice: install espeak-ng")
                command = [espeak, "-f", str(src), "-w", str(out)]
            subprocess.run(command, check=True, timeout=60, **NO_WINDOW)
            return read_wav(out)


def read_wav(path: Path, target: int = RATE) -> np.ndarray:
    with wave.open(str(path), "rb") as w:
        frames = w.readframes(w.getnframes())
        rate = w.getframerate()
        data = np.frombuffer(frames, dtype=np.int16).astype(np.float32) / 32768.0
        if w.getnchannels() > 1:
            data = data.reshape(-1, w.getnchannels()).mean(axis=1)
    return _resample(data, rate, target) if rate != target else data


class MingVoice:
    """Ming 3.0 TTS in its own process (PyTorch on the GPU), kept warm.

    Every line is cloned from one reference clip and its exact transcript, so
    the voice is the same person on every sentence and every answer."""

    def __init__(self) -> None:
        self._proc: subprocess.Popen | None = None
        self._lock = threading.Lock()
        self.sample_rate = 0

    @staticmethod
    def available() -> bool:
        return (
            paths.MING_PYTHON.exists()
            and (paths.MING_MODEL / "model.safetensors").exists()
            and paths.MING_WORKER.exists()
        )

    @property
    def running(self) -> bool:
        return self._proc is not None and self._proc.poll() is None

    def stop(self) -> None:
        """Gives the GPU memory back (about 3.3 GB); the next Ming line restarts it."""
        with self._lock:
            proc, self._proc = self._proc, None
        if proc is not None and proc.poll() is None:
            try:
                proc.stdin.close()
                proc.wait(5)
            except Exception:
                proc.kill()
            log.info("Ming worker stopped to free the GPU")

    def _start(self) -> None:
        if self._proc is not None and self._proc.poll() is None:
            return
        log.info("starting the Ming worker")
        stderr = open(paths.LOGS / "ming.log", "a", encoding="utf-8")
        self._proc = subprocess.Popen(
            [str(paths.MING_PYTHON), str(paths.MING_WORKER),
             "--repo", str(paths.MING_REPO), "--model", str(paths.MING_MODEL)],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=stderr,
            text=True, encoding="utf-8", bufsize=1,
            **NO_WINDOW,
        )
        ready = self._read({"ready"})
        self.sample_rate = int(ready["sample_rate"])
        log.info("Ming ready on %s in %s s", ready.get("device"), ready.get("load_s"))

    def _read(self, keys: set[str]) -> dict:
        assert self._proc is not None and self._proc.stdout is not None
        while True:
            line = self._proc.stdout.readline()
            if not line:
                raise RuntimeError("the Ming worker stopped")
            try:
                message = json.loads(line)
            except ValueError:
                continue  # a library printed something
            if isinstance(message, dict) and keys & message.keys():
                return message

    def request(self, req: dict) -> dict:
        with self._lock:
            for attempt in (1, 2):  # the worker exits when idle: start it again once
                try:
                    self._start()
                    assert self._proc is not None and self._proc.stdin is not None
                    self._proc.stdin.write(json.dumps(req) + "\n")
                    self._proc.stdin.flush()
                    answer = self._read({"ok"})
                    break
                except (OSError, RuntimeError):
                    self._proc = None
                    if attempt == 2:
                        raise
            if not answer.get("ok"):
                raise RuntimeError(answer.get("error", "Ming failed"))
            return answer

    def clone(self, text: str, ref_wav: Path, ref_text: str) -> np.ndarray:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "line.wav"
            self.request({"cmd": "clone", "text": text, "ref_wav": str(ref_wav), "ref_text": ref_text, "out": str(out)})
            return read_wav(out)

    def builtin(self, text: str, voice: str, out: Path) -> dict:
        return self.request({"cmd": "ip", "text": text, "voice": voice, "out": str(out)})


GPU_BUSY_PERCENT = 35  # another program keeping the card this busy (a game): use the light voice
_gpu_cache: list = [0.0, False]


def gpu_busy(max_age_s: float = 10.0) -> bool:
    """Whether the NVIDIA card is busy with something else (asked between our
    own renders, so Ming's work never counts). No nvidia-smi: not busy."""
    import time

    now = time.monotonic()
    if now - _gpu_cache[0] < max_age_s:
        return _gpu_cache[1]
    busy = False
    try:
        out = subprocess.run(
            ["nvidia-smi", "--query-gpu=utilization.gpu", "--format=csv,noheader,nounits"],
            capture_output=True, text=True, timeout=5, **NO_WINDOW,
        ).stdout
        busy = max(int(v) for v in out.split() if v.strip().isdigit()) >= GPU_BUSY_PERCENT
    except (OSError, ValueError, subprocess.SubprocessError):
        busy = False
    _gpu_cache[:] = [now, busy]
    return busy


# the light voice: Kokoro on the processor, far quicker than Ming; used while a game keeps the GPU busy,
# and always for an orb switched to it (its menu, Light voice)
LIGHT_PROFILE = {"voice": "bm_george", "lang": "en-gb", "speed": 1.0}


def english_kokoro_voice(name: str) -> bool:
    """An English Kokoro voice, as an orb's own voice: American (a) or British (b), female (f) or male (m)."""
    return bool(re.fullmatch(r"[ab][fm]_[a-z]+", name))


def kokoro_voice_names() -> frozenset[str]:
    """The voices Kokoro's voice file holds (empty when it can't be read: then only the names are checked)."""
    global _KOKORO_NAMES
    if _KOKORO_NAMES is None:
        try:
            with np.load(paths.MODELS / "voices-v1.0.bin") as data:
                _KOKORO_NAMES = frozenset(data.files)
        except (OSError, ValueError):
            return frozenset()
    return _KOKORO_NAMES


_KOKORO_NAMES: frozenset[str] | None = None


def known_voice(name: str) -> bool:
    """A voice an orb can be given on the spot: an English Kokoro voice that the voice file holds."""
    names = kokoro_voice_names()
    return english_kokoro_voice(name) and (not names or name in names)


def kokoro_profile(name: str) -> dict:
    """How an orb's own Kokoro voice is spoken: British English for the b voices, American for the a ones."""
    return {"voice": name, "lang": "en-gb" if name.startswith("b") else "en-us", "speed": 1.0}


def is_kokoro_voice(name: str) -> bool:
    """Kokoro's voices are named like am_puck or bm_george (language, gender, name)."""
    return bool(re.fullmatch(r"[a-z][fm]_[a-z]+", name))


def pick_engine(profile: dict, has_anchor: bool, ming_ready: bool, busy: bool,
                light: dict, fallback: dict) -> tuple[str, dict]:
    """Which engine voices a line, and with which settings.

    A voice with a reference clip is a Ming voice. While another program keeps
    the GPU busy, it speaks with the light voice (Kokoro, on the processor,
    about 11 times faster then). Without Ming, the fallback voice."""
    if not has_anchor:  # a Kokoro voice stays itself; a cloned voice without its clip falls back
        return "kokoro", profile if is_kokoro_voice(str(profile.get("voice", ""))) else fallback
    if ming_ready and not busy:
        return "ming", profile
    return "kokoro", light if busy else fallback


def anchor_for(voice: str) -> tuple[Path, str] | None:
    """The reference clip and transcript that make `voice` a cloned voice."""
    wav = paths.VOICES / f"{voice}-ref.wav"
    txt = paths.VOICES / f"{voice}-ref.txt"
    if wav.exists() and txt.exists():
        return wav, txt.read_text(encoding="utf-8").strip()
    return None


def _resample(samples: np.ndarray, src: int, dst: int) -> np.ndarray:
    n = int(len(samples) * dst / src)
    return np.interp(np.linspace(0, len(samples) - 1, n), np.arange(len(samples)), samples).astype(np.float32)


def level(audio: np.ndarray, target_db: float = -18.0, peak: float = 0.89) -> np.ndarray:
    """Same loudness whatever the engine: the speech frames (50 ms frames above
    -50 dBFS) are brought to -18 dB RMS, with the peak capped at 0.89."""
    frame = int(RATE * 0.05)
    n = len(audio) // frame
    if n == 0:
        return audio
    frames = audio[: n * frame].reshape(n, frame)
    rms = np.sqrt(np.mean(frames**2, axis=1))
    speech = rms > 10 ** (-50 / 20)
    if not speech.any():
        return audio
    current = np.sqrt(np.mean(frames[speech] ** 2))
    gain = 10 ** (target_db / 20) / max(current, 1e-9)
    top = np.abs(audio).max() * gain
    if top > peak:
        gain *= peak / top
    return (audio * gain).astype(np.float32)


# ---------------------------------------------------------------- effects

CAVE = "cave"


def _lowpass(x: np.ndarray, cutoff: float, rate: int = RATE, q: float = 10 ** (1 / 20)) -> np.ndarray:
    """A two-pole low-pass, as a browser's (its default Q of 1 dB)."""
    w = 2 * np.pi * cutoff / rate
    alpha = np.sin(w) / (2 * q)
    cos = np.cos(w)
    a0 = 1 + alpha
    b0, b1, b2 = (1 - cos) / 2 / a0, (1 - cos) / a0, (1 - cos) / 2 / a0
    a1, a2 = -2 * cos / a0, (1 - alpha) / a0
    y = np.zeros_like(x)
    x1 = x2 = y1 = y2 = 0.0
    for i, v in enumerate(x.tolist()):  # the response only: a few seconds, once
        out = b0 * v + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2, x1, y2, y1 = x1, v, y1, out
        y[i] = out
    return y


_cave_ir: np.ndarray | None = None


def cave_response() -> np.ndarray:
    """The cave's answer to a clap, as on the Space page (21/12/2026): 2.8 s of noise dying away as
    (1 - t/T)^3.2, near rock at 23, 41, 67, 97 and 131 ms, after 20 ms; the highs swallowed above
    3800 Hz; loud as the page's normalised convolver."""
    global _cave_ir
    if _cave_ir is None:
        n = int(2.8 * RATE)
        rng = np.random.default_rng(2812)
        ir = rng.uniform(-1, 1, n) * (1 - np.arange(n) / n) ** 3.2
        for ms, gain in ((23, 0.6), (41, 0.42), (67, 0.32), (97, 0.22), (131, 0.15)):
            ir[int(ms * RATE / 1000)] += gain
        # the browser scales the response to a set loudness: at its usual 48 kHz, an RMS gain of about 0.42
        ir *= 0.42 / np.sqrt(np.sum(ir**2))
        ir = _lowpass(np.concatenate([np.zeros(int(0.02 * RATE)), ir]), 3800)
        _cave_ir = ir.astype(np.float32)
    return _cave_ir


CAVE_STRENGTH = 70  # the echo's level in %, unless the orb says otherwise: clearly heard on a phone (the
# Space page's 42 % was too faint there, 21/12/2026)


def cave(audio: np.ndarray, wet: float = CAVE_STRENGTH / 100, dry: float = 0.8) -> np.ndarray:
    """The voice as in a cave: itself, and the rock's echo after it (its tail kept, as it dies)."""
    ir = cave_response()
    n = len(audio) + len(ir) - 1
    size = 1 << (n - 1).bit_length()
    echo = np.fft.irfft(np.fft.rfft(audio, size) * np.fft.rfft(ir, size), size)[:n]
    out = wet * echo
    out[: len(audio)] += dry * audio
    loud = np.nonzero(np.abs(out) > 1e-4)[0]
    out = out[: loud[-1] + 1] if len(loud) else out[: len(audio)]
    return level(out.astype(np.float32))


RADIO = "radio"
EFFECTS = (RADIO, CAVE)  # stacked in this order: through the radio, then into the cave


def _band(audio: np.ndarray, low: float, high: float, order: int = 4) -> np.ndarray:
    """Only what lies between low and high (Hz), with gentle slopes; whole-clip, so no phase smear."""
    n = len(audio)
    size = 1 << (n + RATE // 5 - 1).bit_length()  # room after it: nothing wraps round
    f = np.fft.rfftfreq(size, 1 / RATE)
    gain = 1 / np.sqrt(1 + (f / high) ** (2 * order)) / np.sqrt(1 + (low / np.maximum(f, 1.0)) ** (2 * order))
    return np.fft.irfft(np.fft.rfft(audio, size) * gain, size)[:n]


def _rms(a: np.ndarray) -> float:
    return float(np.sqrt(np.mean(a**2))) if len(a) else 0.0


def radio(audio: np.ndarray, amount: float = 0.5) -> np.ndarray:
    """The voice as through a radio, a little (21/12/2026): 300 to 3400 Hz, softly saturated, the faintest
    hiss under it; no clicks, no squelch. amount: how much of the radio against the plain voice."""
    if not len(audio) or not np.abs(audio).max():
        return audio
    band = _band(audio, 300, 3400)
    x = band / (np.abs(band).max() or 1.0) * 0.8
    warm = np.tanh(1.8 * x) / np.tanh(1.8)  # soft saturation
    hiss = _band(np.random.default_rng(3400).standard_normal(len(audio)), 300, 3400)
    edge = min(len(audio) // 2, int(0.03 * RATE))  # the hiss fades in and out: no click at either end
    ramp = np.ones(len(audio))
    if edge:
        ramp[:edge] = np.linspace(0, 1, edge)
        ramp[-edge:] = np.linspace(1, 0, edge)
    voice = _rms(audio)
    warm *= voice / (_rms(warm) or 1.0)  # as loud as the plain voice: the slider only changes its colour
    hiss *= voice * 10 ** (-40 / 20) / (_rms(hiss) or 1.0) * ramp
    out = amount * (warm + hiss) + (1 - amount) * audio
    soft = min(len(out) // 2, int(0.005 * RATE))  # the filter rings a little at the clip's very ends: eased
    if soft:
        out[:soft] *= np.linspace(0, 1, soft)
        out[-soft:] *= np.linspace(1, 0, soft)
    return level(out.astype(np.float32))


def apply_effect(spec: str, audio: np.ndarray) -> np.ndarray:
    """spec: effects joined by "+", applied in turn, each "cave" or "radio" with its strength in % after a
    colon: "cave:70", "radio:80+cave:60" (radio first, the cave on top)."""
    for part in filter(None, spec.split("+")):
        name, _, arg = part.partition(":")
        if name == CAVE:
            audio = cave(audio, wet=(float(arg) if arg else CAVE_STRENGTH) / 100)
        elif name == RADIO:
            audio = radio(audio, amount=(float(arg) if arg else 50) / 100)
    return audio


class Speaker:
    """Renders text to audio on one background thread, one sentence at a time."""

    PAUSE_S = 0.15

    def __init__(
        self,
        on_done: Callable[[str, str, np.ndarray | None, str], None],
        fallback_profile: dict | None = None,
    ) -> None:
        self._on_done = on_done
        self._jobs: queue.Queue = queue.Queue()
        self._voice = None
        self._fallback = SystemVoice()
        self.ming = MingVoice()
        self.fallback_profile = fallback_profile or {"voice": "am_puck", "lang": "en-us", "speed": 1.1}
        self.light_profile = dict(LIGHT_PROFILE)
        threading.Thread(target=self._run, name="orb-tts", daemon=True).start()

    def render(self, sid: str, key: str, text: str, profile: dict, effect: str = "") -> None:
        """effect: "" or the orb's own sound, as "cave:70" (see apply_effect)."""
        self._jobs.put((sid, key, text, dict(profile), effect))

    def _engine(self):
        if self._voice is None:
            try:
                self._voice = KokoroVoice()
                log.info("Kokoro loaded")
            except Exception:
                log.exception("Kokoro unavailable, using the system voice")
                self._voice = False
        return self._voice or self._fallback

    def _run(self) -> None:
        while True:
            sid, key, text, profile, effect = self._jobs.get()
            try:
                audio, engine_name = self._synth(text, profile)
                if effect:
                    audio = apply_effect(effect, audio)
                    engine_name += f", {effect}"
                self._on_done(sid, key, audio, engine_name)
            except Exception:
                log.exception("speech failed for %s", sid)
                self._on_done(sid, key, None, "none")

    def _synth(self, text: str, profile: dict) -> tuple[np.ndarray, str]:
        # a voice with a reference clip is a Ming voice; its speed is the playback rate
        anchor = anchor_for(str(profile.get("voice", "")))
        busy = anchor is not None and gpu_busy()
        if busy and self.ming.running:
            self.ming.stop()  # the game gets its memory back
        engine_name, chosen = pick_engine(
            profile, anchor is not None, MingVoice.available(), busy, self.light_profile, self.fallback_profile
        )
        if engine_name == "ming" and anchor is not None:
            try:
                audio = self.ming.clone(text, *anchor)
                rate = float(profile.get("speed", 1.0))
                if abs(rate - 1.0) > 0.01:
                    audio = _resample(audio, int(RATE * rate), RATE)
                audio = level(audio)
                fade = min(len(audio), int(RATE * 0.01))
                audio[:fade] *= np.linspace(0, 1, fade, dtype=np.float32)
                return audio, "Ming"
            except Exception:
                log.exception("Ming failed, falling back to Kokoro")
                chosen = self.fallback_profile
        profile = chosen  # never silence: Kokoro, then the system voice
        pause = np.zeros(int(RATE * self.PAUSE_S), dtype=np.float32)
        chunks: list[np.ndarray] = []
        engine = self._engine()
        name = type(engine).__name__ + (" (GPU busy)" if busy else "")
        for sentence in sentences(text):
            try:
                piece = engine.say(sentence, profile)
            except Exception:
                if engine is self._fallback:
                    raise
                log.exception("Kokoro failed on a sentence, trying the system voice")
                piece = self._fallback.say(sentence, profile)
                name = "SystemVoice"
            chunks.extend([piece, pause])
        if not chunks:
            return np.zeros(1, dtype=np.float32), name
        audio = level(np.concatenate(chunks[:-1]))
        fade = min(len(audio), int(RATE * 0.01))
        audio[:fade] *= np.linspace(0, 1, fade, dtype=np.float32)
        return audio, name


# ---------------------------------------------------------------- sounds


def chime() -> np.ndarray:
    """A soft, airy two-note chime: a breath of noise under a fading bell."""
    rng = np.random.default_rng(7)
    dur = 1.1
    t = np.arange(int(RATE * dur)) / RATE
    # breath: band-passed noise, quick swell and fade
    noise = rng.standard_normal(len(t))
    spec = np.fft.rfft(noise)
    freqs = np.fft.rfftfreq(len(t), 1 / RATE)
    spec *= np.exp(-(((freqs - 1800) / 900) ** 2))
    breath = np.fft.irfft(spec, n=len(t))
    breath /= np.abs(breath).max() + 1e-9
    breath *= np.clip(t / 0.05, 0, 1) * np.exp(-t / 0.18) * 0.10
    # bell: two soft notes, the second a fifth above, a little later
    def bell(f0: float, start: float, amp: float) -> np.ndarray:
        tt = np.clip(t - start, 0, None)
        env = np.where(t >= start, np.clip(tt / 0.012, 0, 1) * np.exp(-tt / 0.32), 0)
        tone = np.sin(2 * np.pi * f0 * tt) + 0.25 * np.sin(2 * np.pi * 2.01 * f0 * tt)
        return amp * env * tone

    sound = breath + bell(659.3, 0.03, 0.16) + bell(987.8, 0.16, 0.12)
    return (sound / max(1.0, np.abs(sound).max() / 0.5)).astype(np.float32)


def _band_noise(n: int, rng: np.random.Generator, bands: list[tuple[float, float, float]]) -> np.ndarray:
    """White noise shaped by Gaussian peaks (centre Hz, width Hz, weight), peak 1."""
    spec = np.fft.rfft(rng.standard_normal(n))
    freqs = np.fft.rfftfreq(n, 1 / RATE)
    shape = sum(w * np.exp(-(((freqs - c) / width) ** 2)) for c, width, w in bands)
    out = np.fft.irfft(spec * shape, n=n)
    return out / (np.abs(out).max() + 1e-9)


def breath_chime() -> np.ndarray:
    """An original airy, hollow note, like breath blown across a bottle: a
    soft swell, a slight rise in pitch, a fluttering tone over resonant air."""
    rng = np.random.default_rng(11)
    n = int(RATE * 0.8)
    t = np.arange(n) / RATE
    f0 = 560.0
    glide = np.where(t < 0.08, 0.94 + 0.06 * (t / 0.08), 1.0 - 0.015 * np.clip((t - 0.08) / 0.6, 0, 1))
    phase = 2 * np.pi * np.cumsum(f0 * glide) / RATE
    flutter = _band_noise(n, rng, [(8.0, 12.0, 1.0)])  # slow wavering, like breath
    tone = (np.sin(phase) + 0.16 * np.sin(2 * phase) + 0.05 * np.sin(3 * phase)) * (1 + 0.22 * flutter)
    air = _band_noise(n, rng, [(f0, 70, 1.0), (2 * f0, 120, 0.35), (3200, 1400, 0.12)])
    env_tone = (1 - np.exp(-t / 0.04)) * np.exp(-t / 0.21)
    env_air = (1 - np.exp(-t / 0.025)) * np.exp(-t / 0.13)
    sound = 0.6 * tone * env_tone + 0.42 * air * env_air
    tail = min(n, int(RATE * 0.05))
    sound[-tail:] *= np.linspace(1, 0, tail)
    return (0.5 * sound / (np.abs(sound).max() + 1e-9)).astype(np.float32)


def drop_chime() -> np.ndarray:
    """A soft water drop: a short note that rises, then a smaller echo."""
    n = int(RATE * 0.45)
    t = np.arange(n) / RATE

    def plop(start: float, f_from: float, f_to: float, amp: float) -> np.ndarray:
        tt = np.clip(t - start, 0, None)
        f = f_to + (f_from - f_to) * np.exp(-tt / 0.03)
        phase = 2 * np.pi * np.cumsum(f) / RATE
        env = np.where(t >= start, np.clip(tt / 0.004, 0, 1) * np.exp(-tt / 0.07), 0)
        return amp * env * np.sin(phase)

    sound = plop(0.0, 700, 1500, 1.0) + plop(0.16, 900, 1750, 0.35)
    return (0.45 * sound / (np.abs(sound).max() + 1e-9)).astype(np.float32)


CHIMES = {"breath": breath_chime, "bell": chime, "drop": drop_chime}


def make_chime(name: str) -> np.ndarray:
    """The named chime at one calm loudness (0.06 RMS), whichever it is."""
    sound = CHIMES.get(name, breath_chime)()
    gain = 0.06 / (np.sqrt(np.mean(sound**2)) + 1e-9)
    gain = min(gain, 0.6 / (np.abs(sound).max() + 1e-9))
    return (sound * gain).astype(np.float32)


def alert() -> np.ndarray:
    """A short low double tone, for a failure."""
    t = np.arange(int(RATE * 0.5)) / RATE
    env = np.exp(-((t % 0.22) / 0.07)) * (t < 0.44)
    return (0.18 * env * np.sin(2 * np.pi * 330 * t)).astype(np.float32)
