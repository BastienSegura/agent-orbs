# Agent orbs — ideas not built

Ideas that were considered and not built, or alternatives that were weighed and set aside, with the reasoning recorded at the time. They are here so that you don't redo the thinking, and so you can pick up the ones that fit your user. Where no reasoning was recorded, the entry says so.

## Talking and listening

### End a dictation without a click

- **The idea:** send a dictation without touching anything.
- **Recommended first:** a spoken end phrase ("orb, send"): the last words, then about a second of silence; the phrase is removed from the text. Thinking pauses can't trigger it, which is the main risk of any silence-based send.
- **Possible later, off by default, per orb:** send after about 3 s of silence, with a countdown ring so the user sees it coming.
- **Kept:** clicking to send stays in every case.

### Captions

- **The idea:** show the spoken answer on screen, word by word, while it plays.
- **How it would work:** align the rendered clip with its text using the speech-to-text model's word timings, then overlay the line with the current word highlighted. Optional, off by default.
- **Status:** planned early as a third step, after playback and dictation; never needed enough to build.

### Answer the agent's questions through the orb

- **Today:** the orb reads a question, a plan to approve or a permission prompt aloud, but the user answers in the agent itself.
- **No reasoning recorded** for leaving it there. The likely obstacle is that the agents' own question and permission dialogs take no answer from outside.

### More and better voices

- **Goal:** more voices to choose from (female voices, a very calm male voice), good enough to use daily, still quick while a game holds the GPU. Speed alone gains little: the processor voice already keeps up during a game.
- **Looked at, not integrated:**
  - Pocket TTS (Kyutai, about 100M, processor only): as fast as Kokoro here, with good built-in British voices; cloning needs weights gated behind the authors' terms.
  - NeuTTS Air (Neuphonic, about 0.5B): clones from a clip and its transcript, English only.
  - NeuTTS Mini (Neuphonic, about 48M, about 80 MB, processor only, streaming, no PyTorch): clones from a 5 to 8 s clip and its transcript with a separate small voice encoder; needs AVX2. **Judged the best fit.**
  - Phonon (Gradium, 4.5M to 13M): tiny and very fast, but fixed voices, cloning only through an online studio, and a non-commercial licence. Probably less natural than Kokoro.
  - MOSS-TTS-Nano (OpenMOSS, 100M, ONNX): clones from a clip; built-in voices mostly Chinese.
- **Set aside:** Supertonic (fast but robotic at its fastest setting, licence unclear), KittenTTS (tiny, lower quality), Piper (fast, more robotic).
- **Done instead, for now:** every English Kokoro voice is usable per orb, and a favourites list is drawn from at random.

## The orb on screen

### Every virtual desktop on Windows

- **The idea:** orbs visible on every virtual desktop, as they are on every macOS Space.
- **Why not:** Windows has no public API for it. The known method is undocumented and can break after a Windows update. The orbs stay on the current desktop.

### A silent flash of the agent's terminal pane

- **The idea:** when a session finishes or needs the user, its terminal pane flashes twice: a silent tint, no focus change. On Windows Terminal, its visual bell with the sound off.
- **Status:** not built; the orbs run mostly with a desktop agent app, where the chime and the orb's pulse do the job.

### Terminal sessions on Windows

- **The problem:** there is no clean way to type into a Windows Terminal tab without focusing it, and "Open session" can raise the terminal window but not reliably the right tab.
- **Options recorded:** write into the console's input buffer (to be tested), or launch the agent through a small wrapper that owns its input.
- **Status:** not needed while the agents run in a desktop app; for terminal agents, dictation goes to the clipboard.

### Joining from the desktop app's own interface

- **The idea:** sessions placed in an "Orbs" tab group get orbs, and a title-bar button starts and stops them.
- **Why not:** the desktop app's mod API had no hook for sidebar groups or the title bar. `$orb` and `$orb off` (or a slash command) do the job instead.

### More looks: flowers

- **The idea:** flower orbs (tulip, sunflower, rose, orchid, lotus, dandelion), several variations each. A reworked "working" animation was also wished for, later.
- **What the mocks taught:** a first round drawn with precise lines lost the orbs' spirit. The look that works is soft, misty and slightly pixelated, as if seen on an old screen: each flower drawn small (72 × 72, like the sky inside an orb), enlarged softly into the droplet, with a misty bloom, faint scan lines and a quiet halo. The next wish was 3D: each orb a ball of flower heads over leaves, spinning slowly about a tilted axis, still through the old screen.
- **Status:** mocked as videos only. The space worlds were built first.

## Sleeping orbs and waking

### Keeping threads from sleeping under memory pressure

- **The problem:** when a game starts, the agent app can close every idle thread within seconds to free memory. With no orb awake, nothing can pass a message on, so the first wake must reopen a thread through its link, which shows the app's window for a few seconds.
- **Options weighed:** a larger page file; a "keeper" session that never sleeps; running sessions outside the agent app; putting the game back in front at once after a wake.
- **Decision:** none of them. They all looked like patches; the brief window on the first wake is accepted.

### Waking through background sessions

- **Weighed when the wake page was designed:** running sleeping orbs' sessions in the background, outside the agent app.
- **Decision:** no. The thread in the agent app stays the truth; the wake page is only a shortcut to reopen it there.

### New sessions from the phone: the alternatives

- **Built:** the new session starts in the agent desktop app, through its own session tools, from an awake orb.
- **Weighed:** a background command-line session started with a first message (the fallback if the app offered no way in), and a cloud session (set aside: far more work to give it an orb). The agent CLI's own remote control already lets its mobile app start sessions on the computer, but with no orb.
- **Questions raised before building:** the permission mode for sessions nobody at the computer can approve, and keeping that door limited to the user's own devices. As built, a new session inherits the mode of the session that starts it, and the request comes only through the phone API, open to the user's own devices on the private network.

## The phone

### Say why the computer can't be reached

- **The idea:** "the private network is off on this phone" instead of "Laptop unreachable".
- **Why it came up:** the computer stayed reachable while the phone itself dropped off the private network, most likely stopped by the phone's battery saving. The message blamed the wrong side.

### Other ideas recorded, not built

- A headset button to talk.
- Sharing from other apps straight into an orb.
- A home-screen widget.
- Fetching back old pictures whose preview the phone lost (the computer still has the files).
- Telling the phone when a delivery failed on the computer's side (set aside as a feature, not a bug).

### Known gaps

- A prompt typed on the computer that joins a running turn doesn't appear in the phone's chat.
- After the agent's context is cleared, the orb only has its short reminder, so the speaking style can fade.

## Other agents

- **Copilot:** the same design fits any agent with a hook or extension that sees turn start, turn end and session end and can send text into the session.
- **Gemini:** left out on purpose when the bridges were made generic; no reasoning recorded.
