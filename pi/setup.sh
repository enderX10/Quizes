#!/bin/bash
# Installs the game on a Raspberry Pi: starts it on boot and creates its Wi-Fi.
#   sudo bash pi/setup.sh            install or update
#   sudo bash pi/setup.sh --remove   undo everything
set -euo pipefail
export LC_ALL=C PATH=/usr/sbin:/usr/bin:/sbin:/bin
[ "$(id -u)" = 0 ] || { echo "Run this with sudo."; exit 1; }
GAME=$(cd "$(dirname "$0")/.." && pwd)
OWNER=$(stat -c %U "$GAME")
CON=quizes-hotspot

if [ "${1:-}" = --remove ]; then
    systemctl disable --now quizes-hotspot quizes 2>/dev/null || true
    rm -f /etc/systemd/system/quizes.service /etc/systemd/system/quizes-hotspot.service /usr/local/lib/quizes-hotspot.sh
    nmcli connection delete "$CON" 2>/dev/null || true
    systemctl daemon-reload
    echo "Removed. The game files are still in $GAME."
    exit 0
fi

setting() { python3 -c 'import json, sys; print(json.load(open(sys.argv[1]))[sys.argv[2]])' "$GAME/settings.json" "$1"; }
SSID=$(setting wifi_name)
PASSWORD=$(setting wifi_password)
[ -n "$SSID" ] && [ "${#PASSWORD}" -ge 8 ] || { echo "Set wifi_name and wifi_password (8+ characters) in settings.json."; exit 1; }
for tool in nmcli iw nft dnsmasq; do command -v $tool >/dev/null || { echo "Missing program: $tool"; exit 1; }; done

# The ready-made program if it is here, otherwise the source code with Python.
if [ -x "$GAME/quizes" ]; then RUN="$GAME/quizes"; else RUN="$GAME/venv/bin/python $GAME/app.py"; fi

systemctl stop quizes-hotspot 2>/dev/null || true
nmcli connection delete "$CON" >/dev/null 2>&1 || true
nmcli connection add type wifi con-name "$CON" ifname ap0 ssid "$SSID" autoconnect no \
    802-11-wireless.mode ap 802-11-wireless.cloned-mac-address preserve \
    802-11-wireless-security.key-mgmt wpa-psk 802-11-wireless-security.proto rsn \
    802-11-wireless-security.pairwise ccmp 802-11-wireless-security.group ccmp \
    802-11-wireless-security.pmf disable 802-11-wireless-security.psk "$PASSWORD" \
    ipv4.method shared ipv4.addresses 10.42.0.1/24 ipv6.method disabled >/dev/null

# Root runs this copy, so it must not be a file that the game's user can change.
install -o root -g root -m 755 "$GAME/pi/hotspot.sh" /usr/local/lib/quizes-hotspot.sh

cat > /etc/systemd/system/quizes.service <<UNIT
[Unit]
Description=Quizes game server
After=network.target

[Service]
User=$OWNER
WorkingDirectory=$GAME
Environment=PYTHONUNBUFFERED=1 PYTHONWARNINGS=ignore
ExecStart=$RUN
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
UNIT
cat > /etc/systemd/system/quizes-hotspot.service <<UNIT
[Unit]
Description=Quizes game Wi-Fi
After=NetworkManager.service
Wants=NetworkManager.service

[Service]
ExecStart=/usr/local/lib/quizes-hotspot.sh run
ExecStopPost=/usr/local/lib/quizes-hotspot.sh stop

[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable quizes quizes-hotspot >/dev/null 2>&1
systemctl restart quizes
systemctl restart quizes-hotspot --no-block

echo "Starting Wi-Fi \"$SSID\", this can take up to a minute..."
for _ in $(seq 75); do
    if journalctl -u quizes-hotspot --since "-90s" -o cat 2>/dev/null | grep -q "Game Wi-Fi is ready"; then
        echo "DONE. Wi-Fi \"$SSID\" works and the game is at http://10.42.0.1:5000"
        exit 0
    fi
    systemctl is-active -q quizes-hotspot || break
    sleep 1
done
echo "The game Wi-Fi did not start:"
journalctl -u quizes-hotspot --since "-90s" -o cat | tail -15
exit 1
