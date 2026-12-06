#!/system/bin/sh
# Boot hook for the container WebRTC endpoint (install to /data/adb/service.d/).
#
# What survives a reboot and what does not:
#   - container itself   run_at_boot=1 in container.config -> comes up by itself
#   - sink + sender      systemd units are enabled -> started with the container
#   - host network       iptables DNAT + the ip rule are memory-only -> LOST
#
# So this hook only restores the network plumbing. It does not start processes:
# doing that here would race the container's own systemd.
#
# Opt out without uninstalling: touch /data/adb/anland-rtc/disabled
# Log: /data/adb/anland-rtc/boot.log
set -u

DIR=/data/adb/anland-rtc
SWITCH=$DIR/disabled
LOG=$DIR/boot.log
CONFIG=/data/local/Droidspaces/Containers/ubuntu2/container.config
PORT=8190

log() { echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG" 2>/dev/null; }

if [ -f "$SWITCH" ]; then
    log "disabled by $SWITCH"
    exit 0
fi

[ -f "$DIR/host-net.sh" ] || { log "host-net.sh missing in $DIR"; exit 1; }

CONTAINER_IP=$(sed -n 's/^static_nat_ip=//p' "$CONFIG" 2>/dev/null | head -1)
[ -n "$CONTAINER_IP" ] || { log "no static_nat_ip in $CONFIG"; exit 1; }

# wlan2 only exists once the hotspot is up, and the hotspot is not guaranteed to
# be on at boot (the user may enable it later). Poll for a bounded time rather
# than failing instantly or looping forever.
i=0
HOTSPOT_IP=""
while [ "$i" -lt 150 ]; do
    HOTSPOT_IP=$(ip -4 addr show wlan2 2>/dev/null \
        | awk '/inet /{print $2}' | cut -d/ -f1 | head -1)
    [ -n "$HOTSPOT_IP" ] && break
    sleep 2
    i=$((i + 1))
done

if [ -z "$HOTSPOT_IP" ]; then
    log "no hotspot address after 5 min; run host-up.sh by hand once the hotspot is on"
    exit 0
fi

sh "$DIR/host-net.sh" "$HOTSPOT_IP" "$CONTAINER_IP" "$PORT" add >> "$LOG" 2>&1
log "network restored: $HOTSPOT_IP -> $CONTAINER_IP:$PORT"
