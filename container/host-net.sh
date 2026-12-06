#!/bin/sh
# Host-side (Android, as root) plumbing for the container WebRTC endpoint.
#
# Droidspaces puts the container behind NAT (172.28.188.53). Two things are
# needed and neither is persistent across a phone reboot:
#
#   1. DNAT the signalling port and the whole UDP range browsers use for ICE
#      into the container.
#   2. A policy route for container -> hotspot traffic. Android's ip rules send
#      every packet sourced from 172.28/16 to the local_network table, which has
#      no route back to 10.95.177.x, so the reply dies after ds-br0. Without
#      rule (2) the SYN reaches the phone and the SYN-ACK vanishes -- and no
#      iptables SNAT rule can fix it, because the routing decision happens
#      before POSTROUTING.
#
# usage: sh host-net.sh [hotspot-ip] [container-ip] [signal-port] [add|del]
set -eu

HOTSPOT_IP="${1:-10.95.177.9}"
CONTAINER_IP="${2:-172.28.188.53}"
SIGNAL_PORT="${3:-8190}"
ACTION="${4:-add}"

if [ "$(id -u)" != "0" ]; then
    echo "must run as root" >&2
    exit 1
fi

if [ "$ACTION" = "del" ]; then
    iptables -t nat -D PREROUTING -p tcp -d "$HOTSPOT_IP" --dport "$SIGNAL_PORT" \
        -j DNAT --to-destination "$CONTAINER_IP:$SIGNAL_PORT" 2>/dev/null || true
    iptables -t nat -D PREROUTING -p udp -d "$HOTSPOT_IP" --dport 10000:65000 \
        -j DNAT --to-destination "$CONTAINER_IP" 2>/dev/null || true
    while ip rule del from 172.28.0.0/16 to "${HOTSPOT_IP%.*}.0/24" lookup wlan2 pref 6000 2>/dev/null; do :; done
    echo "removed"
    exit 0
fi

# Signalling (HTTP): TCP.
iptables -t nat -C PREROUTING -p tcp -d "$HOTSPOT_IP" --dport "$SIGNAL_PORT" \
    -j DNAT --to-destination "$CONTAINER_IP:$SIGNAL_PORT" 2>/dev/null ||
iptables -t nat -A PREROUTING -p tcp -d "$HOTSPOT_IP" --dport "$SIGNAL_PORT" \
    -j DNAT --to-destination "$CONTAINER_IP:$SIGNAL_PORT"

# ICE/RTP: aiortc picks an ephemeral port per session, so the whole range goes
# to the container.
iptables -t nat -C PREROUTING -p udp -d "$HOTSPOT_IP" --dport 10000:65000 \
    -j DNAT --to-destination "$CONTAINER_IP" 2>/dev/null ||
iptables -t nat -A PREROUTING -p udp -d "$HOTSPOT_IP" --dport 10000:65000 \
    -j DNAT --to-destination "$CONTAINER_IP"

# Reply path: container -> hotspot clients must use the wlan2 table.
ip rule list | grep -q "from 172.28.0.0/16 to ${HOTSPOT_IP%.*}.0/24 lookup wlan2" ||
ip rule add from 172.28.0.0/16 to "${HOTSPOT_IP%.*}.0/24" lookup wlan2 pref 6000

echo "ok: tcp/$SIGNAL_PORT + udp/10000-65000 -> $CONTAINER_IP, route via wlan2"
echo "open http://$HOTSPOT_IP:$SIGNAL_PORT/?token=\$RTC_TOKEN"
