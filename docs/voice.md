# Agent orbs — voice

## The idea: one voice, the same person every time

The butler speaks with one calm British male voice, identical on every sentence and every answer. Speech is generated locally and offline.

The voice is **George**, Ming 3.0 TTS's built-in `UK_George`, but never rendered from the voice name. With only a name, Ming draws the voice again for each fragment, so George drifts from one sentence (and one answer) to the next. Instead:

1. **The anchor.** George says one sentence several times: *"Certainly. The review is complete, and nothing is blocking. Shall I prepare the comment for you?"* Each take is read back with Parakeet to check every word, and the cleanest is kept (exact words, length closest to 6.3 s, no long pause), with its exact transcript.
2. **Every line is cloned** from that one clip and transcript, so it is the same George every time.

This repository ships its anchor in [`voice/george-ref.wav`](../voice/george-ref.wav) with [its transcript](../voice/george-ref.txt), so every install gets the same George. `python -m agent_orbs.anchor` makes a new one (six takes, checked) if you want another.

## Engines

| Engine | Where | Used for |
| --- | --- | --- |
| Ming 3.0 TTS 0.5B (optional) | NVIDIA GPU, in its own environment, kept warm by [`voice/ming_worker.py`](../voice/ming_worker.py) (exits after 20 idle minutes) | George |
| Kokoro 82M (ONNX) | processor | the fallback (`am_puck`, speed 1.1) and the light voice (`bm_george`) |
| System voice | Windows speech, macOS `say`, or `espeak-ng` on Linux | last resort, never silence |
| Parakeet TDT 0.6B v3 (int8 ONNX) | processor | dictation, and checking the anchor's takes |

Every engine's output is levelled the same way: the speech frames (50 ms frames above -50 dBFS) are brought to -18 dB RMS, with the peak capped at 0.89. Kokoro speaks one sentence at a time with 0.15 s between sentences.

## When the GPU is busy

Before each render the app asks `nvidia-smi` how busy the card is (cached 10 s). If another program keeps it at 35% or more, a game for example, the butler speaks with Kokoro `bm_george` instead of George, and the idle Ming worker is stopped so the game gets its memory back (about 3.3 GB). George returns once the card is free.

Measured on a laptop with an RTX 5060 (8 GB) and a Ryzen AI 7 350, with a game running, the same three sentences, two warm runs:

| Model | Speech | Render | Render ÷ speech |
| --- | --- | --- | --- |
| Ming 0.5B, GPU, George clone | 5.5 s | 19.3 s | 3.5 |
| Kokoro 82M, CPU, `bm_george` | 6.0 s | 1.9 s | 0.32 |
| Kokoro 82M, CPU, `am_puck` | 4.5 s | 1.5 s | 0.34 |

A higher GPU scheduling priority for Ming didn't help: with the game open, the card's memory is nearly full. Ming's "tiny" model is 18 GB, so it isn't a smaller option.

## Installing Ming

Ming needs an NVIDIA GPU with CUDA (Windows or Linux). Its code pins PyTorch 2.6 with CUDA 12.4, which predates recent NVIDIA cards. `python -m agent_orbs.setup --with-ming` installs PyTorch 2.7.1 with CUDA 12.8 and keeps every other pin; text normalisation (pynini, conda only) is switched off. Ming loads in about 30 s the first time and a few seconds once cached.

## Profiles and settings

`config.json` in the data folder (see [protocol.md](protocol.md)):

```json
{
  "profile": "butler",
  "profiles": {
    "butler": {"voice": "george", "lang": "en-gb", "speed": 1.0},
    "standard": {"voice": "am_puck", "lang": "en-us", "speed": 1.1}
  },
  "chime": "breath",
  "private": false,
  "wake": 0.65,
  "controller": true
}
```

`wake` is the time, in seconds, a sound device gets to wake up after the app opens it (the output closes after 4 quiet seconds). Wireless headsets and speakers in power saving lose the start of a sound while they wake, so a sound that starts sooner waits in silence until then. Pressing an orb opens the output at once, so the click delay covers most of that wait. Raise it if the first words are still cut; 0 turns it off. `controller` lets the Xbox button drive the orbs (Windows; see [design.md](design.md#xbox-controller-windows)).

A voice with a reference clip in the data folder's `voices/<voice>-ref.wav` (and `.txt`) is a cloned Ming voice, and its speed is the playback rate. Any other name is a Kokoro voice (`am_puck`, `bm_george`, …) and its speed the speaking speed. Without Ming or the clip, a cloned voice falls back to Kokoro `am_puck`.

## Other small voices looked at

Two solid small models can clone a voice on the processor: **Pocket TTS** (Kyutai, 100M; as fast as Kokoro here, its cloning weights are gated behind Kyutai's terms on Hugging Face) and **NeuTTS Air** (Neuphonic, about 0.5B, clones from a clip and its transcript, English only). Not integrated yet.
