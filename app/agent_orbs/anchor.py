"""Makes a cloned voice's anchor: one reference clip, chosen from several takes.

With only a voice name, Ming draws the voice again for each fragment, so it
drifts from one sentence (and one answer) to the next. Instead, the built-in
voice says one sentence several times; each take is read back with Parakeet
to check every word; the cleanest is kept with its exact transcript, and
every later line is cloned from it.

  python -m agent_orbs.anchor [--voice george] [--ip UK_George] [--takes 6]
"""

from __future__ import annotations

import argparse
import re
import shutil
import sys
import wave

import numpy as np

from . import paths
from .speech import MingVoice, read_wav
from .stt import RATE as STT_RATE
from .stt import Transcriber

ANCHOR_TEXT = "Certainly. The review is complete, and nothing is blocking. Shall I prepare the comment for you?"
IDEAL_S = 6.3


def words(text: str) -> list[str]:
    return re.findall(r"[a-z']+", text.lower())


def longest_pause(audio: np.ndarray, rate: int) -> float:
    """Longest run of quiet (50 ms frames under -40 dBFS) between speech."""
    frame = int(rate * 0.05)
    n = len(audio) // frame
    rms = np.sqrt(np.mean(audio[: n * frame].reshape(n, frame) ** 2, axis=1))
    loud = np.flatnonzero(rms > 10 ** (-40 / 20))
    if len(loud) < 2:
        return 0.0
    quiet = rms[loud[0] : loud[-1] + 1] <= 10 ** (-40 / 20)
    run = best = 0
    for q in quiet:
        run = run + 1 if q else 0
        best = max(best, run)
    return best * 0.05


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--voice", default="george")
    parser.add_argument("--ip", default="UK_George")
    parser.add_argument("--takes", type=int, default=6)
    args = parser.parse_args()
    paths.ensure()
    takes_dir = paths.VOICES / "takes"
    takes_dir.mkdir(exist_ok=True)

    ming = MingVoice()
    stt = Transcriber()
    expected = words(ANCHOR_TEXT)
    results = []
    for i in range(1, args.takes + 1):
        out = takes_dir / f"{args.voice}-take-{i}.wav"
        info = ming.builtin(ANCHOR_TEXT, args.ip, out)
        heard = stt.text(read_wav(out, STT_RATE))
        with wave.open(str(out), "rb") as w:
            rate = w.getframerate()
        audio = read_wav(out, rate)
        seconds = len(audio) / rate
        pause = longest_pause(audio, rate)
        exact = words(heard) == expected
        score = (0 if exact else 1, round(abs(seconds - IDEAL_S), 2) + max(0.0, pause - 0.45) * 4)
        results.append((score, i, out, seconds, pause, exact, heard, info.get("render_s")))
        print(f"take {i}: {seconds:.2f} s, longest pause {pause:.2f} s, "
              f"{'exact' if exact else 'DIFFERS'}, rendered in {info.get('render_s')} s: {heard}")
        sys.stdout.flush()

    results.sort(key=lambda r: r[0])
    best = results[0]
    if not best[5]:
        print("No take matched the text word for word; keeping none.")
        return 1
    shutil.copyfile(best[2], paths.VOICES / f"{args.voice}-ref.wav")
    (paths.VOICES / f"{args.voice}-ref.txt").write_text(ANCHOR_TEXT, encoding="utf-8")
    print(f"kept take {best[1]} as {args.voice}-ref.wav ({best[3]:.2f} s)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
