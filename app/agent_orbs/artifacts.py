"""Artifacts: files an orb sends to the phone.

A session's orb_send tool (the Claude Code mod) copies the file into
artifacts/<id>.<ext> and then writes artifacts/<id>.json, last:
{id, sid, title, name, file, caption, size, at (epoch ms), source}.
The orb app lists them for the phone, serves them (byte ranges too, so audio
and video play while they come), makes small previews of images, and drops
them after KEEP_DAYS.
"""

from __future__ import annotations

import json
import logging
import mimetypes
import re
import time
from pathlib import Path

from . import paths

log = logging.getLogger("orbs.artifacts")

KEEP_DAYS = 30
THUMB_PX = 240
ID = re.compile(r"[A-Za-z0-9-]{1,64}")
TEXT_EXT = {
    ".txt", ".md", ".markdown", ".log", ".csv", ".tsv", ".json", ".yaml", ".yml", ".toml", ".ini", ".xml",
    ".py", ".js", ".ts", ".tsx", ".jsx", ".java", ".kt", ".lua", ".sh", ".ps1", ".bat", ".c", ".h", ".cpp",
    ".cs", ".go", ".rs", ".rb", ".php", ".sql", ".css", ".html", ".htm", ".srt", ".vtt",
}
EXTRA_TYPES = {".md": "text/markdown", ".markdown": "text/markdown", ".ts": "text/plain", ".tsx": "text/plain",
               ".lua": "text/plain", ".log": "text/plain", ".ps1": "text/plain", ".m4a": "audio/mp4",
               ".opus": "audio/ogg", ".webp": "image/webp", ".heic": "image/heic", ".mkv": "video/x-matroska"}


def mime_of(name: str) -> str:
    ext = Path(name).suffix.lower()
    return EXTRA_TYPES.get(ext) or mimetypes.guess_type(name)[0] or "application/octet-stream"


def kind_of(name: str) -> str:
    """image, audio, video, pdf, text, or file: what the phone shows it as."""
    ext = Path(name).suffix.lower()
    mime = mime_of(name)
    if ext == ".pdf":
        return "pdf"
    for kind in ("image", "audio", "video"):
        if mime.startswith(kind + "/"):
            return kind
    if ext in TEXT_EXT or mime.startswith("text/"):
        return "text"
    return "file"


class Artifacts:
    """The artifacts folder, read again whenever it changed."""

    def __init__(self, folder: Path | None = None) -> None:
        self.folder = folder or paths.ARTIFACTS
        self._stamp: tuple[int, int] | None = None
        self._items: list[dict] = []

    def _scan(self) -> list[dict]:
        try:
            stat = self.folder.stat()
            stamp = (stat.st_mtime_ns, len(list(self.folder.glob("*.json"))))
        except OSError:
            return []
        if stamp == self._stamp:
            return self._items
        items = []
        for meta_path in self.folder.glob("*.json"):
            try:
                meta = json.loads(meta_path.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                continue  # being written
            aid = str(meta.get("id", ""))
            stored = self.folder / str(meta.get("file", ""))
            if not ID.fullmatch(aid) or stored.parent != self.folder or not stored.is_file():
                continue
            name = str(meta.get("name") or stored.name)
            items.append({
                "id": aid,
                "sid": str(meta.get("sid", "")),
                "title": str(meta.get("title", "")),
                "name": name,
                "caption": str(meta.get("caption", "")),
                "size": stored.stat().st_size,
                "at": int(meta.get("at") or 0),
                "kind": kind_of(name),
                "mime": mime_of(name),
                "path": stored,
            })
        items.sort(key=lambda m: m["at"], reverse=True)
        self._stamp, self._items = stamp, items
        return items

    def all(self, sid: str = "") -> list[dict]:
        """Newest first; with a session id, only that orb's."""
        return [m for m in self._scan() if not sid or m["sid"] == sid]

    def get(self, aid: str) -> dict | None:
        if not ID.fullmatch(aid or ""):
            return None
        return next((m for m in self._scan() if m["id"] == aid), None)

    def latest(self) -> dict[str, dict]:
        """Each orb's newest artifact."""
        out: dict[str, dict] = {}
        for meta in self._scan():
            out.setdefault(meta["sid"], meta)
        return out

    @staticmethod
    def public(meta: dict) -> dict:
        """For the phone: everything but the path object, and where the laptop
        keeps the file ("kept"), so a copied name can lead an agent to it."""
        out = {key: value for key, value in meta.items() if key != "path"}
        out["kept"] = str(meta["path"])
        return out

    def thumb(self, aid: str) -> bytes | None:
        """A small JPEG of an image, made once."""
        meta = self.get(aid)
        if meta is None or meta["kind"] != "image":
            return None
        cached = self.folder / "thumbs" / f"{aid}.jpg"
        if cached.is_file():
            return cached.read_bytes()
        from PySide6.QtCore import QBuffer, QByteArray, QIODevice, Qt
        from PySide6.QtGui import QImageReader

        reader = QImageReader(str(meta["path"]))
        reader.setAutoTransform(True)  # a phone photo's pixels lie sideways: its EXIF tag turns them upright
        image = reader.read()
        if image.isNull():
            return None
        small = image.scaled(THUMB_PX, THUMB_PX, Qt.AspectRatioMode.KeepAspectRatioByExpanding,
                             Qt.TransformationMode.SmoothTransformation)
        data = QByteArray()
        buffer = QBuffer(data)
        buffer.open(QIODevice.OpenModeFlag.WriteOnly)
        small.save(buffer, "JPG", 82)
        buffer.close()
        jpeg = bytes(data.data())
        try:
            cached.parent.mkdir(parents=True, exist_ok=True)
            cached.write_bytes(jpeg)
        except OSError:
            pass
        return jpeg

    def clean(self) -> None:
        """Artifacts older than KEEP_DAYS go, with their previews."""
        cutoff = (time.time() - KEEP_DAYS * 86400) * 1000
        removed = 0
        for meta in list(self._scan()):
            if meta["at"] and meta["at"] < cutoff:
                for path in (meta["path"], self.folder / f"{meta['id']}.json", self.folder / "thumbs" / f"{meta['id']}.jpg"):
                    try:
                        path.unlink(missing_ok=True)
                    except OSError:
                        pass
                removed += 1
        if removed:
            self._stamp = None
            log.info("artifacts: %d older than %d days removed", removed, KEEP_DAYS)
