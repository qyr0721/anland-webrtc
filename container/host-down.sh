#!/system/bin/sh
# Host-side (Android, root) teardown for the container WebRTC endpoint.
#
# Stops the two container processes and removes the DNAT / policy-route rules
# host-up.sh installed. The container itself and its desktop are left alone --
# stopping the compositor is a different decision with different risks.
#
# usage: sh host-down.sh [--keep-net]
set -eu

HOTSPOT_IF="${HOTSPOT_IF:-wlan2}"
PORT="${RTC_PORT:-8190}"
CONFIG="${CONTAINER_CONFIG:-/data/local/Droidspaces/Containers/ubuntu2/container.config}"
HERE=$(cd "$(dirname "$0")" && pwd)
KEEP_NET=0

while [ $# -gt 0 ]; do
    case "$1" in
        --keep-net) KEEP_NET=1; shift ;;
        -h|--help) sed -n '2,10p' "$0"; exit 0 ;;
        *) echo "unknown argument: $1" >&2; exit 2 ;;
    esac
done

if [ "$(id -u)" != "0" ]; then
    echo "must run as root (su -c 'sh $0')" >&2
    exit 1
fi

KWIN_PID=$(pidof kwin_wayland 2>/dev/null | awk '{print $1}')
if [ -n "$KWIN_PID" ]; then
    # Match on the command line, not the process name: the sender runs as
    # "python", which is far too generic to pkill by name.
    #
    # The [s] in each pattern is deliberate. pkill -f matches the whole command
    # line, and this very shell's command line contains both patterns, so a
    # literal pattern kills the shell before the second pkill runs -- measured
    # as "sink stopped, sender survived, no output". A character class matches
    # the real process and not its own command line.
    nsenter -t "$KWIN_PID" -m -p -- /usr/bin/env \
        PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
        /bin/sh -c 'pkill -f "/opt/anland/[s]ink" 2>/dev/null; pkill -f "rtc_[s]ender.py" 2>/dev/null; exit 0'
    echo "stopped sink + sender in container $KWIN_PID"
else
    echo "container is not running; nothing to stop inside it"
fi

if [ "$KEEP_NET" -eq 0 ]; then
    CONTAINER_IP=$(sed -n 's/^static_nat_ip=//p' "$CONFIG" 2>/dev/null | head -1)
    HOTSPOT_IP=$(ip -4 addr show "$HOTSPOT_IF" 2>/dev/null \
        | awk '/inet /{print $2}' | cut -d/ -f1 | head -1)
    if [ -n "${CONTAINER_IP:-}" ] && [ -n "${HOTSPOT_IP:-}" ]; then
        sh "$HERE/host-net.sh" "$HOTSPOT_IP" "$CONTAINER_IP" "$PORT" del
    else
        echo "skipped network teardown: could not resolve container/hotspot address"
    fi
fi

# The shared-memory ring outlives the sink on purpose: the sender reads it, and
# a viewer reconnecting right after a restart should not see a half-written
# header. It is re-initialised by the next sink.
echo "done"
