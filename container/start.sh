#!/bin/sh
# Container-side launcher. Two processes, because they have different lifetimes:
# the sink owns the display connection (and the dma-bufs) and must survive a
# viewer coming and going; the sender only exists while somebody might connect.
#
# systemd units anland-sink.service / anland-rtc.service call this with one
# argument; running it bare starts both in the background (handy over ssh).
set -eu

# systemd starts us with a sane PATH; nsenter does not -- it hands over the
# caller's environment, and the caller is Android's shell, whose PATH points at
# /system/bin, which does not exist inside the container. Every helper this
# script calls (sleep, and the python wrapper) then fails with "not found".
# Pin it here so both entry points behave the same.
PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
export PATH

SHM=/dev/shm/anland_frames
WIDTH="${ANLAND_WIDTH:-1216}"
HEIGHT="${ANLAND_HEIGHT:-1920}"
FPS="${RTC_FPS:-30}"
PORT="${RTC_PORT:-8190}"
ADVERTISE="${RTC_ADVERTISE:-}"
SOCK="${ANLAND_SOCKET:-/run/display.sock}"

start_sink() {
    exec /opt/anland/sink --socket "$SOCK" --width "$WIDTH" --height "$HEIGHT" \
        --fps "$FPS" --shm "$SHM"
}

start_sender() {
    # Wait for the sink's ring: an offer that arrives before the first frame
    # would answer with a blank video track and never recover.
    i=0
    while [ ! -e "$SHM" ] && [ "$i" -lt 50 ]; do sleep 0.2; i=$((i + 1)); done
    export RTC_PORT="$PORT" RTC_FPS="$FPS" RTC_SHM="$SHM"
    [ -n "$ADVERTISE" ] && export RTC_ADVERTISE="$ADVERTISE"
    exec /opt/rtc/bin/python /opt/rtc/rtc_sender.py
}

case "${1:-all}" in
    sink) start_sink ;;
    sender) start_sender ;;
    all)
        setsid /opt/anland/sink --socket "$SOCK" --width "$WIDTH" --height "$HEIGHT" \
            --fps "$FPS" --shm "$SHM" >>/tmp/sink.log 2>&1 </dev/null &
        sleep 1
        start_sender >>/tmp/rtc.log 2>&1 </dev/null &
        echo "sink + sender started (log: /tmp/sink.log /tmp/rtc.log)"
        ;;
    *) echo "usage: $0 [sink|sender|all]" >&2; exit 2 ;;
esac
