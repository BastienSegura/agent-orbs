"""Sets up Agent orbs on this computer: the speech models (every file's
SHA-256 checked), launch.json (how bridges start the app) and the orb
instructions the bridges hand to agents.

    uv run python -m agent_orbs.setup              (from the app folder)
    uv run python -m agent_orbs.setup --with-ming  also George (NVIDIA GPU)

Then connect an agent: python -m agent_orbs.connect --help
"""

from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

from . import paths
from .bridge.common import write_instructions

HF = "https://huggingface.co"
KOKORO = "https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0"
PARAKEET = f"{HF}/istupakov/parakeet-tdt-0.6b-v3-onnx/resolve/main"
MING_MODEL = f"{HF}/inclusionAI/Ming-3.0-tts-0.5B/resolve/main"
MING_CODE = "https://github.com/inclusionAI/Ming-3.0-tts.git"
MING_COMMIT = "c88c023ea6ccc08fd1e7a1d289cb6246c21deff1"

MODELS = {
    f"{KOKORO}/kokoro-v1.0.onnx": ("kokoro-v1.0.onnx", "7d5df8ecf7d4b1878015a32686053fd0eebe2bc377234608764cc0ef3636a6c5"),
    f"{KOKORO}/voices-v1.0.bin": ("voices-v1.0.bin", "bca610b8308e8d99f32e6fe4197e7ec01679264efed0cac9140fe9c29f1fbf7d"),
    f"{PARAKEET}/config.json": ("parakeet-tdt-0.6b-v3/config.json", "666903c76b9798caf2c210afd4f6cd60b08a8dbf9800ec8d7a3bc0d2148ac466"),
    f"{PARAKEET}/vocab.txt": ("parakeet-tdt-0.6b-v3/vocab.txt", "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"),
    f"{PARAKEET}/nemo128.onnx": ("parakeet-tdt-0.6b-v3/nemo128.onnx", "a9fde1486ebfcc08f328d75ad4610c67835fea58c73ba57e3209a6f6cf019e9f"),
    f"{PARAKEET}/decoder_joint-model.int8.onnx": ("parakeet-tdt-0.6b-v3/decoder_joint-model.int8.onnx", "eea7483ee3d1a30375daedc8ed83e3960c91b098812127a0d99d1c8977667a70"),
    f"{PARAKEET}/encoder-model.int8.onnx": ("parakeet-tdt-0.6b-v3/encoder-model.int8.onnx", "6139d2fa7e1b086097b277c7149725edbab89cc7c7ae64b23c741be4055aff09"),
}

MING_FILES = {
    "config.json": "2fb0767361b3cd3f41dc9392709fc23fe5b40a39f19d70a38d04acabe991822c",
    "configuration.json": "6720b8448f6ad5b4631689a60857bdeb238053a37f6cc6a5936eb50c2a3b9296",
    "added_tokens.json": "34394b1e16d7da2db16618bd43a0f970902ade0075480bcd812fe62d559ec319",
    "special_tokens_map.json": "2c2ec51b9da5db654ac20de8310350d0c9c1a65918ae0181b80dacd2919b4fc3",
    "tokenizer_config.json": "12d6162c815edef24f8606e65b60d43fe0d92b0a4e150a0db8fa01c523aaf36a",
    "tokenizer.json": "87d54ca3b44ea2f822ba39a0a45cb1b61644bd6606d9d3536dea75367bffb06d",
    "vocab.json": "ca10d7e9fb3ed18575dd1e277a2579c16d108e32f27439684afa0e10b1440910",
    "merges.txt": "8831e4f1a044471340f7c0a83d7bd71306a5b867e95fd870f74d0c5308a904d5",
    "campplus.onnx": "a6ac6a63997761ae2997373e2ee1c47040854b4b759ea41ec48e4e42df0f4d73",
    "model.safetensors": "45c4d78d8ad6b1d942e3da86ba035fece02de569f7b2ca7e9d121dfaf18d674c",
}

# Ming pins PyTorch 2.6 with CUDA 12.4, which predates recent NVIDIA cards:
# 2.7.1 with CUDA 12.8 instead, every other pin kept.
MING_TORCH = ["torch==2.7.1", "torchaudio==2.7.1", "--index-url", "https://download.pytorch.org/whl/cu128"]
MING_PACKAGES = [
    "transformers==4.46.3", "tokenizers", "accelerate==1.3.0", "huggingface_hub", "numpy", "soundfile==0.12.1",
    "tqdm", "loguru", "x_transformers==2.9.2", "diffusers==0.33.0", "onnxruntime", "inflect", "einops", "packaging",
]


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        for block in iter(lambda: fh.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def fetch(url: str, dest: Path, expected: str) -> None:
    """Downloads with resume and retries; keeps the file only if its hash matches."""
    if dest.exists() and sha256(dest) == expected:
        print(f"  ok    {dest.name}")
        return
    dest.parent.mkdir(parents=True, exist_ok=True)
    part = dest.with_name(dest.name + ".part")
    for attempt in range(1, 7):
        have = part.stat().st_size if part.exists() else 0
        request = urllib.request.Request(url, headers={"User-Agent": "agent-orbs-setup", **({"Range": f"bytes={have}-"} if have else {})})
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                if have and response.status != 206:  # no resume: start over
                    have = 0
                total = have + int(response.headers.get("Content-Length") or 0)
                with open(part, "ab" if have else "wb") as fh:
                    last = time.monotonic()
                    while block := response.read(1 << 20):
                        fh.write(block)
                        have += len(block)
                        if time.monotonic() - last > 2 and total:
                            print(f"  ...   {dest.name} {have / total:.0%}", flush=True)
                            last = time.monotonic()
            break
        except (urllib.error.URLError, TimeoutError, ConnectionError) as exc:
            if isinstance(exc, urllib.error.HTTPError) and exc.code == 416:  # already complete
                break
            print(f"  retry {dest.name} ({attempt}): {exc}")
            time.sleep(2 * attempt)
    else:
        raise SystemExit(f"Could not download {dest.name}; run setup again to resume.")
    if sha256(part) != expected:
        part.unlink(missing_ok=True)
        raise SystemExit(f"Checksum mismatch for {dest.name}; run setup again.")
    part.replace(dest)
    print(f"  got   {dest.name}")


def launch_file() -> dict:
    """The commands bridges run: the app, the launcher, the hook bridge and the MCP server."""
    python = Path(sys.executable)
    windowed = python
    if sys.platform == "win32" and python.name.lower() == "python.exe":
        windowed = python.with_name("pythonw.exe")
    data = {
        "app": [str(windowed), "-m", "agent_orbs"],
        "launch": [str(windowed), "-m", "agent_orbs.launch"],
        "hook": [str(python), "-m", "agent_orbs.bridge.hook"],
        "mcp": [str(python), "-m", "agent_orbs.bridge.mcp"],
        "cwd": str(paths.REPO / "app"),
        "repo": str(paths.REPO),
    }
    paths.LAUNCH.write_text(json.dumps(data, indent=1), encoding="utf-8")
    return data


def run(command: list[str], **kwargs) -> None:
    if subprocess.run(command, **kwargs).returncode != 0:
        raise SystemExit(f"Failed: {' '.join(command[:3])} ...")


def install_ming() -> None:
    if sys.platform == "darwin":
        raise SystemExit("George (Ming) needs an NVIDIA GPU with CUDA; it isn't available on macOS.")
    for tool in ("git", "uv"):
        if not shutil.which(tool):
            raise SystemExit(f"{tool} is needed to install Ming.")
    code = paths.MING_REPO
    if not code.exists():
        run(["git", "clone", "-q", MING_CODE, str(code)])
    run(["git", "-C", str(code), "checkout", "-q", MING_COMMIT])
    if not paths.MING_PYTHON.exists():
        run(["uv", "venv", "-q", "--python", "3.12", str(paths.MING / ".venv")])
    run(["uv", "pip", "install", "-q", "--python", str(paths.MING_PYTHON), *MING_TORCH])
    run(["uv", "pip", "install", "-q", "--python", str(paths.MING_PYTHON), *MING_PACKAGES])
    for name, expected in MING_FILES.items():
        fetch(f"{MING_MODEL}/{name}", paths.MING_MODEL / name, expected)
    for suffix in ("wav", "txt"):
        shutil.copyfile(paths.REPO / "voice" / f"george-ref.{suffix}", paths.VOICES / f"george-ref.{suffix}")
    print("  ok    George's reference clip")


def main() -> int:
    parser = argparse.ArgumentParser(description="Set up Agent orbs on this computer.")
    parser.add_argument("--with-ming", action="store_true", help="also install George (Ming 3.0 TTS, NVIDIA GPU, about 6 GB)")
    args = parser.parse_args()

    print(f"Agent orbs setup\n  data folder: {paths.ROOT}")
    paths.ensure()
    print("1. Speech models")
    for url, (name, expected) in MODELS.items():
        fetch(url, paths.MODELS / name, expected)
    print("2. Launcher and instructions")
    launch_file()
    write_instructions()
    print("  ok    launch.json, instructions.json")
    if args.with_ming:
        print("3. Ming 3.0 TTS for George (NVIDIA GPU)")
        install_ming()

    print(f"\nDone. Now connect your agent (one or more), from {paths.REPO / 'app'}:\n")
    for agent in ("claude-code", "codex", "opencode"):
        print(f"  uv run python -m agent_orbs.connect {agent}")
    print("\nThen restart the agent and type $orb in a session.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
