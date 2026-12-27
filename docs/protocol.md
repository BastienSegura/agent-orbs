# Agent orbs: the protocol

The orb app and the agents never talk directly. A **bridge**, a small piece that runs with each agent, writes a few JSON files into a shared folder; the app watches the folder. Any agent can get orbs with a bridge that follows this page.

## The data folder

| System | Folder |
| --- | --- |
| Windows | `%LOCALAPPDATA%\AgentOrbs` |
| macOS | `~/Library/Application Support/AgentOrbs` |
| Linux | `$XDG_DATA_HOME/agent-orbs` (default `~/.local/share/agent-orbs`) |

`AGENT_ORBS_HOME`, if set, replaces it everywhere. Write each file whole: to a temporary name, then rename it over the old one.

## Files

| File | Written by | Purpose |
| --- | --- | --- |
| `joined/<id>.json` | bridge | The session wants an orb. `{"id", "name", "cwd", "at"}`. Removed by `$orb off`, or by the app ("Remove orb"). |
| `sessions/<id>.json` | bridge | The session's state, below. |
| `inbox/<id>.json` | app | Dictated text for the session: `{"id", "text", "at"}`. |
| `requests/<id>.json` | app | A new session asked for from the phone, for this awake session's bridge to start: `{"id", "folder", "name", "text", "at"}`. The bridge deletes it (one older than five minutes is answered `ok: false`, not started), starts the session and writes `requests/<id>.done.json`: `{"id", "ok", "session"?, "error"?}`. Only for a bridge that sets `"starts": true`. |
| `relay/<id>.json` | app | A message for a sleeping orb, for this awake session's bridge to pass on to that orb's thread: `{"id", "to" (the thread's `local_…` id in the Claude app), "text", "at"}`. The bridge deletes it (one older than two minutes is answered `ok: false`), passes it on and writes `relay/<id>.done.json`: `{"id", "ok", "said"?, "error"?}`. Only for a bridge that sets `"relays": true`. |
| `inbox/<id>.failed.json` | bridge | The text could not be submitted: `{"text", "error"}`. |
| `notes/<id>/<time>.json` | app | What waits for the user's next prompt, one file each, named so that they sort in order: `{"kind": "said", "text"}` (said while a turn ran; with `"queued": true`, queued on purpose from the phone, the bridge words it "Before this prompt, I also said"), `{"kind": "file", "path", "image"?}`, `{"kind": "link", "url"}` or `{"kind": "text", "text"}` (dropped on the orb or pasted in its reply box), each with `"at"`. A note may carry `"line"`, the app's own words for it in the prompt (a video: where its frames are and what is said in it), which a bridge then uses as they are. No `kind` means said. Files and saved images stay where they are; only the note is removed. Only for a bridge that sets `"notes": true`. |
| `attachments/<id>/` | app | Images dropped or pasted without a file of their own, saved as PNG; removed after 14 days. |
| `config.json` | app | Voice profile (`profile`), chime, privacy, sound wake-up time, controller. Bridges read `profile`. |
| `artifacts/<artifact>.<ext>` + `artifacts/<artifact>.json` | bridge | A file sent to the phone (`orb_send`): the copy, then its description, written last: `{"id", "sid", "title", "name", "file", "caption", "size", "at" (epoch ms), "source", "modified"}` (`modified`: the source file's modification time, epoch ms). The app serves them to the Android app and removes them after 30 days. |
| `instructions.json` | app, setup | The orb instructions per profile: `{"profiles": {"butler": "...", ...}, "reminder": "...", "tool": "orb_say"}`. |
| `launch.json` | setup | Commands: `app`, `launch` (starts the app if needed and returns at once; with `--agent-file <path>` it writes the caller's agent process there as `{"pid", "started"}` instead), `hook`, `mcp`. |
| `app-alive` | app | Epoch milliseconds, renewed every few seconds. |

`<id>` is the agent's session id; use only characters that are safe in a file name.

## The session file

```json
{
  "id": "ses_123",
  "agent": "opencode",
  "title": "Release notes",
  "folder": "agent-orbs",
  "cwd": "/home/me/agent-orbs",
  "working": false,
  "waiting": null,
  "lastPrompt": "Draft the release notes",
  "promptAt": 1796473590120,
  "promptsPerTurn": true,
  "turnPrompt": null,
  "replyPrompt": {"text": "Draft the release notes", "at": 1796473590120},
  "replyId": "msg_42",
  "replyText": "The release notes are drafted ...",
  "spoken": {"turnId": "msg_42", "text": "Done, sir. The notes are drafted."},
  "dictation": "inbox",
  "notes": true,
  "pid": 41230,
  "pidStarted": 1796473599.37,
  "app": "",
  "heartbeat": 1796473601234
}
```

- **`working`**: a turn is running. The orb spins.
- **`agents`** (optional): how many of the session's subagents are still at work once its turn has ended (background agents). Above 0, the orb keeps working, grey, until they are done; an answer not yet heard still shows first. The Claude Code bridge counts them with `$.agent.list()` when a turn ends and when one of them finishes.
- **`waiting`**: the session waits on the user, even mid-turn: `{"what": "question" | "plan" | "permission prompt" | "input needed", "since": ms, "question": "...", "options": ["..."], "detail": "run git"}`. The orb chimes and reads it. `null` otherwise.
- **`lastPrompt`, `promptAt`** (`promptAt` optional): the user's last prompt, and when it came (epoch ms). Only a prompt from the user changes them: a turn something else starts (a task's notice, a timer) keeps them, and its answer then shows no new message from the user. Without `promptAt`, the app compares the words, so the same prompt sent twice in a row counts once.
- **`doing`** (optional): while a turn runs, what it is at, for the phone: `{"step", "number", "steps", "action", "plan"}`, the step of the turn's task list under way (its number, of how many; `""` and 0 without a task list), the whole list (`plan`: up to 20 `{"text", "state"}`, `state` being `done`, `now` or `todo`; `[]` without a task list) and the last thing it did, in words ("Editing OrbActivity.java", or a command's own description); `null` when no turn runs. The Claude Code bridge reads them from the task list tools (the desktop app's `update_plan`, `TodoWrite`) and from each tool call.
- **`promptsPerTurn`, `turnPrompt`, `replyPrompt`** (optional, better): the bridge keeps each turn's own prompt, `{"text", "at"}`: `turnPrompt` is the user's prompt the running turn began with, `replyPrompt` the one the answer in `replyId` had; `null` for a turn the user didn't start (a task's notice, a timer, a continuation). With `promptsPerTurn: true` the app takes them as they are and guesses nothing from `lastPrompt`: a prompt typed while a turn runs, two turns back to back, or an interrupted turn then can't pair an answer with the wrong prompt.
- **`replyId`, `replyText`**: the last finished turn and its written reply. A new `replyId` is a new answer.
- **`spoken`**: the short spoken version the agent gave through `orb_say`, with the turn it belongs to. When `spoken.turnId` equals `replyId`, the orb speaks it; otherwise it reads a cleaned, shortened `replyText`.
- **`dictation`**: `"inbox"` if the bridge submits dictated text as the user's prompt; anything else, and the app puts the text on the clipboard and brings the session's window forward.
- **`notes`** (optional): `true` if the bridge puts notes in front of the user's next prompt (step 6 below). Then the app keeps what the user says during a turn as a note instead of sending it.
- **`starts`**, **`relays`** (optional): `true` if the bridge starts new sessions (step 8) or passes messages on to sleeping orbs' threads (step 9).
- **`starts`** (optional): `true` if the bridge can start a new session with its own orb (step 8 below), asked for from the phone.
- **`pid`, `pidStarted`** (optional): the agent's process and its start time (epoch seconds). The session ends when that process does; "Open session" brings forward its window, or its nearest ancestor's (the terminal).
- **`app`** (optional): the name of an app to bring forward when no window is found from `pid` (`"Claude"`).
- **`heartbeat`** (optional): epoch ms. If present, the session ends after 150 s without a new one. A bridge that can't keep a heartbeat leaves it at 0 and gives `pid`.
- **`title`**: the user's name for the orb (`$orb Some name`), else the agent's (`orb_say`'s `title`), else empty (the card then shows `folder`).

## What a bridge does

1. **Join and leave.** When the user's prompt contains `$orb` (or "dollar orb", dictated), write `joined/<id>.json` and start the app with `launch.json`'s `launch` command. `$orb Some name` (the whole prompt) or `$orb "Some name"` (anywhere) names the orb. `$orb off` removes `joined/` and `sessions/` files. When `joined/<id>.json` disappears (removed from the orb's menu), stop.
2. **Report.** Keep `sessions/<id>.json` current: `working` when a turn starts and ends, `waiting` when a question, plan or permission is put to the user, the reply when a turn ends. When the agent quits, remove `sessions/<id>.json` but keep `joined/<id>.json`, so a resumed session gets its orb back.
3. **Instruct.** While joined, add `instructions.json`'s text for the current profile to the agent's context, so the model ends each turn with one `orb_say` call.
4. **Offer `orb_say`.** A tool with `text` (required) and `title`; it sets `spoken = {"turnId": <current turn>, "text": text}`.
5. **Deliver dictation** (optional). Poll `inbox/<id>.json`; delete it, then submit its text as the user's prompt (queued if a turn runs). On failure write `inbox/<id>.failed.json`. Set `"dictation": "inbox"`.
6. **Send files** (optional). A tool `orb_send` with `path` (required), `caption` and `name`: copy the file (one regular file, up to 200 MB) to `artifacts/<artifact>.<ext>`, then write `artifacts/<artifact>.json`; the artifact id is `<epoch ms>-<hex>`. The same file, unchanged (same path, size and modification time), sent by the same orb in the last 5 minutes is not sent again: the tool answers that it is already on the phone, so a repeated call never shows a file twice.
7. **Carry notes** (optional, with 5). When the user's next prompt goes out, typed or dictated, take every `notes/<id>/*.json` in name order (read, then delete; skip one that can't be read yet) and put them in front of it: first `Attached to this prompt:` with one line each (`- File: <path>`, `- Image: <path> (open the file to see it)`, `- Link: <url>`, or `- Text:` and the text quoted with `  > `), then `While you were working, I said:` with one `- ` line per note said, each part followed by a blank line, then the prompt. Set `"notes": true`.
8. **Start sessions** (optional). Poll `requests/<id>.json`; delete it, start a new session of the agent's app in its `folder` whose first prompt is `$orb <name>`, a blank line and its `text` (so it gives itself an orb and answers the message), then write `requests/<id>.done.json`. Set `"starts": true`. The Claude Code mod does this through the Claude desktop app's own session tools (`start_session`, then `detach_session` so the new session stands on its own), so it works in that app only. Once the new session's mod loads, it takes its first answer, and the message it answered, from the transcript, so its orb starts with them.
9. **Pass messages on** (optional). Poll `relay/<id>.json`; delete it, send its `text` to the thread `to`, then write `relay/<id>.done.json`. Set `"relays": true`. This is how a message wakes a sleeping orb: the Claude app reopens a thread from its link but only starts it while its window stays on that thread, so with nobody at the computer it never starts; a message from another session does start it. The Claude Code mod sends it with the app's `send_message` session tool, wrapped so the woken session treats it as the user's own prompt (its orb shows it as such). The orb app tries this first; if no awake orb can, or its bridge doesn't take it within 15 seconds, it reopens the thread instead (and puts the Claude app back down once the orb is back, unless it was in front); a message that still can't reach the orb waits as a note for its next prompt.
10. **Compact on request** (optional, Claude Code bridge). A tool `orb_compact` with an optional `focus`: the agent calls it when the user asks, in plain words, to compact the conversation. The bridge runs the agent app's own `/compact` as if the user typed it (`focus` as its instructions), from a timer just outside the tool's hook, because the app refuses a command run inside a hook the turn waits on. The command is queued and runs as soon as the answer is finished.

## The bridges in this repository

| Agent | Bridge | Dictation |
| --- | --- | --- |
| Claude Code | hooks + MCP server: `app/agent_orbs/bridge/hook.py`, `mcp.py` | clipboard |
| Claude Code (mod engine) | mod: `bridges/claude-code-mod/` | submitted as your prompt |
| Codex | hooks + MCP server: `app/agent_orbs/bridge/hook.py`, `mcp.py` | clipboard |
| OpenCode | plugin: `bridges/opencode/agent-orbs.ts` | submitted as your prompt |

The hook bridge runs as `python -m agent_orbs.bridge.hook <agent>` with the event's JSON on stdin (the format Claude Code and Codex share: `hook_event_name`, `session_id`, `cwd`, `prompt`, `tool_name`, `tool_input`, `last_assistant_message`, `transcript_path`). It answers `UserPromptSubmit` with the instructions as `hookSpecificOutput.additionalContext`. Its MCP server (`python -m agent_orbs.bridge.mcp`) finds the session from the `session` argument the instructions give the model, or from the agent process that started it.
