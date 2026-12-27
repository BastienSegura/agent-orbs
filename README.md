# Agent orbs

**An ambient voice companion for AI coding agents.** A small floating orb for each agent session you follow: its status at a glance, a short spoken answer when you click it, your spoken prompt when you hold it. Calm, local, and it never steals focus.

![Five orbs: idle, working, ready, playing and listening](docs/orbs.png)

Works with **Claude Code**, **Codex** and **OpenCode**, on **Windows, macOS and Linux**. Speech runs on your machine: nothing goes to a cloud voice service.

**Building your own?** This repository is meant as a reference as much as an app: point your agent at [AGENTS.md](AGENTS.md) and let it build what fits you. Every feature, why it exists, the traps it cost and where its code is: [features](docs/features.md).

## What it does

- **Status at a glance:** a slow breath when idle, a grey orb with a spinning arc in colour while the agent works (so a coloured orb has something for you), ripples and a soft chime when an answer is ready. Names can stay under the orbs all the time.
- **A bar under the orb:** hover it for play, its name and a microphone; while an answer plays, its voice's live waves in the orb's colour, with pause; while you talk, your voice's waves with cancel, queue (kept for your next prompt) and send. It is 118 pt wide, a long name shortened.
- **Click to listen:** the agent writes a short spoken version of each answer (1-3 plain sentences); the orb renders it in the background and plays it when you click. Your written reply stays complete.
- **Reply box:** double-click an orb to read its answer silently and type a reply in a small panel above it; Escape gives the keyboard back to your app, and drafts are kept per orb.
- **Drop context on an orb:** files, images, links or text dropped on an orb (or pasted into its reply box) go in front of your next prompt.
- **On your phone:** leave the computer on and hear and answer your orbs from your phone, over a private network such as Tailscale, in the browser or with a small Android app that notifies you of new answers. See [phone](docs/phone.md).
- **Looks:** clouds, a spiral, or space (each orb a little world: a sun, a moon, an eclipse, a black hole, Saturn, Jupiter, the Earth), or a random pick per orb; classic or muted executive palettes, and a shuffle.
- **Hold to talk:** hold the orb, speak as long as you like, click to send. The words appear live, and your text goes to that session as your prompt; while it works, what you say waits as a note in front of your next prompt. Local speech-to-text (Parakeet), English, French and more.
- **Questions don't get lost:** when the agent asks you something, needs a plan approved or wants a permission, the orb chimes and reads the question and its choices.
- **Per-orb settings:** size, colour, transparency, auto speak, effects on its voice (a radio, a cave's echo, or both stacked, each on its own slider, on the phone too), a light voice (quicker answers), and how long the card stays after the mouse leaves.
- **A butler or a colleague:** voice profiles pair a voice with a speaking style the agent follows. The default is a composed British butler ("Done, sir. The three prompts are open. Shall I draft the comment?").
- **Stays out of the way:** borderless, always on top, never takes keyboard focus, hidden from screen sharing on request.

More: [features](docs/features.md) · [design](docs/design.md) · [look](docs/look.md) · [voice](docs/voice.md) · [protocol](docs/protocol.md) · [ideas not built](docs/ideas.md).

## How it works

Three parts, talking through small files in a shared data folder:

1. **The orb app** ([`app/`](app/), Python and Qt): the orbs, their card and menu, playback and dictation.
2. **The voice:** Kokoro (82M) on the processor; optionally **George**, cloned with Ming 3.0 on an NVIDIA GPU from one reference clip so he sounds the same every time; Parakeet for dictation. When a game holds the GPU, the butler switches to a light voice so answers stay quick.
3. **A bridge per agent:** it reports what the session is doing, gives the agent an `orb_say` tool for the spoken version, and adds the speaking style to its instructions. The [protocol](docs/protocol.md) is a handful of JSON files, so a bridge for another agent is small.

| Agent | Bridge | Your dictated prompt |
| --- | --- | --- |
| Claude Code | hooks and an MCP server | goes to the clipboard: paste it |
| Codex | hooks and an MCP server | goes to the clipboard: paste it |
| OpenCode (V2 plugins) | a plugin | is sent to the session |
| Claude Code with the mod engine | a mod ([`bridges/claude-code-mod/`](bridges/claude-code-mod/)) | is sent to the session |

Claude Code and Codex take no prompt from outside the terminal, so for them the orb copies your words and brings the session's window forward.

## Requirements

- [uv](https://docs.astral.sh/uv/) and Git
- About 1.2 GB of disk for the speech models
- **Linux:** an X11 session, or Wayland with XWayland; PortAudio and the Qt XCB libraries (Debian/Ubuntu: `sudo apt install libportaudio2 libxcb-cursor0`). Optional: `espeak-ng` (a last-resort voice), `xdotool` (Open session).
- **macOS:** allow the microphone the first time you dictate.
- Optional, for George: an NVIDIA GPU with 8 GB and about 6 GB more of downloads (Windows or Linux)

## Install

```sh
git clone https://github.com/BastienSegura/agent-orbs.git
cd agent-orbs/app
uv run python -m agent_orbs.setup
```

Add `--with-ming` to also install George. Setup creates the app's environment, downloads the models (checking each file's SHA-256) and writes the launcher the bridges use.

Then connect your agent, once (each is undone with `--remove`):

```sh
uv run python -m agent_orbs.connect claude-code   # hooks in ~/.claude/settings.json + the orb_say MCP server
uv run python -m agent_orbs.connect codex         # hooks and the MCP server in ~/.codex/config.toml
uv run python -m agent_orbs.connect opencode      # the plugin in ~/.config/opencode/plugins/
```

Restart the agent. Codex asks you to review and trust the new hooks.

<details>
<summary>Claude Code with the mod engine</summary>

Claude Code builds that load mods can use [`bridges/claude-code-mod/`](bridges/claude-code-mod/) instead of the hooks; it also sends your dictated prompt to the session. Use one or the other, not both. Load it in every session (it stays dormant until `$orb`) by adding the folder's full path to `CLAUDE_CODE_PLUGIN_DIRS` in the `env` block of `~/.claude/settings.json`, or only on request with [`attach.py`](bridges/claude-code-mod/attach.py), which links it into one session's mods folder.
</details>

## Use

- Type **`$orb`** in a session (or `$orb Some name`). The orb appears with the answer, and the app starts by itself.
- **Click** to hear the latest answer; click again to stop.
- **Hold** for half a second to talk (0.8 s on an orb with an answer you haven't heard, so a slow click still plays it); release, speak, click to send. Click anywhere else, drag away, or right-click to cancel.
- **Xbox controller** (Windows), even in a game: press the Xbox button for a menu of your orbs, press again to move, double press to listen, hold to talk, then press to send; with nothing open, a hold answers the orb you heard last. See [design](docs/design.md#xbox-controller-windows). Turn off the Game Bar's use of that button in Windows settings first.
- **Right-click** for size, transparency, keep card, auto speak, radio, cave, light voice, colour, chime, voice, show names, grey while working and more.
- **`$orb off`** or **Remove orb** takes it away.
- **Sleeping orbs and the wake page.** When a thread closes (the Claude app quit or restarted, or left a thread idle), its orb sleeps. The orb page (right-click → **Wake page…**, or the phone) lists them under **Asleep**: **Wake** reopens that thread in the Claude desktop app and its orb comes back in about ten seconds (then the Claude app goes back down, unless it was in front); a message sent to a sleeping orb from the phone is passed on to its thread by an awake orb, which wakes it even with nobody at the computer; **Wake all** wakes them one after the other; **×** forgets one.
- **Start at login** (Windows): `python -m agent_orbs.login --install` (in the app's virtual environment; `--uninstall` undoes it). At login the orbs app starts and, if orbs sleep, opens the wake page. If your agent runs inside the Claude desktop app, run this from a terminal outside it: that app is an MSIX package with its own copy of `%LOCALAPPDATA%` and `%APPDATA%`, which `agent_orbs.login` finds for the orb data; the virtual environment's Python must also exist outside it (with uv, a junction from `%APPDATA%\uv\python\<version>` to the package's `LocalCache\Roaming\uv\python\<version>` does it).

### Changing an orb by voice

Everything in an orb's right-click menu can also be changed by its agent, so a spoken sentence such as "cave at 40" is enough: every orb session is told how, with its own orb id, in the instructions the orb adds. On the computer:

```sh
curl -s -X POST -H "X-Orbs: 1" -H "Content-Type: application/json" \
  http://127.0.0.1:8787/api/orbs/<orb id>/settings -d '{"fx":{"cave":40}}'
```

`GET` the same address reads the settings. The orb id is the agent session's id. Keys (any of them, in one call):

| Key | Value |
| --- | --- |
| `fx` | `{"radio": 0-100, "cave": 0-100}`, 0 is off; both on, they stack (radio first) |
| `light` | `true`: answers in the light voice (quicker, plainer) |
| `voice` | the orb's own voice, any English Kokoro voice (`af_heart`, `bf_emma`, `am_onyx`, `bm_lewis`…: American `a` or British `b`, female `f` or male `m`), from its next answer on. A new orb gets one **at random** among the favourites in `config.json` (`"voices"`), and keeps it. `"random"` picks another favourite; `""` or `"usual"` goes back to the usual voices, for good. These voices run on the processor, so they stay themselves while a game holds the GPU |
| `autospeak` | `true`: a new answer plays by itself |
| `size` | points: the nearest of 56, 72, 92, 116 |
| `transparency` | 0-80 % |
| `keepCard` | 0-30 s |
| `colour` | a palette colour's name, as in the menu |
| `look` | `clouds`, `spiral`, `space` or `space:<design>/<variant>` |
| `name` | the orb's name |
| `names` | `true`: every orb keeps its name under it, all the time (for every orb at once) |
| `greyWorking` | `true` (the default): an orb is grey while its agent works, its arc alone in colour (for every orb at once) |
| `hold` | ms a press is held before the orb listens, 200-1500 (default 500; an orb with an answer you haven't heard waits 300 more), for every orb at once |
| `liveLines` | how many of your newest words' lines the card shows while you talk: 0 none, 1-10, `"all"` (default 3), for every orb at once |
| `listenStatus` | `true`: the card's "Listening · Click to send" line while you talk (default off), for every orb at once |
| `cardFolder` | `true`: the session's folder after the orb's name on its card (default off), for every orb at once |

The answer says what was `applied`, what was `refused` and the `settings` now. A sleeping orb takes `fx`, `light` and `autospeak`; the rest needs it awake.

Just for fun: `uv run python -m agent_orbs.maxing` fills your screen with fake orbs (click one to end).

## Limits

- You answer the agent's questions and permission prompts in the agent, not through the orb.
- Windows: orbs stay on the current virtual desktop and don't show over exclusive full-screen games.
- macOS: orbs follow you across Spaces; screen-sharing privacy uses the system's own window sharing setting.
- Linux: no hiding from screen sharing, and the clear margin around an orb catches clicks.
- George is slow while a game uses the GPU, hence the automatic light voice.
- Windows is where the orbs see the most use; macOS and Linux support is newer, and reports are welcome.

## Development

```sh
cd app
uv run pytest
node ../bridges/opencode/test.mjs
```

The mod is checked with `claude plugin validate bridges/claude-code-mod` and a TypeScript check against the engine's declarations (laid in its `.claude-plugin/types/` when it loads).

## Licence

MIT, see [LICENSE](LICENSE). The models are downloaded from their authors under their own licences: see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
