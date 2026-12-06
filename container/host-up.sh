#!/system/bin/sh
# Host-side (Android, root) one-shot launcher for the container WebRTC endpoint.
#
# Why this exists: host-net.sh only does the network plumbing, and the two
# container processes had to be started by hand with the right nsenter flags.
# Getting them wrong is silent -- miss -n and the sender listens on the host's
# network stack, so the DNAT forwards to a dead port and the viewer just times
# out. Everything that has to line up is checked and wired up here.
#
# usage: sh host-up.sh [--port N]
#   RTC_TOKEN=...      pin the viewer token instead of reusing/generating one
#   HOTSPOT_IF=wlan2   interface that carries the hotspot
#   CONTAINER_CONFIG=...  path to the Droidspaces container.config
set -eu

HOTSPOT_IF="${HOTSPOT_IF:-wlan2}"
PORT="${RTC_PORT:-8190}"
CONFIG="${CONTAINER_CONFIG:-/data/local/Droidspaces/Containers/ubuntu2/container.config}"
HERE=$(cd "$(dirname "$0")" && pwd)

while [ $# -gt 0 ]; do
    case "$1" in
        --port) PORT="$2"; shift 2 ;;
        --port=*) PORT="${1#--port=}"; shift ;;
        -h|--help) sed -n '2,14p' "$0"; exit 0 ;;
        *) echo "unknown argument: $1" >&2; exit 2 ;;
    esac
done

if [ "$(id -u)" != "0" ]; then
    echo "must run as root (su -c 'sh $0')" >&2
    exit 1
fi

[ -f "$CONFIG" ] || { echo "container config not found: $CONFIG" >&2; exit 1; }

# Droidspaces pins the container's NAT address; without it the DNAT has no
# destination to point at.
CONTAINER_IP=$(sed -n 's/^static_nat_ip=//p' "$CONFIG" | head -1)
[ -n "$CONTAINER_IP" ] || { echo "static_nat_ip missing from $CONFIG" >&2; exit 1; }

# The address clients can reach. Deriving it beats asking the user to type it,
# and failing beats guessing wrong: a wrong advertise address produces a viewer
# that connects and never shows a picture.
HOTSPOT_IP="${RTC_ADVERTISE:-$(ip -4 addr show "$HOTSPOT_IF" 2>/dev/null \
    | awk '/inet /{print $2}' | cut -d/ -f1 | head -1)}"
[ -n "$HOTSPOT_IP" ] || {
    echo "no IPv4 address on $HOTSPOT_IF -- is the hotspot up? (set RTC_ADVERTISE to override)" >&2
    exit 1
}

# The compositor owns the container's mount/pid/net namespaces, so it is the
# process every nsenter below targets. Its absence means the container is down.
KWIN_PID=$(pidof kwin_wayland 2>/dev/null | awk '{print $1}')
[ -n "$KWIN_PID" ] || {
    echo "kwin_wayland is not running -- start the container first" >&2
    exit 1
}

# Only one consumer can be served at a time (the backend keeps a single primary
# session), so a running app silently starves the sink: it connects, pushes its
# buffers, gets EAGAIN and exits. Say so instead of showing a black page.
if pidof com.anland.consumer >/dev/null 2>&1; then
    echo "WARNING: com.anland.consumer is running and owns the display session." >&2
    echo "         The sink will exit with rendered=0 and the viewer stays black." >&2
    echo "         Stop it first:  am force-stop com.anland.consumer" >&2
fi

sh "$HERE/host-net.sh" "$HOTSPOT_IP" "$CONTAINER_IP" "$PORT" add

# Token: pinned by env, else reused from disk, else generated once. A constant
# default in the source meant every install shared one secret.
TOKEN="${RTC_TOKEN:-}"
if [ -z "$TOKEN" ] && [ -f "$HERE/token" ]; then
    TOKEN=$(cat "$HERE/token")
fi
if [ -z "$TOKEN" ]; then
    TOKEN=$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')
    printf '%s\n' "$TOKEN" > "$HERE/token"
    chmod 600 "$HERE/token"
fi

# Start both container processes. -n is the one that matters: without it the
# sender lands on the host's network stack and the DNAT forwards into nothing.
nsenter -t "$KWIN_PID" -m -p -n -- /usr/bin/env \
    PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    RTC_PORT="$PORT" RTC_ADVERTISE="$HOTSPOT_IP" RTC_TOKEN="$TOKEN" \
    /bin/sh /opt/rtc/start.sh all

# The sender binds after the sink has a ring; give it a moment before the
# viewer is told the URL, otherwise the first open can beat the listener.
i=0
while [ "$i" -lt 25 ]; do
    if nsenter -t "$KWIN_PID" -m -p -n -- /usr/bin/env \
        PATH=/usr/bin:/bin /usr/bin/ss -lnt 2>/dev/null | grep -q ":$PORT "; then
        break
    fi
    sleep 0.2
    i=$((i + 1))
done

echo
echo "viewer: http://$HOTSPOT_IP:$PORT/?token=$TOKEN"
echo "stop:   sh $HERE/host-down.sh"
