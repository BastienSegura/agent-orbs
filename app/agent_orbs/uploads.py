"""Files sent from the phone: kept under their own name in the orb's attachments, for its next
prompt. A video (a screen recording, say) is also turned into what an agent can look at: still
frames, one or two a second, and the words said in it, read with the speech model.

FFmpeg reads the video: the one AGENT_ORBS_FFMPEG names, else the one on the PATH, else data folder/tools/ffmpeg.exe, else the one the
imageio-ffmpeg package brings. Without it, a video is kept as a plain file.
"""

from __future__ import annotations

import logging
import os
import re
import secrets
import shutil
import subprocess
import time
import wave
from pathlib import Path
from typing import Callable

import numpy as np

from . import paths

log = logging.getLogger("orbs.uploads")

MAX_UPLOAD = 200 * 1024 * 1024
VIDEO_EXT = {".mp4", ".mov", ".webm", ".mkv", ".3gp", ".avi", ".m4v"}
IMAGE_EXT = {".png", ".jpg", ".jpeg", ".webp", ".gif", ".heic", ".bmp"}
MAX_FRAMES = 60
RATE = 16000
_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)


def safe_name(name: str) -> str:
    """The file's own name, without folders or characters a path can't hold."""
    name = re.sub(r'[\\/:*?"<>|\x00-\x1f]', "_", Path(name or "").name).strip(" .")
    return name[:120] or "file"


def save(sid: str, read: Callable[[int], bytes], length: int, name: str) -> Path:
    """Writes the upload (read in pieces, length bytes) to the orb's attachments, under its
    own name with the time in front, so two files of the same name both stay."""
    folder = paths.ATTACHMENTS / sid
    folder.mkdir(parents=True, exist_ok=True)
    path = folder / f"{time.strftime('%Y%m%d-%H%M%S')}-{secrets.token_hex(2)}-{safe_name(name)}"
    left = length
    with open(path, "wb") as out:
        while left > 0:
            piece = read(min(left, 1 << 20))
            if not piece:
                break
            out.write(piece)
            left -= len(piece)
    if left > 0:
        path.unlink(missing_ok=True)
        raise IOError("the upload stopped short")
    return path


def orientation(path: Path) -> int:
    """A JPEG's EXIF Orientation (1-8: how to turn its pixels to stand upright), 0 if it has none. Phone
    cameras store a portrait photo's pixels sideways with this tag (6 for the usual hold), and whatever
    shrinks or previews it must turn it."""
    try:
        with open(path, "rb") as f:
            data = f.read(256 * 1024)
    except OSError:
        return 0
    if data[:2] != b"\xff\xd8":
        return 0
    i = 2
    while i + 4 <= len(data) and data[i] == 0xFF:
        marker, length = data[i + 1], int.from_bytes(data[i + 2:i + 4], "big")
        if marker == 0xE1 and data[i + 4:i + 10] == b"Exif\0\0":
            tiff = data[i + 10:i + 2 + length]
            order = "little" if tiff[:2] == b"II" else "big"
            ifd = int.from_bytes(tiff[4:8], order)
            count = int.from_bytes(tiff[ifd:ifd + 2], order)
            for k in range(count):
                entry = tiff[ifd + 2 + 12 * k:ifd + 14 + 12 * k]
                if len(entry) == 12 and int.from_bytes(entry[:2], order) == 0x0112:
                    value = int.from_bytes(entry[8:10], order)
                    return value if 1 <= value <= 8 else 0
            return 0
        if marker == 0xDA:  # the picture itself: no tag before it
            return 0
        i += 2 + length
    return 0


def sent_file(sid: str, name: str, at_ms: int) -> Path | None:
    """The file the phone sent this orb under that name, the one saved closest to at_ms (the phone's time
    of sending), within a day; None if none."""
    folder = paths.ATTACHMENTS / sid
    suffix = "-" + safe_name(name)
    best, gap = None, 86400.0
    try:
        candidates = [p for p in folder.iterdir() if p.name.endswith(suffix) and p.is_file()]
    except OSError:
        return None
    for path in candidates:
        off = abs(path.stat().st_mtime - at_ms / 1000)
        if off < gap:
            best, gap = path, off
    return best


def ffmpeg() -> str | None:
    named = os.environ.get("AGENT_ORBS_FFMPEG", "")
    if named and Path(named).exists():
        return named
    found = shutil.which("ffmpeg")
    if found:
        return found
    kept = paths.ROOT / "tools" / "ffmpeg.exe"
    if kept.exists():
        return str(kept)
    try:
        import imageio_ffmpeg

        return imageio_ffmpeg.get_ffmpeg_exe()
    except Exception:  # noqa: BLE001
        return None


def _duration(tool: str, video: Path) -> float:
    run = subprocess.run([tool, "-hide_banner", "-i", str(video)], capture_output=True, text=True,
                         timeout=60, creationflags=_NO_WINDOW)
    found = re.search(r"Duration: (\d+):(\d+):(\d+(?:\.\d+)?)", run.stderr)
    if not found:
        return 0.0
    h, m, s = found.groups()
    return int(h) * 3600 + int(m) * 60 + float(s)


def frames(video: Path) -> tuple[Path | None, float, int]:
    """Still frames of the video in a folder beside it (frame-001.jpg …), 720 pixels wide at
    most: one a second, fewer for a long one (MAX_FRAMES at most). The folder, the seconds
    between two frames, and how many."""
    tool = ffmpeg()
    if tool is None:
        return None, 0.0, 0
    seconds = _duration(tool, video)
    every = max(1.0, seconds / MAX_FRAMES) if seconds else 1.0
    folder = video.with_name(video.name + "-frames")
    folder.mkdir(exist_ok=True)
    cmd = [tool, "-hide_banner", "-loglevel", "error", "-y", "-i", str(video),
           "-vf", f"fps=1/{every:.3f},scale='min(720,iw)':-2", "-frames:v", str(MAX_FRAMES), "-q:v", "4",
           str(folder / "frame-%03d.jpg")]
    run = subprocess.run(cmd, capture_output=True, text=True, timeout=600, creationflags=_NO_WINDOW)
    count = len(list(folder.glob("frame-*.jpg")))
    if run.returncode != 0 or count == 0:
        log.warning("no frames from %s: %s", video.name, run.stderr.strip()[-300:])
        shutil.rmtree(folder, ignore_errors=True)
        return None, 0.0, 0
    return folder, every, count


def sound(video: Path) -> np.ndarray | None:
    """The video's sound, 16 kHz mono, for the speech model; None without sound."""
    tool = ffmpeg()
    if tool is None:
        return None
    out = video.with_name(video.name + ".wav")
    cmd = [tool, "-hide_banner", "-loglevel", "error", "-y", "-i", str(video), "-vn", "-ac", "1",
           "-ar", str(RATE), "-f", "wav", str(out)]
    run = subprocess.run(cmd, capture_output=True, text=True, timeout=600, creationflags=_NO_WINDOW)
    if run.returncode != 0 or not out.exists():
        return None
    try:
        with wave.open(str(out)) as w:
            pcm = w.readframes(w.getnframes())
        return np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768.0
    except (OSError, wave.Error, EOFError):
        return None
    finally:
        out.unlink(missing_ok=True)


def describe(path: Path, mime: str, read_speech: Callable[[np.ndarray], str] | None = None) -> dict:
    """The note for the orb's next prompt: what the file is, and for a video where its frames
    are and what is said in it."""
    ext = path.suffix.lower()
    image = mime.startswith("image/") or ext in IMAGE_EXT
    note: dict = {"kind": "file", "path": str(path), "image": image, "text": f"Attached file: {path}"}
    if not (mime.startswith("video/") or ext in VIDEO_EXT):
        return note
    started = time.monotonic()
    folder, every, count = frames(path)
    said = ""
    audio = sound(path)
    if audio is not None and read_speech is not None and len(audio) > RATE * 0.5:
        from .phone import silent  # the phone's own test for a recording with no voice in it

        said = "" if silent(audio) else read_speech(audio)
    line = f"Video: {path}"
    if folder is not None:
        line += (f"\n  its frames, one every {every:.0f} s ({count}): {folder} (open them to see it)")
    if said:
        line += f"\n  what is said in it: \"{said}\""
    elif folder is not None:
        line += "\n  nothing said in it"
    log.info("video %s: %d frames, %d words said, in %.1f s", path.name, count, len(said.split()),
             time.monotonic() - started)
    return {**note, "video": True, "line": line, "text": line}
