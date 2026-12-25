# Quizes

A quiz game for a group in one room. The host shows the questions, players answer on their phones.
Everything runs on the local network, with no accounts and no internet needed.

| Device | What it can do | How to get it |
|---|---|---|
| Windows | Hosts the game, can make a Wi-Fi network for guests | `Quizes.exe` from Releases |
| Android 10 or newer | Plays, and hosts a game without a computer | the APK from Releases |
| Raspberry Pi and other 64-bit ARM Linux | Hosts the game, with its own Wi-Fi | `quizes-linux-aarch64.tar.gz` from Releases |
| iPhone and anything with a browser | Plays | scan the QR code in the lobby |

## Features

- Four kinds of questions: one answer, many answers, put in order, type the answer; each can have an image
- Answers survive a lost connection and are scored by the time on the player's phone
- Themes with backgrounds, avatars and music
- Any language: translate the game with `language_generator.html` (Polish is included)

## Running from source

Python 3.11 or newer:

```
python -m venv venv
venv/bin/pip install -r requirements.txt      (Windows: venv\Scripts\pip)
venv/bin/python app.py                        (Windows: venv\Scripts\python)
```

Then open `http://localhost:5000/setup`. The password is in `data/host_password.txt`, created on the first run.
Make quizzes with `generator.html`. Everything else is in [README.txt](README.txt).

## Building

| Result | Command |
|---|---|
| `Quizes.exe` | `python -m venv venv-win`, `venv-win\Scripts\pip install -r requirements.txt`, then `build_exe.bat` |
| Linux program | `bash pi/build_linux.sh`, on the kind of device it is meant for |
| Android app | open `android` in Android Studio, or `gradlew assembleDebug` in that folder |

## What is where

| Path | Contents |
|---|---|
| `app.py`, `templates/`, `static/` | The game server and its pages; the Android app uses the same pages |
| `quizes_desktop.py`, `hotspot.ps1` | The Windows program |
| `android/` | The Android app, with its own server in Java |
| `pi/` | Autostart and Wi-Fi for Linux |
| `languages/` | Translations |

The game uses [Socket.IO](https://socket.io), [SortableJS](https://sortablejs.github.io/Sortable/) and
[canvas-confetti](https://github.com/catdad/canvas-confetti), included in `static/lib`.
