"""A message dictated on the laptop keeps its recording: the phone shows it as a voice message (27/12/2026)."""

import json

import numpy as np

from agent_orbs import paths

from test_dictation import FakeDictation, flush, manager  # noqa: F401  (the fixture: a fake microphone)
from test_manager import write_session


def dictate(m, words, seconds=1.5):
    m.bar_action("d1", "mic")
    fake = FakeDictation.last
    fake.on_started()
    flush()
    m.send_dictation()
    t = np.linspace(0, seconds, int(16000 * seconds), dtype=np.float32)
    fake.audio = (0.3 * np.sin(2 * np.pi * 220 * t) * (0.5 + 0.5 * np.sin(2 * np.pi * 3 * t))).astype(np.float32)
    fake.on_final(words, seconds)
    flush()


def test_a_dictated_prompt_comes_to_the_phone_as_a_voice_message(manager):
    for f in list(paths.SAID.glob("d1/*")):
        f.unlink()
    dictate(manager, "Check the release notes, please.")
    kept = list((paths.SAID / "d1").glob("*.json"))
    assert len(kept) == 1 and (paths.SAID / "d1" / f"{kept[0].stem}.wav").exists()
    said = json.loads(kept[0].read_text(encoding="utf-8"))
    assert said["ms"] == 1500 and len(said["peaks"]) == 36

    # the bridge submits it; the session's answer names it as its prompt
    write_session("d1", working=True, lastPrompt="Check the release notes, please.")
    manager._poll()
    orb = next(o for o in manager.phone_orbs() if o["id"] == "d1")
    assert orb["promptVoice"] == said["id"] and orb["promptMs"] == 1500
    write_session("d1", working=False, lastPrompt="Check the release notes, please.", replyId="t1",
                  replyText="Done.", spoken={"turnId": "t1", "text": "Done."})
    manager._poll()
    entry = manager.phone_history("d1")[-1]
    assert entry["promptVoice"] == said["id"] and entry["promptPeaks"] == said["peaks"]
    wav = manager.said_audio("d1", said["id"])
    assert wav[:4] == b"RIFF" and len(wav) > 40_000
    assert manager.said_audio("d1", "../etc") is None


def test_a_typed_prompt_stays_text(manager):
    dictate(manager, "Something I said.")
    write_session("d1", working=False, lastPrompt="Something I typed instead", replyId="t2", replyText="Ok.",
                  spoken={"turnId": "t2", "text": "Ok."})
    manager._poll()
    assert "promptVoice" not in manager.phone_history("d1")[-1]
