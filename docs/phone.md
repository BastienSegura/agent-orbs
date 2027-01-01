# Agent orbs on your phone

Leave the computer on and talk to your orbs from your phone: see every orb and its state, hear its answer in the same voice, and answer it by voice, text or photo. What you send goes to the right session, exactly as if you had talked to the orb: at once, or as a note for your next prompt while the session works.

The orb app serves a small web app that installs on the phone's home screen. It listens on the computer itself only (`127.0.0.1`); a private network carries it to the phone. Nothing is opened to the internet.

## Set up (once)

1. **Turn it on.** In the data folder's `config.json`: `"phone": {"enabled": true, "port": 8787}`, then restart the orb app.
2. **A private network between the computer and the phone.** Install [Tailscale](https://tailscale.com) on both and sign in with the same account. On the computer, run:

   ```
   tailscale serve --bg 8787
   ```

   It gives the orb app an `https://<computer>.<network>.ts.net` address that only your own devices can open (the first time, Tailscale may ask you to allow HTTPS certificates for your network). The microphone needs that https address.
3. **Open it on the phone.** In Chrome, open that address. Nothing to pair: through Tailscale the orb app knows the phone belongs to the computer's own Tailscale user, and lets it in. (Without Tailscale, or for a device of another user, right-click any orb → **Pair a phone…** shows a six-digit code for five minutes, to type on the phone; five wrong tries end the code. The menu entry only shows when it's needed.)
4. **Install it.** In Chrome's menu, **Add to home screen** (or **Install app**): it opens like an app, called Orbs.
5. **Keep the computer awake** while you're away: no sleep when plugged in.

To unpair every phone paired with a code, delete `phone.json` in the data folder; to stop a Tailscale device, remove it from your Tailscale account.

## Use

- **The list:** every orb with its colours and state (new answer, working, waiting for you), the most recently active first, with its latest answer, or your last prompt while it works. The phone buzzes when an answer arrives while the app is open.
- **Tap an orb:** its answer to read, **Listen** to hear it (the computer makes the voice if it hasn't yet; hearing it on the phone counts as heard), and three ways to answer:
  - **the microphone:** tap to talk, tap again to send (Cancel to drop it). The phone records; the computer reads it with the same speech model as dictation, so the words never leave your network;
  - **typing**, with the phone keyboard's own dictation if you like; drafts are kept per orb on the phone;
  - **a photo**, which waits for your next prompt like a file dropped on the orb.
- While the session works, what you send waits as a note for your next prompt; the orb says so.

## The Android app

A small native app does the same, plus a **notification when an orb has a new answer or waits for you**, even with the app closed: see [android/README.md](../android/README.md). The orb app serves the latest build at `/orbs.apk`, and the web page links to it.

## How it is built

`app/agent_orbs/phone.py` and `app/agent_orbs/phone_web/`. The server runs in the orb app on worker threads; anything that touches the orbs is queued to the Qt thread. Who may call: a request through `tailscale serve` from a device of the computer's own Tailscale user (Tailscale's identity header, which clients can't set; the user is read from `tailscale status` at start, or listed in `"phone": {"users": [...]}`), or one with the token a phone got by pairing (kept hashed in `phone.json`), or a program on this computer (an agent changing an orb by voice) calling `127.0.0.1` directly: not through `tailscale serve`, which always adds `X-Forwarded-For` and `Tailscale-Headers-Info`, even when a caller forges the `Host`. Every API call must also carry an `X-Orbs` header and, if the browser names its origin, come from the page itself, so another site open in the same browser can't send anything; and only the names `localhost`, `127.0.0.1` and `*.ts.net` are answered, so no web page can reach it through another name. The phone sends speech as 16 kHz, 16-bit mono audio; recordings longer than 85 s are read in pieces of at most a minute cut at pauses.

| Request | What it does |
| --- | --- |
| `POST /api/pair` `{"code"}` | Without Tailscale: the six-digit code, once: `{"token"}`. |
| `GET /api/orbs` | Every orb: id, title, four colours (its palette's, or a world's own accent), state, latest answer, the prompt of the turn under way (`lastPrompt`, empty for a turn the user didn't start, and `promptAt`, when it came, epoch ms), how much waits for the next prompt, when it was last active, the name of its current voice (`voice`), whether that voice can be heard yet (`voiceReady`: false while a new answer's voice is still being made; the Android app shows the orb as still at work until then, for two minutes at most), and while it works what it is at (`doing`: `{"step", "number", "steps", "action", "plan"}`, `plan` being the whole task list as `{"text", "state"}` with `state` `done`, `now` or `todo`; else `null`); with a signature `sig` and whether the Android app can be downloaded (`apk`). With `?wait=<sig>`, it answers only once something changed, or after 25 s: how the Android app learns of a new answer without asking every second. |
| `GET /api/orbs` → `asleep` | With the orbs, those whose thread is closed: id, title, colours, theme, last answer, when last active (`active`, epoch s), whether the Claude app has a link to its thread (`wake`), whether that thread is archived, and whether a wake was just asked (`waking`). |
| `POST /api/orbs/<id>/wake` | Reopens that orb's thread in the Claude desktop app (`claude://claude.ai/epitaxy/<thread>`, from the app's own record of it): `waking`, `awake`, `no link` or `gone`. |
| `GET /api/folders` | Where a new orb may start: `{"folders": [{"path", "name"}]}`, the folders of the orbs and of the Claude app's sessions (its scratch folders left out), the latest first. |
| `POST /api/orbs/new` | `{"folder", "name", "text"}`: a new session with its own orb. An awake orb whose bridge can start sessions gets the request (an idle one first); with none awake, the latest sleeping orb is woken first. Waits for the bridge (up to 45 s, 90 s when waking): `started`, `failed` (with `error`), `pending` (asked, no answer yet), `no host`, `cannot wake`, `no folder` or `busy` (another new orb is being started through the same orb). The request carries `at`; a bridge drops one older than five minutes. |
| `POST /api/wake-all` | Every sleeping orb with a link (archived threads left out), one every six seconds: `{"count"}`. |
| `POST /api/orbs/<id>/forget` | A sleeping orb removed (its `joined` file): its thread, when reopened, has no orb. |
| `GET /orbs.apk` | The Android app, if one was built (`orbs.apk` in the data folder; the orb list's `app` gives its version from `orbs-version.json`, for the app's update banner). |
| `GET /api/orbs/<id>/audio` | The answer as WAV (200), still being made (202), or nothing (404). With `?prefetch=1` it isn't counted as heard: the Android app fetches a new answer's voice ahead. |
| `GET /api/orbs/<id>/settings` | The orb's own settings: `fx` (`radio`, `cave` in %), `light`, `autospeak`, `size`, `transparency`, `keepCard`, `colour`, `look`, `name`. |
| `POST /api/orbs/<id>/settings` | Any of those keys: what an agent changes for the user by voice, without the menu (see the README, "Changing an orb by voice"). Answers `{"result", "applied", "refused", "settings"}`; 404 for an unknown orb. |
| `POST /api/orbs/<id>/hold` | `{"seconds"}`: I'm talking to this orb (a page that hears me, such as Space, calls it every 2 s): its new answer doesn't play by itself until the hold has passed, neither the laptop's auto speak nor the phone's (`?prefetch=1` answers 202 meanwhile); a tap still plays at once. Extends the hold, never past 15 s from now. Answers `{"result": "held", "seconds"}` (left). |
| `POST /api/orbs/<id>/heard` | `{"voice"}`: the voice fetched ahead was played; that answer is heard (if it's still the current one). |
| `POST /api/orbs/<id>/rename` | `{"name"}`: the orb's name, as the laptop's Rename (empty: its session's title again). |
| `POST /api/orbs/<id>/colour` | `{"colour"}`: one of `GET /api/palettes` (the colours of the palette set chosen on the laptop, each with its four stops). |
| `POST /api/orbs/<id>/look` | `{"look"}`: `clouds`, `spiral`, `space` (the orb's own world, as its random roll gives it) or `space:<design>/<variant>`. Kept for that orb across restarts, over the laptop's Theme menu; `/api/orbs` then gives it as the orb's `theme`. |
| `POST /api/orbs/<id>/clear-notes` | Drops the notes waiting for its next prompt, as the laptop's Clear notes. |
| `POST /api/orbs/<id>/queued/<note>/remove` | Drops one note waiting for its next prompt (the ✕ on a queued card): `<note>` is the `noteId` that `say`, `text`, `file` or `photo` answered when it queued something. Answers `removed`, or `gone` when the note was no longer there (its prompt already went). |
| `GET /api/artifacts` | What the orbs sent (`orb_send`), newest first; `?orb=<id>`: one orb's. Each `{"id", "sid", "title", "colors", "name", "caption", "kind" (image, audio, video, pdf, text, file), "mime", "size", "at", "kept" (the full path of the copy the laptop keeps, for the phone's Copy name)}`. The orb list carries each orb's newest as `artifact`. |
| `GET /api/artifacts/<artifact>/file` | The file, with byte ranges (`Range`), so audio and video play while they come. |
| `GET /api/artifacts/<artifact>/thumb` | An image's small JPEG preview. |
| `POST /api/orbs/<id>/read` | `{"voice"}`: the Android app opened the orb's chat; that answer is read, which counts as heard (if it's still the current one), as in the laptop's reply box. |
| `GET /api/orbs/<id>/history?limit=N` | The latest N exchanges only, with `total` (how many there are) and `before` (when the one just before them was, epoch s; 0 if none): the Android app pages its chat this way. |
| `GET /api/orbs/<id>/history` | The orb's recent exchanges, oldest first: `{"id", "at", "prompt", "spoken", "reply"}` each, with `voiceMs` and `peaks` (its voice's length and 36 bars, 0 to 100, for the chat's voice message) once its voice is made (`prompt` empty for a turn the user didn't start, such as a task's notice) (the last 40, kept in the data folder's `history/` from when the orb app first saw each answer). |
| `GET /api/orbs/<id>/history/<entry>/audio` | An older answer's voice, the same way (hearing an old answer doesn't change what's new). |
| `GET /api/orbs/<id>/said/<said>/audio` | A message I dictated on the laptop, its recording as WAV (16 kHz mono): history entries and the orb list carry `promptVoice` (its id), `promptMs` and `promptPeaks` (36 bars, 0 to 100) when the prompt is exactly what I said there, and the Android app draws it as a voice message like its own (27/12/2026). The orb app keeps the last 60 per orb, 30 days, in the data folder's `said/`. |
| `POST /api/orbs/<id>/say` | Speech; answers `{"result": "sent" | "note" | …, "text", "noteId"}` (`noteId`: the note it became when kept for the next prompt, else empty; `text`, `file` and `photo` answer it too). `?end=` says what ended the recording (button, released, tap, bubble, notification, limit): the log line also says where the voice is in it (first and last voiced second, longest pause, silent tail) and how many words were read, and the last forty recordings are kept in the data folder's `logs/phone-audio`, to trace a message cut short. `&note=1`: queued, kept as a note for the next prompt rather than sent (answers `note`; no turn starts). |
| `POST /api/orbs/<id>/text` | `{"text", "note"?}`, the same way (`"note": true`: queued). To a sleeping orb (thread closed), a message answers `waking`: an awake orb passes it on to that thread, which starts to answer it (even with nobody at the laptop); with none that can, the laptop reopens the thread and delivers it once the orb is back (several in one prompt), then puts the Claude app back down unless it was in front. A message that still can't reach it within three minutes waits as a note for its next prompt; `cannot wake` when its thread has no link; a queued message or a photo simply waits for its next prompt. A sleeping orb's history and voices (as kept on disk, else made then) are served like an awake one's. |
| `POST /api/orbs/<id>/file?name=` | Any file (a photo, a video, a document), up to 200 MB, its type in `Content-Type`: written to the orb's `attachments/` as it comes, under its own name, and kept for its next prompt (answers `attached`; asleep, it waits too). A video also gets its still frames (one a second, 60 at most, 720 pixels wide, in a folder beside it) and the words said in it (read with the speech model), and the note says where they are, so the agent can look at it. FFmpeg reads videos: `AGENT_ORBS_FFMPEG`, the one on the PATH, the data folder's `tools/ffmpeg.exe`, or the imageio-ffmpeg package's. |
| `GET /api/orbs/<id>/turn?name=&at=` | How a photo the phone sent this orb stands upright: `{"orientation": n}`, its EXIF Orientation (1-8; 6 for a phone held upright), from the copy in `attachments/` with that name saved closest to `at` (the phone's ms), 0 if none. The Android app asks once per photo sent before 0.83, whose previews lost the tag, and turns them in place. |
| `POST /api/orbs/<id>/photo` | An image, kept for the next prompt. |
| `POST /api/crash` | The Android app's last crash (its version, the phone, the error), sent at its next start; kept in the data folder's `logs/phone-crashes.log`. |
| `POST /api/phone-log` | The Android app at each start: its version, and why Android stopped it before (with the time, and whether it was in use); kept in the data folder's `logs/phone.log`. |
