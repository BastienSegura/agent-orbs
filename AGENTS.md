# For agents: how to use this repository

You are probably here because someone asked you to build them something like this: a voice companion for their AI agents, tailored to their own needs. That is what this repository is for. **Read it as a reference, not as software to install.** The code runs, and you may use it, but the main value is in the description: what was built, why, what went wrong, and how it was fixed. Take what fits your user, leave the rest, and build it the way their machine, their agents and their habits need.

## What this is, in one paragraph

One small floating orb per agent session the user follows. The orb shows the session's state at a glance (idle, working, an answer ready, waiting on the user). A click plays a short spoken version of the agent's last answer, written by the agent for the ear. Holding the orb records the user's voice, transcribes it locally and sends it to that session as the prompt. Around that core: a phone app to hear and answer the orbs from anywhere, files sent from agents to the phone, sleeping sessions that wake when messaged, a game controller as a remote, voice effects, and looks. Speech runs on the user's machine.

## Reading order

1. [docs/features.md](docs/features.md): every feature that was built, each with what the user gets, why it exists, how it works, the traps met and where the code is. It opens with the top lessons: the things you cannot guess and that cost days. **Start here.**
2. [docs/design.md](docs/design.md): how the orbs behave, state by state and gesture by gesture.
3. [docs/look.md](docs/look.md): how they are drawn, precisely enough to redraw them.
4. [docs/voice.md](docs/voice.md): how they speak: one voice that stays the same person, engines, fallbacks.
5. [docs/protocol.md](docs/protocol.md): the files the orb app and the agents exchange. A bridge for another agent is small.
6. [docs/phone.md](docs/phone.md) and [android/README.md](android/README.md): the phone side and its API.
7. [docs/ideas.md](docs/ideas.md): ideas considered and not built, with the reasoning.
8. The code map below, when you need the real implementation of something.

## Principles worth keeping, whatever you build

These held up through weeks of daily use. Break them only on purpose.

- **Calm.** No pop-ups, no system notifications on the computer, no motion that demands attention. Status is a breath, an arc, a ripple.
- **Nothing plays by itself.** The user clicks to hear. Auto speak exists, but it is a per-orb choice, and it never plays into a recording or while the user is talking.
- **Never steal focus.** The orb windows never take the keyboard. The one panel that does (the reply box) gives it back to the app the user was in.
- **Never lose a word.** A dictation that cannot be delivered becomes a note, a file, or the clipboard, never nothing. Silence or a dead microphone is said out loud, not swallowed. Recordings are kept to trace a cut.
- **A short spoken version, written for the ear.** The agent writes one to three plain sentences for the voice, the outcome first. The written reply stays complete. Reading the written reply aloud is only the fallback.
- **The signal means what it says.** An answer turns "ready" only once its audio exists, so the chime always means "you can listen now". The phone shows a new answer only once its voice can be heard.
- **Every setting changeable by the agent, while the app runs.** The user may only speak. Everything in an orb's menu is also an HTTP call the agent can make ("cave at 40"), applied at once, with no restart.
- **The agent app's thread is the truth.** The orbs follow sessions; they never run a hidden copy of them.
- **Local speech.** Text-to-speech and speech-to-text run on the user's machine.
- **Simple, like a good chat app.** On the phone, the benchmark is a mainstream messaging app: every feature earns its place, and the app never explains itself (no tips, hints or tutorial lines).

## What has seen real use

Know which parts are proven before you lean on them.

- **Daily use:** Windows 11, with agents in the Claude desktop app and the Claude Code mod as the bridge; the Android app on one phone, plus emulators for testing; the Xbox controller during games.
- **Tested, not lived with:** the hook and MCP bridges as real processes; the OpenCode plugin against a fake host; the app's tests on Linux under WSL.
- **Never run for real, as far as recorded:** macOS, a real Linux desktop, and real Codex or OpenCode sessions. The code for them exists and follows the same design; expect to fix things.

## Code map

The orb app is Python with Qt (PySide6). The phone app is plain Java with no library beyond Android. Bridges are small: Python, a TypeScript mod and a TypeScript plugin.

| Path | What it holds |
| --- | --- |
| `app/agent_orbs/app.py` | The orb manager: reads sessions, creates and removes orbs, clicks to speech, dictation delivery, notes, history, settings API handlers, sleeping orbs, the right-click menu. The centre of everything. |
| `app/agent_orbs/orb.py` | One orb's window and its hover card: drawing, states, hover, press, hold and drag. |
| `app/agent_orbs/look.py` | Palettes and motion constants (docs/look.md). |
| `app/agent_orbs/clouds.py`, `spiral.py`, `space.py` | The three looks: the living-sky texture, the vortex, and the worlds (maps made once with numpy). |
| `app/agent_orbs/icon.py` | The app icon, drawn as an orb. |
| `app/agent_orbs/speech.py` | Text for the ear, the voice engines (Ming worker, Kokoro, system voice), the GPU-busy switch, voice effects, chimes. |
| `app/agent_orbs/audio.py` | A tiny mixer: plays speech and chimes, fades on stop, gives a sleeping sound device time to wake. |
| `app/agent_orbs/stt.py` | Hold-to-talk: microphone capture, live words, the final reading, re-reading skipped stretches, the dead-microphone check, spoken shortcuts. |
| `app/agent_orbs/anchor.py` | Makes a cloned voice's anchor clip: several takes, each checked by transcription. |
| `app/agent_orbs/replybox.py` | The reply box: read an answer silently and type a reply. |
| `app/agent_orbs/pad.py`, `padmenu.py` | The Xbox button as a remote, and its on-screen menu (Windows). |
| `app/agent_orbs/phone.py`, `phone_web/` | The phone server (auth, API) and the installable web page. |
| `app/agent_orbs/uploads.py` | Files sent from the phone; a video turned into frames and words. |
| `app/agent_orbs/artifacts.py` | Files the agents send to the phone (`orb_send`): listing, serving, previews, expiry. |
| `app/agent_orbs/wake.py` | Waking a sleeping orb by reopening its thread in the Claude desktop app. |
| `app/agent_orbs/store.py` | Reading session files; the app's own saved state (positions, colours, settings, history). |
| `app/agent_orbs/paths.py` | The data folder and every path in it, per operating system. |
| `app/agent_orbs/native/` | What Qt does not cover, per OS: windows that never take focus, click-through, capture exclusion, staying on top, bringing an agent's window forward. |
| `app/agent_orbs/procs.py` | Which agent process ran a bridge command, and whether it still runs. |
| `app/agent_orbs/setup.py`, `connect.py`, `launch.py`, `login.py` | Install (models checked by SHA-256), connecting each agent, starting the app once, starting at Windows login. |
| `app/agent_orbs/bridge/` | The hook bridge and minimal MCP server for Claude Code and Codex, and what every bridge shares (the instructions, `$orb` parsing). |
| `app/agent_orbs/maxing.py` | Fills the screen with fake orbs, for a picture. |
| `bridges/claude-code-mod/hooks/register.ts` | The richest bridge: a Claude Code mod. Session state, turn pairing, the live task list, `orb_say`, `orb_send`, `orb_compact`, notes, delivering dictation, starting sessions and passing messages to sleeping ones. |
| `bridges/opencode/agent-orbs.ts` | The OpenCode plugin bridge. |
| `voice/ming_worker.py`, `voice/george-ref.*` | The cloned voice: a worker that keeps Ming 3.0 warm on the GPU, and the anchor clip with its transcript. |
| `android/app/src/main/java/dev/agentorbs/phone/` | The Android app. `Api` talks to the laptop, `WatchService` keeps the background link, `Audio` and `MiniPlayer` play, `OrbActivity` is a chat, `Floats` the floating orb, `Sky` and `Space` draw the orbs as the laptop does, `Updater` installs updates. |
| `android/publish.py`, `android/space_maps.py` | Build the app and serve it from the laptop; export the space looks' maps for the phone. |
| `app/tests/` | The app's tests (pytest), with mocks instead of real speech models. |
