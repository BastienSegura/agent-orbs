# Agent orbs — features

Everything that was built, one entry per feature, written so that an agent can rebuild any of them without reading the code. Each entry says what the user gets, why it exists, how it works, the traps met on the way and where the code is. Paths are relative to the repository root. Where an entry names the Claude Code mod, the other bridges may do less: see [protocol.md](protocol.md).

Start with the top lessons. They are the expensive part: each one cost hours or days of real use to find.

## Top lessons

1. **A sleeping sound device eats the first half second.** The output closes after a few quiet seconds, and wireless headsets and speakers in power saving need a moment to wake when it reopens. Open the output as soon as the user presses, and make the first sound on a fresh output wait in silence for a wake time (0.65 s by default).
2. **A voice name is not the same voice twice.** Given only a voice name, a text-to-speech model draws the voice again for every fragment, so it drifts between sentences and answers. Clone every line from one fixed reference clip and its exact transcript. Choose that clip from several takes, each transcribed back to check every word.
3. **Speech-to-text silently drops what follows a pause.** Parakeet sometimes stops reading after a pause, and whether it does turns on tiny details of the sound: the same recording one bit quieter reads whole. Read with word timings, find stretches of voice with no word near them, read only those again and put them back in place.
4. **A microphone can be open and dead.** Some opens deliver nothing but zeros, and on Windows a dead stream still carries specks around 1e-7, so "zero" must mean "below one 16-bit step". Reopen after 1.2 s of nothing (a good recording starts with some zeros while a headset wakes), a few times, and if it never comes back say so out loud.
5. **A speech model hears words in silence.** An empty recording can come back as "Yeah." Never send a recording with no voice in it.
6. **Ready means audible.** Never announce an answer before its audio exists, on any device. Otherwise the user clicks, waits, and stops trusting the signal.
7. **Pair each answer with its own prompt.** A prompt typed during a turn, two turns back to back, a slash command, an interrupted turn, and a turn the user did not start (a timer, a background task's notice) all break "the last prompt goes with the last answer". The bridge must record each turn's own prompt and when it came.
8. **The spoken version can arrive before its reply.** The agent calls `orb_say` during its turn, so for a moment the session holds the next answer's spoken text beside the previous reply. Reading that mismatch as "no spoken version" rewrote every answer in the history. Once an answer has a spoken version, keep it.
9. **A reload must never put back older state.** When the bridge reloads mid-turn and restores its state from the session file, it must only fill what is still unset. Otherwise it writes back the value it just read over the one set meanwhile.
10. **Filter the agent app's own messages.** System notices injected into prompts must never show as the user's words, including notices cut short by truncation. A turn that only says "your add-ons loaded" (it happens each time a thread wakes) must stay quiet: no new answer, no notification, no voice.
11. **Devices disagree about the time.** The phone's clock ran a few seconds ahead of the computer's, which put messages after the answers they got. Put everything on one clock: the computer sends its time with every list.
12. **Things start in the wrong order at login.** The orb app starts before the private network is up. Anything asked once at start (who owns this computer) must be asked again until it answers, and a page that was refused must keep retrying quietly.
13. **Nothing the user is doing may belong to a screen.** On Android, a recording owned by a chat screen died when the phone turned (the screen is rebuilt) or when the user went back to the list. Recordings, sends and playback belong to the app.
14. **The agent app closes threads by itself.** It stops sessions when it quits or restarts, when a thread sits idle for hours, and all at once when memory runs low (a game starting closed every idle thread within seconds). Plan for sleeping orbs from the start: their history, voices and files must survive, and a message must be able to wake them.

## The orb on screen

### One orb per session

- **You get:** `$orb` in a prompt gives that session an orb; `$orb Some name` (the whole prompt) or `$orb "Some name"` (anywhere) names it; "dollar orb" works when dictated. `$orb off`, or Remove orb in its menu, takes it away. The orb goes when the session ends and comes back when it resumes.
- **Why:** the user follows a few sessions, not all of them. Joining must be explicit and cheap.
- **How:** the bridge spots `$orb`, writes `joined/<id>.json` and starts the app with `launch.json`'s `launch` command. The bridge keeps `sessions/<id>.json` current. When the agent quits, the session file goes but `joined/` stays, so a resumed session gets its orb back. The name shown is the user's own (Rename… in the menu, which wins), else the agent's title, else the folder.
- **Traps:** agents first titled their orb after the task of the moment, so names kept changing. The instructions now ask for 1 to 3 words naming the project or general area, given once. A session ends when its agent process ends (process id plus start time, against reused ids) or after 150 s without a heartbeat.
- **Code:** `app/agent_orbs/bridge/common.py` (`$orb` parsing), `app/agent_orbs/app.py`, `app/agent_orbs/store.py`, `app/agent_orbs/procs.py`.

### States you read at a glance

- **You get:** idle, a slow breath. Working, a thin arc circling, with a quick extra lap every 14 to 30 s. Ready, a double shiver, two ripple rings, a glow surge and a chime, then ripples every 3 to 7 s until heard. Playing, a livelier wobble and a brighter glow. Listening, coral, larger, a strong glow.
- **Why:** the point is knowing without reading anything.
- **How:** every motion is offset by a constant drawn from the session id, so a row of orbs never moves in step. Working also covers rendering the audio and transcribing a dictation. Heard answers stop pulsing and stay heard after a restart.
- **Traps:** ready must wait for the audio (lesson 6).
- **Code:** `app/agent_orbs/orb.py`, `app/agent_orbs/look.py`, [look.md](look.md).

### Grey while working

- **You get:** while its agent works, an orb turns grey and only its circling arc keeps the orb's colour. So across a row of orbs, colour means "something for you here" and grey means "still busy".
- **Why:** with several sessions running, the user wanted to see at once which ones had answered, without reading the arcs or hovering.
- **How:** the orb eases each of its four colours toward its own lightness over about 0.6 s; a world's image is drained the same way, its transparency kept. It follows the agent's own working flag, not the orb's working look: waiting on the user and voicing the answer already count as done, so the orb is in colour before the chime. On by default; the menu's Grey while working, or `greyWorking` in the settings call, turns it off for every orb.
- **Code:** `app/agent_orbs/orb.py`, `app/agent_orbs/look.py` (`desaturate`, `greyed`).

### The bar under the orb

- **You get:** hover an orb and a small bar opens under it: play, its name, microphone. While an answer plays, its waves in the orb's colour with pause and a microphone (stop and answer at once), and a click on the waves moves there. While you talk, your voice's waves in grey with cancel, Queue (kept for your next prompt, no answer starts) and send.
- **Why:** clicking and holding the orb itself for everything was awkward; the phone app's play button, waves and Queue worked so well that the user wanted them on the computer, Queue above all, for a few rounds of feedback on the same thing before the agent answers.
- **How:** one small window per orb, which is also its name tag: click-through while it shows only the name, taking clicks (never the keyboard) as a bar. It stays a moment after the mouse leaves the orb so the mouse can reach it. The voice's waves come from the samples playing, the live waves from the microphone's 50 ms blocks. Pause holds the voice in the mixer; Queue writes a queued note like the phone's.
- **Traps:** a click on the bar's buttons while listening first looked like a click away and cancelled the dictation; the bar is now excluded from that check. The name tag let the mouse through, so hovering it did nothing; the pointer is now read against the pill, name or bar. Raising every window to the top in turn every few seconds made an orb flash over the card: they are now stacked in one pass, each right under the one before.
- **Code:** `app/agent_orbs/orb.py` (`OrbBar`), `app/agent_orbs/app.py` (`_tick_tags`, `bar_action`), `app/agent_orbs/audio.py` (pause, seek), `app/agent_orbs/stt.py` (levels).

### Names under the orbs

- **You get:** Show names keeps each orb's name in a small white pill under it, all the time, not only on the hover card.
- **Why:** with many orbs the user wanted to know which is which without hovering each one.
- **How:** a small click-through window per orb that follows it, fades with the orb's transparency, and opens into the bar on hover. Off by default; the menu's Show names, or `names` in the settings call, for every orb at once.
- **Code:** `app/agent_orbs/orb.py` (`NameTag`), `app/agent_orbs/app.py`.

### Waiting on you

- **You get:** when the agent asks a question, wants a plan approved or needs a permission, the orb chimes even mid-turn. A click speaks the question with its choices, the plan, or what needs approval. The card says "Waiting for you".
- **Why:** questions got lost while the user looked elsewhere, and the agent sat idle.
- **How:** the bridge sets `waiting` in the session file: `what`, `question`, `options`, and a `detail` such as the command's own description, the file to edit or the site to open. The app treats it as ready. The user still answers in the agent.
- **Code:** `bridges/claude-code-mod/hooks/register.ts`, `app/agent_orbs/bridge/hook.py`, `app/agent_orbs/app.py`.

### The hover card

- **You get:** on hover the orb swells by 7.5 % and a white card fades in above it (below it at the top of the screen): the title, plus the last prompt while it works, the spoken text while it plays, the last spoken text after 1.5 s on a heard orb, the live words while dictating, the question while it waits, and a count of what waits for the next prompt ("2 attached · 1 note for your next prompt").
- **Why:** a glance at what an orb is doing, without opening anything.
- **How:** drawn by the orb's own window. Keep card holds it 0 to 30 s after the mouse leaves; with auto speak it also shows an answer while it plays by itself.
- **Code:** `app/agent_orbs/orb.py`.

### Placement, sizes and screens

- **You get:** new orbs line up near the bottom of the main screen (three from the bottom-left corner, three from the bottom-right, then a row up). Drag one anywhere and its place is kept. Sizes 56, 72, 92 or 116 pt per orb.
- **Why:** a stable place per session is how the user finds it without reading.
- **How:** positions are saved per session. When a screen is plugged in or out, every orb is resized for the new scale and brought back onto a visible screen. The window is larger than the orb, to give the glow and ripples room, but only clicks within the radius plus 5 pt act on it.
- **Traps:** a Qt menu created without a parent took the main screen's scale, so on a laptop screen at 150 % it opened tiny. The menu is now created on the orb's own screen.
- **Code:** `app/agent_orbs/app.py`, `app/agent_orbs/orb.py`.

### Colours that stay

- **You get:** each session keeps its colour, different from every other visible orb. Change colour picks another free one and fades it in.
- **Why:** colour is the fastest way to tell orbs apart.
- **How:** twelve palettes of four stops. A new orb takes its colour from a hash of its session id, or a free one if that colour is taken, and the choice is saved.
- **Code:** `app/agent_orbs/look.py`, `app/agent_orbs/app.py`.

### Windows that never get in the way

- **You get:** borderless orbs, always on top, over borderless full-screen games, out of window switching, never taking the keyboard. Optionally hidden from screen sharing.
- **Why:** the orbs live on top of real work and games.
- **How:** a native layer per operating system. Windows: non-activating, click-through outside the orb, excluded from capture. macOS: an accessory app with non-activating panels on every Space. Linux: Qt's own flags under X11 or XWayland.
- **Traps:** Windows has no public way to pin a window to every virtual desktop (the known method is undocumented and breaks with updates), and nothing shows over exclusive full-screen games; both are left as limits. Linux cannot hide a window from capture.
- **Code:** `app/agent_orbs/native/`.

### Per-orb settings and the menu

- **You get:** a right-click menu per orb: type reply, size, transparency (0 to 80 %; solid again under the mouse and while listening), keep card, auto speak, radio, cave, light voice, rename, change colour, open session (brings its terminal or app forward), remove orb, clear notes, cancel dictation, theme, palette, chime, voice profile, show names, grey while working, hide from screen sharing, wake page, quit. Each orb's settings are kept across restarts.
- **Why:** some orbs matter more than others; one may speak by itself, another stay faint.
- **How:** settings are saved in the app's state, and every one is also reachable by HTTP (see "Settings by voice").
- **Code:** `app/agent_orbs/app.py`, `app/agent_orbs/store.py`.

### Chimes

- **You get:** a soft chime when an answer can be heard (Breath, the default, Bell, Drop, or off), and a low tone when something fails.
- **Why:** a sound tells you without looking; the user wanted it quiet and airy.
- **How:** the chimes are synthesized, original sounds ("Breath" is an airy, hollow note, like breath across a bottle). No chime while a microphone is on.
- **Code:** `app/agent_orbs/speech.py`, `app/agent_orbs/app.py`.

### The reply box

- **You get:** double-click an orb (or Type reply…) for a small white panel above it: the latest spoken answer as selectable text, and a multi-line input. Enter sends, Shift+Enter starts a new line, Escape closes. Drafts are kept per orb.
- **Why:** to read and answer without sound.
- **How:** the only orb window that takes the keyboard. When it closes it gives the keyboard back to the app that had it, and clicking another app closes it. Reading counts as hearing. Sent text goes like dictation: at once, or as a note while the session works.
- **Traps:** the first click of a double-click must not start playback. It doesn't, because a click waits 0.35 s before playing.
- **Code:** `app/agent_orbs/replybox.py`, `app/agent_orbs/native/`.

### Drop context on an orb

- **You get:** drop files, images, links or text on an orb (a white ring while hovering, a flash on drop), or paste them into its reply box. They go in front of the next prompt, typed or dictated.
- **Why:** to hand context to an agent without switching windows.
- **How:** each item becomes a note file (`kind`: file, link or text). Files go by their path and are never moved. An image without a file is saved as a PNG in `attachments/` for 14 days, so the agent can open it. The bridge puts them first, under "Attached to this prompt:", one line each.
- **Code:** `app/agent_orbs/app.py`, `app/agent_orbs/orb.py`, `bridges/claude-code-mod/hooks/register.ts`.

## Hearing answers

### A spoken version written by the agent

- **You get:** a click plays one to three plain sentences, the outcome first. The written reply stays complete.
- **Why:** a written reply read aloud is long and full of paths, code and lists.
- **How:** while an orb is on, the bridge adds instructions to the agent's context: end every turn with one `orb_say` call holding the spoken version (no Markdown, paths, code, URLs or IDs), in the style of the current voice profile, with a short reminder on each prompt. The tool stores `spoken = {turnId, text}`. Without one, the app reads the cleaned reply, cut at a sentence near 780 characters, followed by "The rest is in the written reply."
- **Traps:** lesson 8. After the agent's context is cleared, only the short reminder is left, so the style can weaken.
- **Code:** `app/agent_orbs/bridge/common.py`, `app/agent_orbs/speech.py`, `bridges/claude-code-mod/hooks/register.ts`.

### Ready before you click

- **You get:** a click plays at once.
- **How:** the audio renders in the background as soon as the spoken text exists, often before the turn ends. Every voice made is also kept on disk for ten days (`voice-cache`), so a restart doesn't make it again. A click waits 0.35 s (to tell it from a double-click or a hold); a click while the audio is still rendering queues it; a second click stops with a 0.5 s fade.
- **Traps:** the app kept one "being made" mark per orb. Two voices asked together wiped each other's mark, and the GPU made the same two voices for ten minutes while everything else waited. Keep a set of voices being made per orb.
- **Code:** `app/agent_orbs/speech.py`, `app/agent_orbs/app.py`, `app/agent_orbs/paths.py`.

### No cut first word

- **You get:** the first word of an answer is never lost.
- **How:** pressing an orb opens the sound output at once. A sound on a freshly opened output waits in silence until the device has had its wake time (`wake` in `config.json`, 0.65 s; 0 turns it off). The output closes after 4 quiet seconds.
- **Traps:** lesson 1. It looked like a rendering bug at first; stopping and clicking again within a few seconds played it whole, which pointed to the device.
- **Code:** `app/agent_orbs/audio.py`.

### Voice profiles: a voice and a manner

- **You get:** Butler, the default: a calm, very polite British butler ("Done, sir. The three prompts are open. Shall I draft the comment?"). Standard: a friendly colleague, plain, up to five short sentences.
- **Why:** a consistent character makes very short answers feel natural, and the style belongs with the voice.
- **How:** a profile pairs a voice name and speed with a speaking style that the bridge adds to the agent's instructions. One profile applies to every session, changed from the menu (`profile` in `config.json`).
- **Code:** `app/agent_orbs/bridge/common.py`, `app/agent_orbs/speech.py`, [voice.md](voice.md).

### One cloned voice that stays the same person

- **You get:** George, a calm British male voice, identical on every sentence and every answer.
- **How:** Ming 3.0 TTS 0.5B on an NVIDIA GPU, in its own environment, kept warm by a worker process that answers one JSON line per request and exits after 20 idle minutes. The anchor: the model's built-in voice says one sentence six times, each take is transcribed back, and the take with the exact words, a length closest to 6.3 s and no long pause is kept with its transcript. Every line is cloned from that clip. All engines' output is levelled the same way (speech frames to -18 dB RMS, peak capped at 0.89). If anything fails, the voice falls back to Kokoro, then to the system's own voice: never silence.
- **Traps:** lesson 2. Ming pins an old PyTorch build that predates recent NVIDIA cards, so setup installs a newer one and switches off a text-normalisation package that only installs through conda. Ming takes about 3.3 GB of the card's memory and about 30 s to load the first time. A higher GPU priority didn't help while a game ran. The repository ships its anchor clip so every install gets the same George.
- **Code:** `voice/ming_worker.py`, `voice/george-ref.wav`, `app/agent_orbs/anchor.py`, `app/agent_orbs/speech.py`.

### Light voice, and the GPU-busy switch

- **You get:** while a game holds the GPU, answers stay quick in a plainer voice. Per orb, Light voice uses it always.
- **Why:** with a game running, cloning took 3.5 times the speech's length; Kokoro on the processor takes about a third of it.
- **How:** before each render the app asks `nvidia-smi` how busy the card is (cached 10 s). At 35 % or more from another program, it uses Kokoro `bm_george` and stops the idle Ming worker so the game gets its memory back. Light voice per orb renders with Kokoro whatever the profile; switching it makes the current answer again at once.
- **Code:** `app/agent_orbs/speech.py` (`pick_engine`).

### A voice of its own per orb

- **You get:** each new orb gets one of the favourite voices at random and keeps it. The agent changes it on request: a voice name, "random" for another favourite, or "usual" to go back.
- **Why:** to tell orbs apart by ear. The favourites came from a trial of all 28 English Kokoro voices, rated one by one.
- **How:** `voices` in `config.json` lists the favourites; a new orb takes one no other orb speaks with, if it can. The `voice` setting accepts any English Kokoro voice from the next answer on, with no restart. These voices run on the processor, so they stay themselves while a game holds the GPU.
- **Code:** `app/agent_orbs/app.py`, `app/agent_orbs/store.py`, `app/agent_orbs/speech.py`.

### Voice effects: radio and cave

- **You get:** two sliders per orb, Radio and Cave, each off or 10 to 100 %. Both on, they stack: through the radio first, then into the cave.
- **Why:** a character for an orb, and another way to tell them apart.
- **How:** the effect is added when the voice is made, so the laptop, the phone and the history all hear the same thing; a new setting makes the answer again once the slider rests. Radio: 300 to 3400 Hz, softly saturated, the faintest hiss 40 dB under the voice, eased in and out, mixed with the plain voice by strength. Cave: the voice, then 2.8 s of noise falling as (1 - t/T)^3.2, near rock at 23 to 131 ms after 20 ms of nothing, highs above 3800 Hz swallowed, the plain voice at 0.8.
- **Traps:** a strength that sounds right on laptop speakers is too faint on a phone, so the cave starts at 70 %.
- **Code:** `app/agent_orbs/speech.py`.

### Auto speak, and waiting while the user talks

- **You get:** per orb, a new answer can play by itself after its chime, one orb at a time, never while a microphone is on. While the user is talking to an orb, its new answer waits for them to finish.
- **How:** a hold: a program that hears the user (a full-screen voice page, say) calls `POST /api/orbs/<id>/hold` every 2 s while they talk. Until the hold passes (never more than 15 s ahead), the orb's new answer doesn't play by itself, neither on the laptop nor on the phone; a tap still plays at once.
- **Code:** `app/agent_orbs/app.py` (`hold`), `app/agent_orbs/phone.py`.

## Talking to an agent

### Hold to talk

- **You get:** hold an orb for half a second (0.8 s on an orb with an answer you haven't heard): it turns coral, "Starting microphone…", then "Listening · Click to send". Release and talk as long as you like; the words appear live on the card. One click sends. To cancel: click anywhere else, drag about 60 pt away before releasing, or right-click.
- **Why:** talking is faster than typing, and once the orb is held the hands are free.
- **How:** Parakeet TDT 0.6B v3 (int8 ONNX) on the processor; live words refreshed about once a second, then a clean final reading of the whole recording. Starting stops any playback; while the microphone is on there is no chime and other orbs ignore clicks. Spoken shortcuts become written ones ("dollar orb" becomes `$orb`). Every transcript is logged on the machine.
- **Traps:** at 0.3 s, too many clicks meant to play an answer started listening instead. A press first wakes the sound output (opening it blocks for a moment), and a busy frame can hold the event loop, so the hold timer could run out before the release was even read. The hold now starts counting after the wake, it is longer (0.5 s, 0.8 s on an unheard answer, `hold` in the settings call), and when it runs out the physical button is checked: already let go, it is a click.
- **Code:** `app/agent_orbs/stt.py`, `app/agent_orbs/orb.py`, `app/agent_orbs/app.py`.

### Delivering what was said

- **You get:** the text goes to that session as the user's prompt.
- **How:** the app writes `inbox/<id>.json`. A bridge that can submit prompts (the Claude Code mod, OpenCode) submits it, queued if a turn runs. For agents that take no prompt from outside their terminal (Claude Code with hooks, Codex), the text goes to the clipboard and the session's window comes forward. If a bridge fails to submit, it writes `inbox/<id>.failed.json` and the text goes to the clipboard with an alert tone.
- **Traps:** two quick sends to an idle orb overwrote each other; they now join.
- **Code:** `app/agent_orbs/app.py`, `bridges/claude-code-mod/hooks/register.ts`, `bridges/opencode/agent-orbs.ts`, `app/agent_orbs/native/_windows.py`.

### Notes while the session works

- **You get:** talking to a working orb doesn't interrupt it. What you say waits as a note ("Kept for your next prompt"), and the next prompt, typed or dictated, goes out with the notes in front of it: "While you were working, I said: …". Clear notes drops them.
- **Why:** ideas come while the agent works, and queued prompts derailed its turn.
- **How:** one file per note in `notes/<id>/`, named so that they sort in order. When the next prompt goes, the bridge reads them in order, deletes them and puts them in front. A note queued on purpose from the phone is worded "Before this prompt, I also said".
- **Traps:** a dictation begun while the session worked, but sent just after the turn ended, became a prompt of its own; it now stays a note, since the user was still talking about the running turn. Conversely, a message that wakes a sleeping orb must be a prompt, not a note.
- **Code:** `app/agent_orbs/app.py` (`_deliver`), `bridges/claude-code-mod/hooks/register.ts`.

### Nothing skipped: reading again what the model dropped

- **You get:** long dictations arrive whole.
- **How:** the final reading uses word timings. A stretch of voice with no word within a second of it is read again on its own (from the last word read, when the voice runs on from it) and replaces what the reading had there, if it hears at least three more words that are not fillers. When that finds nothing, a recording under 40 s is read again whole, slightly changed (louder, dithered, quieter, or split at the pause), and a clearly fuller reading is kept. It costs up to about 3 s, and only when a skip is found.
- **Traps:** lesson 3. The first fix re-read the whole recording in changed copies; on a one-minute message every copy skipped the same last sentence and the message waited 12 s. Reading only the skipped stretch fixed both. Checked on kept real recordings in six versions each: every skipped reading came back whole and nothing else changed.
- **Code:** `app/agent_orbs/stt.py`.

### A dead microphone is opened again; silence is said

- **You get:** a dictation that would have come back empty works on the first try, or says "the microphone sent only silence" instead of vanishing.
- **How:** a stream with nothing but zeros (below one 16-bit step) for 1.2 s after opening is closed and opened again, up to eight times (2 s after a reopen, for someone who waits before speaking). On the phone path, a recording with no voice in it is never sent. Each start logs whether a sound was playing, to settle the cause.
- **Traps:** lessons 4 and 5. The first fix compared samples with exact zero and missed the dead stream's specks. One suspected cause: a wireless headset that serves one device at a time leaves the other device's microphone present but silent.
- **Code:** `app/agent_orbs/stt.py`, `app/agent_orbs/phone.py`, `app/agent_orbs/app.py` (the start log).

## The agent side

### A file protocol any agent can join

- **You get:** a bridge for a new agent is a small piece of code.
- **How:** the app and the agents never talk directly. They share a data folder per user (`AGENT_ORBS_HOME` overrides it): `joined/`, `sessions/`, `inbox/`, `notes/`, `attachments/`, `artifacts/`, `requests/`, `relay/`, `config.json`, `instructions.json`, `launch.json` and an `app-alive` heartbeat. Every file is written whole, to a temporary name and then renamed over the old one.
- **Traps:** when the app went away, every orb session started it at the same moment. The extra copies exited on the lock but had already written `instructions.json`, and on Windows the clashing renames left temporary files behind. Write shared files only once the lock is held, retry a busy file briefly, and always remove the temporary file.
- **Code:** [protocol.md](protocol.md), `app/agent_orbs/paths.py`, `app/agent_orbs/launch.py`.

### Four bridges

- **You get:** orbs in Claude Code, Codex and OpenCode.
- **How:** Claude Code and Codex share a hook bridge (a command run on each lifecycle event, with the event's JSON on stdin) and a minimal MCP server offering `orb_say`. OpenCode gets a plugin. Claude Code also has a mod for its mod engine, the richest bridge: it submits dictation, carries notes, reports live steps, and offers `orb_send` and `orb_compact`.
- **Traps:** the hook bridge uses only the standard library so a hook starts fast. The MCP server finds its session from a `session` argument the instructions give the model, or from the agent process that started it.
- **Code:** `app/agent_orbs/bridge/`, `bridges/claude-code-mod/`, `bridges/opencode/`.

### Instructions that travel with the orb

- **You get:** every orb session knows how to speak for the orb and how to change it.
- **How:** while joined, the bridge adds to the agent's context: the `orb_say` rules, the speaking style of the current profile, the orb's id with the call that changes its settings, and a note that prompts may be speech transcriptions, so a word that reads oddly should get a "Did you mean …?" before any action.
- **Code:** `app/agent_orbs/bridge/common.py`, `app/agent_orbs/setup.py` (`instructions.json`), `bridges/claude-code-mod/hooks/register.ts`.

### Each answer with its own prompt

- **You get:** a history where every answer sits under the message that asked for it, on the phone and in the logs.
- **How:** the mod records each turn's own prompt with its time (`turnPrompt`, `replyPrompt`, `promptAt`, `promptsPerTurn`), and `null` for turns the user didn't start. The app takes them as they are. Prompts are kept whole. A turn that failed with nothing said doesn't replace the last answer. The app keeps the last 40 exchanges per orb on disk, from when it first saw each answer.
- **Traps:** lessons 7 and 10. Prompts were once cut at 600 characters, so long dictations showed cut and their voice messages vanished.
- **Code:** `bridges/claude-code-mod/hooks/register.ts`, `app/agent_orbs/store.py`, `app/agent_orbs/app.py`.

### Live step and the task list

- **You get:** on the phone, while an orb works, the step of its task list under way ("Test it · 3 of 4") and the last thing it did, in words. The whole list sits at the bottom of the chat: done steps as filled dots, a spinner on the current one, empty rings for the rest.
- **Why:** to see where the agent is in its plan without reading its output.
- **How:** the mod follows the task list tools (`update_plan`, `TodoWrite`) and every tool call's own description ("Editing OrbActivity.java", "Searching the web") and writes `doing` into the session file: the step, its number, how many, the last action and up to 20 plan items with their state. The agent's reasoning is not shown: too long and raw.
- **Traps:** the session file now changes at every tool call, so the app refreshes far more often. That exposed the "being made" mark bug (see "Ready before you click").
- **Code:** `bridges/claude-code-mod/hooks/register.ts`, `app/agent_orbs/app.py`, `android/app/src/main/java/dev/agentorbs/phone/OrbActivity.java`.

### orb_send: files from the agent to the phone

- **You get:** "send me the chart" puts the file in the orb's chat on the phone and on its Artifacts screen.
- **How:** a tool with `path`, `caption` and `name`. The bridge copies one regular file, up to 200 MB, into `artifacts/` and writes its description last. The app lists them, serves the files with byte ranges (audio and video play while they arrive), makes small previews of images, and removes them after 30 days. The same unchanged file from the same orb within 5 minutes is refused with "Already on the phone".
- **Traps:** a session sent the same PDF twice, 18 s apart; hence the refusal. A file brings no notification of its own (the orb's answer announces it), or the badge never clears.
- **Code:** `bridges/claude-code-mod/hooks/register.ts`, `app/agent_orbs/artifacts.py`.

### orb_compact: compacting by asking

- **You get:** saying "compact" compacts the conversation once the answer ends.
- **How:** the tool runs the agent app's own `/compact` as if the user typed it, with an optional focus. It runs from a timer just outside the tool's hook, because the app refuses a command run inside a hook the turn waits on.
- **Code:** `bridges/claude-code-mod/hooks/register.ts`.

### Settings by voice

- **You get:** "cave at 40", "make it smaller", "a British voice": the agent changes the orb at once, with no menu.
- **Why:** the user works by voice and doesn't touch menus. Every setting must be reachable by the agent and apply live.
- **How:** `GET` and `POST /api/orbs/<id>/settings` on the computer, with any of `fx` (radio, cave), `light`, `voice`, `autospeak`, `size`, `transparency`, `keepCard`, `colour`, `look`, `name`, and for every orb at once `names`, `greyWorking`, `hold`, `liveLines`, `listenStatus` and `cardFolder`. The answer says what was applied, what was refused, and the settings now. Each orb session is told its own id and the exact call. A sleeping orb takes `fx`, `light` and `autospeak`; the rest needs it awake.
- **Traps:** a call from this computer is trusted only when it reaches `127.0.0.1` directly, not through the private-network proxy, which always adds forwarding headers even when a caller forges the host name.
- **Code:** `app/agent_orbs/app.py`, `app/agent_orbs/phone.py`, `app/agent_orbs/bridge/common.py`.

### Quiet housekeeping, safe reloads

- **You get:** no empty "the orb is back" answers, and no answer that plays the previous answer's words.
- **How:** a turn whose only content is the agent app's "add-ons loaded" notice leaves the last answer as it was, and `orb_say` answers that nothing was sent. The agent app's notices are removed from every prompt shown, including notices cut short. After a reload, the mod takes back its state from the session file, filling only what is still unset.
- **Traps:** lessons 9 and 10. The reload bug only appeared in turns that edited the bridge itself, because the agent app reloads it before running its tool.
- **Code:** `bridges/claude-code-mod/hooks/register.ts`, `app/agent_orbs/app.py`.

## Sessions asleep and waking

### Sleeping orbs

- **You get:** when a thread closes, its orb sleeps instead of vanishing. Its history, voices and files stay, and its chat on the phone still reads and plays.
- **Why:** lesson 14.
- **How:** a sleeping orb is one that has `joined/` but no live session. The app serves its history and voices as kept on disk (or makes a voice then), and its entry names its newest file, so the phone still fetches the files it sent.
- **Code:** `app/agent_orbs/app.py`, `app/agent_orbs/wake.py`.

### The wake page

- **You get:** a page, in the computer's browser or on the phone, listing the sleeping orbs: Wake, Wake all (one every six seconds), and a cross to forget one.
- **How:** the Claude desktop app keeps a link per thread; opening it reopens that thread, and its orb is back in about ten seconds. Archived threads are left out of Wake all.
- **Traps:** opening a link brings the agent app's window forward, so the orb app puts it back down once the orb is back, unless it was in front. Each wake starts a turn that only says the add-ons loaded (lesson 10).
- **Code:** `app/agent_orbs/wake.py`, `app/agent_orbs/phone.py`, `app/agent_orbs/phone_web/index.html`.

### A message wakes a sleeping orb

- **You get:** a message sent to a sleeping orb wakes it and gets an answer, even with nobody at the computer and the screen locked.
- **Why:** the agent app reopens a thread from its link but only starts it while its window shows that thread, so with the computer locked it never woke and the message went nowhere.
- **How:** the app writes `relay/<id>.json` for an awake orb's bridge, which sends the text to the sleeping thread with the agent app's own session tool (`send_message`), wrapped so that the woken session treats it as the user's prompt. If no awake bridge takes it within 15 s, the app reopens the thread through its link and delivers the message once the orb is back (several messages join in one prompt). If that fails within three minutes, the message waits as a note for the next prompt.
- **Traps:** when every thread closed at once, no orb is awake to pass a message on, so the first wake briefly shows the agent app's window. Kept as a known limit.
- **Code:** `app/agent_orbs/app.py`, `bridges/claude-code-mod/hooks/register.ts`, `app/agent_orbs/wake.py`.

### A new session from the phone

- **You get:** a "+" in the phone's list: pick a folder, a name and a first message, and a new session starts on the computer with its own orb, its first answer already in the chat.
- **How:** `POST /api/orbs/new` writes `requests/<id>.json` for an awake orb's bridge (an idle one first; with none awake, the latest sleeping orb is woken first). The mod starts the session with the agent app's own `start_session`, detaches it so it stands on its own, and gives it `$orb <name>` and the message as its first prompt. The new session's mod takes its first answer from the transcript. A request older than five minutes is refused.
- **Traps:** it works only while the agent app runs, and the new session starts with the permission mode of the session that started it.
- **Code:** `app/agent_orbs/app.py`, `bridges/claude-code-mod/hooks/register.ts`, `android/app/src/main/java/dev/agentorbs/phone/NewOrbActivity.java`.

### Start at login

- **You get:** on Windows, the orb app starts at login and opens the wake page if orbs sleep.
- **How:** a per-user Run entry starts `python -m agent_orbs.login`.
- **Traps:** the Claude desktop app is an MSIX package with its own private copy of `%LOCALAPPDATA%` and `%APPDATA%`. Orb data written by sessions inside it lives in the package's `LocalCache`, and so does a Python installed by uv from inside it. The login entry points at the package's copy, and a directory junction makes that Python visible from outside.
- **Code:** `app/agent_orbs/login.py`.

## The phone

### A private, safe way in

- **You get:** the orbs on the phone, from anywhere, with no account and nothing open to the internet.
- **How:** the orb app serves a small web app on `127.0.0.1` only. A private network (Tailscale's `serve`) carries it to the user's own devices over HTTPS, which the phone's microphone requires. Who may call: a request through the proxy from a device of the computer's own network user (an identity header clients can't set), a phone paired with a six-digit code (five minutes, five tries, the token kept hashed), or a program on the same computer calling `127.0.0.1` directly. Every API call needs an `X-Orbs` header and, when the browser names one, the page's own origin, so another site can't send a prompt. Only local and private-network host names are answered. Orb ids are checked (no path traversal), and authentication comes before reading a body.
- **Traps:** lesson 12: at login the app asked the network once who owns the computer, got no answer, and refused the phone until a restart. It now asks every 5 s for two minutes, then every minute, and the page keeps retrying.
- **Code:** `app/agent_orbs/phone.py`.

### The installable web page

- **You get:** a page that installs on the phone's home screen: every orb, its answer to hear, and answers by voice, text or photo.
- **How:** the phone records 16 kHz, 16-bit mono audio and the computer reads it with the same model as dictation, so the words never leave the user's network. Recordings over 85 s are read in pieces of at most a minute, cut at pauses.
- **Code:** `app/agent_orbs/phone_web/`, `app/agent_orbs/phone.py`.

### Android: chats like a messaging app

- **You get:** every orb, awake or asleep, as a conversation in one list, newest first. The preview says "You: …" when the user spoke last, otherwise the answer; an unread answer is bright, with a dot in the orb's colour; while an orb works, its step shows in the preview's place. Holding a row gives Talk, Archive, Mute, Float and Profile. Archived chats show when the list is pulled down from its top, and a new answer brings one back. The profile (a tap on the chat's name) holds rename, look, float, auto speak, mute and the notes waiting.
- **Why:** the user's benchmark is a mainstream messaging app: simple, every feature earning its place.
- **How:** the list comes from `GET /api/orbs`. Opening a chat marks its answer read on the computer (`POST /api/orbs/<id>/read`), which clears the notification, the dot, the badge and the laptop orb's "new" together. Profile changes go to the laptop too (`/rename`, `/look`, `/colour`, `/clear-notes`).
- **Code:** `android/app/src/main/java/dev/agentorbs/phone/MainActivity.java`, `ArchivedActivity.java`, `PullDown.java`, `ProfileActivity.java`.

### Android: notifications that are ready to play

- **You get:** a notification when an orb has a new answer or waits for the user, even with the app closed. A tap opens the chat and plays the answer.
- **How:** a background service long-polls `GET /api/orbs?wait=<sig>`, which answers only when something changed, or after 25 s. A new answer's notification waits until its voice has reached the phone (a minute at most); questions notify at once. The open chat never notifies; only unread chats count on the badge. The always-on connection notification has its own channel, so it can be hidden alone.
- **Traps:** one notification per file kept the badge up until each was tapped; files no longer notify. Turning off all notifications to hide the connection one silenced the answers too: give it its own channel.
- **Code:** `android/app/src/main/java/dev/agentorbs/phone/WatchService.java`, `OrbsApp.java`.

### Android: one player for the whole app

- **You get:** what plays goes on across screens, shown by a floating mini player at the foot of every other screen. Voices play at 1x, 1.5x or 2x. Dragging along a wave moves through the answer. An answer that ends is followed by the next unheard ones. Auto speak plays through the same player, so its wave moves in the chat.
- **How:** one player for the app, the last 200 voices kept on the phone, and the voices of a chat's last answers fetched ahead when it opens (`?prefetch=1`, which doesn't count as heard). It plays at the media volume and pauses music. A new answer shows only once its voice can be heard (`voiceReady`; after two minutes it shows anyway).
- **Traps:** auto speak first used the assistant sound stream, which has its own volume on some phones; it now uses media. With the screen locked, the phone slept between fetching a voice and speaking it: hold a partial wake lock from the new answer until it has been spoken (five minutes at most). A second player for auto speak meant the chat never showed it playing.
- **Code:** `android/app/src/main/java/dev/agentorbs/phone/Audio.java`, `MiniPlayer.java`, `Voices.java`, `WaveView.java`, `LiveWaveView.java`.

### Android: voice messages that are never lost

- **You get:** record from a chat, the list, the floating orb or a notification: tap to start and tap to send, or hold and release. Queue keeps the message as a note instead of starting a turn. Swiping the mini player away discards a recording, with Undo for five seconds. "Not sent" sends again on a tap.
- **How:** one recording for the whole app, not for a screen. It goes on across screens and other apps, shown by the mini player and by a notification with Send and Cancel. It ends only on Send, Cancel, letting go of a held button, or ten minutes. Sends go one at a time, in order, and survive their screen; a send is tried again for about half a minute when the computer refuses the connection or its proxy answers 502, 503 or 504, and is never sent twice. The phone says what ended each recording, and the computer logs where the voice is in it and keeps the last 40.
- **Traps:** lesson 13. A held button that the system interrupted sent the message instead of keeping it going. A tap on the orb in the list while recording meant "send" by habit; it now opens the chat with the recording going on.
- **Code:** `android/app/src/main/java/dev/agentorbs/phone/Audio.java`, `OrbActivity.java`, `MiniPlayer.java`, `Resend.java`, `Sent.java`.

### Android: the chat

- **You get:** the user's messages and the answers both drawn as voice messages (play, a wave that fills as it plays, the length, the time). Show transcript unfolds the words. A tap on an answer plays it; holding it, or Full answer, opens it formatted to read. The last ten exchanges show, with "Show earlier messages" for more. The chat sticks to the bottom. What will go with the next prompt sits together at the very bottom, under the task list.
- **How:** history comes a page at a time (`?limit=N`, with `total` and `before`) and only when the orb changed. Messages and files are merged by time on the computer's clock. A small Markdown renderer with no library draws headings, lists, code, quotes and links, and turns a table into one short block per row.
- **Traps:** a message bubble holding the focus made Android scroll to the top on each redraw; messages no longer take focus. Lessons 7 and 11.
- **Code:** `android/app/src/main/java/dev/agentorbs/phone/OrbActivity.java`, `AnswerActivity.java`, `Markdown.java`, `Sent.java`.

### Android: sending anything to an agent

- **You get:** the paperclip sends any file, up to 200 MB (a photo, a screen recording, a document), for the next prompt. Queued things show as small cards above the message box, each with a cross to remove it. Once sent, a prompt's attachments sit above it: a few at their own size, many in one frame across the width. A picture opens full size over the chat while a recording goes on, so the user can talk about what they see.
- **How:** `POST /api/orbs/<id>/file?name=` writes the file as it arrives under its own name. A video is turned on the computer into still frames (one a second, at most 60, 720 pixels wide) and the words said in it, read with the speech model; the note tells the agent where they are.
- **Traps:** a queued card first showed in the chat, then jumped into the tray when the computer answered. It now goes straight into the tray, faded until the computer has it. The app may show the settled state before it is confirmed, as long as it corrects itself.
- **Code:** `app/agent_orbs/uploads.py`, `android/app/src/main/java/dev/agentorbs/phone/Cards.java`.

### Android: artifacts

- **You get:** files the agents sent, in the chat and on an Artifacts screen (by day, then by orb), with a strip of the newest on the home screen. Viewers: images to zoom, audio and video streamed (videos loop), PDFs page by page with pinch to 5x, text with Markdown formatted. Open with, Share, and Copy name, which copies the name, the orb, the day and where the computer keeps the file, so any agent can open it from a paste.
- **How:** files download by themselves (up to 100 MB). Previews are kept in memory, so cards don't flicker on redraw. A small read-only provider shares files from the app's cache.
- **Traps:** PDFs exhausted memory until pages were drawn only as they scroll into view; two downloads of the same file corrupted it, so there is one download per file. A tap on a video's timeline went back to its start: Android seeks to the keyframe before the point by default, and the computer's clips (Sentinel's 15-second ones) hold a single keyframe, at the start. The video now seeks to the exact moment (`SEEK_CLOSEST`, Orbs 0.81).
- **Code:** `android/app/src/main/java/dev/agentorbs/phone/ArtifactsActivity.java`, `ArtifactActivity.java`, `Gallery.java`, `ZoomPages.java`, `ZoomImageView.java`, `FilesProvider.java`, `app/agent_orbs/artifacts.py`.

### Android: the floating orb

- **You get:** an orb over every other app, like a chat head: tap to listen, hold to talk, and its chat opens as a panel over the current app. One bubble, with a badge counting new answers. Drag it onto a cross to put it away.
- **Traps:** several bubbles stacked looked messy; one bubble is clearer. A label belonging to the floating orb stayed stuck when a recording ended elsewhere. The app must not crash when the user revokes the overlay permission.
- **Code:** `android/app/src/main/java/dev/agentorbs/phone/Floats.java`, `PanelActivity.java`.

### Android: readable offline

- **You get:** with the computer off or away, every chat still reads and its kept voices play, marked "Laptop unreachable · saved" with the time.
- **How:** the list, each chat's latest exchanges and the files are saved on the phone as the computer last gave them.
- **Code:** `android/app/src/main/java/dev/agentorbs/phone/Offline.java`.

### Android: updates in one tap, and reports that explain

- **You get:** a banner when the computer serves a newer build; one tap installs it.
- **How:** `android/publish.py` builds the app and puts it in the data folder with its version, which the computer serves. The app installs its own update without Android's confirmation once it is the installer of record (`USER_ACTION_NOT_REQUIRED` with `UPDATE_PACKAGES_WITHOUT_USER_ACTION`). It installs only a version newer than its own, never during a recording, and restarts its link afterwards. Crashes are kept and sent at the next start; each start also reports its version and Android's own record of why it was last stopped.
- **Traps:** an install could hang inside Android; taps were then ignored, and the hung installs finished later and put an older version back. Every install left waiting is now dropped before a new one and at each start. The start reports showed that what looked like crashes were installs.
- **Code:** `android/app/src/main/java/dev/agentorbs/phone/Updater.java`, `UpdateReceiver.java`, `UpdatedReceiver.java`, `android/publish.py`, `app/agent_orbs/phone.py`.

### Android: appearance, and the glass mini player

- **You get:** Dark, Light or Match the phone. One accent for every chat; only the orbs keep their colours. Over a file, the mini player is clear glass. No tips, hints or explanatory lines anywhere.
- **How:** every colour comes from one palette per appearance, so a new appearance is one more palette. The glass draws the page behind it again into a RenderNode, blurs it with a RenderEffect and bends it at the rims with an AGSL lens shader, under a light frost; videos play in a TextureView so their frames are part of that drawing.
- **Traps:** the first glass copied pixels about 15 times a second: it flickered (each capture showed black before the video frame came) and looked pixelated. Only a frame-by-frame screen recording showed it; still screenshots looked fine.
- **Code:** `android/app/src/main/java/dev/agentorbs/phone/Look.java`, `MiniPlayer.java`, `VideoPane.java`.

## Xbox controller (Windows)

### The Xbox button as a remote

- **You get:** while playing, press for a menu of the orbs, double press to listen, hold to talk, press to send, hold to cancel. The controller buzzes once when listening starts, twice when it sends, once and longer when it cancels.
- **Why:** to hear and answer agents during a game, without the mouse and without looking.
- **How:** the button is read with XInput's undocumented `XInputGetStateEx` (ordinal 100 in `xinput1_4.dll`, guide bit `0x0400`), because the documented call leaves it out. Games never see this button, so it is safe mid-game; every other button would reach the game. A press counts on release, a hold fires at half a second, a double press is two presses within 0.4 s. A dictation started from the controller ignores mouse clicks, which may be meant for the game.
- **Traps:** holding the button about six seconds turns a wireless controller off, so a hold must fire well before. Windows' Game Bar also claims the button until its option is turned off.
- **Code:** `app/agent_orbs/pad.py`.

### The controller menu

- **You get:** every orb in a column at the right edge of the screen, the most recently active at the top, opening on the orb with a new answer. It never takes focus and closes 15 s after the last press. With nothing open, a hold answers the orb heard last, its name flashing for 2 s where the menu opens.
- **Why:** "heard last", not "most active", because the most active orb can change without the user noticing.
- **How:** activity (a prompt, a reply, a question, not a heartbeat) is timed and kept across restarts. The order holds still while the menu is open, so a press always lands where expected. A faint panel and white text with a soft shadow keep the game visible.
- **Code:** `app/agent_orbs/padmenu.py`, `app/agent_orbs/pad.py`, `app/agent_orbs/app.py`.

## Looks

### Clouds: a small sphere of living sky

- **You get:** soft sunlit clouds drifting inside a wobbling droplet, with a glow in the orb's own colour.
- **How:** a 72 × 72 texture recomputed every frame and enlarged smoothly; domain-warped noise so clouds curl; sunlight from the upper left with a four-stop colour ramp; sampled tighter at the centre to fake a dome; an outline made of three slow waves with unrelated speeds; 45 frames a second. Every exact value is in [look.md](look.md).
- **Traps:** a sharp, full-resolution texture looks cheaper. The look the user wanted is soft and misty, slightly pixelated, like an old screen: precise lines break it.
- **Code:** `app/agent_orbs/clouds.py`, `app/agent_orbs/orb.py`, `app/agent_orbs/look.py`.

### Spiral, palettes and random looks

- **You get:** a spiral theme (the clouds wound into a slow off-centre vortex, faster as the orb works, speaks or listens), a classic or a darker executive palette, Shuffle colours, and Random per orb.
- **How:** on a logarithmic spiral, turning and flowing inward are one motion, so one phase drives it at a speed set by the state. Random rolls twice, both fixed by the session id: first the pack (clouds, spiral or space), then the world within space. A look chosen for one orb (from the phone) is kept over the Theme menu.
- **Code:** `app/agent_orbs/spiral.py`, `app/agent_orbs/look.py`, `app/agent_orbs/app.py`.

### Space: each orb a little world

- **You get:** 24 worlds (suns, moons, eclipses, black holes, Saturn, Jupiter, the Earth), each with a quiet halo, and an accent colour of its own wherever the orb's colour stands for it elsewhere (waves, notifications, the controller menu).
- **How:** maps made once from 3D value noise on the sphere (or in angle × radius for coronas and discs), in a worker thread, kept on disk; a plain ball in the world's colour shows meanwhile. Each frame samples them at 72 pixels and enlarges, for the same soft grain. A world is a rigid ball: no wobble; ripples and the arc go round it.
- **Traps:** the halos first looked too strong; they were drawn at 60 % and half as wide, and the worlds 10 % larger in the room that freed.
- **Code:** `app/agent_orbs/space.py`, `android/space_maps.py`, `android/app/src/main/java/dev/agentorbs/phone/Space.java`.

### The same orb on the phone, and as the icon

- **You get:** the phone draws each orb exactly as the computer does, and the app icon is an orb.
- **How:** the Android drawing code ports the clouds and spiral, seeded by the same session id; the space worlds read the same maps, halved. The icon is drawn by the same code and fills the whole adaptive icon, so the launcher's shape is all orb.
- **Code:** `android/app/src/main/java/dev/agentorbs/phone/Sky.java`, `OrbView.java`, `app/agent_orbs/icon.py`.

## Setup and housekeeping

### Install in two commands

- **You get:** `python -m agent_orbs.setup`, then `python -m agent_orbs.connect <agent>`; each undone with `--remove`.
- **How:** setup creates the environment, downloads the speech models (about 1.2 GB) checking each file's SHA-256, and writes the launcher the bridges use. `--with-ming` adds the cloned voice. Connect writes the hooks, MCP server or plugin into each agent's own configuration.
- **Code:** `app/agent_orbs/setup.py`, `app/agent_orbs/connect.py`.

### One app, started by whoever needs it

- **You get:** the app starts by itself when a session joins, and never twice.
- **How:** `launch` starts the app, detached, when its heartbeat (`app-alive`, renewed every few seconds) is older than 8 s and no start is already under way; a lock file keeps one instance.
- **Code:** `app/agent_orbs/launch.py`, `app/agent_orbs/app.py`, `app/agent_orbs/paths.py`.

### Logs that answer questions later

- **You get:** when something goes wrong, the answer is usually already written down.
- **How:** every transcript is logged; the last 40 recordings are kept in `logs/phone-audio`, with where the voice is in each and what ended it; the phone's crashes and start reports go to `logs/`; each dictation logs whether a sound was playing when it started. Several hard bugs (vanishing words, phantom downgrades, a re-render loop) were found only through these logs.
- **Code:** `app/agent_orbs/stt.py`, `app/agent_orbs/phone.py`, `app/agent_orbs/app.py`.

### Tests without models

- **You get:** `uv run pytest` in `app/`, fast.
- **How:** tests run in a throwaway data folder, with no real windows, controller or speech model (a fake sound device for the mixer). They once downloaded the real model into each throwaway folder; they no longer load it. The OpenCode plugin is tested against a fake host. For fun, `python -m agent_orbs.maxing` fills the screen with fake orbs.
- **Code:** `app/tests/`, `bridges/opencode/test.mjs`, `app/agent_orbs/maxing.py`.
