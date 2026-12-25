QUIZES

QUIZES.EXE (Windows, nothing to install)
  Double-click Quizes.exe and press START: the host page opens in your browser, no password needed.
  Wi-Fi for guests makes a network on this computer. Windows limits the number of devices
  (often 8) and needs the computer to be connected to some network. For more players use a router.
  Wi-Fi for guests on Linux device starts and stops the game and its Wi-Fi on a Raspberry Pi
  or another Linux device prepared with pi/setup.sh.
  PHONES CAN'T JOIN? lets phones through Windows Firewall.
  Quizzes, themes, languages and settings are kept in folders next to Quizes.exe.
  To use it on another computer, copy just Quizes.exe (and those folders, if you want your quizzes).
  After changing the game's files, build it again with build_exe.bat.

STARTING AND STOPPING FROM A TEXT MENU (computer and Raspberry Pi together)
  Double-click Quizes.bat. The Pi's address is at the top of that file.

RUNNING ON A COMPUTER (Windows, PowerShell)
  python -m venv venv-win
  venv-win\Scripts\python.exe -m pip install -r requirements.txt
  venv-win\Scripts\python.exe app.py

LINUX WITHOUT PYTHON (quizes-linux-aarch64.tar.gz, for a 64-bit Raspberry Pi)
  tar xzf quizes-linux-aarch64.tar.gz
  quizes/quizes                    runs the game
  sudo bash quizes/pi/setup.sh     starts it on boot, with its own Wi-Fi; fill in settings.json first
  Build it on the device itself with: bash pi/build_linux.sh

RUNNING ON A RASPBERRY PI FROM SOURCE (starts on boot, with its own Wi-Fi "Quiz")
  Copy this folder to the Pi without venv, venv-win and android, then on the Pi:
  python3 -m venv venv
  venv/bin/pip install -r requirements.txt
  sudo bash pi/setup.sh
  Set the Wi-Fi name and password in settings.json first (the app expects the same ones).
  Undo with: sudo bash pi/setup.sh --remove

Players:  http://ADDRESS:5000
Host:     http://ADDRESS:5000/setup
Host password: data/host_password.txt (created on first run).
To change it, type a new one in that file and restart the game.

JOINING
  One game on the network: players only enter a nickname.
  More games: players also enter the PIN shown in the lobby of their game.
  Automatic search uses UDP port 5005, the game itself uses TCP port 5000.
  On iPhone, scan the QR code from the lobby; there is no app to install.

MAKING A QUIZ
  Open generator.html in a browser. Images you add there are saved inside the
  quiz file, so you only upload that one file on the /setup page.

LANGUAGES
  Choose the language of the game on the /setup page; players and the host's screen use it.
  Make your own with language_generator.html and upload the file on /setup, or load it
  in the Android app when you host a quiz. Texts you leave empty stay in English.

SETTINGS (settings.json)
  wifi_name, wifi_password - once filled in, the lobby shows a Wi-Fi QR code
  game_url                 - address in the QR code, e.g. "http://10.42.0.1:5000"; empty = automatic

ANDROID APP (android folder)
  PLAYER joins a game. HOST opens your quizzes and themes: create them on the phone
  and run the game there, without a computer or Raspberry Pi. Players must be on the
  same Wi-Fi as the host's phone, or on its hotspot. Keep the app open during the game.
  The app includes templates/, static/ and languages/, so rebuild it after changing those files.
  Open the android folder in Android Studio. Ready-made test build:
  android/app/build/outputs/apk/debug/app-debug.apk
