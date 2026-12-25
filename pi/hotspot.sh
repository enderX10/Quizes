#!/bin/bash
# Runs the game's own Wi-Fi next to the Pi's normal Wi-Fi connection.
# The Pi has a single radio, so both must use the same channel.
# Started by quizes-hotspot.service; see setup.sh.
CON=quizes-hotspot
AP=ap0
export LC_ALL=C PATH=/usr/sbin:/usr/bin:/sbin:/bin

channel_of() { iw dev "$1" info 2>/dev/null | awk '$1 == "channel" {print $2; exit}'; }
home_connected() { iw dev wlan0 link 2>/dev/null | grep -q '^Connected'; }
home_works() {
    local gateway
    gateway=$(ip -4 route show default dev wlan0 | awk '{print $3; exit}')
    [ -n "$gateway" ] && ping -c1 -W2 -I wlan0 "$gateway" >/dev/null 2>&1
}

stop() {
    nmcli connection down "$CON" >/dev/null 2>&1
    iw dev "$AP" del 2>/dev/null
    nft delete table inet quizes 2>/dev/null
    return 0
}

start_ap() {
    local channel band=bg
    channel=$(channel_of wlan0)
    home_connected && [ -n "$channel" ] || channel=6
    [ "$channel" -gt 14 ] && band=a
    echo "Starting the game Wi-Fi on channel $channel"
    nmcli connection modify "$CON" 802-11-wireless.band "$band" 802-11-wireless.channel "$channel" &&
        nmcli --wait 30 connection up "$CON" ifname "$AP"
}

run() {
    stop
    # After boot, give the normal Wi-Fi a moment: it decides the channel.
    for _ in $(seq 30); do home_connected && break; sleep 1; done
    local had_home=no
    for _ in 1 2 3 4 5; do home_works && { had_home=yes; break; }; sleep 1; done

    # A fixed address lets phones recognise the network and skip the permission prompt.
    local mac
    mac=$(cat /sys/class/net/wlan0/address)
    mac=$(printf '%02x:%s' $(( (0x${mac%%:*} | 2) ^ 4 )) "${mac#*:}")
    iw dev wlan0 interface add "$AP" type __ap addr "$mac" || { echo "Could not create $AP"; exit 1; }
    for _ in $(seq 20); do nmcli device set "$AP" autoconnect no managed yes 2>/dev/null && break; sleep 0.5; done
    iw dev wlan0 set power_save off

    # Players can reach the game, but not the home network or the internet behind the Pi.
    nft -f - <<NFT
table inet quizes {
    chain forward {
        type filter hook forward priority -10;
        iifname "$AP" drop
        oifname "$AP" drop
    }
}
NFT
    start_ap || { echo "Could not start the game Wi-Fi"; stop; exit 1; }

    if [ "$had_home" = yes ]; then
        sleep 5
        local ok=no
        for _ in $(seq 10); do home_works && { ok=yes; break; }; sleep 2; done
        if [ "$ok" = no ]; then
            echo "The normal Wi-Fi stopped working, so the game Wi-Fi was turned off"
            stop
            exit 1
        fi
    fi
    echo "Game Wi-Fi is ready"

    # Follow the normal Wi-Fi when it moves to another channel.
    while sleep 10; do
        local want have
        have=$(channel_of "$AP")
        want=$have
        home_connected && want=$(channel_of wlan0)
        if [ -z "$have" ] || { [ -n "$want" ] && [ "$want" != "$have" ]; }; then
            start_ap || echo "Restarting the game Wi-Fi failed, trying again"
        fi
    done
}

case "$1" in
    run) run ;;
    stop) stop ;;
    *) echo "Usage: $0 run|stop"; exit 2 ;;
esac
