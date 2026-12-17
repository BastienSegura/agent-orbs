# Orbs for Android

A small Android app for agent orbs: the same orbs as the phone web page ([docs/phone.md](../docs/phone.md)), plus a **notification when an orb has a new answer or waits for you**, even with the app closed.

It talks only to your computer's orb app, at its Tailscale address, so Tailscale must be on on the phone. No Google service, no account, no library beyond Android itself.

## What it does

- **The list:** every orb on the computer in its colours, with its state and latest answer.
- **An orb:** read its answer, **Listen** to it, answer by voice (tap to talk, tap to send; the computer reads it), by text, or with a photo, exactly like the web page.
- **Notifications:** a background link to the computer (Android shows it as a quiet "Orbs" notification) waits for changes; the computer answers as soon as an orb has a new answer or a question, and the app shows a notification with the orb's colour and its words. Tapping it opens that orb; hearing the answer anywhere (computer or phone) removes it.
- **Settings** (the gear): the computer's address, and **Notifications in the background**, which asks Android not to put the app to sleep, so notifications keep coming when the phone is idle.

## Install

The orb app serves the latest build at `https://<computer>.<network>.ts.net/orbs.apk`, and the phone web page shows a link to it. Open it on the phone, allow Chrome to install apps when Android asks, then open **Orbs** and enter the computer's address once.

## Build

Needs the Android SDK (as Android Studio installs it) and a JDK 17 or later (Android Studio's own works):

```
cd android
gradlew assembleDebug
```

The app is `app/build/outputs/apk/debug/app-debug.apk`. Copy it to the orb data folder as `orbs.apk` to serve it to the phone. Later builds install over the first one as long as they're signed with the same debug key (the one in `~/.android`).
