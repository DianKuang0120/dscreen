# DScreen wire protocol v1

Board side (host, C) ⇄ tablet side (Android app).

* **TCP 4711** — control channel (handshake, keyframe requests, input events)
* **UDP 4712** — video channel (fragmented H.264 Annex-B access units)

All multi-byte integers are **big endian** on the wire (`htons`/`htonl`).

## 1. Control channel (TCP 4711)

Every message is a 4-byte header followed by `len` payload bytes:

```
struct msg_hdr { u8 type; u8 flags; u16 len; }
```

| type | name          | direction | payload |
|------|---------------|-----------|---------|
| 0x01 | HELLO         | C → S     | u8 version(=1), u16 width, u16 height, u8 flags |
| 0x02 | STREAM_INFO   | S → C     | u16 width, u16 height, u8 fps, u8 reserved, u16 sps_len, u16 pps_len, sps[], pps[] |
| 0x03 | KEY_REQUEST   | C → S     | — (client asks for a fresh IDR after a lost frame) |
| 0x04 | NACK          | C → S     | u16 frame_id (server resends that frame from a 24-frame history) |
| 0x10 | KEY           | C → S     | u8 down(1/0), u16 evdev_code |
| 0x11 | MOUSE_MOVE    | C → S     | u16 x, u16 y  (0..65535 normalised to surface) |
| 0x12 | MOUSE_BTN     | C → S     | u8 button(1=left,2=right,3=middle), u8 down |
| 0x13 | MOUSE_WHEEL   | C → S     | s16 dy (120 = one notch) |
| 0x14 | TEXT          | C → S     | UTF-8, soft-keyboard fallback |

Loss recovery: the server keeps the last 24 encoded frames; a client that misses a
fragment sends `NACK(frame_id)` and the server replays that frame. If the frame is
gone from history the client sends `KEY_REQUEST` and the server forces an IDR.

SPS/PPS are sent as raw Annex-B NAL units **including** the 4-byte start code.

## 2. Video channel (UDP 4712)

### 2.1 Client probe

The client binds a UDP socket and sends a 4-byte probe `"DSV1"` to the server's
port 4712. The server locks onto the probe's source address and streams there.
The probe may be resent every 500 ms until the first video packet arrives.

### 2.2 Video packet

```
struct vid_hdr {
  u32 magic;      // 'D','S','V','1'
  u16 frame_id;   // increments once per encoded frame
  u16 seq;        // 0..total-1
  u16 total;      // number of packets in this frame
  u8  flags;      // bit0 = keyframe, bit1 = last packet, bit2 = config (SPS/PPS)
  u8  reserved;   // 0
  u16 len;        // payload length
};
```

* Payload ≤ 1200 bytes (safe MTU under WireGuard/Tailscale too).
* The payload is a slice of the frame's Annex-B byte stream; the client
  concatenates `seq = 0..total-1` and feeds the result to MediaCodec.
* A frame is only decoded once `last` is set and all packets arrived.
  Missing packets ⇒ drop the frame; the client may then send `KEY_REQUEST`
  equivalent by asking for an IDR (v1: server sends an IDR every 60 frames,
  and also on connect).
* Frames are always sent in decode order; the server never blocks on the
  client (fire-and-forget UDP).

## 3. Startup sequence

```
client                              server
  |-- TCP connect 4711 ------------->|
  |-- HELLO(1,w,h) ----------------->|
  |<---------------- STREAM_INFO ----|  (SPS/PPS from the first encoded frame)
  |-- UDP probe "DSV1" to 4712 ----->|
  |<---------------- video packets --|
  |-- KEY / MOUSE_* / TEXT --------->|  (whenever the user interacts)
```

## 4. Codec constraints

* H.264 Main profile, `yuv420p` (NV12 source), CBR, keyframe every 30–60 frames.
* No B-frames, no SEI, no in-band SPS/PPS (venus cannot repeat headers), so the
  client must configure MediaCodec with csd-0 = SPS, csd-1 = PPS from `STREAM_INFO`.
