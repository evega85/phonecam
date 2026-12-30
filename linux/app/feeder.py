#!/usr/bin/python3
"""Feeds the virtual webcam, and never lets go of it: browsers, Teams and Zoom give a camera up for good when its picture stops.
Usage: feeder.py DEVICE [rtsp://...]    Without an address it reads addresses from stdin, one a line, and ends when stdin closes.
While the phone is away it repeats the last picture for 3 seconds, then shows a dark one. Prints "live" and "waiting"."""
import fcntl
import os
import select
import signal
import struct
import subprocess
import sys
import time

import core

W, H, FPS = 1920, 1080, 30
SIZE = W * H * 3 // 2
DARK = b"\x10" * (W * H) + b"\x80" * (W * H // 2)


def open_webcam(device):
    fd = os.open(device, os.O_WRONLY)
    fmt = bytearray(208)  # struct v4l2_format, for output
    struct.pack_into("=I4x8I", fmt, 0, 2, W, H, int.from_bytes(b"YU12", "little"), 1, W, SIZE, 1, 0)
    fcntl.ioctl(fd, 0xC0D05605, fmt)  # VIDIOC_S_FMT
    if struct.unpack_from("=3I", fmt, 8)[:2] != (W, H):
        raise OSError("the virtual camera is used with another picture size")
    parm = bytearray(204)  # struct v4l2_streamparm
    struct.pack_into("=5I", parm, 0, 2, 0, 0, 1, FPS)
    try:
        fcntl.ioctl(fd, 0xC0CC5616, parm)  # VIDIOC_S_PARM
    except OSError:
        pass  # only tells apps the rate
    return fd


def main():
    out = open_webcam(sys.argv[1])
    address = sys.argv[2] if len(sys.argv) > 2 else None
    listen = address is None
    typed = b""
    source = None
    frame, view, filled = bytearray(SIZE), None, 0
    view = memoryview(frame)
    last = DARK
    seen = -99.0       # when the last real picture came
    retry = repeat = 0.0
    live = None
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    signal.signal(signal.SIGINT, lambda *_: sys.exit(0))

    def stop():
        if source:
            source.kill()
            source.wait()
            source.stdout.close()

    try:
        while True:
            now = time.monotonic()
            if address and not source and now >= retry:
                source = subprocess.Popen(core.decode_command(address, W, H, FPS), stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
                os.set_blocking(source.stdout.fileno(), False)
                try:
                    fcntl.fcntl(source.stdout, fcntl.F_SETPIPE_SZ, 1 << 20)
                except OSError:
                    pass
                filled = 0
            inputs = ([source.stdout] if source else []) + ([sys.stdin] if listen else [])
            ready = select.select(inputs, [], [], 0.05)[0]
            if listen and sys.stdin in ready:
                new = os.read(sys.stdin.fileno(), 4096)
                if not new:
                    return
                typed += new
                *lines, typed = typed.split(b"\n")
                if lines and lines[-1].decode() != address:
                    address = lines[-1].decode()
                    stop()
                    source, retry = None, 0.0
                    continue
            if source and source.stdout in ready:
                n = source.stdout.readinto(view[filled:])
                if n == 0:  # ended: the phone is away or changed its picture size
                    stop()
                    source, retry = None, time.monotonic() + 1
                elif n:
                    filled += n
                    if filled == SIZE:
                        os.write(out, frame)
                        last, filled, seen = bytes(frame), 0, time.monotonic()
            now = time.monotonic()
            if now - seen > 0.5 and now >= repeat:
                os.write(out, last if now - seen < 3 else DARK)
                repeat = now + 0.1
            if (now - seen < 1.5) != live:
                live = now - seen < 1.5
                print("live" if live else "waiting", flush=True)
    finally:
        stop()


if __name__ == "__main__":
    try:
        main()
    except BrokenPipeError:
        pass
    except OSError as e:
        print(e, file=sys.stderr)
        sys.exit(1)
