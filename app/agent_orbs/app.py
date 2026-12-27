"""The orb manager: sessions in, orbs out, clicks to speech."""

from __future__ import annotations

import logging
import logging.handlers
import hashlib
import math
import os
import random
import re
import shutil
import sys
import threading
import time
import uuid
import wave
import zlib
from dataclasses import dataclass
from pathlib import Path
from datetime import datetime
from typing import NamedTuple

import numpy as np
from PySide6.QtCore import QLockFile, QMimeData, QObject, QPointF, Qt, QTimer, QUrl, Signal
from PySide6.QtGui import QAction, QColor, QCursor, QDesktopServices, QGuiApplication, QImage
from PySide6.QtWidgets import (
    QApplication, QHBoxLayout, QInputDialog, QLabel, QMenu, QSlider, QWidget, QWidgetAction,
)

from . import look, native, paths, procs, space, wake
from .artifacts import Artifacts
from .audio import Player, Voice
from .bridge.common import write_instructions
from .clouds import djb2_seed
from .orb import Card, Orb, OrbBar
from .pad import Pad, Taps
from .padmenu import PadMenu, Row
from .phone import PhoneServer, wav_bytes
from .replybox import ReplyBox
from .speech import (CAVE, CAVE_STRENGTH, CHIMES, EFFECTS, LIGHT_PROFILE, Speaker, alert, english_kokoro_voice,
                     fallback_text, known_voice, kokoro_profile, make_chime)
from .speech import RATE as SPEECH_RATE
from .store import AppState, Config, Session, SessionFolder, read_json, write_json
from .stt import RATE as STT_RATE, Dictation, Transcriber

log = logging.getLogger("orbs")

FRAME_MS = 22  # about 45 frames per second
POLL_MS = 700
MENU_IDLE_S = 15.0  # the controller menu closes after this long without a press
PASTE_KEY = "⌘V" if sys.platform == "darwin" else "Ctrl+V"

WAITING_LINES = {
    "butler": {
        "permission prompt": "I'm afraid I need your approval to continue, sir.",
        "input needed": "I need your answer before I can continue, sir.",
        "": "I'm waiting for you, sir.",
    },
    "standard": {
        "permission prompt": "I need your approval to continue.",
        "input needed": "I need your answer before I can go on.",
        "": "I'm waiting for you.",
    },
}


CORAL_TEXT = QColor("#e0584b")
GRAY_TEXT = QColor("#6e7781")
CANCEL_DISTANCE = 60  # drag this far from the press point to cancel a dictation
DELIVERY_TIMEOUT_S = 8.0


def voice_shape(samples, rate: int, bars: int = 36) -> dict:
    """A voice's length (ms) and its wave as the phone draws a voice message: 36 bars, 0 to 100,
    each the bar's loudness against the loudest."""
    a = np.asarray(samples, dtype=np.float32)
    if len(a) == 0:
        return {}
    per = max(1, len(a) // bars)
    loud = [float(np.sqrt(np.mean(a[i * per:(i + 1) * per] ** 2))) if i * per < len(a) else 0.0 for i in range(bars)]
    top = max(loud) or 1.0
    return {"voiceMs": int(len(a) * 1000 / rate), "peaks": [int(round(min(100.0, 100 * v / top))) for v in loud]}


class Item(NamedTuple):
    key: str  # what "heard" is recorded against: the reply's turn id
    text: str
    render_key: str  # the audio for this exact text and voice (and the orb's sound, as the cave)
    effect: str = ""  # the orb's sound: "" or effects with their strength %, stacked: "radio:80+cave:60"
    light: bool = False  # voiced by the light voice (Kokoro, quick), whatever the chosen voice
    voice: str = ""  # the orb's own voice (an English Kokoro voice, set by its agent), over both of those


@dataclass
class Listening:
    """The one dictation in progress."""

    sid: str
    run: int
    worker: Dictation | None = None
    phase: str = "starting"  # starting -> listening -> transcribing
    partial: str = ""
    cancel_armed: bool = False
    by_pad: bool = False  # started from the controller: a mouse click in a game doesn't cancel it
    as_note: bool = False  # begun while the session worked: a note, even if the turn ends before I send
    queued: bool = False  # ended with the bar's Queue: kept for my next prompt, worded as the phone's queue


@dataclass
class Note:
    text: str
    color: QColor
    until: float


class Manager(QObject):
    speech_ready = Signal(str, str, object, str)
    heard_started = Signal(int)
    heard_partial = Signal(int, str)
    heard_final = Signal(int, str, float)
    heard_error = Signal(int, str)

    def __init__(self) -> None:
        super().__init__()
        self.config = Config()
        space.cache_dir = paths.data_root() / "space-maps"
        self.state = AppState()
        self.folder = SessionFolder()
        self.player = Player(wake=self.config.wake)
        self.pad = Pad(enabled=bool(self.config.data.get("controller", True)))
        self.speaker = Speaker(lambda *args: self.speech_ready.emit(*args))
        self.speech_ready.connect(self._on_speech, Qt.ConnectionType.QueuedConnection)
        queued = Qt.ConnectionType.QueuedConnection
        self.heard_started.connect(self._on_heard_started, queued)
        self.heard_partial.connect(self._on_heard_partial, queued)
        self.heard_final.connect(self._on_heard_final, queued)
        self.heard_error.connect(self._on_heard_error, queued)
        self.transcriber = Transcriber()
        self.dictation: Listening | None = None
        self._runs = 0
        self._button_was_down = False
        self.render_failed: dict[str, str] = {}
        self.quiet: set[str] = set()
        self.auto_queue: list[tuple[str, str]] = []  # (session, answer) waiting to be auto-spoken
        self.auto_playing: set[str] = set()
        self.card_hold: dict[str, float] = {}  # session -> show the card until
        self._hover_prev: set[str] = set()
        self.notes: dict[str, Note] = {}
        self.deliveries: dict[str, tuple[str, str, float]] = {}
        self.card = Card(self)
        self.pad_menu = PadMenu(self)
        self.reply_box = ReplyBox(self)
        self._clean_attachments()
        self._clean_voices()
        self.artifacts = Artifacts()
        self.artifacts.clean()
        self.waker = wake.Waker()
        self._threads: dict[str, dict] = {}
        self._threads_at = -1e9
        self.phone: PhoneServer | None = None
        phone = self.config.data.get("phone") or {}
        if phone.get("enabled"):
            self.phone = PhoneServer(self, int(phone.get("port", 8787)))
            if not self.phone.start():
                self.phone = None
        self._pair_box = None
        self._history_seen: dict[str, tuple] = {}
        self._shapes: dict[str, dict] = {}  # each made voice's length and wave, by voice id
        self._history_items: dict[str, list] = {}  # session -> its history, as last read or written
        self._spoken_for: dict[str, dict[str, str]] = {}  # session -> turn -> its spoken version (_known_spoken)
        self.taps = Taps()
        self.pad_sel: str | None = None  # the orb chosen in the controller menu
        self.pad_until = 0.0  # the menu closes then
        self._pad_skip = False  # the press that opened the menu doesn't also move on
        self.pad_last: str | None = None  # the orb last chosen with the controller
        self.pad_frozen: list[str] = []  # the open menu's order: it doesn't shuffle under me
        self.orbs: dict[str, Orb] = {}
        self.dying: list[Orb] = []
        self.tags: dict[str, OrbBar] = {}  # per orb, what sits under it: its name, or the bar
        self._bar_until: dict[str, float] = {}  # per orb: its hover bar stays until then (crossing to it)
        self._bar_blocks: dict[int, np.ndarray] = {}  # a playing voice's loudness, block by block, by voice id
        self.audio: dict[str, dict[str, np.ndarray]] = {}
        self._after_wake: dict[str, tuple[list[str], float]] = {}  # messages for sleeping orbs, sent once awake
        self._relays: dict[str, dict] = {}  # sleeping orb -> its message, being passed on by an awake orb's bridge
        self.in_flight: dict[str, set[str]] = {}  # per orb, the voices being made (an answer's, the last one's...)
        self._cave_timers: dict[str, QTimer] = {}  # per orb: its cave voice made again once the slider rests
        self.holds: dict[str, float] = {}  # per orb: no answer plays by itself before then (monotonic), I'm talking
        self.want_play: dict[str, Item] = {}
        self.voices: dict[str, Voice] = {}
        self.playing_text: dict[str, str] = {}
        self.announced: dict[str, str] = {}
        self.menu_open: str | None = None
        self.first_poll = True
        self.chime = make_chime(self.chime_name)
        self.alert = alert()
        self._last = time.monotonic()

        self._timer(FRAME_MS, self._tick)
        self._timer(POLL_MS, self._poll)
        self._timer(2000, self._heartbeat)
        self._timer(3000, self._keep_on_top)
        self._timer(4000, self.state.save)
        self._heartbeat()
        self._poll()
        QTimer.singleShot(3000, self._preload_stt)
        if "--login" in sys.argv:  # started by Windows at login (agent_orbs.login)
            QTimer.singleShot(8000, self._login_page)
        screens = QGuiApplication.instance()
        if screens is not None:
            screens.aboutToQuit.connect(self.pad.stop)  # no motor left running
            screens.aboutToQuit.connect(self.reply_box._keep_draft)
            screens.aboutToQuit.connect(lambda: self.phone and self.phone.stop())
        if screens is not None:  # a screen plugged in or out: bring every orb back
            for signal in (screens.screenAdded, screens.screenRemoved, screens.primaryScreenChanged):
                signal.connect(lambda *_: QTimer.singleShot(800, self._rehome))
        log.info("orbs started, profile %s", self.config.profile_name)

    def _preload_stt(self) -> None:
        """Load Parakeet in the background so the first dictation is quick."""
        if Transcriber.available():
            threading.Thread(target=self._safe_load, name="orb-stt-load", daemon=True).start()

    def _safe_load(self) -> None:
        try:
            self.transcriber.load()
        except Exception:
            log.exception("loading Parakeet")

    def _timer(self, ms: int, fn) -> QTimer:
        timer = QTimer(self)
        timer.timeout.connect(fn)
        timer.start(ms)
        return timer

    @property
    def private(self) -> bool:
        return bool(self.config.data.get("private"))

    HOLD_MS = 500  # a press held this long starts listening (0.3 s turned too many clicks into listening)
    HOLD_READY_EXTRA_MS = 300  # more on an orb whose answer I haven't heard: the click that plays it is likely

    @property
    def hold_base(self) -> int:
        """How long a press is held before the orb listens, in ms (config "hold", 200 to 1500)."""
        try:
            return max(200, min(1500, int(self.config.data.get("hold", self.HOLD_MS))))
        except (TypeError, ValueError):
            return self.HOLD_MS

    def hold_ms(self, orb: Orb) -> int:
        """This press's hold time: longer while the orb has an answer or a question I haven't heard (Bastien,
        27/12/2026: "the orb should wait a little bit more before listening, especially when there is a message
        I didn't hear yet")."""
        return self.hold_base + (self.HOLD_READY_EXTRA_MS if orb.mode == "ready" else 0)

    def set_hold(self, ms: int) -> None:
        self.config.set("hold", max(200, min(1500, int(ms))))
        log.info("hold to talk: %s ms", self.hold_base)

    @property
    def card_folder(self) -> bool:
        """The session's folder after the orb's name on its card ("Agent orbs · life"); off by default (27/12/2026)."""
        return bool(self.config.data.get("cardFolder", False))

    @property
    def listen_status(self) -> bool:
        """The card's "Listening · Click to send" kind of line while I talk; off by default, the orb and its bar
        say it already (27/12/2026)."""
        return bool(self.config.data.get("listenStatus", False))

    LIVE_ALL = 99

    @property
    def live_lines(self) -> int:
        """How many of the newest lines of my live words the card shows while I talk: 0 none, 99 all that fit."""
        try:
            return max(0, min(self.LIVE_ALL, int(self.config.data.get("liveLines", 3))))
        except (TypeError, ValueError):
            return 3

    def set_card(self, folder: bool | None = None, status: bool | None = None, lines: int | None = None) -> None:
        for key, value in (("cardFolder", folder), ("listenStatus", status)):
            if value is not None:
                self.config.set(key, bool(value))
        if lines is not None:
            self.config.set("liveLines", max(0, min(self.LIVE_ALL, int(lines))))
        log.info("card: folder %s, listening status %s, live lines %s", self.card_folder, self.listen_status, self.live_lines)

    @property
    def show_names(self) -> bool:
        """Every orb's name kept under it, not only on its card (Bastien, 27/12/2026)."""
        return bool(self.config.data.get("names", False))

    @property
    def grey_working(self) -> bool:
        """An orb is grey while its agent works, its working arc alone in colour, so a coloured orb is one
        with something for me (Bastien, 27/12/2026)."""
        return bool(self.config.data.get("greyWorking", True))

    @property
    def chime_name(self) -> str:
        """breath, bell, drop or off (an older true/false setting reads as breath/off)."""
        value = self.config.data.get("chime", "breath")
        if value is True:
            return "breath"
        if value is False:
            return "off"
        return value if value in CHIMES or value == "off" else "breath"

    # ---------------------------------------------------------------- loop
    def _tick(self) -> None:
        now = time.monotonic()
        dt = min(0.1, now - self._last)
        self._last = now
        for voice in self.player.collect_finished():
            self._voice_ended(voice)
        for kind, slot in self.pad.poll(now):
            self._on_pad(kind, slot, now)
        if self.phone is not None:
            self.phone.run_jobs()
        self._pad_menu_tick(now)
        self._check_click_away()
        for orb in list(self.orbs.values()):
            orb.tick(dt, now)
        for orb in list(self.dying):
            orb.tick(dt, now)
            if orb.fade < 0.02:
                self.dying.remove(orb)
        self._update_card(now)
        self.card.tick(dt)
        self._tick_tags(dt)
        self.pad_menu.tick(dt)

    BAR_GRACE_S = 0.35  # the mouse may cross from the orb to its bar

    def _tick_tags(self, dt: float) -> None:
        """What sits under each orb: the bar while I talk to it or its answer plays, on hover; else its name
        while names are shown. Each fades out with its orb."""
        now = time.monotonic()
        names = self.show_names
        for sid, orb in self.orbs.items():
            tag = self.tags.get(sid)
            mode = self._bar_mode(sid, orb, tag, now, names)
            if tag is None:
                if mode is None:
                    continue
                tag = self.tags[sid] = OrbBar(self, orb)
            tag.tick(dt, mode, self._bar_state(sid, orb, mode) if mode else {"title": tag.text})
        for sid in [s for s in self.tags if s not in self.orbs]:
            tag = self.tags[sid]
            tag.tick(dt, None, {"title": tag.text})
            if not tag.isVisible():
                del self.tags[sid]
                tag.close()
                tag.deleteLater()

    def _bar_mode(self, sid: str, orb: Orb, tag: OrbBar | None, now: float, names: bool) -> str | None:
        if orb.closing or not orb.isVisible():
            return None
        d = self.dictation
        if d is not None and d.sid == sid:
            return "transcribing" if d.phase == "transcribing" else "recording"
        if sid in self.voices:
            return "playing"
        aside = (self.menu_open is not None or d is not None or orb.dragging
                 or (self.reply_box.isVisible() and self.reply_box.sid == sid))
        if not aside and (orb.hovered or (tag is not None and tag.hovered)):
            self._bar_until[sid] = now + self.BAR_GRACE_S
        if not aside and now < self._bar_until.get(sid, 0.0):
            return "hover"
        return "name" if names else None

    @staticmethod
    def _bar_accent(orb: Orb) -> QColor:
        """The orb's colour on the white bar: its deepest, darkened when too light to read."""
        colour = QColor(orb.colours[0])
        return look.mix(colour, QColor(0, 0, 0), 0.25) if colour.lightnessF() > 0.62 else colour

    def _bar_state(self, sid: str, orb: Orb, mode: str) -> dict:
        state: dict = {"title": self._title(sid), "accent": self._bar_accent(orb)}
        if mode == "hover":
            session = self.folder.sessions.get(sid)
            working = session is None or (session.working and not session.waiting)
            has = session is not None and (self.item_for(session) is not None or bool(self.state.get(sid).get("lastSpoken")))
            state["can_play"] = not working and has
            state["fresh"] = orb.mode == "ready"
            state["can_talk"] = self.dictation is None
        elif mode == "playing":
            voice = self.voices[sid]
            state["levels"] = self._play_levels(voice)
            state["paused"] = bool(getattr(voice, "paused", False))
            state["can_talk"] = self.dictation is None
        elif mode in ("recording", "transcribing"):
            state["levels"] = self._mic_levels()
            session = self.folder.sessions.get(sid)
            state["can_queue"] = session is not None and self._keeps_notes(session)
        return state

    PLAY_BLOCK_S = 0.05

    def _play_levels(self, voice) -> list[float]:
        """The answer as it is heard, block by block up to where it is: live waves, drawn as my own voice is,
        not the whole answer laid out (Bastien, 27/12/2026)."""
        samples = getattr(voice, "samples", None)
        if samples is None:
            return []
        per = max(1, int(SPEECH_RATE * self.PLAY_BLOCK_S))
        key = getattr(voice, "id", id(voice))
        blocks = self._bar_blocks.get(key)
        if blocks is None:
            a = np.asarray(samples, dtype=np.float32)
            n = len(a) // per
            blocks = np.sqrt(np.mean(a[:n * per].reshape(n, per) ** 2, axis=1)) if n else np.zeros(0, np.float32)
            if len(self._bar_blocks) > 20:
                self._bar_blocks.clear()
            self._bar_blocks[key] = blocks
        at = int(getattr(voice, "pos", 0)) // per
        top = max(0.03, float(blocks.max()) if len(blocks) else 0.0)
        return [max(0.1, min(1.0, float(v) / top)) ** 0.8 for v in blocks[max(0, at - 80):at]]

    def _mic_levels(self) -> list[float]:
        """My voice, block by block, as the bar draws it: against the loudest of the last few seconds."""
        d = self.dictation
        recorder = getattr(getattr(d, "worker", None), "recorder", None)
        if recorder is None or not hasattr(recorder, "levels"):
            return []
        levels = recorder.levels(80)
        top = max([0.03, *levels[-60:]])
        return [max(0.1, min(1.0, v / top)) ** 0.8 for v in levels]

    def bar_action(self, sid: str, name: str) -> None:
        """A button of an orb's bar: play, pause, mic, cancel, queue or send."""
        orb = self.orbs.get(sid)
        if orb is None:
            return
        d = self.dictation
        if name in ("play", "pause"):
            if sid in self.voices:
                self.toggle_pause(sid)
            else:
                self._play_or_stop(orb, delay_ms=0)
        elif name == "mic" and d is None:
            self.begin_dictation(orb)
        elif d is not None and d.sid == sid:
            if name == "cancel":
                self.cancel_dictation()
            elif name == "queue":
                self.queue_dictation()
            elif name == "send":
                self.send_dictation()
        log.info("bar of %s: %s", sid, name)

    def toggle_pause(self, sid: str) -> None:
        """An answer held where it is, or going on from there."""
        voice = self.voices.get(sid)
        if voice is None:
            return
        paused = not getattr(voice, "paused", False)
        pause = getattr(self.player, "pause", None)
        if pause is not None:
            pause(voice, paused)
        else:
            voice.paused = paused
        self._refresh(sid)

    def _heartbeat(self) -> None:
        try:
            paths.ALIVE.write_text(str(int(time.time() * 1000)), encoding="utf-8")
        except OSError:
            log.exception("heartbeat")

    def _keep_on_top(self) -> None:
        """Back on top every few seconds, in one order: the reply box, the pad's menu, the card, the bars, the orbs."""
        widgets = [self.reply_box, self.pad_menu, self.card, *self.tags.values(), *self.orbs.values()]
        native.stack_on_top([w for w in widgets if w.isVisible()])

    # ---------------------------------------------------------------- sessions
    def _poll(self) -> None:
        changed, gone = self.folder.poll()
        joined = {p.stem for p in paths.JOINED.glob("*.json")}
        stale = {sid for sid, session in self.folder.sessions.items() if session.is_stale}
        for sid in stale:  # its agent has ended: the bridge can't tidy up any more
            if self.folder.sessions[sid].pid:
                (paths.SESSIONS / f"{sid}.json").unlink(missing_ok=True)
        for sid in list(self.orbs):
            session = self.folder.sessions.get(sid)
            if sid in gone or session is None or sid not in joined or sid in stale:
                self._remove(sid)
        for session in changed:
            if session.id in joined and session.id not in stale:
                self._upsert(session)
        for sid, session in self.folder.sessions.items():
            if sid in joined and sid not in self.orbs and sid not in stale:
                self._upsert(session)
        for orb in self.orbs.values():  # a screen went away: bring the orb back
            if not orb.dragging and QGuiApplication.screenAt(orb.center_global().toPoint()) is None:
                self._place(orb, self._free_slot(exclude=orb))
        self._check_deliveries()
        self._check_relays()
        self._deliver_after_wake()
        if self.waker.settle(self.orbs):
            log.info("the Claude app put back down after a wake")
        self.first_poll = False

    def _upsert(self, session: Session) -> None:
        if session.id not in self.orbs:
            self._create_orb(session)
        self._track_activity(session)
        self._record_history(session)
        self._refresh(session.id)

    HISTORY_KEEP = 40
    # whole: the phone finds its voice message in it by the words, and a long dictation cut
    # short showed as text instead
    PROMPT_KEEP = 6000
    # a notice cut short (prompts are kept truncated) runs to the end
    _NOTICES = re.compile(r"<(system-reminder|task-notification)>(?:.*?</\1>|.*)", re.DOTALL)

    @classmethod
    def clean_prompt(cls, text: str) -> str:
        """A prompt as I wrote it: without the notices the agent's app adds to it
        (a turn another session's event started may hold nothing else)."""
        return cls._NOTICES.sub("", text).strip()

    def _record_history(self, session: Session) -> None:
        """Each finished exchange (my prompt, the spoken answer, the written
        reply) joins the orb's history, from now on: the phone shows it as a
        conversation."""
        if not session.reply_id:
            return
        if session.spoken_id and session.spoken_text.strip():
            self._spoken_for.setdefault(session.id, {})[session.spoken_id] = session.spoken_text.strip()
        own = session.spoken_text.strip() if session.spoken_id == session.reply_id else ""
        # While the next turn runs, its orb_say lands before its reply: the file then names this
        # answer with the next turn's spoken version. This answer keeps the one it had.
        spoken = own or self._known_spoken(session.id, session.reply_id)
        if session.prompts_per_turn:  # the bridge says which prompt this answer had
            prompt = self.clean_prompt(session.reply_prompt)[:self.PROMPT_KEEP]
        else:  # seen while the next turn runs (the app started meanwhile): its prompt isn't known
            prompt = "" if session.working else self.clean_prompt(session.last_prompt)[:self.PROMPT_KEEP]
        entry = {
            "id": session.reply_id,
            "prompt": prompt,
            "spoken": spoken or fallback_text(session.reply_text),  # no spoken version ever: the reply, cut
            "reply": session.reply_text[:8000],
        }
        if session.prompts_per_turn:
            if session.reply_prompt_at:
                entry["promptAt"] = session.reply_prompt_at
        elif not session.working and session.prompt_at:
            entry["promptAt"] = session.prompt_at
        mark = (session.reply_id, entry["spoken"])
        if self._history_seen.get(session.id) == mark:
            return
        self._history_seen[session.id] = mark
        path = paths.HISTORY / f"{session.id}.json"
        items = (read_json(path) or {}).get("items", []) if path.exists() else []
        if not session.prompts_per_turn and entry["prompt"] and self._answered_before(
                session, entry["prompt"], items, session.reply_id):
            entry["prompt"] = ""  # a turn a task's notice or a timer started: no new message of mine
        if items and items[-1].get("id") == session.reply_id:
            if not entry["prompt"]:
                entry["prompt"] = items[-1].get("prompt", "")  # known from before: kept
            if "promptAt" not in entry and "promptAt" in items[-1]:
                entry["promptAt"] = items[-1]["promptAt"]
            if all(items[-1].get(k) == v for k, v in entry.items()):
                return
            entry["at"] = items[-1].get("at", int(time.time()))
            items[-1] = entry  # the spoken version arrived after the reply
        else:
            entry["at"] = int(time.time())
            items.append(entry)
        paths.HISTORY.mkdir(parents=True, exist_ok=True)
        write_json(path, {"items": items[-self.HISTORY_KEEP:]})
        self._history_items[session.id] = items[-self.HISTORY_KEEP:]

    @staticmethod
    def _answered_before(session: Session, prompt: str, items: list, skip_id: str | None = None) -> bool:
        """The session's last prompt is the one an earlier answer already
        answered: the turn under way was started by something else (a task's
        notice, a timer), not by a new message of mine. By the prompt's time
        when the bridge gives it, else by its words."""
        earlier = [i for i in items if i.get("id") != skip_id]
        if session.prompt_at:
            for i in reversed(earlier):
                if i.get("promptAt"):
                    return i["promptAt"] == session.prompt_at
                if i.get("prompt"):
                    break  # recorded before prompts had a time: by the words
        for i in reversed(earlier):
            if i.get("prompt"):
                return i["prompt"] == prompt
        return False

    def _history_of(self, sid: str) -> list:
        if sid not in self._history_items:
            path = paths.HISTORY / f"{sid}.json"
            self._history_items[sid] = (read_json(path) or {}).get("items", []) if path.exists() else []
        return self._history_items[sid]

    def phone_prompt(self, session: Session) -> str:
        """What the phone shows as my message while the session works: nothing
        when that turn wasn't started by a new message of mine."""
        if session.prompts_per_turn:
            return self.clean_prompt(session.turn_prompt)[:self.PROMPT_KEEP] if session.working else ""
        prompt = self.clean_prompt(session.last_prompt)[:self.PROMPT_KEEP]
        if session.working and prompt and self._answered_before(session, prompt, self._history_of(session.id)):
            return ""
        return prompt

    def _track_activity(self, session: Session) -> None:
        """When the session last did something (a prompt, a reply, a question),
        kept across restarts: the controller menu lists the most recent first."""
        mark = zlib.crc32(f"{session.working}|{session.waiting}|{session.last_prompt}|{session.reply_id}".encode())
        saved = self.state.get(session.id)
        if saved.get("activity") == mark:
            return
        known = "activity" in saved
        self.state.set(session.id, activity=mark)
        if known or not self.first_poll:  # at start-up, an unknown session only gets its mark
            self.state.set(session.id, active=time.time())

    def _create_orb(self, session: Session) -> Orb:
        sid = session.id
        saved = self.state.get(sid)
        color_name = self._pick_color(sid, saved.get("color"))
        size = saved.get("size") if saved.get("size") in look.SIZES else look.DEFAULT_SIZE
        orb = Orb(self, sid, color_name, size)
        orb.set_theme(self._theme_for(sid))
        orb.opacity = orb.opacity_now = min(1.0, max(0.2, float(saved.get("opacity", 1.0))))
        pos = saved.get("pos")
        center = QPointF(*pos) if isinstance(pos, list) and len(pos) == 2 else None
        if center is None or QGuiApplication.screenAt(center.toPoint()) is None:
            center = self._free_slot()
        self.orbs[sid] = orb
        orb.move_center(self._clamp(center, orb.diameter))
        orb.show()
        self.state.set(sid, color=color_name, size=size, seen=time.time())
        if not saved.get("voice"):  # a voice of its own, at random among the favourites, kept (26/12/2026)
            picked = self._random_voice(sid)
            if picked:
                self.state.set(sid, voice=picked)
        log.info("orb for %s (%s, %s, voice %s)", self._title(sid), color_name, size, self.orb_voice(sid) or "usual")
        return orb

    def _random_voice(self, sid: str) -> str:
        """One of the favourite voices (config "voices"), preferring one no other orb speaks with."""
        pool = [v for v in self.config.voice_pool if known_voice(v)]
        if not pool:
            return ""
        used = {self.orb_voice(other) for other in self.orbs if other != sid}
        mine = self.orb_voice(sid)
        free = [v for v in pool if v not in used and v != mine] or [v for v in pool if v != mine] or pool
        return random.choice(free)

    def _remove(self, sid: str) -> None:
        orb = self.orbs.pop(sid, None)
        if orb is None:
            return
        voice = self.voices.pop(sid, None)
        if voice:
            self.player.fade_out(voice, 0.3)
        self.want_play.pop(sid, None)
        if self.dictation and self.dictation.sid == sid:
            self.cancel_dictation()
        orb.close_softly()
        self.dying.append(orb)
        if self.reply_box.sid == sid:
            self.reply_box.close_box()
        log.info("orb removed for %s", sid)

    def _pick_color(self, sid: str, saved: str | None) -> str:
        """The saved colour; else one from a hash of the session id; else a free one."""
        used = {orb.color_name for orb in self.orbs.values()}
        names = self._colors()
        if saved in look.PALETTES:
            saved = look.counterpart(saved, self.palette_set)  # kept, in the palette now chosen
            if saved not in used:
                return saved
        _seed, h = djb2_seed(sid)
        hashed = names[h % len(names)]
        if hashed not in used:
            return hashed
        for name in names:
            if name not in used:
                return name
        return saved if saved in look.PALETTES else hashed

    # looks: palette set and theme ------------------------------------------------
    @property
    def palette_set(self) -> str:
        name = self.config.data.get("palette", "classic")
        return name if name in look.PALETTE_SETS else "classic"

    @property
    def theme(self) -> str:
        name = self.config.data.get("theme", "clouds")
        return name if name in look.THEMES else "clouds"

    def _colors(self) -> list[str]:
        return look.colors(self.palette_set)

    @staticmethod
    def _valid_look(name: str) -> bool:
        return name in ("clouds", "spiral") or space.world(name) is not None

    def _theme_for(self, sid: str) -> str:
        """One orb's look: the one chosen for it (on the phone), else stable from its session id. Random rolls
        twice (Bastien, 20/12/2026): the pack first (clouds, spiral or space, all as likely), then within space
        the world (every kept variant as likely)."""
        chosen = str(self.state.get(sid).get("look") or "")
        if self._valid_look(chosen):
            return chosen
        pack = self.theme
        if pack == "random":
            pack = look.PACKS[self._roll(sid, 0) % len(look.PACKS)]
        if pack == "space":
            return self._world_for(sid)
        return pack

    @staticmethod
    def _roll(sid: str, k: int) -> int:
        roll = hashlib.sha256(f"look:{sid}".encode()).digest()  # even rolls (djb2's upper bits are not)
        return int.from_bytes(roll[4 * k:4 * k + 4], "big")

    def _world_for(self, sid: str) -> str:
        return "space:" + space.NAMES[self._roll(sid, 1) % len(space.NAMES)]

    def set_theme(self, name: str) -> None:
        """Clouds, spiral, space, or random per orb (stable: from the session id)."""
        self.config.set("theme", name)
        for sid, orb in self.orbs.items():
            orb.set_theme(self._theme_for(sid))
        log.info("theme: %s", name)

    def set_palette(self, name: str) -> None:
        """Every orb moves to its counterpart in the other set, faded in."""
        self.config.set("palette", name)
        for sid, orb in self.orbs.items():
            colour = look.counterpart(orb.color_name, name)
            if colour != orb.color_name:
                orb.set_color(colour)
                self.state.set(sid, color=colour)
        self.state.save()
        log.info("palette: %s", name)

    def shuffle_colours(self) -> None:
        """A new colour for every visible orb at once, all different (as far as
        twelve go), each other than its own where possible."""
        names = self._colors()
        orbs = list(self.orbs.values())
        for _ in range(20):
            picks = random.sample(names, len(names))
            picks = [picks[i % len(picks)] for i in range(len(orbs))]
            if len(orbs) < 2 or all(pick != orb.color_name for pick, orb in zip(picks, orbs)):
                break
        for orb, name in zip(orbs, picks if orbs else []):
            if name != orb.color_name:
                orb.set_color(name)
                self.state.set(orb.sid, color=name)
        self.state.save()
        log.info("colours shuffled")

    def _waiting_line(self, session: Session) -> str:
        """What the orb says while the session waits on me: the question and its
        choices, the plan to approve, or what it needs permission for."""
        butler = self.config.profile_name == "butler"
        sir = ", sir" if butler else ""
        what = session.waiting or ""
        if what == "question" and session.waiting_question:
            options = session.waiting_options
            choices = ""
            if len(options) > 1:
                choices = " The choices are " + ", ".join(options[:-1]) + ", or " + options[-1] + "."
            lead = "If I may, sir, a question." if butler else "A question for you."
            return f"{lead} {session.waiting_question}{choices}"
        if what == "plan":
            return f"The plan is ready{sir}. Shall I go ahead?"
        if what == "permission prompt":
            action = session.waiting_detail or "continue"
            return (f"I'm afraid I need your approval to {action}, sir." if butler
                    else f"I need your approval to {action}.")
        lines = WAITING_LINES.get(self.config.profile_name, WAITING_LINES["standard"])
        return lines.get(what, lines[""])

    def item_for(self, session: Session) -> Item | None:
        if session.waiting:  # mid-turn too: a question is the thing to hear
            key = f"wait:{session.waiting_since}"
            text = self._waiting_line(session)
        elif session.reply_id:
            key = session.reply_id
            if session.spoken_id == session.reply_id and session.spoken_text.strip():
                text = session.spoken_text.strip()
            else:  # the next turn's orb_say came first: this answer's own, if it had one
                text = self._known_spoken(session.id, session.reply_id) or fallback_text(session.reply_text)
        else:
            return None
        return self._item(key, text, session.id) if text.strip() else None

    def _known_spoken(self, sid: str, reply_id: str) -> str:
        """The spoken version an answer had, once seen (or kept in its history)."""
        known = self._spoken_for.setdefault(sid, {})
        if reply_id not in known:
            path = paths.HISTORY / f"{sid}.json"
            items = (read_json(path) or {}).get("items", []) if path.exists() else []
            known[reply_id] = next((str(i.get("spoken") or "") for i in reversed(items) if i.get("id") == reply_id), "")
        return known[reply_id]

    def _item(self, key: str, text: str, sid: str = "") -> Item:
        effect, light, own = self.effect(sid), self.light_voice(sid), self.orb_voice(sid)
        voice = own or ("light" if light else self.config.profile_name)
        digest = zlib.crc32(f"{text}|{voice}{'|' + effect if effect else ''}".encode())
        return Item(key, text, f"{key}|{digest:x}", effect, light, own)

    def light_voice(self, sid: str) -> bool:
        """The orb voiced by the light voice (its menu, Light voice): quicker answers, a plainer voice."""
        return bool(sid and self.state.get(sid).get("light"))

    def orb_voice(self, sid: str) -> str:
        """The orb's own voice ("bf_emma"), given at random when it appeared or by its agent; "" for the
        usual voices (saved as "usual" when chosen, so that no random voice replaces them)."""
        name = str(self.state.get(sid).get("voice") or "") if sid else ""
        return name if english_kokoro_voice(name) else ""

    def effects(self, sid: str) -> dict[str, int]:
        """The orb's effects on its voice and their strength in % (its menu's Radio and Cave sliders; 0: off)."""
        saved = self.state.get(sid) if sid else {}
        fx = saved.get("fx")
        if not isinstance(fx, dict):  # kept as before the stack: one effect and its strength, or the cave alone
            chosen, strength = saved.get("sound"), saved.get("strength")
            if chosen is None:
                chosen, strength = (CAVE, saved.get("cave")) if saved.get("cave") else ("", 0)
            fx = {chosen: CAVE_STRENGTH if strength is True else strength or 50} if chosen else {}
        out = {}
        for name in EFFECTS:
            try:
                value = max(0, min(100, int(fx.get(name) or 0)))
            except (TypeError, ValueError):
                value = 0
            if value:
                out[name] = value
        return out

    def effect(self, sid: str) -> str:
        """The orb's own sound on its voice, as the voice is made: "radio:80+cave:60", "cave:50" or none."""
        return "+".join(f"{name}:{value}" for name, value in self.effects(sid).items())

    def _refresh(self, sid: str) -> None:
        session = self.folder.sessions.get(sid)
        orb = self.orbs.get(sid)
        if session is None or orb is None:
            return
        if session.spoken_id and session.spoken_text.strip():
            self._ensure_audio(sid, self._item(session.spoken_id, session.spoken_text.strip(), sid))
        item = self.item_for(session)
        heard = self.state.get(sid).get("heard")
        if self.dictation and self.dictation.sid == sid:
            mode = "transcribing" if self.dictation.phase == "transcribing" else "listening"
        elif sid in self.voices:
            mode = "idle" if getattr(self.voices[sid], "paused", False) else "playing"
        elif session.working and not session.waiting:  # waiting on me is not working
            mode = "working"
        elif item and item.key != heard:
            playable = item.render_key in self.audio.get(sid, {}) or self.render_failed.get(sid) == item.render_key
            if playable:
                mode = "ready"
            else:  # still being voiced: the spinner turns, no chime until it can be heard
                mode = "working"
                self._ensure_audio(sid, item)
                if self.first_poll:
                    self.quiet.add(item.key)  # an old answer at start-up: no chime when it's ready
        elif session.agents and not session.waiting:  # its agents still at work: it works (27/12/2026)
            mode = "working"
        else:
            mode = "idle"
        orb.busy = bool((session.working or (session.agents and mode == "working")) and not session.waiting)
        if mode == "ready" and item and self.announced.get(sid) != item.key:
            self.announced[sid] = item.key
            if self.first_poll or item.key in self.quiet:
                orb.quiet_ready()
            else:
                orb.arrive()
                self._chime()
                if self.state.get(sid).get("autospeak"):
                    self._auto_play(sid, item.key)
        orb.mode = mode

    # ---------------------------------------------------------------- speech
    @staticmethod
    def voice_id(render_key: str) -> str:
        """A short, stable name for one made voice (an answer, in one voice profile)."""
        return hashlib.sha1(render_key.encode()).hexdigest()[:20]

    def _voice_file(self, render_key: str) -> Path:
        return paths.VOICE_CACHE / f"{self.voice_id(render_key)}.npy"

    def _ensure_audio(self, sid: str, item: Item) -> None:
        making = self.in_flight.setdefault(sid, set())
        # each voice is made once: two asked for the same orb (a new answer's, and the last one's) used to
        # wipe each other's mark, and every refresh then queued the same voice again (19/12/2026)
        if item.render_key in self.audio.get(sid, {}) or item.render_key in making:
            return
        kept = self._voice_file(item.render_key)
        if kept.exists():  # made before the app restarted: no need to make it again
            try:
                samples = np.load(kept).astype(np.float32) / 32767.0
            except (OSError, ValueError):
                kept.unlink(missing_ok=True)
            else:
                making.add(item.render_key)
                QTimer.singleShot(0, lambda: self._on_speech(sid, item.render_key, samples, "kept on disk"))
                return
        making.add(item.render_key)
        if item.voice:  # the orb's own voice, on the processor: it stays itself while a game holds the GPU
            profile = kokoro_profile(item.voice)
        else:
            profile = LIGHT_PROFILE if item.light else self.config.profile
        self.speaker.render(sid, item.render_key, item.text, profile, item.effect)

    def _keep_voice(self, render_key: str, samples) -> None:
        try:
            paths.VOICE_CACHE.mkdir(parents=True, exist_ok=True)
            pcm = (np.clip(np.asarray(samples, dtype=np.float32), -1, 1) * 32767).astype(np.int16)
            np.save(self._voice_file(render_key), pcm)
        except OSError:
            log.warning("voice not kept on disk")

    @staticmethod
    def _clean_voices() -> None:
        cutoff = time.time() - 10 * 86400
        for path in paths.VOICE_CACHE.glob("*.npy"):
            try:
                if path.stat().st_mtime < cutoff:
                    path.unlink()
            except OSError:
                pass

    def _on_speech(self, sid: str, render_key: str, samples, engine: str) -> None:
        self.in_flight.get(sid, set()).discard(render_key)
        wanted = self.want_play.get(sid)
        if samples is None:
            log.warning("no audio for %s", sid)
            self.render_failed[sid] = render_key  # don't hide the answer: show it as ready
            if wanted and wanted.render_key == render_key:
                self.want_play.pop(sid, None)
                if sid in self.orbs:
                    self.orbs[sid].rendering = False
                self.player.play(self.alert, 0.8, tag="alert")
            self._refresh(sid)
            return
        cache = self.audio.setdefault(sid, {})
        cache[render_key] = samples
        if engine != "kept on disk":
            self._keep_voice(render_key, samples)
        while len(cache) > 3:
            cache.pop(next(iter(cache)))
        log.info("audio ready for %s: %.1f s (%s)", sid, len(samples) / 24000, engine)
        if wanted and wanted.render_key == render_key:
            self.want_play.pop(sid, None)
            self._start_voice(sid, wanted, samples)
        else:
            self._refresh(sid)  # now it can be heard: ready, with the chime

    def _chime(self) -> None:
        if self.dictation is None and self.chime_name != "off":  # no chime while the mic is on
            self.player.play(self.chime, 0.8, tag="chime")

    def _start_voice(self, sid: str, item: Item, samples: np.ndarray) -> None:
        orb = self.orbs.get(sid)
        if orb is None:
            return
        for other, voice in list(self.voices.items()):  # one voice at a time
            if other != sid:
                self.player.fade_out(voice, 0.4)
        orb.rendering = False
        self.voices[sid] = self.player.play(samples, 1.0, tag=sid)
        self.playing_text[sid] = item.text
        self.state.set(sid, heard=item.key, lastSpoken=item.text, seen=time.time(), listened=time.time())
        self.state.save()
        self._refresh(sid)

    def _voice_ended(self, voice: Voice) -> None:
        sid = voice.tag
        if self.voices.get(sid) is voice:
            del self.voices[sid]
            self.playing_text.pop(sid, None)
            if sid in self.auto_playing:  # an auto-spoken answer: keep its card a while
                self.auto_playing.discard(sid)
                linger = int(self.state.get(sid).get("linger", 0))
                if linger > 0:
                    self.card_hold[sid] = time.monotonic() + linger
            self._refresh(sid)
        self._resume_auto()

    def _resume_auto(self) -> None:
        """The next queued auto-spoken answer, once nothing plays and the mic is off."""
        if not self.voices and self.dictation is None and self.auto_queue:
            next_sid, next_key = self.auto_queue.pop(0)
            QTimer.singleShot(400, lambda: self._auto_start(next_sid, next_key))

    HOLD_MAX_S = 15.0

    def hold(self, sid: str, seconds: float) -> float:
        """While I'm talking to this orb (Space tells it every 2 s), its new answer doesn't play by itself, here
        or on the phone, until the hold has passed; a tap still plays at once. Extends the hold, never past
        15 s from now. Returns the seconds left."""
        now = time.monotonic()
        try:
            wanted = max(0.0, min(float(seconds), self.HOLD_MAX_S))
        except (TypeError, ValueError):
            wanted = 0.0
        self.holds[sid] = min(max(self.holds.get(sid, 0.0), now + wanted), now + self.HOLD_MAX_S)
        return self.held_for(sid)

    def held_for(self, sid: str) -> float:
        """Seconds before the orb's answer may play by itself (0: now)."""
        return max(0.0, self.holds.get(sid, 0.0) - time.monotonic())

    def phone_hold(self, sid: str, seconds: float) -> dict:
        return {"result": "held", "seconds": round(self.hold(sid, seconds), 1)}

    def _auto_play(self, sid: str, key: str) -> None:
        """Auto speak: play a new answer on its own, after the chime, one at a time."""
        wait = self.held_for(sid)
        if wait > 0:  # I'm still talking to it: after me
            QTimer.singleShot(int(wait * 1000) + 200, lambda: self._auto_play(sid, key))
            return
        if self.voices or self.dictation is not None:
            if (sid, key) not in self.auto_queue:
                self.auto_queue.append((sid, key))
            return
        QTimer.singleShot(900, lambda: self._auto_start(sid, key))

    def _auto_start(self, sid: str, key: str) -> None:
        session = self.folder.sessions.get(sid)
        orb = self.orbs.get(sid)
        if session is None or orb is None or self.dictation is not None:
            return
        if self.held_for(sid) > 0:  # I started talking to it meanwhile
            self._auto_play(sid, key)
            return
        item = self.item_for(session)
        if item is None or item.key != key or self.state.get(sid).get("heard") == key:
            return  # already heard, or a newer answer came
        if self.voices:
            self._auto_play(sid, key)
            return
        self.auto_playing.add(sid)
        orb.pending_play = True
        self._begin(sid, item)

    # ---------------------------------------------------------------- dictation
    STOP_FOR_MIC_S = 0.012  # an answer cut when I start talking: a click-free ramp, nothing more

    def begin_dictation(self, orb: Orb) -> None:
        """Held long enough (hold_ms): the orb turns coral and the microphone opens."""
        if self.dictation is not None:
            return
        if not Transcriber.available():
            orb.holding = False
            self._note(orb.sid, "The speech model is missing", GRAY_TEXT, 4)
            self.player.play(self.alert, 0.8, tag="alert")
            return
        sound = self.player.describe() if hasattr(self.player, "describe") else "?"
        for voice in list(self.voices.values()):  # starting stops playback at once: no fade for the
            self.player.fade_out(voice, self.STOP_FOR_MIC_S)  # microphone to catch (Bastien, 27/12/2026)
        self.reply_box.close_box()
        orb.pending_play = False
        self.want_play.pop(orb.sid, None)
        self._runs += 1
        run = self._runs
        self.dictation = Listening(orb.sid, run)
        begun_in = self.folder.sessions.get(orb.sid)
        self.dictation.as_note = bool(begun_in and self._takes_note(begun_in))
        self.dictation.worker = Dictation(
            self.transcriber,
            on_started=lambda: self.heard_started.emit(run),
            on_partial=lambda text: self.heard_partial.emit(run, text),
            on_final=lambda text, seconds: self.heard_final.emit(run, text, seconds),
            on_error=lambda message: self.heard_error.emit(run, message),
        )
        self.notes.pop(orb.sid, None)
        self._refresh(orb.sid)
        log.info("dictation started for %s (%s)", orb.sid, sound)

    def dictation_dragged(self, orb: Orb, distance: float) -> None:
        if self.dictation and self.dictation.sid == orb.sid:
            self.dictation.cancel_armed = distance > CANCEL_DISTANCE

    def dictation_released(self, orb: Orb) -> None:
        """End of the hold: cancel if dragged away, else keep listening."""
        if self.dictation and self.dictation.sid == orb.sid and self.dictation.cancel_armed:
            self.cancel_dictation()

    def send_dictation(self) -> None:
        d = self.dictation
        if d is None or d.phase == "transcribing" or d.worker is None:
            return
        d.phase = "transcribing"
        orb = self.orbs.get(d.sid)
        if orb:
            orb.rendering = True
        d.worker.finish()
        self._refresh(d.sid)

    def queue_dictation(self) -> None:
        """The bar's Queue: what I said is kept for my next prompt, no answer starts (as on the phone)."""
        d = self.dictation
        if d is None or d.phase == "transcribing":
            return
        d.queued = True
        self.send_dictation()

    def cancel_dictation(self) -> None:
        d, self.dictation = self.dictation, None
        if d is None:
            return
        if d.worker:
            d.worker.cancel()
        orb = self.orbs.get(d.sid)
        if orb:
            orb.rendering = False
            orb.holding = False
        log.info("dictation cancelled for %s", d.sid)
        self._note(d.sid, "Cancelled", GRAY_TEXT, 1.5)
        self._refresh(d.sid)
        self._resume_auto()

    # ---------------------------------------------------------------- controller
    def _on_pad(self, kind: str, slot: int, now: float) -> None:
        """The controller's Xbox button, a press or a hold (docs/design.md):
        - while I dictate: a press sends, a hold cancels;
        - in the menu: a press picks the next orb, a double press plays it,
          a hold talks to it;
        - while an answer plays: a press stops it, a hold answers it;
        - otherwise: a hold answers the orb I heard last, and a press opens
          the menu (a double press plays the orb it selects).
        The controller rumbles to confirm what can't be seen."""
        d = self.dictation
        if d is not None:
            if kind == "press" and d.phase != "transcribing" and d.worker is not None:
                log.info("controller: send")
                self.send_dictation()
                self.pad.rumble(slot, "sent", now)
            elif kind == "hold":
                log.info("controller: cancel")
                self.cancel_dictation()
                self.pad.rumble(slot, "cancelled", now)
            return
        if self.pad_menu.is_open:
            self.pad_until = now + MENU_IDLE_S
            if kind == "hold":
                if self.pad_sel:
                    self._pad_talk(self.pad_sel, slot, now)
            elif self.taps.press(now) == "double":
                self._pad_skip = False
                self._pad_listen()
            return
        if self.voices:
            sid = next(iter(self.voices))
            if kind == "press":
                self.player.fade_out(self.voices[sid], 0.5)
            else:
                self._pad_answer(sid, slot, now)
            return
        if kind == "hold":
            sid = self._last_heard()
            if sid is not None:
                self._pad_answer(sid, slot, now)
                return
        self._pad_open(now)  # nothing heard yet: the hold opens the menu, like a press
        if kind == "press" and self.pad_menu.is_open:
            self.taps.press(now)
            self._pad_skip = True

    def _pad_order(self) -> list[str]:
        """The most recently active orb first; ties as they sit on screen, left to right."""

        def key(sid: str) -> tuple[float, float, float]:
            center = self.orbs[sid].center_global()
            return -float(self.state.get(sid).get("active", 0)), center.x(), center.y()

        return sorted(self.orbs, key=key)

    def _pad_current(self) -> list[str]:
        """The open menu keeps its order: orbs gone drop out, new ones join at the end."""
        kept = [sid for sid in self.pad_frozen if sid in self.orbs]
        return kept + [sid for sid in self._pad_order() if sid not in kept]

    def _pad_rows(self, order: list[str]) -> list[Row]:
        rows = []
        for sid in order:
            orb = self.orbs[sid]
            rows.append(Row(sid, self._title(sid), orb.mode, orb.colours))
        return rows

    def _pad_open(self, now: float) -> None:
        order = self._pad_order()
        if not order:
            return
        self.pad_frozen = order
        ready = [sid for sid in order if self.orbs[sid].mode == "ready"]  # the newest answer first
        self.pad_sel = ready[0] if ready else self.pad_last if self.pad_last in order else order[0]
        self.pad_until = now + MENU_IDLE_S
        self.taps.reset()
        self._pad_skip = False
        self.pad_menu.open(self._pad_rows(order), self.pad_sel)
        log.info("controller: menu")

    def _pad_close(self) -> None:
        self.pad_menu.close_soft()
        self.taps.reset()
        self._pad_skip = False

    def _pad_menu_tick(self, now: float) -> None:
        if not self.pad_menu.is_open:
            return
        order = self._pad_current()
        if not order or now > self.pad_until:
            self._pad_close()
            return
        if self.pad_sel not in order:
            self.pad_sel = order[0]
        if self.taps.due(now) == "single":
            if self._pad_skip:
                self._pad_skip = False
            else:
                self.pad_sel = order[(order.index(self.pad_sel) + 1) % len(order)]
        self.pad_menu.set_rows(self._pad_rows(order), self.pad_sel)

    def _pad_listen(self) -> None:
        sid = self.pad_sel
        self._pad_close()
        orb = self.orbs.get(sid) if sid else None
        if orb is not None:
            self.pad_last = sid
            log.info("controller: listen to %s", sid)
            self._play_or_stop(orb, delay_ms=0)

    def _pad_talk(self, sid: str, slot: int, now: float) -> None:
        self._pad_close()
        orb = self.orbs.get(sid)
        if orb is None:
            return
        self.pad_last = sid
        self.begin_dictation(orb)  # it stops any playback
        if self.dictation is not None and self.dictation.sid == sid:
            self.dictation.by_pad = True
            self.pad.rumble(slot, "listening", now)
            log.info("controller: talk to %s", sid)

    def _pad_answer(self, sid: str, slot: int, now: float) -> None:
        """Talk without the menu: the orb's name shows a moment at the right edge,
        so I know where my words go before I speak."""
        self._pad_talk(sid, slot, now)
        d = self.dictation
        if d is not None and d.sid == sid and d.by_pad:
            self.pad_menu.flash(self._pad_rows([sid]), sid)

    def _last_heard(self) -> str | None:
        """The orb whose answer I heard last: by a click, the controller or auto speak."""
        heard = [(float(self.state.get(sid).get("listened", 0)), sid) for sid in self.orbs]
        heard = [entry for entry in heard if entry[0] > 0]
        return max(heard)[1] if heard else None

    def _check_click_away(self) -> None:
        """While listening, a new left click anywhere but on the orb cancels."""
        down = native.left_button_down()
        if down is None:  # unknown on this system: right-click or drag away cancels
            return
        pressed_now = down and not self._button_was_down
        self._button_was_down = down
        d = self.dictation
        if not pressed_now or d is None or d.by_pad or d.phase not in ("starting", "listening"):
            return
        orb = self.orbs.get(d.sid)
        bar = self.tags.get(d.sid)
        if bar is not None and bar.contains_global(QPointF(QCursor.pos())):
            return  # its bar's own buttons: cancel, queue, send
        if orb is not None and not orb.holding and not orb.contains(QPointF(QCursor.pos())):
            log.info("click away from the orb")
            self.cancel_dictation()

    def _current(self, run: int) -> Listening | None:
        return self.dictation if self.dictation and self.dictation.run == run else None

    def _on_heard_started(self, run: int) -> None:
        d = self._current(run)
        if d and d.phase == "starting":
            d.phase = "listening"

    def _on_heard_partial(self, run: int, text: str) -> None:
        d = self._current(run)
        if d:
            d.partial = text

    def _on_heard_final(self, run: int, text: str, seconds: float) -> None:
        d = self._current(run)
        if d is None:
            return
        self.dictation = None
        orb = self.orbs.get(d.sid)
        if orb:
            orb.rendering = False
        self._log_transcript(d.sid, text, seconds)
        self._keep_said(d.sid, text, getattr(d.worker, "audio", None))
        session = self.folder.sessions.get(d.sid)
        if d.queued and text.strip() and session is not None and self._keeps_notes(session):
            self._write_note(d.sid, {"kind": "said", "text": text, "queued": True})
            self._note(d.sid, "Kept for your next prompt", GRAY_TEXT, 3)
            log.info("queued for %s", d.sid)
        else:
            self._deliver(d.sid, text, as_note=d.as_note or d.queued)
        self._refresh(d.sid)
        self._resume_auto()

    def _on_heard_error(self, run: int, message: str) -> None:
        d = self._current(run)
        if d is None:
            return
        self.dictation = None
        orb = self.orbs.get(d.sid)
        if orb:
            orb.rendering = False
            orb.holding = False
        log.warning("dictation failed: %s", message)
        self._note(d.sid, message, GRAY_TEXT, 5)
        self.player.play(self.alert, 0.8, tag="alert")
        self._refresh(d.sid)

    SAID_KEEP = 60  # per orb: more than its 40 exchanges hold
    SAID_DAYS = 30

    def _keep_said(self, sid: str, text: str, audio) -> None:
        """A dictation's recording, kept with its words: when it becomes my message, the phone shows it as a
        voice message, as the ones I record there (Bastien, 27/12/2026: "why is it a regular text message?")."""
        if audio is None or not len(audio) or not text.strip():
            return
        try:
            folder = paths.SAID / sid
            folder.mkdir(parents=True, exist_ok=True)
            now = int(time.time() * 1000)
            said_id = f"{now}-{uuid.uuid4().hex[:6]}"
            samples = np.asarray(audio, dtype=np.float32)
            pcm = (np.clip(samples, -1.0, 1.0) * 32767).astype("<i2")
            part = folder / f"{said_id}.wav.part"
            with wave.open(str(part), "wb") as out:
                out.setnchannels(1)
                out.setsampwidth(2)
                out.setframerate(STT_RATE)
                out.writeframes(pcm.tobytes())
            part.replace(folder / f"{said_id}.wav")
            shape = voice_shape(samples, STT_RATE)
            write_json(folder / f"{said_id}.json", {"id": said_id, "text": text.strip(), "at": now,
                                                    "ms": shape.get("voiceMs", 0), "peaks": shape.get("peaks", [])})
            kept = sorted(folder.glob("*.json"))
            old_cut = now - self.SAID_DAYS * 86_400_000
            for meta in kept[:-self.SAID_KEEP] + [m for m in kept if int(m.stem.split("-")[0]) < old_cut]:
                meta.unlink(missing_ok=True)
                meta.with_suffix(".wav").unlink(missing_ok=True)
            self._said_cache.pop(sid, None)
        except (OSError, ValueError):
            log.exception("keeping a dictation's recording")

    _said_cache: dict[str, tuple[float, list[dict]]] = {}

    def _said(self, sid: str) -> list[dict]:
        """My kept dictations for an orb, oldest first (read again when the folder changes)."""
        folder = paths.SAID / sid
        try:
            stamp = folder.stat().st_mtime
        except OSError:
            return []
        cached = self._said_cache.get(sid)
        if cached and cached[0] == stamp:
            return cached[1]
        metas = [m for m in (read_json(p) for p in sorted(folder.glob("*.json"))) if isinstance(m, dict) and m.get("id")]
        self._said_cache[sid] = (stamp, metas)
        return metas

    @staticmethod
    def _squash(text: str) -> str:
        return re.sub(r"[^\w]+", " ", text.lower()).strip()

    def _said_for(self, sid: str, prompt: str, before_ms: int = 0) -> dict:
        """The voice of a prompt I dictated on the laptop, as the phone draws a voice message: its id, length
        and wave; {} for one I typed, or one with more than my words in it."""
        words = self._squash(prompt)
        if not words:
            return {}
        for meta in reversed(self._said(sid)):
            if before_ms and int(meta.get("at", 0)) > before_ms:
                continue
            said = self._squash(str(meta.get("text", "")))
            if said == words or (len(prompt) >= self.PROMPT_KEEP and said.startswith(words)):  # cut at PROMPT_KEEP
                return {"promptVoice": meta["id"], "promptMs": int(meta.get("ms", 0)), "promptPeaks": meta.get("peaks", [])}
        return {}

    def said_audio(self, sid: str, said_id: str) -> bytes | None:
        """A kept dictation's recording, as WAV (GET /api/orbs/<id>/said/<said>/audio)."""
        if not re.fullmatch(r"\d{10,16}-[0-9a-f]{6}", said_id):
            return None
        path = paths.SAID / sid / f"{said_id}.wav"
        try:
            return path.read_bytes()
        except OSError:
            return None

    def _log_transcript(self, sid: str, text: str, seconds: float) -> None:
        line = f"{datetime.now().isoformat(timespec='seconds')}\t{sid}\t{seconds:.1f}s\t{text}\n"
        try:
            with open(paths.LOGS / "transcripts.log", "a", encoding="utf-8") as fh:
                fh.write(line)
        except OSError:
            log.exception("transcript log")

    def _deliver(self, sid: str, text: str, as_prompt: bool = False, as_note: bool = False) -> None:
        """Hands the text to the session's bridge, which submits it as my
        prompt; a bridge that can't goes through the clipboard. as_prompt: a
        prompt even while a turn runs (it then waits for its turn), not a note.
        as_note: a note even if the turn has ended (a dictation begun while it ran)."""
        if not text.strip():
            self._note(sid, "Nothing heard", GRAY_TEXT, 3)
            return
        session = self.folder.sessions.get(sid)
        if session is None or session.dictation != "inbox":
            QGuiApplication.clipboard().setText(text)
            self._open_session(session)
            self._note(sid, f"Copied · paste it with {PASTE_KEY}", GRAY_TEXT, 6)
            log.info("dictation for %s copied to the clipboard", sid)
            return
        if not as_prompt and (self._takes_note(session) or (as_note and self._keeps_notes(session))):
            self._keep_note(sid, text)
            return
        pending = paths.INBOX / f"{sid}.json"
        waiting = read_json(pending) if pending.exists() else None
        if isinstance(waiting, dict) and str(waiting.get("text") or "").strip():
            # not picked up yet (the bridge looks every second): one prompt with both, none lost
            text = f"{str(waiting['text']).rstrip()}\n\n{text}"
        delivery_id = uuid.uuid4().hex
        write_json(pending, {"id": delivery_id, "text": text, "at": int(time.time() * 1000)})
        self.deliveries[sid] = (delivery_id, text, time.monotonic() + DELIVERY_TIMEOUT_S)
        self._note(sid, "Sending…", GRAY_TEXT, DELIVERY_TIMEOUT_S + 1)

    @staticmethod
    def _keeps_notes(session: Session) -> bool:
        """Whether the session's bridge can carry notes to my next prompt."""
        return session.dictation == "inbox" and session.keeps_notes

    @staticmethod
    def _takes_note(session: Session) -> bool:
        """While a turn runs, what I say waits for my next prompt (if the bridge can)."""
        return session.dictation == "inbox" and session.keeps_notes and session.working

    def _keep_note(self, sid: str, text: str) -> None:
        self._write_note(sid, {"kind": "said", "text": text})
        self._note(sid, "Kept for your next prompt", GRAY_TEXT, 3)
        log.info("note kept for %s", sid)

    _last_note = 0  # note names keep their order, even several within a millisecond
    _note_ids: dict[str, str] = {}  # each orb's newest note: the phone keeps it, to remove it from the queue later

    @classmethod
    def _write_note(cls, sid: str, item: dict) -> None:
        folder = paths.NOTES / sid
        folder.mkdir(parents=True, exist_ok=True)
        now = max(int(time.time() * 1000), cls._last_note + 1)
        cls._last_note = now
        name = f"{now}-{uuid.uuid4().hex[:6]}"
        write_json(folder / f"{name}.json", {**item, "at": now})
        cls._note_ids[sid] = name

    def last_note_id(self, sid: str) -> str:
        """The note just written for this orb (what the phone sent and the queue kept)."""
        return self._note_ids.get(sid, "")

    def phone_remove_note(self, sid: str, note_id: str) -> str:
        """One thing queued for the next prompt, removed from the phone (its card's ✕)."""
        if not re.fullmatch(r"\d{10,16}-[0-9a-f]{6}", note_id):
            return "gone"
        path = paths.NOTES / sid / f"{note_id}.json"
        if not path.is_file():
            return "gone"  # it went with a prompt meanwhile, or was cleared
        path.unlink(missing_ok=True)
        log.info("phone: removed a queued note of %s", sid)
        if sid in self.orbs:
            self._refresh(sid)
        return "removed"

    def note_count(self, sid: str) -> int:
        return len(self.staged(sid))

    def staged(self, sid: str) -> list[tuple[Path, dict]]:
        """Everything waiting for my next prompt, oldest first: notes I said,
        and what I dropped or pasted (files, images, links, text)."""
        folder = paths.NOTES / sid
        if not folder.is_dir():
            return []
        items = []
        for path in sorted(folder.glob("*.json")):
            data = read_json(path)
            if isinstance(data, dict):
                items.append((path, data))
        return items

    def remove_staged(self, path: Path) -> None:
        path.unlink(missing_ok=True)

    # staged context: dropped on an orb or pasted in its reply box --------------
    def can_stage(self, sid: str) -> bool:
        session = self.folder.sessions.get(sid)
        return session is not None and session.dictation == "inbox" and session.keeps_notes

    def stage(self, sid: str, mime: QMimeData) -> int:
        """Files, images, links or text, kept for my next prompt; how many."""
        if not self.can_stage(sid):
            return 0
        items = self._items_from(sid, mime)
        for item in items:
            self._write_note(sid, item)
        if items:
            self._note(sid, "Attached · goes with your next prompt", GRAY_TEXT, 2.5)
            log.info("staged %d item(s) for %s", len(items), sid)
        return len(items)

    @staticmethod
    def _items_from(sid: str, mime: QMimeData) -> list[dict]:
        urls = list(mime.urls()) if mime.hasUrls() else []
        files = [os.path.normpath(u.toLocalFile()) for u in urls if u.isLocalFile() and u.toLocalFile()]
        links = [u.toString() for u in urls if u.scheme() in ("http", "https")]
        items: list[dict] = [{"kind": "file", "path": path, "text": f"Attached file: {path}"} for path in files]
        if not files and mime.hasImage():  # an image without a file: saved as one
            image = QImage(mime.imageData())
            if not image.isNull():
                folder = paths.ATTACHMENTS / sid
                folder.mkdir(parents=True, exist_ok=True)
                path = folder / f"image-{datetime.now():%Y%m%d-%H%M%S}-{uuid.uuid4().hex[:4]}.png"
                if image.save(str(path), "PNG"):
                    items.append({"kind": "file", "path": str(path), "image": True, "text": f"Attached image: {path}"})
        elif not files:
            items += [{"kind": "link", "url": url, "text": f"Attached link: {url}"} for url in links]
        if not items and mime.hasText():
            text = mime.text().strip()
            if re.fullmatch(r"https?://\S+", text):
                items.append({"kind": "link", "url": text, "text": f"Attached link: {text}"})
            elif text:
                items.append({"kind": "text", "text": text})
        return items

    @staticmethod
    def stage_label(item: dict) -> str:
        """A short name for a chip or the card: the file's name, the link's
        address, the first words of a text or a note."""
        kind = item.get("kind", "said")
        if kind == "file":
            return Path(str(item.get("path", ""))).name or "file"
        if kind == "link":
            url = QUrl(str(item.get("url", "")))
            label = (url.host().removeprefix("www.") + url.path()).rstrip("/") or url.toString()
            return label if len(label) <= 32 else label[:31] + "…"
        text = " ".join(str(item.get("text", "")).split())
        short = text if len(text) <= 26 else text[:25] + "…"
        return f"“{short}”" if kind == "text" else f"note: {short}"

    def _clean_attachments(self) -> None:
        """Saved images are kept two weeks: the agent opens them after the prompt went."""
        cutoff = time.time() - 14 * 86400
        for path in paths.ATTACHMENTS.glob("*/*"):
            try:
                if path.is_file() and path.stat().st_mtime < cutoff:
                    path.unlink()
                elif path.is_dir() and path.name.endswith("-frames") and path.stat().st_mtime < cutoff:
                    shutil.rmtree(path, ignore_errors=True)  # a video's still frames
            except OSError:
                pass

    def clear_notes(self, sid: str) -> None:
        for note in (paths.NOTES / sid).glob("*.json"):
            note.unlink(missing_ok=True)
        log.info("notes cleared for %s", sid)

    def _check_deliveries(self) -> None:
        for failed in paths.INBOX.glob("*.failed.json"):
            data = read_json(failed) or {}
            failed.unlink(missing_ok=True)
            sid = failed.name[: -len(".failed.json")]
            self.deliveries.pop(sid, None)
            self._delivery_failed(sid, str(data.get("text", "")), str(data.get("error", "")))
        for sid, (delivery_id, text, deadline) in list(self.deliveries.items()):
            pending = paths.INBOX / f"{sid}.json"
            if not pending.exists():
                del self.deliveries[sid]
                self._note(sid, "Sent", GRAY_TEXT, 1.5)
                log.info("dictation delivered to %s", sid)
            elif time.monotonic() > deadline:
                del self.deliveries[sid]
                pending.unlink(missing_ok=True)
                self._delivery_failed(sid, text, "the session did not pick it up")

    def _delivery_failed(self, sid: str, text: str, why: str) -> None:
        """Never lose a word: the text goes to the clipboard, with an alert."""
        if text:
            QGuiApplication.clipboard().setText(text)
        log.warning("dictation not delivered to %s: %s", sid, why)
        self.player.play(self.alert, 0.8, tag="alert")
        self._note(sid, "Couldn't send · copied to the clipboard", CORAL_TEXT, 6)

    def _note(self, sid: str, text: str, color: QColor, seconds: float) -> None:
        self.notes[sid] = Note(text, color, time.monotonic() + seconds)

    # ---------------------------------------------------------------- input
    def orb_pressed(self, orb: Orb) -> None:
        """A press may become a click that plays: wake the sound output now, so
        the click delay is spent waking the device instead of the first words."""
        session = self.folder.sessions.get(orb.sid)
        if session is not None and not (session.working and not session.waiting):
            self.player.warm()

    def orb_double_clicked(self, orb: Orb) -> None:
        """The first click's playback, still waiting, gives way to the reply box."""
        orb.pending_play = False
        orb.rendering = False
        self.want_play.pop(orb.sid, None)
        self.open_reply(orb)

    def open_reply(self, orb: Orb) -> None:
        sid = orb.sid
        session = self.folder.sessions.get(sid)
        if session is None or self.dictation is not None:
            return
        voice = self.voices.get(sid)
        if voice is not None:  # reading silently: this orb stops talking
            self.player.fade_out(voice, 0.3)
        item = self.item_for(session)
        summary = item.text if item else self.state.get(sid).get("lastSpoken", "")
        if item is not None and self.state.get(sid).get("heard") != item.key:
            self.state.set(sid, heard=item.key, lastSpoken=item.text, seen=time.time())  # read counts as heard
            self.state.save()
            self._refresh(sid)
        status = "Working · what you send waits as a note for your next prompt" if self._takes_note(session) else ""
        draft = str(self.state.get(sid).get("draft") or "")
        self.reply_box.open_for(orb, self._title(sid), status, summary, draft)
        log.info("reply box for %s", sid)

    def reply_send(self, sid: str, text: str) -> None:
        if sid in self.orbs and text.strip():
            log.info("typed reply for %s", sid)
            self._deliver(sid, text.strip())

    def reply_draft(self, sid: str, text: str) -> None:
        if self.state.get(sid).get("draft", "") != text:
            self.state.set(sid, draft=text)
            self.state.save()

    # the phone (phone.py): what it asks runs here, on the Qt thread -------------
    def phone_orbs(self) -> list[dict]:
        out = []
        latest = self.artifacts.latest()
        for sid in self._pad_order():  # the most recently active first
            orb, session = self.orbs[sid], self.folder.sessions.get(sid)
            if session is None:
                continue
            item = self.item_for(session)
            new = item is not None and item.key != self.state.get(sid).get("heard")
            if session.waiting:
                state = "waiting"
            elif session.working:
                state = "working"
            else:
                state = "new" if new else ("working" if session.agents else "idle")
            out.append({
                "id": sid,
                "title": self._title(sid),
                "colors": [c.name() for c in orb.colours],  # a world's own accent, else its palette
                "state": state,
                "summary": item.text if item else str(self.state.get(sid).get("lastSpoken", "")),
                "lastPrompt": self.phone_prompt(session),
                **self._said_for(sid, self.phone_prompt(session)),  # dictated here: a voice message on the phone
                "promptAt": session.turn_prompt_at if session.prompts_per_turn else session.prompt_at,  # epoch ms
                "staged": self.note_count(sid),
                "notes": self._takes_note(session),
                "active": int(float(self.state.get(sid).get("active", 0))),  # epoch s: the list's time
                "voice": self.voice_id(item.render_key) if item else "",  # the phone keeps it under this name
                # a new answer whose voice is still being made: the phone shows it as still at work until it
                # can be heard, as the laptop's orb does (a voice that failed counts as ready: shown as text)
                "voiceReady": state != "new" or item is None or item.render_key in self.audio.get(sid, {})
                or self.render_failed.get(sid) == item.render_key,
                # for its profile on the phone
                "name": str(self.state.get(sid).get("name") or ""),  # the name I gave it, if any
                "palette": orb.color_name,
                "theme": self._theme_for(sid),  # clouds, spiral or space:<design>/<variant>, as on the laptop
                "folder": session.folder,
                "agent": session.agent,
                "since": int(session.pid_started or 0),  # epoch s: when its session started
                "artifact": self.artifacts.public(latest[sid]) if sid in latest else None,  # its newest
                "doing": self._doing(session) if state == "working" else None,
            })
        return out

    def phone_artifacts(self, sid: str = "") -> list[dict]:
        """What the orbs sent to the phone, newest first, each with its orb's
        name and colours as they are now (or as they were, for an orb gone)."""
        out = []
        for meta in self.artifacts.all(sid):
            item = self.artifacts.public(meta)
            orb = self.orbs.get(meta["sid"])
            if orb is not None:
                item["title"] = self._title(meta["sid"])
                item["colors"] = [c.name() for c in orb.colours]
            out.append(item)
        return out

    def phone_palettes(self) -> list[dict]:
        """The colours an orb can take, in the palette set chosen on the laptop."""
        return [{"name": name, "colors": list(look.PALETTES[name])} for name in self._colors()]

    def phone_look(self, sid: str, name: str) -> str:
        """The look chosen for one orb on the phone, kept across restarts and over the Theme menu: clouds,
        spiral, space (its own world, as the second roll gives it) or space:<design>/<variant>."""
        orb = self.orbs.get(sid)
        if orb is None:
            return "gone"
        if name == "space":
            current = self._theme_for(sid)
            name = current if current.startswith("space:") else self._world_for(sid)
        if not self._valid_look(name):
            return "unknown"
        self.state.set(sid, look=name)
        self.state.save()
        orb.set_theme(name)
        log.info("look of %s: %s (from the phone)", sid, name)
        return "set"

    def orb_settings(self, sid: str) -> dict:
        """An orb's own settings, as an agent reads them (GET /api/orbs/<id>/settings)."""
        saved = self.state.get(sid)
        orb = self.orbs.get(sid)
        opacity = orb.opacity if orb is not None else float(saved.get("opacity", 1.0) or 1.0)
        return {
            "fx": {name: self.effects(sid).get(name, 0) for name in EFFECTS},
            "light": self.light_voice(sid),
            "voice": self.orb_voice(sid),
            "autospeak": bool(saved.get("autospeak")),
            "size": int(orb.diameter) if orb is not None else int(saved.get("size") or look.DEFAULT_SIZE),
            "transparency": round((1 - opacity) * 100),
            "keepCard": int(saved.get("linger", 0) or 0),
            "colour": orb.color_name if orb is not None else str(saved.get("color") or ""),
            "look": str(saved.get("look") or ""),
            "name": str(saved.get("name") or ""),
            "names": self.show_names,  # these two are the app's, for every orb
            "greyWorking": self.grey_working,
            "hold": self.hold_base,
            "cardFolder": self.card_folder,
            "listenStatus": self.listen_status,
            "liveLines": self.live_lines,
        }

    def phone_settings(self, sid: str, changes: dict) -> dict:
        """Changes an orb's settings without its menu, for an agent (Bastien works by voice: "cave at 40" is
        enough; POST /api/orbs/<id>/settings): any of fx {radio, cave: 0 to 100, 0 off}, light, voice (an English
        Kokoro voice such as bf_emma, "" back to the usual ones), autospeak,
        size (pt: the nearest of the menu's), transparency (0 to 80 %), keepCard (0 to 30 s), colour, look, name;
        and for every orb at once: names (each orb's name kept under it), greyWorking (grey while its agent works),
        hold (ms a press is held before the orb listens), cardFolder, listenStatus, liveLines (0 to 10, "all").
        A sleeping orb takes the voice settings; the rest wait for it to be awake. Returns what was applied,
        what was refused, and the settings now."""
        orb = self.orbs.get(sid)
        if orb is None and sid not in self.state.sessions:
            return {"result": "gone"}

        def on(value) -> bool:
            return value.strip().lower() in ("on", "true", "yes", "1") if isinstance(value, str) else bool(value)

        applied: list[str] = []
        refused: list[str] = []
        for key, value in (changes or {}).items():
            try:
                if key == "fx" and isinstance(value, dict):
                    for name, strength in value.items():
                        if name in EFFECTS:
                            self.set_effect(sid, name, int(strength))
                            applied.append(f"fx.{name}")
                        else:
                            refused.append(f"fx.{name}")
                elif key == "light":
                    self.set_light(sid, on(value))
                    applied.append(key)
                elif key == "voice":
                    name = str(value or "").strip().lower()
                    if name in ("", "default", "off", "none", "usual"):
                        self.set_voice(sid, "usual")
                        applied.append(key)
                    elif name == "random":  # another of the favourites
                        picked = self._random_voice(sid)
                        (applied if picked else refused).append(key)
                        if picked:
                            self.set_voice(sid, picked)
                    elif known_voice(name):
                        self.set_voice(sid, name)
                        applied.append(key)
                    else:
                        refused.append(key)
                elif key == "autospeak":
                    self.state.set(sid, autospeak=on(value))
                    self.state.save()
                    applied.append(key)
                elif key == "size" and orb is not None:
                    self._resize(orb, min(look.SIZES, key=lambda s: abs(s - int(value))))
                    applied.append(key)
                elif key == "transparency" and orb is not None:
                    self.set_opacity(orb, 1 - max(0, min(80, int(value))) / 100)
                    applied.append(key)
                elif key == "keepCard" and orb is not None:
                    self.set_linger(orb, max(0, min(30, int(value))))
                    applied.append(key)
                elif key == "colour":
                    (applied if self.phone_colour(sid, str(value)) == "set" else refused).append(key)
                elif key == "look":
                    (applied if self.phone_look(sid, str(value)) == "set" else refused).append(key)
                elif key == "name" and orb is not None:
                    self.rename(sid, str(value))
                    applied.append(key)
                elif key == "names":  # every orb's
                    self.set_names(on(value))
                    applied.append(key)
                elif key == "greyWorking":  # every orb's
                    self.set_grey_working(on(value))
                    applied.append(key)
                elif key == "hold":  # every orb's, in ms
                    self.set_hold(int(value))
                    applied.append(key)
                elif key == "cardFolder":  # every orb's
                    self.set_card(folder=on(value))
                    applied.append(key)
                elif key == "listenStatus":  # every orb's
                    self.set_card(status=on(value))
                    applied.append(key)
                elif key == "liveLines":  # every orb's: 0 none, "all" as many as fit
                    all_ = isinstance(value, str) and value.strip().lower() in ("all", "every", "max")
                    self.set_card(lines=self.LIVE_ALL if all_ else int(value))
                    applied.append(key)
                else:
                    refused.append(key)
            except (TypeError, ValueError):
                refused.append(key)
        if applied:
            log.info("settings of %s: %s", sid, ", ".join(applied))
        return {"result": "set" if applied else "unchanged", "applied": applied, "refused": refused,
                "settings": self.orb_settings(sid)}

    def phone_rename(self, sid: str, name: str) -> str:
        if sid not in self.orbs:
            return "gone"
        self.rename(sid, name)
        return "renamed"

    def phone_colour(self, sid: str, name: str) -> str:
        orb = self.orbs.get(sid)
        if orb is None:
            return "gone"
        if name not in self._colors():
            return "unknown"
        if name != orb.color_name:
            orb.set_color(name)
            self.state.set(sid, color=name)
            self.state.save()
            log.info("colour of %s: %s (from the phone)", sid, name)
        return "set"

    def phone_clear_notes(self, sid: str) -> str:
        if sid not in self.orbs:
            return "gone"
        self.clear_notes(sid)
        return "cleared"

    # sleeping orbs: their thread is closed; waking reopens it in the Claude app -----------------
    def asleep(self) -> list[dict]:
        """The orbs whose session is closed, the most recently active first: what
        the wake page lists. `wake`: the Claude app has a link to its thread."""
        if time.monotonic() - self._threads_at > 10:  # the Claude app's records, read again now and then
            self._threads, self._threads_at = wake.threads(), time.monotonic()
        threads = self._threads
        latest = self.artifacts.latest()  # a sleeping orb's chat still shows the files it sent
        out = []
        for path in paths.JOINED.glob("*.json"):
            sid = path.stem
            if sid in self.orbs:
                continue
            saved = self.state.get(sid)
            thread = threads.get(sid) or {}
            joined = read_json(path) or {}
            name = saved.get("name") if isinstance(saved.get("name"), str) else ""
            folder = os.path.basename(str(joined.get("cwd") or "").rstrip("\\/"))
            colour = saved.get("color") if saved.get("color") in look.PALETTES else "blue"
            out.append({
                "id": sid,
                "title": (name or "").strip() or thread.get("title") or folder or "Agent session",
                "colors": list(space.world(self._theme_for(sid)).accent) if space.world(self._theme_for(sid))
                else [c.name() for c in look.palette(colour)],
                "theme": self._theme_for(sid),
                "summary": str(saved.get("lastSpoken") or ""),
                "active": int(float(saved.get("active") or saved.get("seen") or 0)),  # epoch s
                "folder": folder,
                "wake": bool(thread.get("local")),
                "archived": bool(thread.get("archived")),
                "waking": self.waker.waking(sid),
                "artifact": self.artifacts.public(latest[sid]) if sid in latest else None,  # its newest
            })
        out.sort(key=lambda o: -o["active"])
        return out

    def phone_wake(self, sid: str) -> str:
        if sid in self.orbs:
            return "awake"
        if not (paths.JOINED / f"{sid}.json").exists():
            return "gone"
        thread = wake.threads().get(sid)
        if not thread or not thread.get("local"):
            return "no link"  # not a thread of the Claude app (a terminal session): reopen it there
        self.waker.wake(sid, thread["local"])
        log.info("waking %s (thread %s)", sid, thread["local"])
        return "waking"

    def phone_wake_all(self) -> int:
        """Every sleeping orb with a link, archived threads left out, one every few
        seconds: each opened thread brings the Claude app's window to it."""
        todo = [o["id"] for o in self.asleep() if o["wake"] and not o["archived"] and not o["waking"]]
        for n, sid in enumerate(todo):
            self.waker.asked[sid] = time.time()  # shown as waking at once
            QTimer.singleShot(int(n * wake.Waker.GAP_S * 1000), lambda sid=sid: self.phone_wake(sid))
        log.info("waking %d orbs", len(todo))
        return len(todo)

    # a new orb from the phone: a new session, started by an awake orb's bridge ---------------
    def phone_folders(self) -> list[dict]:
        """The project folders the orbs and the Claude app's sessions worked in, the latest
        first: where a new orb may start."""
        found: dict[str, tuple[float, str]] = {}
        for active, cwd in wake.folders():  # the Claude app's sessions, orbs or not
            if os.path.isdir(cwd):
                found[os.path.normcase(os.path.normpath(cwd))] = (active, cwd)
        for path in paths.JOINED.glob("*.json"):
            joined = read_json(path) or {}
            cwd = str(joined.get("cwd") or "").strip()
            if not cwd or not os.path.isdir(cwd):
                continue
            saved = self.state.get(path.stem)
            active = float(saved.get("active") or saved.get("seen") or 0) or float(joined.get("at") or 0) / 1000
            key = os.path.normcase(os.path.normpath(cwd))
            if active >= found.get(key, (-1.0, ""))[0]:
                found[key] = (active, cwd)
        ordered = sorted(found.values(), key=lambda item: -item[0])
        return [{"path": cwd, "name": os.path.basename(cwd.rstrip("\\/")) or cwd} for _, cwd in ordered]

    def _start_host(self) -> str | None:
        """An awake orb whose bridge can start sessions in the Claude app: an idle one first."""
        best: tuple[int, float, str] | None = None
        for sid in self.orbs:
            session = self.folder.sessions.get(sid)
            if session is None or not session.raw.get("starts"):
                continue
            rank = (0 if session.working else 1, float(self.state.get(sid).get("active") or 0), sid)
            if best is None or rank > best:
                best = rank
        return best[2] if best else None

    def phone_new_orb(self, folder: str, name: str, text: str) -> dict:
        """A new session with its own orb, asked from the phone. The Claude app starts sessions
        only from one of its own, so an awake orb's bridge asks it (requests/<that orb>.json);
        with none awake, the latest sleeping one is woken first and asks once it is back."""
        folder = folder.strip()
        if folder and not os.path.isdir(folder):
            return {"result": "no folder"}
        host = self._start_host()
        woken = False
        if host is None:
            sleeping = [o["id"] for o in self.asleep() if o["wake"] and not o["archived"]]
            if not sleeping:
                return {"result": "no host"}
            host = sleeping[0]
            if self.phone_wake(host) not in ("waking", "awake"):
                return {"result": "cannot wake"}
            woken = True
        rid = uuid.uuid4().hex
        paths.REQUESTS.mkdir(parents=True, exist_ok=True)
        waiting = paths.REQUESTS / f"{host}.json"
        if waiting.exists() and time.time() - waiting.stat().st_mtime < 300:
            return {"result": "busy"}  # another one is being started through it: its outcome is not overwritten
        (paths.REQUESTS / f"{host}.done.json").unlink(missing_ok=True)
        request = {"id": rid, "folder": folder, "name": name.strip()[:60], "text": text.strip()[:20000],
                   "at": int(time.time() * 1000)}  # the bridge drops one that waited too long (a host that never woke)
        write_json(paths.REQUESTS / f"{host}.json", request)
        log.info("phone: new orb asked (in %s), through %s%s", folder or "its folder", host, " once awake" if woken else "")
        return {"result": "asked", "id": rid, "host": host, "waking": woken}

    @staticmethod
    def new_orb_outcome(host: str, rid: str) -> dict | None:
        """What the bridge reported for that request, once it has (None: not yet)."""
        done = read_json(paths.REQUESTS / f"{host}.done.json")
        if not isinstance(done, dict) or done.get("id") != rid:
            return None
        (paths.REQUESTS / f"{host}.done.json").unlink(missing_ok=True)
        return done

    def phone_forget(self, sid: str) -> str:
        """A sleeping orb removed: its thread, when reopened, has no orb."""
        if sid in self.orbs:
            return "awake"
        (paths.JOINED / f"{sid}.json").unlink(missing_ok=True)
        self.clear_notes(sid)
        log.info("sleeping orb %s removed", sid)
        return "removed"

    def wake_page(self) -> None:
        """The wake page in the browser, at this laptop's Tailscale address."""
        address = self._phone_address()
        if address.startswith("https://"):
            QDesktopServices.openUrl(QUrl(address + "/#asleep"))
            log.info("wake page opened in the browser")

    def _login_page(self, tries: int = 0) -> None:
        """Started by Windows at login: the wake page opens if orbs are asleep,
        once Tailscale is up (it may start after the orb app)."""
        if not self.asleep():
            return
        if not self._phone_address().startswith("https://") and tries < 24:
            QTimer.singleShot(5000, lambda: self._login_page(tries + 1))
            return
        self.wake_page()

    def phone_history(self, sid: str) -> list[dict]:
        path = paths.HISTORY / f"{sid}.json"
        items = list((read_json(path) or {}).get("items", [])) if path.exists() else []
        out = []
        for e in items:
            prompt = self.clean_prompt(str(e.get("prompt") or ""))
            out.append({**e, "prompt": prompt, **self._voice_shape(sid, str(e.get("id") or ""), str(e.get("spoken") or "")),
                        **self._said_for(sid, prompt, int(e.get("at", 0) or 0) * 1000 + 5000)})
        return out

    @staticmethod
    def _doing(session: Session) -> dict | None:
        """What a working session is at, for the phone: the step of its task list under way
        (number of steps), the last thing it did, and the whole list (each step done, under way
        or to come)."""
        d = session.doing
        step, action = str(d.get("step") or "")[:200], str(d.get("action") or "")[:200]
        plan = [{"text": str(p.get("text") or "")[:160], "state": p.get("state")}
                for p in (d.get("plan") or [])[:20]
                if isinstance(p, dict) and p.get("state") in ("done", "now", "todo")]
        if not step and not action and not plan:
            return None
        number, steps = d.get("number"), d.get("steps")
        return {"step": step, "number": number if isinstance(number, int) else 0,
                "steps": steps if isinstance(steps, int) else 0, "action": action, "plan": plan}

    def _voice_shape(self, sid: str, key: str, text: str) -> dict:
        """An answer's voice length and wave, once its voice is made: the phone draws the answer
        as a voice message. Kept in memory: a voice once made doesn't change."""
        if not text:
            return {}
        for item in (self._item(key, text, sid), self._item("replay", text, sid)):
            vid = self.voice_id(item.render_key)
            if vid in self._shapes:
                return self._shapes[vid]
            samples = self.audio.get(sid, {}).get(item.render_key)
            if samples is None:
                kept = self._voice_file(item.render_key)
                if not kept.exists():
                    continue
                try:
                    samples = np.load(kept).astype(np.float32) / 32767.0
                except (OSError, ValueError):
                    continue
            if len(self._shapes) > 400:
                self._shapes.clear()
            self._shapes[vid] = voice_shape(samples, SPEECH_RATE)
            return self._shapes[vid]
        return {}

    def phone_audio(self, sid: str, entry: str = "", mark: bool = True) -> tuple[str, bytes | None]:
        """The answer's voice: ready (WAV), pending (being made), or none.
        With an entry id, an older answer from the history. mark=False: the
        phone fetches it ahead, it isn't heard yet."""
        if not mark and self.held_for(sid) > 0:  # fetched ahead for auto speak while I'm talking: after me
            return "pending", None
        session = self.folder.sessions.get(sid)
        if session is None or sid not in self.orbs:
            return self._asleep_audio(sid, entry)
        item = self.item_for(session)
        if entry and (item is None or item.key != entry):
            old = next((e for e in self.phone_history(sid) if e.get("id") == entry), None)
            item = self._item("replay", str(old.get("spoken", "")), sid) if old and old.get("spoken") else None
        if item is None:
            last = self.state.get(sid).get("lastSpoken")
            item = self._item("replay", last, sid) if last else None
        if item is None:
            return "none", None
        samples = self.audio.get(sid, {}).get(item.render_key)
        if samples is None:
            if self.render_failed.get(sid) == item.render_key:
                return "none", None
            self._ensure_audio(sid, item)
            return "pending", None
        if item.key != "replay" and mark:  # heard on the phone counts as heard
            self._heard_on_phone(sid, item)
        log.info("phone: %s %s", "played" if mark else "fetched ahead", sid)
        return "ready", wav_bytes(samples, SPEECH_RATE)

    def _asleep_audio(self, sid: str, entry: str) -> tuple[str, bytes | None]:
        """A sleeping orb's answer (entry, else its last): its voice as kept on disk, else made
        now (the orb needn't be awake for that)."""
        if not self._asleep(sid):
            return "none", None
        items = self.phone_history(sid)
        old = next((e for e in items if e.get("id") == entry), None) if entry else (items[-1] if items else None)
        spoken = str((old or {}).get("spoken") or "")
        if not spoken:
            return "none", None
        replay = self._item("replay", spoken, sid)
        for item in (self._item(str(old.get("id") or ""), spoken, sid), replay):
            samples = self.audio.get(sid, {}).get(item.render_key)
            kept = self._voice_file(item.render_key)
            if samples is None and kept.exists():
                try:
                    samples = np.load(kept).astype(np.float32) / 32767.0
                except (OSError, ValueError):
                    samples = None
            if samples is not None:
                log.info("phone: voice for %s (asleep)", sid)
                return "ready", wav_bytes(samples, SPEECH_RATE)
        self._ensure_audio(sid, replay)
        return "pending", None

    def _heard_on_phone(self, sid: str, item: Item) -> None:
        now = time.time()
        self.state.set(sid, heard=item.key, lastSpoken=item.text, seen=now, listened=now)
        self.state.save()
        self._refresh(sid)

    def phone_heard(self, sid: str, voice: str) -> str:
        """The phone played a voice it fetched ahead: that answer is heard."""
        session = self.folder.sessions.get(sid)
        item = self.item_for(session) if session else None
        if item is None or self.voice_id(item.render_key) != voice:
            return "stale"
        self._heard_on_phone(sid, item)
        log.info("phone: played %s (fetched ahead)", sid)
        return "heard"

    def phone_read(self, sid: str, voice: str) -> str:
        """The phone opened the orb's chat: its answer is read, which counts as
        heard (as in the laptop's reply box), so it is new nowhere any more."""
        session = self.folder.sessions.get(sid)
        item = self.item_for(session) if session else None
        if item is None or self.voice_id(item.render_key) != voice:
            return "stale"  # a newer answer came meanwhile: that one stays new
        if self.state.get(sid).get("heard") != item.key:
            self.state.set(sid, heard=item.key, lastSpoken=item.text, seen=time.time())
            self.state.save()
            self._refresh(sid)
            log.info("phone: read %s", sid)
        return "read"

    def _asleep(self, sid: str) -> bool:
        """An orb whose thread is closed: no session, but joined (its history and notes stay)."""
        return sid not in self.orbs and (paths.JOINED / f"{sid}.json").exists()

    def _deliver_asleep(self, sid: str, text: str, seconds: float, keep: bool) -> str:
        """A message for a sleeping orb: queued, it waits as a note (nothing to wake); sent, it
        wakes the orb (its thread reopens in the Claude app) and goes once the orb is back."""
        if not self._asleep(sid):
            return "gone"
        self._log_transcript(sid, text, seconds)  # typed too: kept somewhere until it reaches the orb
        if keep:
            self._write_note(sid, {"kind": "said", "text": text, "queued": True})
            log.info("phone: queued for %s (asleep)", sid)
            return "note"
        if sid in self._relays or sid in self._after_wake:  # already being woken: it goes once the orb is back
            texts, since = self._after_wake.get(sid, ([], time.time()))
            self._after_wake[sid] = ([*texts, text], since)
            return "waking"
        if self._relay(sid, text):
            return "waking"
        return self._wake_for(sid, text)

    def _wake_for(self, sid: str, text: str) -> str:
        """Its thread reopened in the Claude app; the message goes once the orb is back."""
        woke = self.phone_wake(sid)
        if woke not in ("waking", "awake"):
            self._keep_for_later(sid, [text], "it cannot wake")
            return "cannot wake"
        texts, since = self._after_wake.get(sid, ([], time.time()))
        self._after_wake[sid] = ([*texts, text], since)
        log.info("phone: waking %s for a message", sid)
        return "waking"

    def _relay_host(self) -> str | None:
        """An awake orb whose bridge can pass a message on to another thread (its relay slot free)."""
        best: tuple[int, float, str] | None = None
        for sid in self.orbs:
            session = self.folder.sessions.get(sid)
            if session is None or not session.raw.get("relays") or (paths.RELAY / f"{sid}.json").exists():
                continue
            rank = (0 if session.working else 1, float(self.state.get(sid).get("active") or 0), sid)
            if best is None or rank > best:
                best = rank
        return best[2] if best else None

    def _relay(self, sid: str, text: str) -> bool:
        """The message handed to an awake orb's bridge, which passes it on to the sleeping orb's
        thread with the Claude app's session tools: that starts the thread even with nobody at the
        computer (reopening it only starts it while its window stays in view). False: no one can."""
        local = (wake.threads().get(sid) or {}).get("local")
        host = self._relay_host() if local else None
        if host is None:
            return False
        rid = uuid.uuid4().hex
        paths.RELAY.mkdir(parents=True, exist_ok=True)
        (paths.RELAY / f"{host}.done.json").unlink(missing_ok=True)
        write_json(paths.RELAY / f"{host}.json", {"id": rid, "to": local, "text": text[:20000],
                                                  "at": int(time.time() * 1000)})
        self._relays[sid] = {"host": host, "id": rid, "text": text, "since": time.time()}
        self.waker.mark(sid)
        log.info("waking %s: its message passed on through %s", sid, host)
        return True

    def _check_relays(self) -> None:
        """Each message being passed on: done (the orb wakes by itself), or, if that bridge never
        took it or couldn't, its thread reopened instead and the message sent once it is back."""
        for sid, relay in list(self._relays.items()):
            host, asked = relay["host"], paths.RELAY / f"{relay['host']}.json"
            done = read_json(paths.RELAY / f"{host}.done.json")
            if isinstance(done, dict) and done.get("id") == relay["id"]:
                (paths.RELAY / f"{host}.done.json").unlink(missing_ok=True)
                del self._relays[sid]
                if done.get("ok"):
                    log.info("passed on to %s through %s: %s", sid, host, str(done.get("said") or "")[:200])
                    continue
                log.warning("could not pass on to %s through %s: %s", sid, host, str(done.get("error") or "")[:300])
            elif time.time() - relay["since"] > 15 and asked.exists():
                try:
                    asked.unlink()  # never taken (that orb went to sleep): nobody will now
                except FileNotFoundError:
                    continue  # taken just now: its outcome comes
                del self._relays[sid]
                log.warning("%s did not pass the message on to %s", host, sid)
            elif time.time() - relay["since"] > 120:
                del self._relays[sid]  # taken, no outcome: it may have gone; not sent twice
                log.warning("no word from %s on the message for %s", host, sid)
                continue
            else:
                continue
            if sid in self.orbs:  # back meanwhile, some other way
                self._deliver(sid, relay["text"], as_prompt=True)
            elif self._asleep(sid):
                self._wake_for(sid, relay["text"])

    def _keep_for_later(self, sid: str, texts: list[str], why: str) -> None:
        """Never lose a word, even with nobody at the computer: what couldn't reach a sleeping orb
        waits as a note and goes with the next prompt it gets."""
        for text in texts:
            if text.strip():
                self._write_note(sid, {"kind": "said", "text": text, "queued": True})
        log.warning("message for %s kept for its next prompt: %s", sid, why)

    def _deliver_after_wake(self) -> None:
        """Messages sent from the phone to a sleeping orb: delivered once its thread is back
        (in one prompt, if several), or to the clipboard if it didn't wake in three minutes."""
        for sid, (texts, since) in list(self._after_wake.items()):
            session = self.folder.sessions.get(sid)
            if sid in self.orbs and session is not None and session.dictation == "inbox":
                del self._after_wake[sid]
                log.info("woken: %d message(s) delivered to %s", len(texts), sid)
                self._deliver(sid, "\n\n".join(texts), as_prompt=True)
            elif time.time() - since > 180:
                del self._after_wake[sid]
                self._keep_for_later(sid, texts, "the orb didn't wake")

    def phone_deliver(self, sid: str, text: str, seconds: float, keep: bool = False) -> str:
        """Like dictation: sent at once, or a note while the session works. keep: queued on
        purpose, a note for my next prompt even when the session is idle (adds to what it knows
        without starting a turn, like a photo)."""
        text = text.strip()
        session = self.folder.sessions.get(sid)
        if not text:
            return "empty"
        if session is None or sid not in self.orbs:
            return self._deliver_asleep(sid, text, seconds, keep)
        if session.dictation != "inbox":
            return "unsupported"
        if seconds:
            self._log_transcript(sid, text, seconds)
        if keep and session.keeps_notes:
            self._write_note(sid, {"kind": "said", "text": text, "queued": True})
            self._note(sid, "Queued for your next prompt", GRAY_TEXT, 3)
            log.info("phone: queued for %s", sid)
            return "note"
        result = "note" if self._takes_note(session) else "sent"
        log.info("phone: %s for %s", result, sid)
        self._deliver(sid, text)
        return result

    def can_attach(self, sid: str) -> bool:
        """The phone may send it a file: it keeps notes (awake), or sleeps (they wait for it)."""
        return self.can_stage(sid) or self._asleep(sid)

    def phone_attach_note(self, sid: str, note: dict) -> bool:
        """A file sent from the phone, kept for the orb's next prompt."""
        if not self.can_attach(sid):
            return False
        self._write_note(sid, note)
        what = "Video" if note.get("video") else "Photo" if note.get("image") else "File"
        self._note(sid, f"{what} attached · goes with your next prompt", GRAY_TEXT, 2.5)
        log.info("phone: %s for %s", what.lower(), sid)
        return True

    def phone_attach(self, sid: str, data: bytes, ext: str) -> bool:
        if not data or not (self.can_stage(sid) or self._asleep(sid)):  # asleep: it waits for the next prompt
            return False
        folder = paths.ATTACHMENTS / sid
        folder.mkdir(parents=True, exist_ok=True)
        path = folder / f"photo-{datetime.now():%Y%m%d-%H%M%S}-{uuid.uuid4().hex[:4]}.{ext}"
        path.write_bytes(data)
        self._write_note(sid, {"kind": "file", "path": str(path), "image": True, "text": f"Attached image: {path}"})
        self._note(sid, "Photo attached · goes with your next prompt", GRAY_TEXT, 2.5)
        log.info("phone: photo for %s", sid)
        return True

    @staticmethod
    def phone_icon(size: int) -> bytes:
        """The home-screen icon: the app's orb on its night backdrop (agent_orbs/icon.py)."""
        from . import icon

        return icon.png(size)

    def pair_phone(self) -> None:
        """A six-digit code for five minutes, to type on the phone."""
        from PySide6.QtWidgets import QMessageBox

        if self.phone is None:
            return
        code = self.phone.pairing.new_code()
        address = self._phone_address()
        box = QMessageBox()
        box.setWindowTitle("Pair a phone")
        box.setText(f"On your phone, open\n{address}\n\nand enter this code within five minutes:\n\n{code[:3]} {code[3:]}")
        box.setWindowFlag(Qt.WindowType.WindowStaysOnTopHint)
        box.setAttribute(Qt.WidgetAttribute.WA_DeleteOnClose)
        box.show()
        self._pair_box = box
        log.info("phone: pairing code shown")

    def _phone_address(self) -> str:
        """This laptop's https name in its Tailscale network, if Tailscale runs."""
        import json as _json
        import subprocess

        from .phone import tailscale_cli

        exe = tailscale_cli()
        try:
            out = subprocess.run([exe, "status", "--json"], capture_output=True, text=True, timeout=4,
                                 creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            name = str(_json.loads(out.stdout).get("Self", {}).get("DNSName", "")).rstrip(".")
            if name:
                return f"https://{name}"
        except (OSError, ValueError, subprocess.SubprocessError):
            pass
        return "this laptop's Tailscale address (https://<laptop>.<network>.ts.net)"

    def orb_clicked(self, orb: Orb) -> None:
        self._play_or_stop(orb, delay_ms=350)  # the delay tells a click from a hold

    def _play_or_stop(self, orb: Orb, delay_ms: int) -> None:
        sid = orb.sid
        if sid in self.voices and getattr(self.voices[sid], "paused", False):  # paused from its bar: go on
            self.toggle_pause(sid)
            return
        if sid in self.voices:  # second click: stop, with a short fade
            self.player.fade_out(self.voices[sid], 0.5)
            return
        if orb.pending_play or sid in self.want_play:
            orb.pending_play = False
            orb.rendering = False
            self.want_play.pop(sid, None)
            return
        session = self.folder.sessions.get(sid)
        if session is None or (session.working and not session.waiting):
            return
        item = self.item_for(session)
        if item is None:
            last = self.state.get(sid).get("lastSpoken")
            item = self._item("replay", last, sid) if last else None
        if item is None:
            return
        orb.pending_play = True
        if delay_ms:
            QTimer.singleShot(delay_ms, lambda: self._begin(sid, item))
        else:
            self._begin(sid, item)

    def _begin(self, sid: str, item: Item) -> None:
        orb = self.orbs.get(sid)
        if orb is None or not orb.pending_play:
            return
        orb.pending_play = False
        samples = self.audio.get(sid, {}).get(item.render_key)
        if samples is not None:
            self._start_voice(sid, item, samples)
        else:
            self.want_play[sid] = item
            orb.rendering = True
            self._ensure_audio(sid, item)

    def orb_moved(self, orb: Orb) -> None:
        center = self._clamp(orb.center_global(), orb.diameter)
        orb.move_center(center)
        self.state.set(orb.sid, pos=[round(center.x()), round(center.y())])
        self.state.save()

    def show_menu(self, orb: Orb, pos) -> None:
        sid = orb.sid
        session = self.folder.sessions.get(sid)
        menu = QMenu()
        header = QAction(self._title(sid), menu)
        header.setEnabled(False)
        menu.addAction(header)
        menu.addSeparator()

        saved = self.state.get(sid)
        size_index = look.SIZES.index(int(orb.diameter)) if int(orb.diameter) in look.SIZES else 1
        self._slider_row(menu, "Size", 0, len(look.SIZES) - 1, size_index, 1,
                         lambda v: self._resize(orb, look.SIZES[v]), lambda v: f"{look.SIZES[v]} pt", ticks=True)
        transparency = round((1 - orb.opacity) * 100)
        self._slider_row(menu, "Transparency", 0, 80, transparency, 5,
                         lambda v: self.set_opacity(orb, 1 - v / 100), lambda v: f"{v}%")
        self._slider_row(menu, "Keep card", 0, 30, int(saved.get("linger", 0)), 1,
                         lambda v: self.set_linger(orb, v), lambda v: "off" if v == 0 else f"{v} s")
        auto_act = menu.addAction("Auto speak")
        auto_act.setCheckable(True)
        auto_act.setChecked(bool(saved.get("autospeak")))
        fx = self.effects(sid)
        for name, label in (("radio", "Radio"), (CAVE, "Cave")):  # stacked: through the radio, then the cave
            self._slider_row(menu, label, 0, 100, fx.get(name, 0), 10,
                             lambda v, n=name: self.set_effect(sid, n, v), lambda v: "off" if v == 0 else f"{v}%")
        light_act = menu.addAction("Light voice")
        light_act.setCheckable(True)
        light_act.setChecked(self.light_voice(sid))
        menu.addSeparator()

        reply_act = menu.addAction("Type reply…")
        pair_act = menu.addAction("Pair a phone…")  # with Tailscale, the owner's phone needs none
        pair_act.setVisible(self.phone is not None and not self.phone.owners)
        rename_act = menu.addAction("Rename…")
        colour_act = menu.addAction("Change colour")
        open_act = menu.addAction("Open session")
        remove_act = menu.addAction("Remove orb")
        reset_act = menu.addAction("Reset all positions")
        notes = self.note_count(sid)
        notes_act = menu.addAction(f"Clear notes ({notes})")
        notes_act.setVisible(notes > 0)
        cancel_act = menu.addAction("Cancel dictation")
        cancel_act.setEnabled(self.dictation is not None)
        menu.addSeparator()
        chime_menu = menu.addMenu("Chime")
        chime_acts = {}
        for name in [*CHIMES, "off"]:
            act = chime_menu.addAction(name.capitalize())
            act.setCheckable(True)
            act.setChecked(name == self.chime_name)
            chime_acts[act] = name
        theme_menu = menu.addMenu("Theme")
        theme_acts = {}
        for name, label in (("clouds", "Clouds"), ("spiral", "Spiral"), ("space", "Space"), ("random", "Random per orb")):
            act = theme_menu.addAction(label)
            act.setCheckable(True)
            act.setChecked(name == self.theme)
            theme_acts[act] = name
        palette_menu = menu.addMenu("Palette")
        palette_acts = {}
        for name, label in (("classic", "Classic"), ("executive", "Executive")):
            act = palette_menu.addAction(label)
            act.setCheckable(True)
            act.setChecked(name == self.palette_set)
            palette_acts[act] = name
        palette_menu.addSeparator()
        shuffle_act = palette_menu.addAction("Shuffle colours")
        voice_menu = menu.addMenu("Voice")
        voice_acts = {}
        for name in self.config.data["profiles"]:
            act = voice_menu.addAction(name.capitalize())
            act.setCheckable(True)
            act.setChecked(name == self.config.profile_name)
            voice_acts[act] = name
        names_act = menu.addAction("Show names")
        names_act.setCheckable(True)
        names_act.setChecked(self.show_names)
        grey_act = menu.addAction("Grey while working")
        grey_act.setCheckable(True)
        grey_act.setChecked(self.grey_working)
        card_menu = menu.addMenu("Card")
        folder_act = card_menu.addAction("Show folder")
        folder_act.setCheckable(True)
        folder_act.setChecked(self.card_folder)
        status_act = card_menu.addAction("Listening status")
        status_act.setCheckable(True)
        status_act.setChecked(self.listen_status)
        lines_menu = card_menu.addMenu("Live words")
        lines_acts = {}
        for count, label in ((0, "Off"), (1, "1 line"), (2, "2 lines"), (3, "3 lines"), (5, "5 lines"),
                             (self.LIVE_ALL, "All")):
            act = lines_menu.addAction(label)
            act.setCheckable(True)
            act.setChecked(count == self.live_lines)
            lines_acts[act] = count
        private_act = menu.addAction("Hide from screen sharing")
        private_act.setCheckable(True)
        private_act.setChecked(self.private)
        private_act.setVisible(native.CAN_HIDE_FROM_CAPTURE)
        wake_act = menu.addAction("Wake page…")  # sleeping orbs, and waking them
        quit_act = menu.addAction("Quit orbs")

        # born on the orb's own screen: made without a parent, the menu took the main screen's scale and, on
        # a laptop screen scaled to 150 %, often opened far too small (Bastien, 26/12/2026)
        screen = QGuiApplication.screenAt(pos) or orb.screen()
        if screen is not None:
            menu.winId()  # its native window now, so it can be placed on that screen before it is laid out
            handle = menu.windowHandle()
            if handle is not None and handle.screen() is not screen:
                handle.setScreen(screen)
            menu.adjustSize()

        self.menu_open = sid
        try:
            chosen = menu.exec(pos)
        finally:
            self.menu_open = None
        if chosen is auto_act:
            self.state.set(sid, autospeak=auto_act.isChecked())
            self.state.save()
            log.info("auto speak for %s: %s", sid, auto_act.isChecked())
        elif chosen is light_act:
            self.set_light(sid, light_act.isChecked())
        elif chosen is reply_act:
            self.open_reply(orb)
        elif chosen is pair_act:
            self.pair_phone()
        elif chosen is rename_act:
            name = self._ask_name(orb)
            if name is not None:
                self.rename(orb.sid, name)
        elif chosen is colour_act:
            self.change_colour(orb)
        elif chosen is open_act:
            self._open_session(session)
        elif chosen is remove_act:
            for folder in (paths.JOINED, paths.SESSIONS):
                (folder / f"{sid}.json").unlink(missing_ok=True)
            self.clear_notes(sid)
            self._remove(sid)
        elif chosen is notes_act:
            self.clear_notes(sid)
        elif chosen is reset_act:
            self._reset_positions()
        elif chosen is cancel_act:
            self.cancel_dictation()
        elif chosen in theme_acts:
            self.set_theme(theme_acts[chosen])
        elif chosen in palette_acts:
            self.set_palette(palette_acts[chosen])
        elif chosen is shuffle_act:
            self.shuffle_colours()
        elif chosen in chime_acts:
            self.set_chime(chime_acts[chosen])
        elif chosen in voice_acts:
            self.config.set("profile", voice_acts[chosen])
            self.audio.clear()
            log.info("voice profile: %s", voice_acts[chosen])
        elif chosen is names_act:
            self.set_names(names_act.isChecked())
        elif chosen is grey_act:
            self.set_grey_working(grey_act.isChecked())
        elif chosen is folder_act:
            self.set_card(folder=folder_act.isChecked())
        elif chosen is status_act:
            self.set_card(status=status_act.isChecked())
        elif chosen in lines_acts:
            self.set_card(lines=lines_acts[chosen])
        elif chosen is private_act:
            self.config.set("private", private_act.isChecked())
            for widget in [*self.orbs.values(), *self.tags.values(), self.card, self.pad_menu, self.reply_box]:
                widget.apply_private(self.private)
        elif chosen is wake_act:
            self.wake_page()
        elif chosen is quit_act:
            QApplication.quit()

    @staticmethod
    def _slider_row(menu: QMenu, label: str, low: int, high: int, value: int, step: int,
                    on_change, describe, ticks: bool = False) -> None:
        """A labelled slider inside the menu; it acts at once as it moves."""
        holder = QWidget()
        row = QHBoxLayout(holder)
        row.setContentsMargins(12, 4, 12, 4)
        name = QLabel(label)
        name.setFixedWidth(78)
        row.addWidget(name)
        slider = QSlider(Qt.Orientation.Horizontal)
        slider.setRange(low, high)
        slider.setSingleStep(step)
        slider.setPageStep(step)
        if ticks:
            slider.setTickPosition(QSlider.TickPosition.TicksBelow)
        slider.setValue(value)
        slider.setFixedWidth(140)
        shown = QLabel(describe(value))
        shown.setFixedWidth(44)

        def moved(v: int) -> None:
            if step > 1 and v % step:
                slider.setValue(round(v / step) * step)
                return
            shown.setText(describe(v))
            on_change(v)

        slider.valueChanged.connect(moved)
        row.addWidget(slider)
        row.addWidget(shown)
        action = QWidgetAction(menu)
        action.setDefaultWidget(holder)
        menu.addAction(action)

    def set_opacity(self, orb: Orb, opacity: float) -> None:
        orb.opacity = min(1.0, max(0.2, opacity))
        self.state.set(orb.sid, opacity=round(orb.opacity, 2))
        self.state.save()

    def set_linger(self, orb: Orb, seconds: int) -> None:
        """How long the card stays after the mouse leaves, or after an auto-spoken answer."""
        self.state.set(orb.sid, linger=int(seconds))
        self.state.save()

    def set_light(self, sid: str, on: bool) -> None:
        """The orb's answers voiced by the light voice (Kokoro, quick) or by the chosen one; made again at once."""
        self.state.set(sid, light=bool(on))
        self.state.save()
        log.info("light voice for %s: %s", sid, bool(on))
        self._refresh(sid)

    def set_voice(self, sid: str, name: str) -> None:
        """The orb's own voice (an English Kokoro voice; "" for the usual ones), from its next answer on,
        without a restart: its agent changes it by voice, to try voices while a game runs (26/12/2026)."""
        self.state.set(sid, voice=name or None)
        self.state.save()
        log.info("own voice for %s: %s", sid, name if english_kokoro_voice(name or "") else "usual")
        self._refresh(sid)

    def set_effect(self, sid: str, name: str, strength: int | bool) -> None:
        """One of the orb's effects ("radio" or "cave") at this strength in % (0: off; True: the cave's usual),
        the others kept: its answers are voiced again that way, the phone's too, once the slider rests."""
        if name not in EFFECTS:
            return
        fx = dict(self.effects(sid))
        fx[name] = CAVE_STRENGTH if strength is True else max(0, min(100, int(strength)))
        self.state.set(sid, fx={n: v for n, v in fx.items() if v})
        self.state.save()
        log.info("effect for %s: %s", sid, self.effect(sid) or "none")
        self._remake_soon(sid)

    def _remake_soon(self, sid: str) -> None:
        """The orb's answer voiced again, once a slider has rested."""
        timer = self._cave_timers.get(sid)
        if timer is None:
            timer = self._cave_timers[sid] = QTimer(self)
            timer.setSingleShot(True)
            timer.timeout.connect(lambda: self._refresh(sid))
        timer.start(700)

    def set_names(self, on: bool) -> None:
        """Every orb's name under it, or only on its card; at once, for every orb."""
        self.config.set("names", bool(on))
        log.info("names shown: %s", bool(on))

    def set_grey_working(self, on: bool) -> None:
        """Orbs grey while their agent works (the arc in colour), or in colour all the time; at once."""
        self.config.set("greyWorking", bool(on))
        log.info("grey while working: %s", bool(on))

    def set_chime(self, name: str) -> None:
        """Choose the arrival chime; a preview plays at once."""
        self.config.set("chime", name)
        if name != "off":
            self.chime = make_chime(name)
            self.player.play(self.chime, 0.8, tag="chime")
        log.info("chime: %s", name)

    def _title(self, sid: str) -> str:
        """The name the user gave the orb, else the session's own title."""
        name = self.state.get(sid).get("name")
        if isinstance(name, str) and name.strip():
            return name.strip()
        session = self.folder.sessions.get(sid)
        return session.display_title if session else "Agent session"

    def rename(self, sid: str, name: str) -> None:
        """The user's name for an orb wins over the title its agent gives; empty gives it back."""
        name = " ".join(name.split())[:40]
        self.state.set(sid, name=name)
        self.state.save()
        log.info("name of %s: %s", sid, name or "(the session's own)")

    def _ask_name(self, orb: Orb) -> str | None:
        dialog = QInputDialog()
        dialog.setWindowTitle("Rename orb")
        dialog.setLabelText("Name (leave it empty for the session's own title):")
        dialog.setTextValue(self._title(orb.sid))
        dialog.setWindowFlag(Qt.WindowType.WindowStaysOnTopHint)
        return dialog.textValue() if dialog.exec() else None

    def change_colour(self, orb: Orb) -> str:
        """Another colour at random, among those no other visible orb has."""
        used = {o.color_name for o in self.orbs.values()}
        names = self._colors()
        choices = [name for name in names if name not in used] or [
            name for name in names if name != orb.color_name
        ]
        name = random.choice(choices)
        orb.set_color(name)
        self.state.set(orb.sid, color=name)
        self.state.save()
        log.info("colour of %s: %s", orb.sid, name)
        return name

    def _resize(self, orb: Orb, size: int) -> None:
        orb.set_diameter(size)
        self.state.set(orb.sid, size=size)
        self.state.save()

    def _open_session(self, session: Session | None) -> None:
        """Brings forward the window that shows the session: its agent's own,
        or the nearest ancestor's (the terminal), or the app it names."""
        if session is None:
            return
        if not native.bring_forward(procs.lineage(session.pid), session.app):
            log.warning("could not bring the window of %s forward", session.id)

    # ---------------------------------------------------------------- placement
    def _free_slot(self, exclude: Orb | None = None, taken: list[QPointF] | None = None) -> QPointF:
        """Main screen, dock height: three from the bottom-left corner, then
        three from the bottom-right, then the next row up."""
        screen = QGuiApplication.primaryScreen()
        geo, full = screen.availableGeometry(), screen.geometry()
        bottom = geo.bottom()
        if geo.height() >= full.height():  # taskbar hidden: leave it room to slide up
            bottom -= 52
        step, edge = max(look.SIZES) + 12, max(look.SIZES) * 0.8 + 6  # the largest size never overlaps
        if taken is None:
            taken = [o.center_global() for o in self.orbs.values() if o is not exclude]
        for row in range(10):
            y = bottom - 74 - row * step
            xs = [geo.left() + edge + i * step for i in range(3)] + [geo.right() - edge - i * step for i in range(3)]
            for x in xs:
                if all(math.hypot(x - c.x(), y - c.y()) > step * 0.6 for c in taken):
                    return QPointF(x, y)
        return QPointF(geo.center())

    def _clamp(self, center: QPointF, diameter: float) -> QPointF:
        screen = QGuiApplication.screenAt(center.toPoint()) or QGuiApplication.primaryScreen()
        geo = screen.geometry()
        r = diameter / 2 + 4
        x = min(max(center.x(), geo.left() + r), geo.right() - r)
        y = min(max(center.y(), geo.top() + r), geo.bottom() - r)
        return QPointF(x, y)

    def _place(self, orb: Orb, center: QPointF) -> None:
        center = self._clamp(center, orb.diameter)
        orb.move_center(center)
        self.state.set(orb.sid, pos=[round(center.x()), round(center.y())])

    def _rehome(self) -> None:
        """After a screen change: sizes redone for the new scale, every orb on a
        screen that exists (its own place if still visible), back on top."""
        log.info("screens changed: %s", [s.name() for s in QGuiApplication.screens()])
        taken: list[QPointF] = []
        for orb in self.orbs.values():
            center = orb.center_global()
            orb._resize_for(orb.diameter)
            if QGuiApplication.screenAt(center.toPoint()) is None:
                center = self._free_slot(exclude=orb, taken=taken)
            center = self._clamp(center, orb.diameter)
            orb.move_center(center)
            taken.append(center)
            self.state.set(orb.sid, pos=[round(center.x()), round(center.y())])
            if orb.isVisible():
                native.keep_on_top(orb)
        self.card.hide_soft()
        self.state.save()

    def _reset_positions(self) -> None:
        self.state.drop_positions()
        taken: list[QPointF] = []
        for orb in self.orbs.values():
            center = self._free_slot(taken=taken)
            orb.move_center(center)
            taken.append(center)
        self.state.save(force=True)

    # ---------------------------------------------------------------- card
    def _card_title(self, session: Session) -> str:
        title = self._title(session.id)
        if self.card_folder and session.folder and session.folder.lower() not in title.lower():
            title = f"{title} · {session.folder}"
        return title

    def _card_body(self, orb: Orb, session: Session, now: float, held: bool) -> str:
        """What I attached, then the usual text."""
        text = self._card_text(orb, session, now, held)
        attached = [self.stage_label(item) for _p, item in self.staged(orb.sid) if item.get("kind", "said") != "said"]
        if not attached:
            return text
        lines = [f"• {label}" for label in attached[:4]]
        if len(attached) > 4:
            lines.append(f"• and {len(attached) - 4} more")
        return "\n".join(lines) + (f"\n\n{text}" if text else "")

    def _card_text(self, orb: Orb, session: Session, now: float, held: bool) -> str:
        if orb.sid in self.voices:
            return self.playing_text.get(orb.sid, "")
        if session.waiting:  # what it waits on me for
            if session.waiting == "question" and session.waiting_question:
                options = "\n".join(f"• {o}" for o in session.waiting_options)
                return session.waiting_question + (f"\n{options}" if options else "")
            if session.waiting == "plan":
                return "The plan is ready for your approval."
            if session.waiting_detail:
                return f"Approval needed to {session.waiting_detail}."
            return "The agent is waiting for you."
        if session.working:
            prompt = self.clean_prompt(session.last_prompt)
            return prompt if len(prompt) <= 600 else prompt[:600].rstrip() + "…"
        if orb.mode == "idle" and (held or now - orb.hover_since >= 1.5):
            return self.state.get(orb.sid).get("lastSpoken", "")
        return ""

    def _card_status(self, session: Session) -> str:
        parts = ["Waiting for you"] if session.waiting else []
        items = [item for _path, item in self.staged(session.id)]
        said = sum(1 for item in items if item.get("kind", "said") == "said")
        attached = len(items) - said
        waiting = []
        if attached:
            waiting.append(f"{attached} attached")
        if said:
            waiting.append(f"{said} note{'s' if said > 1 else ''}")
        if waiting:
            parts.append(" · ".join(waiting) + " for your next prompt")
        return " · ".join(parts)

    def _track_hover(self, now: float) -> None:
        """When the mouse leaves an orb, its card stays for its "Keep card" time."""
        current = {o.sid for o in self.orbs.values() if o.hovered and not o.dragging and not o.closing}
        for sid in self._hover_prev - current:
            linger = int(self.state.get(sid).get("linger", 0))
            if linger > 0:
                self.card_hold[sid] = now + linger
        self._hover_prev = current
        for sid, until in list(self.card_hold.items()):
            if now > until or sid not in self.orbs:
                del self.card_hold[sid]

    def _update_card(self, now: float) -> None:
        self._track_hover(now)
        if self.menu_open or self.reply_box.isVisible():
            self.card.hide_soft()
            return
        d = self.dictation  # dictating: always shown, coral status and live words
        if d and d.sid in self.orbs and d.sid in self.folder.sessions:
            session = self.folder.sessions[d.sid]
            note = self._takes_note(session) or (d.as_note and self._keeps_notes(session))
            action = "keep as a note" if note else "send"
            status = {
                "starting": "Starting microphone…",
                "listening": f"Listening · Click or Xbox button to {action}" if self.pad.connected
                else f"Listening · Click to {action}",
                "transcribing": "Transcribing…",
            }[d.phase]
            if d.cancel_armed:
                status = "Release to cancel"
            elif not self.listen_status:
                status = ""
            self.card.show_for(
                self.orbs[d.sid], self._card_title(self.folder.sessions[d.sid]),
                status=status, status_grey=d.cancel_armed, live=d.partial, follow_hover=False,
            )
            return
        for sid, note in list(self.notes.items()):  # a short notice: sent, failed, nothing heard
            if now > note.until:
                del self.notes[sid]
            elif sid in self.orbs and sid in self.folder.sessions:
                self.card.show_for(
                    self.orbs[sid], self._card_title(self.folder.sessions[sid]),
                    status=note.text, status_grey=note.color != CORAL_TEXT, follow_hover=False,
                )
                return
        hovered = [o for o in self.orbs.values() if o.hovered and not o.dragging and not o.closing]
        if hovered:
            orb = hovered[-1]
            session = self.folder.sessions.get(orb.sid)
            if session is not None:
                self.card.show_for(orb, self._card_title(session), status=self._card_status(session),
                                   body=self._card_body(orb, session, now, False))
                return
        # without the mouse: an answer being auto-spoken, then the card kept for a while
        shown = [sid for sid in self.auto_playing if sid in self.voices and int(self.state.get(sid).get("linger", 0)) > 0]
        shown += sorted(self.card_hold, key=lambda s: self.card_hold[s], reverse=True)
        for sid in shown:
            orb, session = self.orbs.get(sid), self.folder.sessions.get(sid)
            if orb is not None and session is not None and not orb.closing:
                body = self._card_body(orb, session, now, True)
                self.card.show_for(orb, self._card_title(session), status=self._card_status(session),
                                   body=body, follow_hover=False)
                return
        self.card.hide_soft()


def _setup_logging() -> None:
    handler = logging.handlers.RotatingFileHandler(
        paths.LOGS / "orbs.log", maxBytes=1_000_000, backupCount=2, encoding="utf-8"
    )
    handler.setFormatter(logging.Formatter("%(asctime)s %(levelname)s %(name)s: %(message)s"))
    root = logging.getLogger()
    root.setLevel(logging.INFO)
    root.addHandler(handler)
    logging.getLogger("phonemizer").setLevel(logging.ERROR)  # a harmless warning per sentence
    if sys.stderr is not None:
        root.addHandler(logging.StreamHandler())
    sys.excepthook = lambda *exc: logging.getLogger("orbs").error("uncaught", exc_info=exc)


def main() -> int:
    paths.ensure()
    _setup_logging()
    native.prepare_env()
    QGuiApplication.setHighDpiScaleFactorRoundingPolicy(Qt.HighDpiScaleFactorRoundingPolicy.PassThrough)
    app = QApplication(sys.argv)
    native.prepare(app)
    app.setQuitOnLastWindowClosed(False)
    app.setApplicationName("Agent Orbs")
    lock = QLockFile(str(paths.LOCK))
    lock.setStaleLockTime(0)
    if not lock.tryLock(200):  # several bridges may start the app at once: one wins
        log.info("already running")
        return 0
    try:
        write_instructions()  # for the bridges not written in Python
    except OSError:
        log.exception("instructions.json")
    manager = Manager()
    code = app.exec()
    manager.state.save(force=True)
    lock.unlock()
    return code
