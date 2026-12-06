"""Frame source: read the anland sink's shared-memory ring and hand it to aiortc.

The C sink (container/anland_sink.c) is an anland consumer: it owns the dma-bufs
the compositor renders into, converts RGBA8888 -> I420, and publishes the newest
frame into a small seqlock-style ring in /dev/shm/anland_frames. This module is
the read side, exposed as an aiortc VideoStreamTrack.

Why not EGL: inside a container the compositor is llvmpipe, so there is no GPU
to keep the pixels on anyway. Because the consumer allocates the buffers itself
it can mmap them, which is both simpler and faster than an EGLImage round trip
(the Android app needs EGL only because SurfaceFlinger owns the buffers there).
"""
import asyncio
import mmap
import os
import struct
import traceback

import av
import numpy as np
from aiortc import VideoStreamTrack
from aiortc.mediastreams import VIDEO_CLOCK_RATE, VIDEO_TIME_BASE

SHM_MAGIC = 0x414E4C44  # 'ANLD'
# magic,version,w,h,slot_bytes,nslots,stop,pid,seq,ts,data_off,flags
SHM_HEADER_FMT = "<IIIIIIIIQQII"
SHM_HEADER_LEN = struct.calcsize(SHM_HEADER_FMT)  # 56
SHM_SLOT_META_FMT = "<QQII"  # seq,ts_ns,bytes,ready
SHM_SLOT_META_LEN = struct.calcsize(SHM_SLOT_META_FMT)  # 24
SHM_ALIGN = 64


class AnlandFrameSource(VideoStreamTrack):
    """Latest-frame-wins video track fed by the anland sink's shm ring."""

    kind = "video"

    def __init__(self, path="/dev/shm/anland_frames", fps=30):
        super().__init__()
        self._framerate = fps
        self._fd = os.open(path, os.O_RDONLY)
        self._size = os.fstat(self._fd).st_size
        self._buf = mmap.mmap(self._fd, self._size, mmap.MAP_SHARED, mmap.PROT_READ)

        magic, version, w, h, slot_bytes, nslots, _stop, pid, seq, ts, data_off, _flags = struct.unpack_from(SHM_HEADER_FMT, self._buf, 0)
        if magic != SHM_MAGIC:
            raise RuntimeError(f"{path}: bad magic 0x{magic:08x} (sink not running?)")
        self.width, self.height = w, h
        self._slot_bytes = slot_bytes
        self._nslots = nslots
        self._data_off = data_off
        need = data_off + nslots * slot_bytes
        if self._size < need:
            raise RuntimeError(f"{path}: {self._size} bytes, header wants {need}")
        self._last_seq = 0
        self._last_arr = None
        self._frames = 0
        self._blank = np.zeros((h * 3 // 2, w), dtype=np.uint8)
        print(f"frame source: {path} {w}x{h} {nslots} slots writer={pid} version={version}",
              flush=True)

    def _read_latest(self):
        seq = struct.unpack_from("<Q", self._buf, 32)[0]
        if seq == 0 or seq == self._last_seq:
            return None
        idx = seq % self._nslots
        meta_off = SHM_HEADER_LEN + idx * SHM_SLOT_META_LEN
        slot_seq = struct.unpack_from("<Q", self._buf, meta_off)[0]
        if slot_seq != seq:
            return None  # torn / overwritten while we looked
        off = self._data_off + idx * self._slot_bytes
        arr = np.frombuffer(self._buf, dtype=np.uint8, count=self._slot_bytes,
                            offset=off).reshape(self.height * 3 // 2, self.width)
        self._last_seq = seq
        return arr.copy()

    async def recv(self):
        pts, time_base = await self.next_timestamp()
        try:
            return self._build(pts, time_base)
        except Exception:
            traceback.print_exc()
            raise

    def _build(self, pts, time_base):
        arr = self._read_latest()
        if arr is not None:
            self._last_arr = arr
        src = self._last_arr if self._last_arr is not None else self._blank
        frame = av.VideoFrame.from_ndarray(src, format="yuv420p")
        frame.pts = pts
        frame.time_base = time_base
        self._frames += 1
        if self._frames % 30 == 1:
            print(f"track frames={self._frames} seq={self._last_seq}", flush=True)
        return frame

    @property
    def stats(self):
        return {"frames": self._frames, "seq": self._last_seq, "width": self.width,
                "height": self.height}


def probe(path="/dev/shm/anland_frames"):
    """Quick check used by the signalling /api/info endpoint."""
    try:
        fd = os.open(path, os.O_RDONLY)
    except OSError as exc:
        return {"ok": False, "error": str(exc)}
    try:
        buf = mmap.mmap(fd, os.fstat(fd).st_size, mmap.MAP_SHARED, mmap.PROT_READ)
        magic, version, w, h, slot_bytes, nslots, stop, pid, seq, ts, data_off, _flags = struct.unpack_from(SHM_HEADER_FMT, buf, 0)
        return {"ok": magic == SHM_MAGIC, "width": w, "height": h, "seq": seq,
                "writer_pid": pid, "version": version, "slots": nslots}
    finally:
        os.close(fd)
