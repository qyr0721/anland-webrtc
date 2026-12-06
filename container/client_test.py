"""In-container client: offer to the local sender, receive video, count frames.

Isolates "sender/track broken" from "browser/codec broken": if this gets frames
but Edge does not, the problem is on the browser side of the negotiation.
"""
import asyncio
import json
import os
import sys
import time

import aiohttp
from aiortc import RTCPeerConnection, RTCSessionDescription

URL = os.environ.get("URL", "http://127.0.0.1:8190")
TOKEN = os.environ.get("RTC_TOKEN", "48d3aaac8bc88ec0")
SECONDS = float(os.environ.get("SECONDS", "8"))


async def main():
    pc = RTCPeerConnection()
    frames = {"n": 0, "first": None, "last": None, "bytes": 0, "size": None}

    @pc.on("track")
    def on_track(track):
        print("track", track.kind, flush=True)

        @track.on("ended")
        async def ended():
            print("track ended", flush=True)

        async def reader():
            while True:
                try:
                    frame = await track.recv()
                except Exception as exc:  # noqa: BLE001
                    print("recv error", repr(exc), flush=True)
                    return
                frames["n"] += 1
                frames["last"] = frame
                frames["size"] = (frame.width, frame.height)
                if frames["first"] is None:
                    frames["first"] = frame

        asyncio.ensure_future(reader())

    pc.addTransceiver("video", direction="recvonly")
    dc = pc.createDataChannel("anland-input")

    @dc.on("open")
    def on_open():
        print("datachannel open", flush=True)

    await pc.setLocalDescription(await pc.createOffer())
    while pc.iceGatheringState != "complete":
        await asyncio.sleep(0.05)

    async with aiohttp.ClientSession() as sess:
        async with sess.post(f"{URL}/offer?token={TOKEN}", json={
            "sdp": pc.localDescription.sdp, "type": pc.localDescription.type}) as r:
            if r.status != 200:
                print("offer failed", r.status, await r.text(), flush=True)
                return
            ans = await r.json()
    await pc.setRemoteDescription(RTCSessionDescription(sdp=ans["sdp"], type=ans["type"]))
    print("remote answer set, state", pc.connectionState, flush=True)

    t0 = time.time()
    while time.time() - t0 < SECONDS:
        await asyncio.sleep(1)
        stats = await pc.getStats()
        dec = 0
        for rep in stats.values():
            if rep.type == "inbound-rtp" and getattr(rep, "kind", "") == "video":
                dec = getattr(rep, "framesDecoded", 0)
        print(f"t={int(time.time()-t0)} state={pc.connectionState} "
              f"recv={frames['n']} decoded={dec} size={frames['size']}", flush=True)

    if frames["last"] is not None:
        f = frames["last"]
        print("saving frame", f.width, f.height, f.format.name, flush=True)
        f.to_image().save("/tmp/client_frame.png")
        print("saved /tmp/client_frame.png", flush=True)
    await pc.close()


asyncio.run(main())
