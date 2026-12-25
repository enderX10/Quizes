#!/bin/bash
# Builds quizes-linux-ARCHITECTURE.tar.gz: the game for Linux devices without Python.
# It works on the same processor type and the same or a newer system than the one it was built on.
#   bash pi/build_linux.sh [folder for the result]
set -euo pipefail
GAME=$(cd "$(dirname "$0")/.." && pwd)
OUT=$(cd "${1:-$GAME}" && pwd)
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
python3 -m venv "$WORK/venv"
"$WORK/venv/bin/pip" install -q -r "$GAME/requirements.txt" pyinstaller
"$WORK/venv/bin/pyinstaller" --noconfirm --log-level WARN --onefile --name quizes \
    --distpath "$WORK/quizes" --workpath "$WORK/build" --specpath "$WORK" --paths "$GAME" \
    --add-data "$GAME/templates:templates" --add-data "$GAME/static:static" --add-data "$GAME/languages:languages" \
    --add-data "$GAME/generator.html:." --add-data "$GAME/language_generator.html:." \
    --hidden-import engineio.async_drivers.eventlet --collect-submodules eventlet --collect-submodules dns \
    "$GAME/pi/linux_main.py"
mkdir "$WORK/quizes/pi"
cp "$GAME/pi/setup.sh" "$GAME/pi/hotspot.sh" "$WORK/quizes/pi/"
cp "$GAME/README.txt" "$WORK/quizes/"
printf '{\n  "wifi_name": "",\n  "wifi_password": "",\n  "game_url": ""\n}\n' > "$WORK/quizes/settings.json"
tar -C "$WORK" -czf "$OUT/quizes-linux-$(uname -m).tar.gz" quizes
echo "Done: $OUT/quizes-linux-$(uname -m).tar.gz"
