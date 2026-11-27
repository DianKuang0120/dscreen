#!/usr/bin/env python3
"""Minimal dscreen test client: handshake, receive video, type some keys.
Saves the received Annex-B stream (from the first keyframe) to /tmp/client.h264.
Usage: test_client.py [host] [seconds] [keys...]
"""
import select, socket, struct, sys, time

HOST = sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1"
SECONDS = float(sys.argv[2]) if len(sys.argv) > 2 else 6.0
KEYSTRING = sys.argv[3] if len(sys.argv) > 3 else "echo hi"
TCP_PORT, UDP_PORT = 4711, 4712

# minimal evdev map for typing ASCII (us layout, unshifted)
EVDEV = {
    'a': 30, 'b': 48, 'c': 46, 'd': 32, 'e': 18, 'f': 33, 'g': 34, 'h': 35,
    'i': 23, 'j': 36, 'k': 37, 'l': 38, 'm': 50, 'n': 49, 'o': 24, 'p': 25,
    'q': 16, 'r': 19, 's': 31, 't': 20, 'u': 22, 'v': 47, 'w': 17, 'x': 45,
    'y': 21, 'z': 44, ' ': 57, '.': 52, '-': 12, '/': 53, '\n': 28, '\t': 15,
    '\'': 40, ',': 51, ';': 39, '=': 13, '[': 26, ']': 27, '\\': 43, '`': 41,
    '0': 11, '1': 2, '2': 3, '3': 4, '4': 5, '5': 6, '6': 7, '7': 8, '8': 9,
    '9': 10,
}

def msg(t, payload=b""):
    return struct.pack(">BBH", t, 0, len(payload)) + payload

tcp = socket.create_connection((HOST, TCP_PORT), timeout=5)
tcp.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
tcp.sendall(msg(0x01, struct.pack(">BHHB", 1, 1920, 1200, 0)))

udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
udp.bind(("0.0.0.0", 0))
udp.setblocking(False)

tcp.setblocking(False)
rbuf = b""
frames = {}
done = []          # completed access units (in order)
last_id = -1
sps = pps = None
typed = False
probe_at = 0.0
t0 = time.time()
stat_bytes = 0

def drain_tcp():
    global rbuf, sps, pps, typed
    while True:
        try:
            d = tcp.recv(65536)
        except BlockingIOError:
            return
        if not d:
            return
        rbuf += d
        off = 0
        while len(rbuf) - off >= 4:
            t, fl, ln = struct.unpack_from(">BBH", rbuf, off)
            if len(rbuf) - off - 4 < ln:
                break
            pl = rbuf[off+4:off+4+ln]
            if t == 0x02:
                sw, sh = struct.unpack_from(">HH", pl, 0)
                fps = pl[4]
                sl, pln = struct.unpack_from(">HH", pl, 6)
                sps, pps = pl[10:10+sl], pl[10+sl:10+sl+pln]
                print(f"STREAM_INFO {sw}x{sh}@{fps} sps={sl}B pps={pln}B")
            off += 4 + ln
        rbuf = rbuf[off:]

def type_keys(s):
    global typed
    typed = True
    seq = []
    for ch in s:
        k = EVDEV.get(ch)
        if k is None:
            continue
        seq.append(msg(0x10, bytes([1]) + struct.pack(">H", k)))
        seq.append(msg(0x10, bytes([0]) + struct.pack(">H", k)))
    print(f"typing {s!r}")
    try:
        tcp.sendall(b"".join(seq))
    except BlockingIOError:
        pass

while time.time() - t0 < SECONDS:
    now = time.time()
    if not done and now >= probe_at:
        udp.sendto(b"DSV1", (HOST, UDP_PORT))
        probe_at = now + 0.3
    r, _, _ = select.select([tcp, udp], [], [], 0.004)
    if tcp in r:
        drain_tcp()
    if udp in r:
        while True:
            try:
                pkt = udp.recv(4096)
            except BlockingIOError:
                break
            if len(pkt) < 12:
                continue
            magic, fid, seq, total, flags, _, ln = struct.unpack_from(">IHHHBBH", pkt, 0)
            if magic != 0x44535631 or len(pkt) < 12 + ln:
                continue
            ent = frames.setdefault(fid, {"p": {}})
            ent["p"][seq] = pkt[12:12+ln]
            ent["total"] = total
            ent["flags"] = flags
            if len(ent["p"]) == total:
                au = b"".join(ent["p"][i] for i in range(total))
                del frames[fid]
                last_id = fid
                done.append(au)
                stat_bytes += len(au)
                if len(done) == 1:
                    print(f"first frame after {(time.time()-t0)*1000:.0f} ms, {len(au)}B")
    if not typed and done and time.time() - t0 > min(2.0, SECONDS / 3):
        type_keys(KEYSTRING)
    # forget very old partial frames
    for fid in [f for f in frames if fid < last_id - 60]:
        del frames[fid]

dt = time.time() - t0
n = len(done)
print(f"frames={n} in {dt:.1f}s -> {n/dt:.1f} fps, "
      f"{stat_bytes*8/dt/1e6:.2f} Mbit/s")
with open("/tmp/client.h264", "wb") as f:
    started = False
    for au in done:
        if not started and any(au[i:i+3] == b"\x00\x00\x01" and (au[i+3] & 0x1f) == 5 for i in range(min(len(au)-3, 256))):
            started = True
        if started:
            f.write(au)
print("wrote /tmp/client.h264", "(from first IDR)" if started else "(NO IDR SEEN)")
