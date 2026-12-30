#!/usr/bin/env python3
"""Reads the stream's packets while the camera is switched and turned; reports how the stream's clock behaves.
Usage: continuity.py HOST VIDEO_PORT CONTROL_PORT CODE"""
import socket, struct, sys, threading, time, urllib.request
host, vp, cp, code = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), sys.argv[4]
s = socket.create_connection((host, vp), 5); f = s.makefile('rb')
u = f'rtsp://{host}:{vp}/{code}'
def ask(m, extra=''):
    s.sendall(f'{m} {u} RTSP/1.0\r\nCSeq: 1\r\n{extra}\r\n'.encode())
    n = 0
    assert b'200' in f.readline()
    while (l := f.readline().strip()):
        if l.lower().startswith(b'content-length'): n = int(l.split(b':')[1])
    f.read(n)
ask('DESCRIBE'); ask('SETUP', 'Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n'); ask('PLAY')
frames = []  # arrival, rtp time, first nal types
def read():
    last = None; types = []
    try:
        while True:
            h = f.read(4); p = f.read(struct.unpack('>H', h[2:])[0]); ts = struct.unpack('>I', p[4:8])[0]
            t = p[12] & 31; t = p[13] & 31 if t == 28 else t
            if ts != last: types = []; frames.append((time.monotonic(), ts, types)); last = ts
            if t not in types: types.append(t)
    except (ValueError, struct.error, OSError, IndexError): pass
threading.Thread(target=read, daemon=True).start()
def put(k, v): urllib.request.urlopen(urllib.request.Request(f'http://{host}:{cp}/{code}/set?key={k}&value={v}', method='POST'), timeout=5).read()
time.sleep(2); bad = 0
for k, v in [('switch', 1), ('switch', 1), ('turn', 90), ('turn', 0), ('turn', -1)]:
    t0 = time.monotonic(); n0 = len(frames); put(k, v); time.sleep(3)
    w = frames[max(0, n0 - 5):]
    steps = [((b[0] - a[0]) * 1000, ((b[1] - a[1] + 2**31) % 2**32 - 2**31) / 90, b[2]) for a, b in zip(w, w[1:])]
    gap = max(steps, key=lambda x: x[0], default=(9999, 0, [])); back = [round(x[1], 1) for x in steps if x[1] <= 0]
    drift = ((w[-1][0] - w[0][0]) * 1000 - sum(x[1] for x in steps))
    ok = len(w) > 40 and gap[0] < 1500 and not back and abs(drift) < 250 and 7 in gap[2]
    bad += not ok
    print(f"{'ok  ' if ok else 'FAIL'} {k}={v}: pause {gap[0]:.0f} ms, clock step there {gap[1]:.0f} ms, starts with {gap[2]}, clock back {back}, drift {drift:.0f} ms, {len(w)} pictures")
# a new size must end the connection (players freeze on it), and a new one must work
put('tall', 1); time.sleep(2.5); n = len(frames); time.sleep(.7)
ok = len(frames) == n; bad += not ok
print('ok  ' if ok else 'FAIL', 'a new size disconnects the viewer')
put('tall', 0); time.sleep(2)
sys.exit(bad > 0)
