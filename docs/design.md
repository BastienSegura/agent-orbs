# Agent orbs — design

How the orbs behave. [look.md](look.md) says how they are drawn; [voice.md](voice.md) how they speak.

## Goal

One floating orb per agent session you follow: its status at a glance, a short spoken answer when you click it, and your spoken prompts when you hold it. Calm: no pop-ups, and the orbs never steal focus.

## Priorities

- A short spoken summary, written for the ear.
- Nothing plays by itself (unless you turn Auto speak on for an orb).
- Hold, talk freely, click to send.
- A stable colour and place per session.
- Never steal focus, never lose a word.

## Joining and leaving

- `$orb` in a prompt gives that session an orb; `$orb Some name` (the whole prompt) or `$orb "Some name"` (anywhere) names it. Without a name, the agent gives the session a short title: its project or general area. **Rename…** in the orb's right-click menu sets your own name, which wins over the agent's (empty gives the agent's back). Saying "dollar orb" while dictating works too.
- `$orb off`, or **Remove orb** in the orb's menu, takes it away. The orb also goes when the session ends, and comes back when the session is resumed.
- A bridge connects each agent (see the README); it stays dormant in sessions without an orb.

## States

| State | Look |
| --- | --- |
| Idle | A slow breath. |
| Working | A thin arc circles the orb, at its own speed, with a quick extra lap every 14-30 s. Also while the spoken answer renders and while dictation is transcribed. |
| Ready | The answer can be heard: a double shiver, two ripple rings, a glow surge and a chime, then ripples every 3-7 s until heard. |
| Playing | A livelier wobble, a brighter glow. |
| Listening | Coral, larger, a strong glow. |

- An answer turns "ready" only once its audio exists; until then the orb keeps its spinner, so the chime always means "you can listen now".
- **Waiting on you** (a question, a plan to approve, a permission prompt) counts as ready even in the middle of a turn: the orb chimes and speaks the question with its choices, the plan, or what needs approval, and its card says "Waiting for you". You answer in the agent.
- Heard answers stop pulsing. After a restart, answers already heard don't pulse again.

## Placement and sizes

- New orbs appear on the main screen near the bottom: three from the bottom-left corner, then three from the bottom-right, then the next row up.
- Drag an orb anywhere; it stays on screen and its place is kept. When a screen is plugged in or out, every orb is resized for the new scale and brought back onto a visible screen.
- Sizes: 56, 72, 92 or 116 pt per orb. Colours: 12 palettes, chosen from the session id, unique among the visible orbs, kept across restarts.

## Hover and the card

- The orb swells by 7.5% and a white card fades in above it (below it at the top of the screen): the session title, plus
  - while working: your last prompt;
  - while playing: the spoken text;
  - after 1.5 s on a heard orb: the last spoken text;
  - while dictating: your newest words, in italic (three lines by default);
  - while waiting on you: the question and its choices, or what needs approval.

## The bar under the orb

Inspired by the phone app, so the orb itself needn't be clicked or held (Bastien, 27/12/2026).

- **On hover** a small white bar opens under the orb (out of its name tag, when names are shown): **play**, the orb's name, **microphone**. Play is filled with the orb's colour while an answer or a question waits unheard, plain once heard, and faded while the agent works (nothing new to play). The mouse can cross from the orb to its bar: the bar stays about 0.35 s after the orb loses the mouse, and as long as the mouse is on it. Hidden while a menu is open, while the orb is dragged, while its reply box is open, and while another orb listens.
- **Hovering the name** opens the bar as hovering the orb does.
- **While an answer plays** (by the bar, a click or auto speak), the bar shows **pause**, a **microphone** (the answer stops at once, with no fade for the microphone to catch, and the orb listens: answer without hearing it all) and the answer's voice as it is heard, live waves in the orb's colour, drawn as your own voice is: not the whole answer laid out, so the bar stays short (27/12/2026). Paused, the orb rests and a click on it, or on play, goes on; a second click on the orb stops it as before.
- **While you talk** (the microphone, or a hold on the orb), the bar shows **cancel**, your voice's live waves in one neutral grey for every orb (newest on the right), **queue** (a list with a plus) and **send**. Send sends as a click on the orb does; Queue keeps what you said for the next prompt, worded like the phone's queue ("Before this prompt, I also said"), and no answer starts (faded where the session's bridge carries no notes). Clicks on the bar never count as a click away. While transcribing, the bar stays, faded.
- With **Show names** on, the bar closes back into the name; off, it fades out.

- **Stacking:** every few seconds ours go back on top in one pass, each right under the one before: the reply box, the pad's menu, the card, the bars, the orbs. Raising each to the top in turn made an orb flash over the card.

## Click and right-click

- **Click:** plays the answer after about 0.35 s (the bar's play starts at once); a second click stops it with a 0.5 s fade, or goes on if the bar paused it. A working orb ignores clicks (clicking an orb whose answer is still rendering queues the playback).
- **Double click** (or **Type reply…** in the right-click menu): the **reply box**, a small white panel above the orb, to read and answer without a sound. It shows the latest spoken answer as selectable text (reading it counts as hearing it) and a multi-line input: Enter sends, Shift+Enter starts a new line, Escape closes. Unlike the other orb windows it takes the keyboard, and closing it (Escape, or sending) gives the keyboard back to the app you were in; clicking another app also closes it. What you typed stays as a draft for that orb, across restarts. Sent text goes like dictation: at once, or as a note while the session works. The first click's playback never starts, since a click waits 0.35 s anyway.
- **Drag and drop:** drag files, images, links or text onto an orb (a white ring while it hovers, a flash on drop), or paste files and images into its reply box: they wait for your next prompt, typed or dictated, and go in front of it (files by their path; an image without a file is saved as one, so the agent can open it). The hover card lists them, the reply box shows them as chips with a cross to remove one, and the card counts them ("2 attached · 1 note for your next prompt"). A dropped file is never moved. Only for a session whose bridge carries notes.
- **Voices kept:** every voice the app makes is also kept on disk (the data folder's `voice-cache`, ten days), so a restart doesn't make it again.
- **From a phone:** the orb app can serve a small phone web app (off by default): every orb, its answer to hear, and answers by voice, text or photo, sent like dictation. See [phone.md](phone.md).
- **Right-click menu:** type reply, pair a phone (when the phone app is on), size, transparency, keep card, auto speak, radio, cave, light voice, rename, change colour, open session (brings the session's window forward: its terminal or app), remove orb, reset all positions, clear notes (when there are some), cancel dictation, theme (clouds, spiral, space, random per orb), palette (classic, executive, shuffle colours), chime, voice profile, hide from screen sharing, quit.

## Per-orb settings

- **Transparency** 0-80%: the orb turns solid again under the mouse and while it listens.
- **Keep card** 0-30 s: after the mouse leaves, the card stays that long. With Auto speak, the card also shows an answer while it plays by itself, and for that long after, without hovering.
- **Auto speak:** a new answer plays by itself after its chime, one orb at a time, never while the microphone is on.
- **Light voice:** the orb's answers are voiced by the light voice (Kokoro's bm_george, on the processor, as while a game keeps the GPU busy) instead of the chosen one: a plainer voice, ready much sooner. The cave still applies. Switching it makes the answer again at once.
- **Effects:** a **Radio** slider and a **Cave** slider, each off or 10 to 100 %; both on, they stack: through the radio first, then into the cave. They are added when the voice is made, so the laptop, the phone and the history all hear them; a new setting makes the answer again once the slider rests.
- **Radio:** the voice as through a radio, a little: 300 to 3400 Hz, softly saturated, the faintest hiss (40 dB under the voice), eased in and out; no clicks or squelch. The strength mixes it with the plain voice.
- **Cave:** the orb's answers sound as in a cave: the voice, then the rock's echo dying away (2.8 s of noise falling as (1 - t/T)^3.2, near rock at 23 to 131 ms, 20 ms before it, highs above 3800 Hz swallowed). A slider sets the echo's strength, off to 100 % (dry 0.8; 70 % when first switched on, clearly heard on a phone). It is added when the voice is made, so the laptop, the phone and the history all hear it; a new strength makes the answers again once the slider rests.
- **Change colour:** another free colour at random, faded in.

## Dictation

- Hold an orb for 0.5 s (0.8 s while it has an answer or a question you haven't heard, where a click is the likely intent): it turns coral, "Starting microphone…", then "Listening · Click to send".
- Release and talk for as long as you need; the words appear live on the card.
- One click: "Transcribing…", then the text goes to that session as your prompt.
- **While the session works, what you say becomes a note** ("Listening · Click to keep as a note", then "Kept for your next prompt"): nothing is sent, and the card shows "1 note for your next prompt". Your next prompt, typed or dictated, goes out with the notes in front of it ("While you were working, I said: …"). **Clear notes** in the right-click menu drops them. A dictation begun while the session works stays a note even if the turn ends before you send it (you were still talking): it waits for your next prompt like the others. A bridge without notes queues the text as its own prompt instead.
- Starting dictation stops playback. While the microphone is on there is no chime and other orbs ignore clicks.
- **Cancel:** click anywhere off the orb, drag about 60 pt away before releasing ("Release to cancel", in grey), or right-click the orb.
- Speech-to-text is local (Parakeet, English and French among others) and every transcript is logged on your machine. Parakeet sometimes stops reading after a pause and drops what follows, and whether it does turns on tiny details of the sound; so a finished recording is read with word timings, and each stretch of voice with no word within a second of it is read again on its own (from the last word read, when the voice runs on from it) and put back in place, if it heard at least three more words that are not fillers. When that hears nothing, a recording under 40 seconds is read again whole, slightly changed, keeping a clearly fuller reading. The last 40 recordings, laptop dictations included, are kept in `logs/phone-audio` to trace a cut. If the session can't take the text, it goes to the clipboard with an alert sound.

## Xbox controller (Windows)

The Xbox button alone drives the orbs, so you can listen and talk while you play: games never see that button. A press counts on release; a hold fires after half a second (well before the six-second hold that turns a wireless controller off); a double press is two presses within 0.4 s.

| When | Press | Double press | Hold |
| --- | --- | --- | --- |
| Nothing open | Opens the menu | Plays the orb the menu selects | Answers the orb you heard last (the menu, before you've heard one) |
| Menu open | Selects the next orb | Plays the selected orb | Talks to the selected orb |
| An answer plays | Stops it | | Answers that orb (talks to it) |
| You dictate | Sends, like the click | | Cancels |

- **The menu:** every orb in a column at the right edge of the screen, the most recently active at the top (a prompt, a reply or a question counts; the order holds still while the menu is open), each with its title and state ("new answer", "working", …). A faint panel and white text with a soft shadow keep the game visible. It opens on the orb with a new answer (else the one you last used), never takes focus, and closes after 15 s without a press, or as soon as you listen or talk.
- **Answering without the menu:** a hold with nothing open talks to the orb whose answer you heard last (by a click, the controller or auto speak; kept across restarts), not the most active one, which can change without you noticing. Its name shows for 2 s at the right edge, where the menu opens, so you know where your words go; a hold while an answer plays does the same for that orb.
- **Without looking:** the controller buzzes once when it starts listening, twice when it sends, and once, longer, when it cancels. A dictation started from the controller isn't cancelled by mouse clicks (you may be clicking in a game).
- **Set up:** turn off Windows' own use of the button in Settings, Gaming, Game Bar (the option that lets the controller open Game Bar), or both react. A game must run in borderless or windowed full screen for the menu to show over it. `"controller": false` in `config.json` turns all of this off.

## Spoken answers

- As the last step of each turn, the agent hands the orb a spoken version: 1-3 sentences of plain speech, with no Markdown, paths, code, URLs or IDs. The written reply stays complete.
- The orb renders the audio in the background as soon as that text exists, often before the turn ends. Nothing plays until you click, unless Auto speak is on.
- Without a spoken version, the orb reads the cleaned written reply, cut at a sentence near 780 characters, followed by "The rest is in the written reply."

## Voice profiles

A profile pairs a voice with a speaking style that is added to the agent's instructions. One applies to all sessions; change it from the menu.

- **Butler** (default): a calm, very polite British butler. The fact or outcome first, in one short sentence; a status in a few words; a closing in one to three short sentences; composed, never chatty ("Certainly.", "Done.", "I'm afraid the pipeline failed.", "If I may, …"); a risk flagged once ("One caution: auto merge is on."); a decision as one short closing question ("Shall I post it?"); "sir" at most once per line.
- **Standard:** a friendly colleague, plain and direct, up to five short sentences.

## Notifications and privacy

- A chime (Breath, Bell, Drop or off) and the orb's pulse; no system notifications.
- Speech in both directions runs locally; nothing is sent to a cloud voice service.
- Orbs show in screen sharing by default; **Hide from screen sharing** hides them.
