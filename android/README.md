# Orbs for Android

A small Android app for agent orbs: the same orbs as the phone web page ([docs/phone.md](../docs/phone.md)), plus a **notification when an orb has a new answer or waits for you**, even with the app closed.

It talks only to your computer's orb app, at its Tailscale address, so Tailscale must be on on the phone. No Google service, no account, no library beyond Android itself.

## What it does

- **All your orbs at once,** used like on the computer: **tap** an orb to hear its answer (tap again to stop), **hold** it to talk (it turns coral and the phone buzzes; let go and keep talking, then **tap** it to send, or Cancel), **double tap** it to open its screen. A white card at the bottom says what is happening (preparing the voice, speaking, listening with a timer, sent, kept as a note), like the orb's card on the computer. The orbs breathe, send out ripples while an answer waits, turn an arc while they work, glow while they speak.
- **An orb's screen** (double tap, or a notification): its recent exchanges as a conversation (your prompts, its spoken answers; **Full answer** shows the whole written reply; **Listen** under any answer plays it again, the computer making the voice if needed), then the microphone, typing and a photo. The history starts when the orb app first sees each answer and keeps the last 40.
- **Auto speak**, per orb (the switch on its screen): a new answer from that orb plays by itself on the phone, even with the app closed, one at a time, lowering any music meanwhile. It's the phone's own setting, apart from the computer's auto speak.
- **Floating orbs:** the orbs whose **Float** switch is on (on their screen) float over every app, like chat bubbles, and work like on the computer: tap to hear the answer (again to stop), hold to talk (coral; let go and keep talking, tap to send), double tap to open its screen, drag to move (it settles on the nearest edge), drag onto the cross at the bottom to put it away. A short line beside the orb says what happens. Android asks once to let Orbs display over other apps. Quiet orbs barely redraw, to spare the battery.
- **Notifications:** a background link to the computer (Android shows it as a quiet "Orbs" notification) waits for changes; the computer answers as soon as an orb has a new answer or a question, and the app shows a notification with the orb's colour and its words. Tapping it opens that orb; hearing the answer anywhere (computer or phone) removes it.
- **Settings** (the gear): the computer's address, **Update the app**, and **Notifications in the background**, which asks Android not to put the app to sleep, so notifications keep coming when the phone is idle.
- **Updates from inside the app:** when the computer serves a newer version, a banner says "Version 0.4 of Orbs is ready · tap to update". A tap downloads it from the computer and opens Android's installer, which asks once to confirm. The first time, Android asks to allow Orbs to install apps.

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
