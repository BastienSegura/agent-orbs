"""Talk to the orbs from a phone: a small web app the orb app serves.

The laptop stays open; the phone shows every orb, plays its spoken answer,
records what you say (the laptop transcribes it with Parakeet) or takes typed
text and photos, and hands them to the right session, or keeps them as notes
while it works, exactly as the orb itself would.

- It listens on 127.0.0.1 only (config "phone": {"enabled", "port"}). A
  private network carries it to the phone: with Tailscale, `tailscale serve`
  gives it an https address that only your own devices can open.
- Who may call: through `tailscale serve`, Tailscale itself says who is
  asking (its identity headers, which it never lets a client set): the
  computer's own Tailscale user needs nothing more, so a phone signed in to
  the same account just works. Any other way in needs a token, which a phone
  gets by pairing: "Pair a phone…" in an orb's menu shows a six-digit code,
  valid five minutes. Tokens are kept hashed in phone.json.
- Every API call also carries an `X-Orbs` header and, when the browser says
  where it comes from, must come from the page itself: another site open on
  the phone or the computer can't make the browser send one.
- Requests are answered by worker threads, but everything that touches the
  orbs runs on the Qt thread: a request queues a job and waits for it.
"""

from __future__ import annotations

import hashlib
import hmac
import io
import json
import logging
import queue
import re
import secrets
import shutil
import subprocess
import threading
import time
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import TYPE_CHECKING, Any, Callable
from urllib.parse import unquote

import numpy as np

from . import paths, uploads
from .stt import RATE as STT_RATE
from .stt import find_pause, keep_recording, normalize, voiced as voiced_frames

if TYPE_CHECKING:
    from .app import Manager

log = logging.getLogger("orbs.phone")

WEB = Path(__file__).with_name("phone_web")
TOKENS = paths.ROOT / "phone.json"
APK = paths.ROOT / "orbs.apk"  # the Android app, when one was built (android/)
APK_VERSION = paths.ROOT / "orbs-version.json"  # {"version": 3, "name": "0.3"}, beside it (android/publish.py)
WAIT_S = 25.0  # a waiting request for the orb list answers at the latest after this
CODE_S = 300  # a pairing code lasts five minutes
CODE_TRIES = 5
MAX_BODY = 24 * 1024 * 1024  # about 12 minutes of speech, or a large photo
JOB_TIMEOUT_S = 15.0
ONE_PASS_S = 85.0  # longer recordings are read in pieces cut at pauses


def _hash(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


class Pairing:
    """Six-digit codes for the laptop's screen, long tokens for the phone."""

    def __init__(self, path: Path = TOKENS) -> None:
        self.path = path
        self.code: str | None = None
        self.code_until = 0.0
        self.tries = 0
        self._lock = threading.Lock()
        self._hashes: list[str] = []
        self._mtime = -1.0

    def new_code(self) -> str:
        with self._lock:
            self.code = f"{secrets.randbelow(1_000_000):06d}"
            self.code_until = time.time() + CODE_S
            self.tries = 0
            return self.code

    def redeem(self, code: str) -> str | None:
        """The code shown on the laptop, once: a token for this phone."""
        with self._lock:
            if self.code is None or time.time() > self.code_until:
                return None
            self.tries += 1
            if not hmac.compare_digest(code.strip(), self.code):
                if self.tries >= CODE_TRIES:
                    self.code = None  # too many guesses: show a new code
                return None
            self.code = None
        return self.add_token()

    def add_token(self) -> str:
        token = secrets.token_urlsafe(32)
        with self._lock:
            hashes = self._load()
            hashes.append(_hash(token))
            self.path.write_text(json.dumps({"tokens": hashes}), encoding="utf-8")
            self._mtime = -1.0
        return token

    def check(self, token: str) -> bool:
        if not token:
            return False
        digest = _hash(token)
        with self._lock:
            return any(hmac.compare_digest(digest, known) for known in self._load())

    def _load(self) -> list[str]:
        try:
            mtime = self.path.stat().st_mtime
        except OSError:
            self._hashes, self._mtime = [], -1.0
            return self._hashes
        if mtime != self._mtime:
            try:
                data = json.loads(self.path.read_text(encoding="utf-8"))
                self._hashes = [str(h) for h in data.get("tokens", [])]
            except (OSError, ValueError):
                self._hashes = []
            self._mtime = mtime
        return list(self._hashes)


def wav_bytes(samples: np.ndarray, rate: int) -> bytes:
    pcm = (np.clip(samples, -1.0, 1.0) * 32767).astype("<i2")
    out = io.BytesIO()
    with wave.open(out, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(pcm.tobytes())
    return out.getvalue()


def silent(audio: np.ndarray) -> bool:
    """No voice in it at all: the speech model would sometimes hear a "Yeah."
    in such a recording, and send it."""
    if len(audio) == 0:
        return True
    rms = float(np.sqrt(np.mean(audio.astype(np.float64) ** 2)))
    return rms < 0.003 and float(np.max(np.abs(audio))) < 0.05




def voice_profile(audio: np.ndarray) -> str:
    """Where the voice is in a recording, in words for the log: a message cut
    short shows whether the voice went on (the reading lost it) or stopped (the
    recording ended, or the microphone went quiet)."""
    voiced = voiced_frames(audio)  # each 50 ms
    if len(voiced) == 0:
        return "empty"
    if not voiced.any():
        return "no voice"
    where = np.flatnonzero(voiced)
    first, last = where[0] / 20, (where[-1] + 1) / 20
    gaps = np.diff(where)
    pause = float(gaps.max() - 1) / 20 if len(gaps) else 0.0
    return (f"voice {first:.1f}-{last:.1f} s ({voiced.sum() / 20:.1f} s voiced), longest pause {pause:.1f} s, "
            f"silent tail {len(audio) / STT_RATE - last:.1f} s")


def transcribe_long(read: Callable[[np.ndarray], str], audio: np.ndarray) -> str:
    """One pass when it fits, else pieces of at most a minute cut at pauses."""
    if len(audio) <= ONE_PASS_S * STT_RATE:
        return normalize(read(audio))
    texts, start, piece = [], 0, int(60 * STT_RATE)
    while start < len(audio):
        window = audio[start : start + piece]
        cut = len(window)
        if start + piece < len(audio):
            cut = find_pause(window, not_before=int(30 * STT_RATE)) or len(window)
        texts.append(read(window[:cut]))
        start += cut
    return normalize(" ".join(t for t in texts if t))


def app_version() -> dict | None:
    """The Android app on offer: its version number and name, for the app's
    own "a new version is ready" banner."""
    if not APK.exists():
        return None
    try:
        data = json.loads(APK_VERSION.read_text(encoding="utf-8"))
        return {"version": int(data["version"]), "name": str(data.get("name", ""))}
    except (OSError, ValueError, KeyError, TypeError):
        return {"version": 0, "name": ""}


def tailscale_cli() -> str:
    return shutil.which("tailscale") or r"C:\Program Files\Tailscale\tailscale.exe"


def tailscale_login() -> str:
    """This computer's Tailscale user (its login), or "" without Tailscale."""
    try:
        out = subprocess.run([tailscale_cli(), "status", "--json"], capture_output=True, text=True, timeout=6,
                             creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        data = json.loads(out.stdout)
        user = str(data.get("Self", {}).get("UserID", ""))
        return str((data.get("User") or {}).get(user, {}).get("LoginName", ""))
    except (OSError, ValueError, subprocess.SubprocessError, AttributeError):
        return ""


class PhoneServer:
    def __init__(self, manager: "Manager", port: int) -> None:
        self.manager = manager
        self.port = port
        self.pairing = Pairing()
        self.jobs: queue.Queue = queue.Queue()
        self.icons: dict[str, bytes] = {}
        self.owners: set[str] = set(manager.config.data.get("phone", {}).get("users", []))
        self._httpd: ThreadingHTTPServer | None = None
        self._stopping = threading.Event()

    # life ----------------------------------------------------------------------
    def start(self) -> bool:
        try:
            self._httpd = ThreadingHTTPServer(("127.0.0.1", self.port), _handler(self))
        except OSError as err:
            log.warning("phone server not started on port %d: %s", self.port, err)
            return False
        self._httpd.daemon_threads = True
        self._httpd.block_on_close = False  # a phone's long-poll never holds up quitting
        self.port = self._httpd.server_address[1]
        threading.Thread(target=self._httpd.serve_forever, name="phone", daemon=True).start()
        threading.Thread(target=self._find_owner, name="phone-owner", daemon=True).start()
        log.info("phone server on 127.0.0.1:%d", self.port)
        return True

    def _find_owner(self) -> None:
        """The Tailscale user this computer belongs to: their devices need no pairing.

        Asked again until Tailscale answers: at Windows login the orbs start
        before Tailscale is up, and asking only once left the phone shut out
        ("pair this phone first") until the next restart (20/12/2026)."""
        tries = 0
        while not self._stopping.is_set():
            login = tailscale_login()
            if login:
                self.owners.add(login)
                log.info("phone: devices of %s need no pairing%s", login,
                         f" (Tailscale answered after {tries} retries)" if tries else "")
                return
            if tries == 0:
                log.info("phone: Tailscale not answering yet; asking again")
            tries += 1
            self._stopping.wait(5 if tries < 24 else 60)  # every 5 s for two minutes, then every minute

    def stop(self) -> None:
        self._stopping.set()
        if self._httpd is not None:
            self._httpd.shutdown()
            self._httpd.server_close()
            self._httpd = None

    # the Qt thread runs what touches the orbs -----------------------------------
    def call(self, fn: Callable, *args: Any, timeout: float = JOB_TIMEOUT_S) -> Any:
        done = threading.Event()
        box: dict = {}
        self.jobs.put((fn, args, done, box))
        if not done.wait(timeout):
            box["abandoned"] = True  # told "busy": it must not happen behind the phone's back
            if not done.is_set():
                raise TimeoutError("the orb app is busy")
        if "error" in box:
            raise box["error"]
        return box.get("value")

    def run_jobs(self) -> None:
        """From the Qt thread's tick."""
        while True:
            try:
                fn, args, done, box = self.jobs.get_nowait()
            except queue.Empty:
                return
            if box.get("abandoned"):
                done.set()
                continue
            try:
                box["value"] = fn(*args)
            except Exception as err:  # noqa: BLE001  (handed back to the request)
                log.exception("phone job")
                box["error"] = err
            done.set()


def _handler(server: PhoneServer) -> type[BaseHTTPRequestHandler]:
    manager = server.manager

    class Handler(BaseHTTPRequestHandler):
        server_version = "AgentOrbs"
        sys_version = ""

        def log_message(self, fmt: str, *args) -> None:  # quiet: one line per error only
            pass

        # replies -----------------------------------------------------------
        def _send(self, status: int, body: bytes, kind: str, extra: dict | None = None) -> None:
            self.send_response(status)
            self.send_header("Content-Type", kind)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            for key, value in (extra or {}).items():
                self.send_header(key, value)
            self.end_headers()
            self.wfile.write(body)

        def _send_file(self, path: Path, kind: str, name: str) -> None:
            """A file, whole or the byte range asked for (audio and video seek
            this way while they play), read in pieces, never all at once."""
            size = path.stat().st_size
            start, end, status = 0, size - 1, 200
            asked = re.fullmatch(r"bytes=(\d*)-(\d*)", (self.headers.get("Range") or "").strip())
            if asked and size and (asked.group(1) or asked.group(2)):
                first, last = asked.groups()
                if first:
                    start, end = int(first), min(int(last), size - 1) if last else size - 1
                else:
                    start = max(0, size - int(last))
                if start > end or start >= size:
                    self.send_response(416)
                    self.send_header("Content-Range", f"bytes */{size}")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                status = 206
            plain = re.sub(r'[^A-Za-z0-9 ._()-]', "_", name) or "file"
            self.send_response(status)
            self.send_header("Content-Type", kind)
            self.send_header("Content-Length", str(end - start + 1))
            self.send_header("Accept-Ranges", "bytes")
            if status == 206:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            self.send_header("Content-Disposition", f'inline; filename="{plain}"')
            self.send_header("Cache-Control", "private, max-age=3600")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            try:
                with open(path, "rb") as fh:
                    fh.seek(start)
                    left = end - start + 1
                    while left > 0:
                        chunk = fh.read(min(256 * 1024, left))
                        if not chunk:
                            break
                        self.wfile.write(chunk)
                        left -= len(chunk)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                pass  # a player that moved on

        def _json(self, status: int, value: Any) -> None:
            self._send(status, json.dumps(value).encode(), "application/json")

        def _orbs(self, query: str) -> dict:
            """The orb list; with ?wait=<sig>, only once it differs from that
            one (or after 25 s): how the Android app learns of a new answer."""
            params = dict(part.split("=", 1) for part in query.split("&") if "=" in part)
            waited = unquote(params.get("wait", ""))
            until = time.monotonic() + min(WAIT_S, float(params.get("timeout", WAIT_S) or WAIT_S))
            while True:
                orbs = server.call(manager.phone_orbs)
                asleep = server.call(manager.asleep)  # closed threads, to wake
                sig = hashlib.sha1(json.dumps([orbs, asleep], sort_keys=True).encode()).hexdigest()[:16]
                if not waited or sig != waited or time.monotonic() >= until:
                    return {"orbs": orbs, "asleep": asleep, "sig": sig, "apk": APK.exists(), "app": app_version(),
                            "now": int(time.time() * 1000)}  # the phone sets what it sent on the laptop's clock
                time.sleep(1.0)

        # checks ------------------------------------------------------------
        def _host_ok(self) -> bool:
            """Only the names this server is meant to be reached by: no other
            site can point its own name at it (DNS rebinding)."""
            host = self._host()
            allowed = manager.config.data.get("phone", {}).get("hosts", [])
            return host in ("localhost", "127.0.0.1", "::1") or host.endswith(".ts.net") or host in allowed

        def _host(self) -> str:
            return (self.headers.get("Host") or "").rsplit(":", 1)[0].strip("[]").lower()

        def _from_page(self) -> bool:
            """Sent by the orb page itself, not by another site in the same
            browser: the custom header needs the page's own origin."""
            if self.headers.get("X-Orbs") != "1":
                return False
            if self.headers.get("Sec-Fetch-Site", "same-origin") not in ("same-origin", "none"):
                return False
            origin = self.headers.get("Origin")
            if origin:
                origin_host = origin.split("://", 1)[-1].split("/", 1)[0].rsplit(":", 1)[0].strip("[]").lower()
                return origin_host == self._host()
            return True

        def _via_tailscale(self) -> bool:
            """Through tailscale serve, from a device of the computer's own user."""
            login = (self.headers.get("Tailscale-User-Login") or "").strip()
            return self._host().endswith(".ts.net") and bool(login) and login in server.owners

        def _from_this_computer(self) -> bool:
            """A program on this computer, such as an agent changing an orb for me by voice: straight to
            127.0.0.1, not through tailscale serve (which always adds X-Forwarded-For and Tailscale-Headers-Info,
            even under a forged Host), with the orb page's own header (no other site can send it)."""
            if self.client_address[0] not in ("127.0.0.1", "::1") or self._host() not in ("localhost", "127.0.0.1", "::1"):
                return False
            if any(self.headers.get(h) for h in ("X-Forwarded-For", "X-Forwarded-Host", "Forwarded", "Tailscale-Headers-Info")):
                return False
            return self._from_page()

        def _authorized(self) -> bool:
            if self._via_tailscale() or self._from_this_computer():
                return True
            auth = self.headers.get("Authorization") or ""
            token = auth[7:].strip() if auth.lower().startswith("bearer ") else ""
            return server.pairing.check(token)

        def _body(self, most: int = MAX_BODY) -> bytes:
            try:
                length = int(self.headers.get("Content-Length") or 0)
            except ValueError:
                raise ValueError("bad length") from None
            if length < 0 or length > most:
                raise ValueError("too large")
            return self.rfile.read(length) if length else b""

        def _upload(self, sid: str) -> None:
            """A file from the phone (?name=, its type in Content-Type), for the orb's next
            prompt; a video also gets its frames and the words said in it."""
            length = int(self.headers.get("Content-Length") or 0)
            if length <= 0:
                return self._json(400, {"error": "empty"})
            if length > uploads.MAX_UPLOAD:
                return self._json(413, {"error": "too large"})
            query = dict(p.split("=", 1) for p in (self.path.split("?", 1)[1] if "?" in self.path else "").split("&") if "=" in p)
            name = unquote(query.get("name", "")) or "file"
            mime = (self.headers.get("Content-Type") or "").split(";")[0].strip().lower()
            try:
                if not server.call(manager.can_attach, sid):
                    return self._json(409, {"result": "refused"})
                path = uploads.save(sid, self.rfile.read, length, name)
                note = uploads.describe(path, mime, lambda a: transcribe_long(manager.transcriber.text, a))
                ok = server.call(manager.phone_attach_note, sid, note)
            except TimeoutError:
                return self._json(503, {"error": "the orb app is busy"})
            except Exception:  # noqa: BLE001
                log.exception("phone file for %s", sid)
                return self._json(500, {"error": "failed"})
            return self._json(200 if ok else 409, {"result": "attached" if ok else "refused",
                                                   "noteId": server.call(manager.last_note_id, sid) if ok else ""})

        # routes ------------------------------------------------------------
        def do_GET(self) -> None:  # noqa: N802
            if not self._host_ok():
                return self._json(403, {"error": "host"})
            path = self.path.split("?", 1)[0].split("#", 1)[0]
            static = {
                "/": ("index.html", "text/html; charset=utf-8"),
                "/index.html": ("index.html", "text/html; charset=utf-8"),
                "/sw.js": ("sw.js", "text/javascript; charset=utf-8"),
                "/manifest.webmanifest": ("manifest.webmanifest", "application/manifest+json"),
            }
            if path in static:
                name, kind = static[path]
                return self._send(200, (WEB / name).read_bytes(), kind)
            if path == "/orbs.apk":  # the Android app: only inside the private network
                if not APK.exists():
                    return self._json(404, {"error": "no app built"})
                return self._send(200, APK.read_bytes(), "application/vnd.android.package-archive",
                                  {"Content-Disposition": 'attachment; filename="orbs.apk"'})
            if path in ("/icon-192.png", "/icon-512.png"):
                icon = server.icons.get(path)
                if icon is None:
                    size = 192 if "192" in path else 512
                    icon = server.icons[path] = server.call(manager.phone_icon, size)
                return self._send(200, icon, "image/png")
            if not path.startswith("/api/") or self._odd_id():
                return self._json(404, {"error": "not found"})
            if not self._from_page():
                return self._json(403, {"error": "not from the orb page"})
            if not self._authorized():
                return self._json(401, {"error": "pair this phone first"})
            if path == "/api/orbs":
                return self._json(200, self._orbs(self.path.split("?", 1)[1] if "?" in self.path else ""))
            if path == "/api/palettes":
                return self._json(200, {"palettes": server.call(manager.phone_palettes)})
            if path == "/api/folders":  # where a new orb may start: the orbs' folders, the latest first
                return self._json(200, {"folders": server.call(manager.phone_folders)})
            if path == "/api/artifacts":  # what the orbs sent, newest first (?orb=<id>: one orb's)
                query = dict(p.split("=", 1) for p in (self.path.split("?", 1)[1] if "?" in self.path else "").split("&") if "=" in p)
                return self._json(200, {"artifacts": server.call(manager.phone_artifacts, unquote(query.get("orb", "")))})
            match = re.fullmatch(r"/api/artifacts/([^/]+)/(file|thumb)", path)
            if match:
                meta = manager.artifacts.get(unquote(match.group(1)))
                if meta is None:
                    return self._json(404, {"error": "no such artifact"})
                if match.group(2) == "file":
                    return self._send_file(meta["path"], meta["mime"], meta["name"])
                thumb = manager.artifacts.thumb(meta["id"])
                if thumb is None:
                    return self._json(404, {"error": "no preview"})
                return self._send(200, thumb, "image/jpeg")
            match = re.fullmatch(r"/api/orbs/([^/]+)/history", path)
            if match:  # ?limit=N: the latest N only, with how many there are and when the one before was
                items = server.call(manager.phone_history, unquote(match.group(1)))
                query = dict(p.split("=", 1) for p in (self.path.split("?", 1)[1] if "?" in self.path else "").split("&") if "=" in p)
                limit = int(query["limit"]) if query.get("limit", "").isdigit() else 0
                shown = items[-limit:] if 0 < limit < len(items) else items
                before = items[-limit - 1].get("at", 0) if 0 < limit < len(items) else 0
                return self._json(200, {"items": shown, "total": len(items), "before": before})
            match = re.fullmatch(r"/api/orbs/([^/]+)/turn", path)
            if match:  # ?name=&at=: how a photo the phone sent stands upright (EXIF), for its previews made
                # before 0.83, which lost the tag; 0 when no such file is kept
                query = dict(p.split("=", 1) for p in (self.path.split("?", 1)[1] if "?" in self.path else "").split("&") if "=" in p)
                at = int(query["at"]) if query.get("at", "").isdigit() else 0
                found = uploads.sent_file(unquote(match.group(1)), unquote(query.get("name", "")), at)
                return self._json(200, {"orientation": uploads.orientation(found) if found else 0})
            match = re.fullmatch(r"/api/orbs/([^/]+)/settings", path)
            if match:  # what an agent changes for me by voice: see POST below
                return self._json(200, server.call(manager.orb_settings, unquote(match.group(1))))
            match = re.fullmatch(r"/api/orbs/([^/]+)/said/([^/]+)/audio", path)
            if match:  # a message I dictated on the laptop: its recording, the phone's voice message
                wav = server.call(manager.said_audio, unquote(match.group(1)), unquote(match.group(2)))
                return self._send(200, wav, "audio/wav") if wav else self._json(404, {"state": "gone"})
            match = re.fullmatch(r"/api/orbs/([^/]+)/(?:history/([^/]+)/)?audio", path)
            if match:
                ahead = "prefetch=1" in (self.path.split("?", 1)[1] if "?" in self.path else "")
                state, wav = server.call(manager.phone_audio, unquote(match.group(1)), unquote(match.group(2) or ""),
                                         not ahead)
                if state == "ready":
                    return self._send(200, wav, "audio/wav")
                return self._json(202 if state == "pending" else 404, {"state": state})
            return self._json(404, {"error": "not found"})

        def _odd_id(self) -> bool:
            """An orb id in the path that isn't one (a "/" or ".." once decoded)."""
            match = re.fullmatch(r"/api/(?:orbs|artifacts)/([^/]+)(?:/.*)?", self.path.split("?", 1)[0])
            return bool(match) and match.group(1) != "new" and not re.fullmatch(r"[A-Za-z0-9_.-]{1,100}", unquote(match.group(1))) \
                or bool(match) and ".." in unquote(match.group(1))

        def do_POST(self) -> None:  # noqa: N802
            if not self._host_ok():
                return self._json(403, {"error": "host"})
            path = self.path.split("?", 1)[0]
            if self._odd_id():
                return self._json(404, {"error": "not found"})
            if not self._from_page():
                return self._json(403, {"error": "not from the orb page"})
            sent = re.fullmatch(r"/api/orbs/([^/]+)/file", path)
            if sent:  # any file, up to 200 MB: written as it comes, not held in memory
                if not self._authorized():
                    return self._json(401, {"error": "pair this phone first"})
                return self._upload(unquote(sent.group(1)))
            if path != "/api/pair" and not self._authorized():
                try:  # a small body is read and dropped, so the refusal arrives cleanly; a big one never is
                    length = int(self.headers.get("Content-Length") or 0)
                    if 0 < length <= 65536:
                        self.rfile.read(length)
                except (ValueError, OSError):
                    pass
                return self._json(401, {"error": "pair this phone first"})
            try:
                body = self._body(1024 if path == "/api/pair" else MAX_BODY)
            except ValueError:
                return self._json(413, {"error": "too large"})
            if path == "/api/pair":
                try:
                    code = str(json.loads(body or b"{}").get("code", ""))
                except ValueError:
                    code = ""
                token = server.pairing.redeem(code)
                if token is None:
                    return self._json(403, {"error": "wrong or expired code"})
                log.info("a phone was paired")
                return self._json(200, {"token": token})
            if not self._authorized():
                return self._json(401, {"error": "pair this phone first"})
            if path == "/api/crash":  # the Android app's last crash, sent at its next start
                report = body.decode("utf-8", "replace")[:20000]
                with open(paths.LOGS / "phone-crashes.log", "a", encoding="utf-8") as fh:
                    fh.write(f"--- {time.strftime('%Y-%m-%d %H:%M:%S')}\n{report}\n")
                log.warning("phone: the Android app crashed; report in phone-crashes.log")
                return self._json(200, {"result": "kept"})
            if path == "/api/phone-log":  # the Android app's starts and why it last stopped, to find out later
                lines = body.decode("utf-8", "replace")[:20000].strip()
                with open(paths.LOGS / "phone.log", "a", encoding="utf-8") as fh:
                    fh.write(f"--- {time.strftime('%Y-%m-%d %H:%M:%S')}\n{lines}\n")
                return self._json(200, {"result": "kept"})
            match = re.fullmatch(r"/api/orbs/([^/]+)/(rename|colour|look|clear-notes)", path)
            if match:  # the orb's profile on the phone
                sid, what = unquote(match.group(1)), match.group(2)
                data = json.loads(body or b"{}") if body else {}
                if what == "rename":
                    result = server.call(manager.phone_rename, sid, str(data.get("name", "")))
                elif what == "colour":
                    result = server.call(manager.phone_colour, sid, str(data.get("colour", "")))
                elif what == "look":
                    result = server.call(manager.phone_look, sid, str(data.get("look", "")))
                else:
                    result = server.call(manager.phone_clear_notes, sid)
                return self._json(200, {"result": result})
            if path == "/api/orbs/new":  # a new session with its own orb: started by an awake orb's bridge
                data = json.loads(body or b"{}") if body else {}
                asked = server.call(manager.phone_new_orb, str(data.get("folder", "")), str(data.get("name", "")),
                                    str(data.get("text", "")))
                if asked.get("result") != "asked":
                    return self._json(200, asked)
                # the bridge looks every second; a sleeping one first wakes (about ten seconds)
                until = time.monotonic() + (90 if asked.get("waking") else 45)
                while time.monotonic() < until:
                    done = manager.new_orb_outcome(asked["host"], asked["id"])
                    if done is not None:
                        log.info("phone: new orb %s", "started" if done.get("ok") else f"not started: {done.get('error')}")
                        return self._json(200, {"result": "started" if done.get("ok") else "failed",
                                                "error": str(done.get("error") or "")[:300]})
                    time.sleep(0.5)
                return self._json(200, {"result": "pending"})  # asked; the bridge hasn't answered yet
            match = re.fullmatch(r"/api/orbs/([^/]+)/queued/([^/]+)/remove", path)
            if match:  # one card of the queue removed on the phone
                return self._json(200, {"result": server.call(manager.phone_remove_note, unquote(match.group(1)),
                                                               unquote(match.group(2)))})
            if path == "/api/wake-all":  # every sleeping orb, one after the other
                return self._json(200, {"result": "waking", "count": server.call(manager.phone_wake_all)})
            match = re.fullmatch(r"/api/orbs/([^/]+)/(wake|forget)", path)
            if match:  # a sleeping orb: reopen its thread in the Claude app, or remove it
                act = manager.phone_wake if match.group(2) == "wake" else manager.phone_forget
                return self._json(200, {"result": server.call(act, unquote(match.group(1)))})
            match = re.fullmatch(r"/api/orbs/([^/]+)/settings", path)
            if match:  # an agent changing the orb for me, without its menu (I work by voice)
                try:
                    changes = json.loads(body or b"{}")
                except ValueError:
                    return self._json(400, {"error": "json"})
                if not isinstance(changes, dict):
                    return self._json(400, {"error": "json"})
                result = server.call(manager.phone_settings, unquote(match.group(1)), changes)
                return self._json(404 if result.get("result") == "gone" else 200, result)
            match = re.fullmatch(r"/api/orbs/([^/]+)/hold", path)
            if match:  # I'm talking to it: its answer waits for me before playing by itself (see Manager.hold)
                try:
                    seconds = float(json.loads(body or b"{}").get("seconds", 0))
                except (ValueError, TypeError, AttributeError):
                    return self._json(400, {"error": "seconds"})
                return self._json(200, server.call(manager.phone_hold, unquote(match.group(1)), seconds))
            match = re.fullmatch(r"/api/orbs/([^/]+)/(heard|read)", path)
            if match:
                voice = str(json.loads(body or b"{}").get("voice", ""))
                mark = manager.phone_heard if match.group(2) == "heard" else manager.phone_read
                return self._json(200, {"result": server.call(mark, unquote(match.group(1)), voice)})
            match = re.fullmatch(r"/api/orbs/([^/]+)/(say|text|photo)", path)
            if not match:
                return self._json(404, {"error": "not found"})
            sid, what = unquote(match.group(1)), match.group(2)
            try:
                if what == "say":  # 16 kHz mono, 16-bit: the phone resamples
                    audio = np.frombuffer(body[: len(body) // 2 * 2], dtype="<i2").astype(np.float32) / 32768.0
                    query = dict(p.split("=", 1) for p in (self.path.split("?", 1)[1] if "?" in self.path else "").split("&") if "=" in p)
                    ended = re.sub(r"[^a-z-]", "", unquote(query.get("end", "")).lower())[:20] or "?"
                    started = time.monotonic()
                    text = "" if silent(audio) else transcribe_long(manager.transcriber.text, audio)
                    log.info("phone speech for %s: %.1f s read in %.1f s; ended by %s; %s; %d words", sid,
                             len(audio) / STT_RATE, time.monotonic() - started, ended, voice_profile(audio),
                             len(text.split()))
                    keep_recording(audio, sid[:8])
                    keep = query.get("note") == "1"  # queued: kept for the next prompt, not sent
                    result = server.call(manager.phone_deliver, sid, text, len(audio) / STT_RATE, keep)
                    noted = server.call(manager.last_note_id, sid) if result == "note" else ""
                    return self._json(200, {"result": result, "text": text, "noteId": noted})
                if what == "text":
                    data = json.loads(body or b"{}")
                    keep = data.get("note") is True  # queued: kept for the next prompt, not sent
                    result = server.call(manager.phone_deliver, sid, str(data.get("text", "")), 0.0, keep)
                    noted = server.call(manager.last_note_id, sid) if result == "note" else ""
                    return self._json(200, {"result": result, "noteId": noted})
                kind = (self.headers.get("Content-Type") or "").split(";")[0].strip().lower()
                ext = {"image/png": "png", "image/webp": "webp", "image/gif": "gif"}.get(kind, "jpg")
                ok = server.call(manager.phone_attach, sid, body, ext)
                return self._json(200 if ok else 409, {"result": "attached" if ok else "refused",
                                                   "noteId": server.call(manager.last_note_id, sid) if ok else ""})
            except TimeoutError:
                return self._json(503, {"error": "the orb app is busy"})
            except Exception:  # noqa: BLE001
                log.exception("phone %s for %s", what, sid)
                return self._json(500, {"error": "failed"})

    return Handler
