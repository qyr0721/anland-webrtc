#!/opt/rtc/bin/python
"""Minimal WebRTC sender for anland/Droidspaces, running INSIDE the container.

Why here and not in the Android app: Android's NetworkMonitor filters out
LOCAL_NETWORK (hotspot) interfaces, so a WebRTC sender in the app can never
advertise the hotspot address. Inside the container we have a plain Linux
network stack: aiortc binds to 0.0.0.0 and advertises whatever we rewrite into
the SDP.

Frame source: container/anland_sink.c is an anland consumer -- it allocates the
dma-bufs, the compositor (KWin) renders into them, and the sink publishes I420
frames into /dev/shm/anland_frames. RTC_SOURCE=pattern falls back to the ffmpeg
test pattern, which is what the PoC used before the sink existed.

Input: the viewer's DataChannel carries JSON lines; they are translated here
into one short text line per event and sent to the sink over a Unix datagram
socket, because the sink owns the display context and is the only side that can
call push_input_event().

Signalling: GET / for the viewer page, POST /offer with an SDP offer, JSON answer
back.
"""
import asyncio
import json
import logging
import os
import secrets
import socket

from aiohttp import web

logging.basicConfig(level=os.environ.get("RTC_LOGLEVEL", "INFO"),
                    format="%(levelname)s %(name)s: %(message)s")

# aiortc clamps the encoder to MAX_BITRATE; a 1216x1920 stream needs more than the
# 1 Mbps default or everything smears. Patch before any PC is created.
from aiortc import codecs as _codecs
_codecs.h264.DEFAULT_BITRATE = int(os.environ.get("RTC_BITRATE", "6000000"))
_codecs.h264.MAX_BITRATE = max(_codecs.h264.DEFAULT_BITRATE, 20000000)

from aiortc import RTCPeerConnection, RTCSessionDescription
from aiortc.contrib.media import MediaPlayer

import frame_source

def _load_token():
    """Environment, then a file, then a fresh random one.

    The default used to be a constant baked into this file, so every deployment
    shared one secret and anyone who has read the repo could watch any screen.
    A per-install random token in a 0600 file keeps the zero-config path while
    removing the shared secret. Set RTC_TOKEN to override, RTC_TOKEN_FILE to
    move where the generated one lives.
    """
    from_env = os.environ.get("RTC_TOKEN", "").strip()
    if from_env:
        return from_env
    path = os.environ.get("RTC_TOKEN_FILE", "/opt/rtc/token")
    try:
        with open(path, "r", encoding="utf-8") as handle:
            saved = handle.read().strip()
        if saved:
            return saved
    except FileNotFoundError:
        pass
    fresh = secrets.token_hex(8)
    try:
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(fresh + "\n")
        os.chmod(path, 0o600)
        print("generated token %s -> %s" % (fresh, path), flush=True)
    except OSError as exc:
        print("could not persist token to %s: %s" % (path, exc), flush=True)
    return fresh


TOKEN = _load_token()
PORT = int(os.environ.get("RTC_PORT", "8190"))
FPS = int(os.environ.get("RTC_FPS", "30"))
SHM = os.environ.get("RTC_SHM", "/dev/shm/anland_frames")
# The address browsers should connect to: the phone's hotspot IP, reachable
# through Droidspaces --port forwarding. If unset, aiortc advertises the
# container IP (only useful from inside / same bridge).
ADVERTISE = os.environ.get("RTC_ADVERTISE", "")
SOURCE = os.environ.get("RTC_SOURCE", "auto")
INPUT_SOCK = os.environ.get("RTC_INPUT_SOCK", "/tmp/anland_input.sock")

WHEEL_STEP = 10.0  # one notch is 10 axis units, same as the app's ImmersiveMode

pcs = set()


class InputBridge:
    """DataChannel JSON -> one short text line per event for the C sink.

    Datagrams keep input off the frame path: a dropped event is better than a
    stalled stream, and the sink can restart without the sender noticing.
    """

    def __init__(self, path):
        self.path = path
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM)
        self.sock.setblocking(False)
        self.sent = 0

    def send(self, line):
        try:
            self.sock.sendto(line.encode(), self.path)
            self.sent += 1
        except OSError:
            pass  # sink restarting; the next event will land

    def handle(self, text):
        for raw in text.splitlines():
            raw = raw.strip()
            if not raw:
                continue
            try:
                ev = json.loads(raw)
            except ValueError:
                print("input: unparseable", raw, flush=True)
                continue
            kind = ev.get("t")
            if kind == "move":
                self.send("M %.5f %.5f" % (ev.get("x", 0), ev.get("y", 0)))
            elif kind == "btn":
                self.send("B %d %d" % (int(ev.get("b", 0x110)), 1 if ev.get("p") else 0))
            elif kind == "wheel":
                dy = float(ev.get("dy", 0))
                dx = float(ev.get("dx", 0))
                if dy:
                    self.send("A 0 %f 0" % (dy * WHEEL_STEP))
                if dx:
                    self.send("A 1 %f 0" % (dx * WHEEL_STEP))
            elif kind == "key":
                self.send("K %d %d" % (int(ev.get("k", 0)), 1 if ev.get("a") else 0))
            elif kind == "touch":
                self.send("T %d %d %.5f %.5f" % (int(ev.get("a", 2)), int(ev.get("id", 0)),
                                                 ev.get("x", 0), ev.get("y", 0)))
            elif kind == "text":
                payload = ev.get("s", "")
                if payload:
                    self.send("S " + payload.replace("\n", " "))


input_bridge = InputBridge(INPUT_SOCK)


def pick_source():
    if SOURCE in ("pattern", "anland"):
        return SOURCE
    return "anland" if frame_source.probe(SHM).get("ok") else "pattern"


def token_ok(request):
    """Constant-time token check.

    Only /offer used to check the token, so the page and /api/info were open to
    anyone on the hotspot: they leak the resolution, the frame counter and the
    writer pid, and they read viewer.html off disk on every hit. Compare with
    compare_digest so the check does not leak the token a character at a time.
    """
    given = request.rel_url.query.get("token", "")
    return secrets.compare_digest(given, TOKEN)


async def index(request):
    if not token_ok(request):
        return web.Response(
            status=403,
            text="forbidden: open this page with ?token=<token>\n",
            content_type="text/plain")
    html = open("/opt/rtc/viewer.html", encoding="utf-8").read()
    return web.Response(text=html, content_type="text/html")


async def info(request):
    if not token_ok(request):
        return web.Response(status=403)
    return web.json_response({
        "app": "container-webrtc",
        "advertise": ADVERTISE,
        "connections": len(pcs),
        "source": pick_source(),
        "frames": frame_source.probe(SHM),
        "input_events": input_bridge.sent,
    })


def attach_source(pc):
    """Attach the configured video source to a peer connection."""
    if pick_source() == "anland":
        track = frame_source.AnlandFrameSource(SHM, fps=FPS)
        pc.addTrack(track)
        return track

    player = MediaPlayer(
        "/opt/rtc/testpattern.y4m", format="yuv4mpegpipe",
        options={"framerate": str(FPS)},
        loop=True)
    if player.audio:
        pc.addTrack(player.audio)
    if player.video:
        pc.addTrack(player.video)
    return player


async def offer(request):
    if not token_ok(request):
        return web.Response(status=403)
    body = await request.json()
    pc = RTCPeerConnection()
    pcs.add(pc)
    track = None

    @pc.on("connectionstatechange")
    async def on_state():
        print("connection", pc.connectionState, flush=True)
        if pc.connectionState in ("failed", "closed"):
            if track is not None and hasattr(track, "stop"):
                track.stop()
            await pc.close()
            pcs.discard(pc)

    @pc.on("track")
    def on_track(t):
        print("track", t.kind, flush=True)

    @pc.on("datachannel")
    def on_datachannel(channel):
        print("datachannel", channel.label, flush=True)

        @channel.on("message")
        def on_message(msg):
            input_bridge.handle(msg if isinstance(msg, str) else msg.decode("utf-8", "replace"))

    track = attach_source(pc)
    await pc.setRemoteDescription(RTCSessionDescription(
        sdp=body["sdp"], type=body["type"]))
    answer = await pc.createAnswer()
    await pc.setLocalDescription(answer)

    sdp = pc.localDescription.sdp
    if ADVERTISE:
        # Replace candidate addresses with the reachable hotspot address.
        out = []
        for line in sdp.splitlines():
            line = line.rstrip("\r")
            if line.startswith("a=candidate:"):
                parts = line.split(" ")
                if len(parts) >= 6:
                    parts[4] = ADVERTISE
                    line = " ".join(parts)
            if line:
                out.append(line)
        sdp = "\r\n".join(out) + "\r\n"
    return web.json_response({"sdp": sdp, "type": pc.localDescription.type})


async def main():
    app = web.Application()
    app.router.add_get("/", index)
    app.router.add_get("/api/info", info)
    app.router.add_post("/offer", offer)
    runner = web.AppRunner(app)
    await runner.setup()
    site = web.TCPSite(runner, "0.0.0.0", PORT)
    await site.start()
    print("signalling on 0.0.0.0:%d advertise=%s source=%s fps=%d shm=%s"
          % (PORT, ADVERTISE, pick_source(), FPS, SHM), flush=True)
    await asyncio.Event().wait()


if __name__ == "__main__":
    asyncio.run(main())
