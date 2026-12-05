"""Ming 3.0 TTS worker for the orb app. Runs in its own environment (PyTorch
with CUDA), keeps the model on the GPU and answers one JSON request per line
on stdin with one JSON line on stdout:

  {"cmd": "clone", "text": "...", "ref_wav": "...", "ref_text": "...", "out": "x.wav"}
      every line cloned from one reference clip and its exact transcript
  {"cmd": "ip", "text": "...", "voice": "UK_George", "out": "x.wav"}
      a built-in voice (used once, to make the reference clip)

It exits after IDLE_EXIT_S without a request, to give the GPU memory back;
the app starts it again when it needs it.

  python ming_worker.py --repo <Ming-3.0-tts checkout> --model <model folder>
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import threading
import time

IDLE_EXIT_S = 20 * 60


def reply(message: dict) -> None:
    sys.stdout.write(json.dumps(message) + "\n")
    sys.stdout.flush()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo", required=True)
    parser.add_argument("--model", required=True)
    parser.add_argument("--device", default="cuda:0")
    args = parser.parse_args()

    sys.path.insert(0, args.repo)
    os.environ.setdefault("HF_HUB_OFFLINE", "1")
    import torch
    import torchaudio
    from ming_tts import MingTTS

    device = args.device if torch.cuda.is_available() else "cpu"
    started = time.monotonic()
    model = MingTTS(args.model, device=device, text_normalization=False)
    reply({"ready": True, "sample_rate": model.sample_rate, "device": device,
           "load_s": round(time.monotonic() - started, 1)})

    last = [time.monotonic()]

    def idle_watch() -> None:
        while True:
            time.sleep(30)
            if time.monotonic() - last[0] > IDLE_EXIT_S:
                os._exit(0)

    threading.Thread(target=idle_watch, daemon=True).start()

    for raw in sys.stdin:
        raw = raw.strip()
        if not raw:
            continue
        last[0] = time.monotonic()
        try:
            req = json.loads(raw)
            text = re.sub(r"\s+", " ", str(req["text"])).strip()  # collapse whitespace
            began = time.monotonic()
            if req["cmd"] == "clone":
                wave = model.synthesize(
                    task="TTS", text=text, language_id="en",
                    prompt_wav_path=req["ref_wav"], prompt_text=req["ref_text"], use_spk_emb=True,
                )
            elif req["cmd"] == "ip":
                wave = model.synthesize(
                    task="IP", text=text, language_id="en",
                    controls={"ip": req.get("voice", "UK_George")}, use_zero_spk_emb=True,
                )
            else:
                raise ValueError(f"unknown cmd {req['cmd']!r}")
            wave = wave.detach().float().cpu()
            if wave.dim() == 1:
                wave = wave.unsqueeze(0)
            torchaudio.save(req["out"], wave, sample_rate=model.sample_rate, bits_per_sample=16)
            reply({"ok": True, "out": req["out"], "seconds": round(wave.shape[-1] / model.sample_rate, 2),
                   "render_s": round(time.monotonic() - began, 2)})
        except Exception as exc:  # keep serving after a bad request
            reply({"ok": False, "error": f"{type(exc).__name__}: {exc}"})
        last[0] = time.monotonic()
    return 0


if __name__ == "__main__":
    sys.exit(main())
