# Third-party notices

Agent orbs itself is MIT-licensed (see [LICENSE](LICENSE)). It does not ship any model: its setup downloads them from their authors' official pages, each under its own licence.

| Component | Used for | Source | Licence |
| --- | --- | --- | --- |
| Kokoro v1.0 (82M), ONNX build | spoken answers on the processor (the fallback and the light voice) | [hexgrad/Kokoro-82M](https://huggingface.co/hexgrad/Kokoro-82M), files from [thewh1teagle/kokoro-onnx](https://github.com/thewh1teagle/kokoro-onnx) | Apache 2.0 |
| kokoro-onnx | runs Kokoro | [PyPI](https://pypi.org/project/kokoro-onnx/) | MIT |
| Parakeet TDT 0.6B v3 (NVIDIA), int8 ONNX | local speech-to-text for dictation | [nvidia/parakeet-tdt-0.6b-v3](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3), ONNX by [istupakov/parakeet-tdt-0.6b-v3-onnx](https://huggingface.co/istupakov/parakeet-tdt-0.6b-v3-onnx) | CC-BY-4.0 |
| onnx-asr | runs Parakeet | [PyPI](https://pypi.org/project/onnx-asr/) | MIT |
| Ming 3.0 TTS 0.5B (optional) | the cloned "George" voice on an NVIDIA GPU | [inclusionAI/Ming-3.0-tts-0.5B](https://huggingface.co/inclusionAI/Ming-3.0-tts-0.5B), code [inclusionAI/Ming-3.0-tts](https://github.com/inclusionAI/Ming-3.0-tts) | MIT |
| `voice/george-ref.wav` | the reference clip George is cloned from | generated with Ming 3.0's built-in `UK_George` voice | output of an MIT model |
| Qt for Python (PySide6) | the orb windows | [PyPI](https://pypi.org/project/PySide6-Essentials/) | LGPL v3 |
| PyTorch (optional, with Ming) | runs Ming | [pytorch.org](https://pytorch.org) | BSD-3-Clause |
| NumPy, sounddevice, ONNX Runtime | arrays, audio, model runtime | PyPI | BSD-3-Clause, MIT, MIT |
| psutil, PyObjC (macOS) | agent processes, macOS windows | PyPI | BSD-3-Clause, MIT |

The chimes and the orb look are original to this project.
