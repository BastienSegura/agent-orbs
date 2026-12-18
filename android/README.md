# Orbs for Android

A small Android app for agent orbs: the same orbs as the phone web page ([docs/phone.md](../docs/phone.md)), plus a **notification when an orb has a new answer or waits for you**, even with the app closed.

It talks only to your computer's orb app, at its Tailscale address, so Tailscale must be on on the phone. No Google service, no account, no library beyond Android itself.

## What it does

- **Your orbs, one per line,** like the conversations of a chat app: each with the last message, its state, and when it was last active. As in WhatsApp, **"You: …"** means you spoke last (it is working on it); otherwise it's the orb's answer, and an answer you haven't read yet shows bright, with the time and a **dot** in the orb's colour. **Tap** one to open its chat; **hold** it to talk at once (it turns coral and the phone buzzes; let go and keep talking, then tap it to send, or Cancel), with a white card at the bottom saying what happens and a live wave of your voice.
- **An orb's chat** (a tap, or a notification): your messages and its answers, oldest first. **Opening it reads the answer**, as in a chat app: it is new nowhere any more (its notification goes, the dot and the bubble's badge too, and the laptop's orb stops showing it as new, as its reply box does), and no notification comes for an orb whose chat you have open. The chat shows the last ten exchanges; **Show earlier messages** at the top adds ten more each time, and what you were reading stays in place. While you read further up, a round **↓** brings you back to the latest messages. **A tap on an answer plays its voice** (again: stop), as its **▶** does (older ones too; the computer makes the voice if needed). **Full answer**, or holding the answer, opens it to read: the whole written reply, full screen and formatted as on the laptop (headings, bold, lists, code, links; a table shows as one short block per row), with **Listen** to hear it meanwhile; the text can be selected and copied there. The composer works like a chat app's: type, attach a photo, or record a voice message: **tap the mic**, talk, then tap **➤** to send (or Cancel); or, as in WhatsApp, **hold the mic** and let go to send (**slide left** to cancel, **slide up** to keep it going hands-free). While you record, your voice draws a **live wave** in the bar, as tall as you are loud, so you can see the microphone hears you. Your voice message shows at once with its waveform and length, then the words the computer understood for five seconds (to catch a mishearing) before they fold into a **Show text** link; it stays on the phone to hear again. A recording with no voice in it is never sent. The history starts when the orb app first sees each answer and keeps the last 40.
- **The orb's profile:** tap the name (or the orb) at the top of its chat, as you'd open a contact in a chat app. It shows the orb large, its name, its state, and its agent, project and start time, with:
  - **Rename** (empty, or "Session's own name", gives back the session's title) and **Colour** (the palettes of the laptop): both change the orb on the laptop too;
  - this phone's switches: **Float**, **Auto speak** and **Mute notifications** (no notification for its answers; the list, the bubble and auto speak still show them). A 🔊 and a 🔕 beside the chat's name say when they're on;
  - the **notes** waiting for its next prompt, with **Clear**.
- **Artifacts:** an orb can send you a file from the computer (its `orb_send` tool: ask it "send me the chart", "show me that recording"). It shows as a card in the orb's chat, comes with a notification ("Orb customization sent you an image"), and joins the **Artifacts** screen (the pictures icon by the gear, with a dot while one is new): by day, newest first; within a day by orb, its name said once (the orb that sent the latest first), then its files with their time; a filter per orb. A tap opens it in the app: an image to zoom (pinch, double tap), audio and video that play as they come, a PDF page by page, text (Markdown formatted); any other file goes to another app with **Open with**, and **Share** sends any of them on. Files up to 200 MB; the computer keeps them 30 days, the phone keeps a 400 MB cache.
- **A recording goes on while you move around:** start a voice message in a chat (or by holding an orb in the list) and go back to the list, another chat or another app: it keeps listening. The list's white card shows it (tap the orb to send), a chat for that orb shows it with Send and Cancel, and outside the app a notification "Recording for …" with a timer has **Send** and **Cancel**. Only Send, Cancel, letting go of a held mic, or ten minutes end it. A hold that the phone itself interrupts keeps recording instead of sending.
- **Auto speak**, per orb (on its profile): a new answer from that orb plays by itself on the phone, even with the app closed, one at a time, lowering any music meanwhile, at the media volume like the play button, and with the phone locked too: the app keeps the phone awake from the new answer until its voice has been spoken (five minutes at most). It's the phone's own setting, apart from the computer's auto speak.
- **Floating orbs:** the orbs whose **Float** switch is on (on their profile) float over every app as **one bubble**, like a chat head: it shows the orb with news (or else the latest active), the others hidden behind it, and a red **badge** counts the orbs with a new answer. **Tap** the bubble to open that orb's chat over the app you're in (every floating orb then lines up at the top: tap another to switch; tap the one open, or outside, to fold it; **⤢** opens that chat in the full app), **hold** it to talk to that orb at once (coral; let go and keep talking, tap to send), drag to move it (it settles on the nearest edge), drag it onto the cross at the bottom to put every floating orb away. They step aside while the Orbs app itself is open. Android asks once to let Orbs display over other apps. Quiet orbs barely redraw, to spare the battery.
- **Voices ready ahead:** when an orb has a new answer, the app fetches its voice in the background as soon as the computer has made it (without counting it as heard), and **the notification waits for it**: when it comes, a tap plays at once. If the voice takes more than a minute, the notification comes without it and says **Voice ready** quietly later. Playing it tells the computer it was heard.
- **Notifications:** a background link to the computer (Android shows it as a quiet "Orbs" notification) waits for changes; the computer answers as soon as an orb has a new answer or a question, and the app shows a notification with the orb's colour and its words. Tapping it opens that orb; hearing the answer anywhere (computer or phone) removes it.
- **Settings** (the gear), a screen of its own: **Appearance** (Dark, Light, Match the phone); the **computer**'s address (tap to change it) and whether it can be reached; **notifications in the background** (asks Android not to put the app to sleep, so notifications come with the app closed) and Android's sound and vibration settings for them; the **version** installed and **updates** ("Up to date", or the newer version to install in a tap).
- **Appearance** (Settings): **Dark**, **Light**, or **Match the phone** (follows the phone's dark mode). Every screen and dialog follows it at once. Each appearance is one palette of colours (`res/values/themes.xml`, `Palette.*`) laid over the screens by `Look.java`, which every screen takes its colours from (`R.attr.o…`): a new appearance is one more palette and one more line in `Look`. The floating orbs and the white card keep their own colours.
- **Updates from inside the app:** when the computer serves a newer version, a banner says "Version 0.23 of Orbs is ready · tap to update". **One tap updates it**: the app installs its own updates without Android's "Do you want to update this app?" (it holds `UPDATE_PACKAGES_WITHOUT_USER_ACTION`, and is the installer of record once it has updated itself). The very first time, and from a version older than 0.23, Android still asks once. (On Bastien's Samsung, Android 13, it still asked once more from 0.23 to 0.25; from 0.25 to 0.26 it went through in one tap. If it ever asks again, the update reports in `logs/phone.log` say which screen asked.) Installing closes the app; a notification "Orbs updated to …" opens it again, and the link to the computer (notifications, floating orbs) starts again by itself. The app installs only a newer version than its own, never while a voice message is being recorded, and tells the computer how each update went (`logs/phone.log`). The first time ever, Android asks to allow Orbs to install apps.

- **Crash reports:** if the app ever crashes, the error is kept on the phone and sent to the orb app at its next start; it lands in the data folder's `logs/phone-crashes.log`, so it can be fixed. Each start also writes to `logs/phone.log` the version and why Android stopped the app before (an update, a force stop, the system short of memory, a crash) and whether it was in use, to explain an app that seems to restart.
- **Turning the phone** keeps the screen as it is: a recording goes on, and a message on its way is still sent.

## Install

The orb app serves the latest build at `https://<computer>.<network>.ts.net/orbs.apk`, and the phone web page shows a link to it. Open it on the phone, allow Chrome to install apps when Android asks, then open **Orbs** and enter the computer's address once.

## Build

Needs the Android SDK (as Android Studio installs it) and a JDK 17 or later (Android Studio's own works):

```
cd android
gradlew assembleDebug
```

The app is `app/build/outputs/apk/debug/app-debug.apk`. Later builds install over the first one as long as they're signed with the same debug key (the one in `~/.android`).

## Publish a new version

Raise `versionCode` (and `versionName`) in `app/build.gradle`, then:

```
python android/publish.py
```

It builds the app, copies it to the orb data folder as `orbs.apk` and writes `orbs-version.json` beside it; the phones then show the update banner.
