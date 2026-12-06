#!/opt/rtc/bin/python
"""Minimal WebRTC sender for anland/Droidspaces, running INSIDE the container.

The point: Android's NetworkMonitor filters out LOCAL_NETWORK (hotspot)
interfaces, so a WebRTC sender in the Android app can never advertise the
hotspot address. Inside the container we have a plain Linux network stack:
aiortc binds to 0.0.0.0 and advertises whatever the STUN/signalling says.

Signalling is the same shape as the app's existing viewer: GET / for the page,
POST /offer with an SDP offer, JSON answer back. DataChannel is reserved for
input relay later.
"""
import asyncio
import json
import os
import sys
from aiohttp import web

from aiortc import RTCPeerConnection, RTCSessionDescription, RTCConfiguration
from aiortc.contrib.media import MediaRelay
from aiortc.mediastreams import MediaStreamError

TOKEN = "48d3aaac8bc88ec0"
PORT = int(os.environ.get("RTC_PORT", "8190"))
# The address browsers should connect to: the phone's hotspot IP, reachable
# through Droidspaces --port forwarding. If unset, aiortc advertises the
# container IP (only useful from inside / same bridge).
ADVERTISE = os.environ.get("RTC_ADVERTISE", "")

pcs = set()


async def index(request):
    html = open("/opt/rtc/viewer.html", encoding="utf-8").read()
    return web.Response(text=html, content_type="text/html")


async def info(request):
    return web.json_response({
        "app": "container-webrtc",
        "advertise": ADVERTISE,
        "connections": len(pcs),
    })


async def offer(request):
    token = request.rel_url.query.get("token", "")
    if token != TOKEN:
        return web.Response(status=403)
    body = await request.json()
    pc = RTCPeerConnection()
    pcs.add(pc)

    @pc.on("connectionstatechange")
    async def on_state():
        print("connection", pc.connectionState, flush=True)
        if pc.connectionState in ("failed", "closed"):
            await pc.close()
            pcs.discard(pc)

    # A synthetic black/video test source first: proves signalling + ICE.
    # Replace with the anland frame source once this works.
    from aiortc.contrib.media import MediaPlayer
    player = MediaPlayer(
        "/opt/rtc/testpattern.y4m", format="yuv4mpegpipe",
        options={"framerate": "30"},
        loop=True)

    @pc.on("track")
    def on_track(track):
        print("track", track.kind, flush=True)

    @pc.on("datachannel")
    def on_datachannel(channel):
        print("datachannel", channel.label, flush=True)

        @channel.on("message")
        def on_message(msg):
            print("input", msg, flush=True)

    if player.audio:
        pc.addTrack(player.audio)
    if player.video:
        pc.addTrack(player.video)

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
    print("signalling on 0.0.0.0:%d advertise=%s" % (PORT, ADVERTISE), flush=True)
    await asyncio.Event().wait()


if __name__ == "__main__":
    asyncio.run(main())
