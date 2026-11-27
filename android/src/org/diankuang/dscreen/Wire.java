package org.diankuang.dscreen;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * DScreen protocol v1 wire format.
 *
 * <p>Pure Java on purpose: this class (together with {@link Reassembler},
 * {@link ControlClient} and {@link VideoReceiver}) has no Android dependencies and is
 * therefore also exercised by the JVM self-test in {@code selftest/}.
 *
 * <p>Everything is big endian, exactly as documented in PROTOCOL.md.
 */
public final class Wire {
    private Wire() {
    }

    public static final int TCP_PORT = 4711;
    public static final int UDP_PORT = 4712;
    public static final int PROTOCOL_VERSION = 1;

    /** Maximum video payload per datagram (PROTOCOL.md 2.2). */
    public static final int MAX_FRAGMENT = 1200;
    /** Defensive upper bound: a 16-bit frame id split into 1200-byte fragments. */
    public static final int MAX_PACKETS_PER_FRAME = 1024;

    /* Control message types (PROTOCOL.md 1). */
    public static final int MSG_HELLO = 0x01;
    public static final int MSG_STREAM_INFO = 0x02;
    public static final int MSG_KEY_REQUEST = 0x03;
    public static final int MSG_NACK = 0x04;
    public static final int MSG_KEY = 0x10;
    public static final int MSG_MOUSE_MOVE = 0x11;
    public static final int MSG_MOUSE_BTN = 0x12;
    public static final int MSG_MOUSE_WHEEL = 0x13;
    public static final int MSG_TEXT = 0x14;

    public static final int MAX_CONTROL_PAYLOAD = 0xFFFF;

    /* vid_hdr is 14 bytes packed; some C compilers send sizeof(struct) == 16. Accept both. */
    public static final int VID_HDR_PACKED = 14;
    public static final int VID_HDR_PADDED = 16;
    public static final int VID_MAGIC = 0x44535631; // 'D','S','V','1'

    public static final int VID_FLAG_KEYFRAME = 0x01;
    public static final int VID_FLAG_LAST = 0x02;
    public static final int VID_FLAG_CONFIG = 0x04;

    public static final int BTN_LEFT = 1;
    public static final int BTN_RIGHT = 2;
    public static final int BTN_MIDDLE = 3;

    private static final byte[] PROBE_BYTES = {'D', 'S', 'V', '1'};

    /* ------------------------------------------------------------------ */
    /* Byte order helpers                                                  */
    /* ------------------------------------------------------------------ */

    public static int u16(byte[] b, int off) {
        return ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff);
    }

    public static int s16(byte[] b, int off) {
        return (short) u16(b, off);
    }

    public static void putU16(byte[] b, int off, int value) {
        b[off] = (byte) ((value >>> 8) & 0xff);
        b[off + 1] = (byte) (value & 0xff);
    }

    public static int u8(byte[] b, int off) {
        return b[off] & 0xff;
    }

    /* ------------------------------------------------------------------ */
    /* Control channel messages                                            */
    /* ------------------------------------------------------------------ */

    /** Prefixes {@code payload} with msg_hdr { u8 type; u8 flags; u16 len; }. */
    public static byte[] control(int type, int flags, byte[] payload) {
        int len = payload == null ? 0 : payload.length;
        if (len > MAX_CONTROL_PAYLOAD) {
            throw new IllegalArgumentException("control payload too large: " + len);
        }
        byte[] out = new byte[4 + len];
        out[0] = (byte) type;
        out[1] = (byte) flags;
        putU16(out, 2, len);
        if (len > 0) {
            System.arraycopy(payload, 0, out, 4, len);
        }
        return out;
    }

    /** HELLO: version=1, u16 width, u16 height, u8 flags(=0). */
    public static byte[] hello(int width, int height) {
        byte[] p = new byte[6];
        p[0] = (byte) PROTOCOL_VERSION;
        putU16(p, 1, clampU16(width));
        putU16(p, 3, clampU16(height));
        p[5] = 0;
        return control(MSG_HELLO, 0, p);
    }

    /** KEY: u8 down, u16 evdev code. */
    public static byte[] key(boolean down, int evdevCode) {
        byte[] p = new byte[3];
        p[0] = (byte) (down ? 1 : 0);
        putU16(p, 1, evdevCode & 0xffff);
        return control(MSG_KEY, 0, p);
    }

    /** MOUSE_MOVE: u16 x, u16 y (0..65535 normalised to the surface). */
    public static byte[] mouseMove(int x, int y) {
        byte[] p = new byte[4];
        putU16(p, 0, clampU16(x));
        putU16(p, 2, clampU16(y));
        return control(MSG_MOUSE_MOVE, 0, p);
    }

    /** MOUSE_BTN: u8 button(1=left,2=right,3=middle), u8 down. */
    public static byte[] mouseButton(int button, boolean down) {
        byte[] p = new byte[2];
        p[0] = (byte) button;
        p[1] = (byte) (down ? 1 : 0);
        return control(MSG_MOUSE_BTN, 0, p);
    }

    /** MOUSE_WHEEL: s16 dy, 120 = one notch (positive = scroll up). */
    public static byte[] mouseWheel(int dy) {
        byte[] p = new byte[2];
        putU16(p, 0, dy & 0xffff);
        return control(MSG_MOUSE_WHEEL, 0, p);
    }

    /** TEXT: raw UTF-8. */
    public static byte[] text(String value) {
        byte[] p = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
        return control(MSG_TEXT, 0, p);
    }

    /** UDP probe payload: ASCII "DSV1". */
    public static byte[] keyRequest() {
        return control(MSG_KEY_REQUEST, 0, new byte[0]);
    }

    public static byte[] nack(int frameId) {
        byte[] payload = new byte[2];
        payload[0] = (byte) ((frameId >> 8) & 0xff);
        payload[1] = (byte) (frameId & 0xff);
        return control(MSG_NACK, 0, payload);
    }

    public static byte[] probe() {
        return PROBE_BYTES.clone();
    }

    /* ------------------------------------------------------------------ */
    /* STREAM_INFO                                                         */
    /* ------------------------------------------------------------------ */

    /**
     * STREAM_INFO payload: u16 width, u16 height, u8 fps, u8 codec (0=H.264, 1=HEVC),
     * u16 sps_len, u16 pps_len, sps[], pps[].  For HEVC the sps field holds
     * VPS+SPS+PPS concatenated (csd-0) and pps_len is 1 (unused).
     */
    public static final class StreamInfo {
        public final int width;
        public final int height;
        public final int fps;
        /** 0 = H.264, 1 = HEVC. */
        public final int codec;
        /** Raw Annex-B SPS, including the start code. */
        public final byte[] sps;
        /** Raw Annex-B PPS, including the start code. */
        public final byte[] pps;

        public StreamInfo(int width, int height, int fps, int codec, byte[] sps, byte[] pps) {
            this.codec = codec;
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.sps = sps;
            this.pps = pps;
        }

        @Override
        public String toString() {
            return width + "x" + height + "@" + fps
                    + " sps=" + (sps == null ? 0 : sps.length)
                    + " pps=" + (pps == null ? 0 : pps.length);
        }
    }

    /** Parses and validates a STREAM_INFO payload; returns null when malformed. */
    public static StreamInfo parseStreamInfo(byte[] payload, int offset, int length) {
        if (payload == null || offset < 0 || length < 10 || offset + length > payload.length) {
            return null;
        }
        int width = u16(payload, offset);
        int height = u16(payload, offset + 2);
        int fps = u8(payload, offset + 4);
        int codec = u8(payload, offset + 5);
        int spsLen = u16(payload, offset + 6);
        int ppsLen = u16(payload, offset + 8);
        if (width <= 0 || height <= 0 || width > 16384 || height > 16384) {
            return null;
        }
        if (spsLen <= 0 || ppsLen < 0 || 10L + spsLen + ppsLen > length) {
            return null;
        }
        if (codec != 0 && codec != 1) {
            codec = 0;
        }
        byte[] sps = Arrays.copyOfRange(payload, offset + 10, offset + 10 + spsLen);
        byte[] pps = ppsLen > 0
                ? Arrays.copyOfRange(payload, offset + 10 + spsLen, offset + 10 + spsLen + ppsLen)
                : new byte[0];
        if (fps < 1 || fps > 240) {
            fps = 30; // tolerate a broken fps field; only used for presentation timestamps
        }
        // The spec requires start codes. Be forgiving if a host omitted them.
        return new StreamInfo(width, height, fps, codec, ensureStartCode(sps), ensureStartCode(pps));
    }

    /** Builds a STREAM_INFO payload (used by the self-test and useful for host debugging). */
    public static byte[] encodeStreamInfo(int width, int height, int fps, byte[] sps, byte[] pps) {
        byte[] s = sps == null ? new byte[0] : sps;
        byte[] p = pps == null ? new byte[0] : pps;
        byte[] out = new byte[10 + s.length + p.length];
        putU16(out, 0, width);
        putU16(out, 2, height);
        out[4] = (byte) fps;
        out[5] = 0;
        putU16(out, 6, s.length);
        putU16(out, 8, p.length);
        System.arraycopy(s, 0, out, 10, s.length);
        System.arraycopy(p, 0, out, 10 + s.length, p.length);
        return out;
    }

    /* ------------------------------------------------------------------ */
    /* Video channel packets                                               */
    /* ------------------------------------------------------------------ */

    /** Parsed vid_hdr plus offsets. */
    public static final class VideoHeader {
        public final int frameId;
        public final int seq;
        public final int total;
        public final int flags;
        public final int headerSize;
        public final int payloadOffset;
        public final int payloadLength;

        VideoHeader(int frameId, int seq, int total, int flags,
                    int headerSize, int payloadOffset, int payloadLength) {
            this.frameId = frameId;
            this.seq = seq;
            this.total = total;
            this.flags = flags;
            this.headerSize = headerSize;
            this.payloadOffset = payloadOffset;
            this.payloadLength = payloadLength;
        }

        public boolean isKeyFrame() {
            return (flags & VID_FLAG_KEYFRAME) != 0;
        }

        public boolean isLast() {
            return (flags & VID_FLAG_LAST) != 0;
        }

        public boolean isConfig() {
            return (flags & VID_FLAG_CONFIG) != 0;
        }

        @Override
        public String toString() {
            return "frame=" + frameId + " seq=" + seq + "/" + total
                    + " flags=0x" + Integer.toHexString(flags)
                    + " len=" + payloadLength + " hdr=" + headerSize;
        }
    }

    /**
     * Parses one UDP datagram as a video packet.
     *
     * <p>Accepts both a packed 14-byte header and a 16-byte (C struct padding) header.
     * The datagram must contain exactly header + payload; anything else is rejected.
     *
     * @return header, or {@code null} if the packet is malformed / not a DScreen packet
     */
    public static VideoHeader parseVideoPacket(byte[] datagram, int length) {
        if (datagram == null || length < VID_HDR_PACKED) {
            return null;
        }
        int magic = ((datagram[0] & 0xff) << 24) | ((datagram[1] & 0xff) << 16)
                | ((datagram[2] & 0xff) << 8) | (datagram[3] & 0xff);
        if (magic != VID_MAGIC) {
            return null;
        }
        int frameId = u16(datagram, 4);
        int seq = u16(datagram, 6);
        int total = u16(datagram, 8);
        int flags = u8(datagram, 10);
        // datagram[11] reserved
        int payloadLength = u16(datagram, 12);
        if (total < 1 || total > MAX_PACKETS_PER_FRAME || seq >= total) {
            return null;
        }
        if (payloadLength > MAX_FRAGMENT) {
            return null;
        }
        final int headerSize;
        if (length == VID_HDR_PACKED + payloadLength) {
            headerSize = VID_HDR_PACKED;
        } else if (length == VID_HDR_PADDED + payloadLength) {
            headerSize = VID_HDR_PADDED;
        } else {
            return null;
        }
        return new VideoHeader(frameId, seq, total, flags, headerSize, headerSize, payloadLength);
    }

    /* ------------------------------------------------------------------ */
    /* Annex-B helpers                                                     */
    /* ------------------------------------------------------------------ */

    public static boolean hasStartCode(byte[] nal) {
        return startCodeLengthAt(nal, 0) > 0;
    }

    /** Ensures the buffer starts with a 4-byte Annex-B start code. */
    public static byte[] ensureStartCode(byte[] nal) {
        if (nal == null || nal.length == 0) {
            return new byte[] {0, 0, 0, 1};
        }
        int sc = startCodeLengthAt(nal, 0);
        if (sc == 4) {
            return nal;
        }
        if (sc == 3) {
            byte[] out = new byte[nal.length + 1];
            out[0] = 0;
            out[1] = 0;
            out[2] = 0;
            out[3] = 1;
            System.arraycopy(nal, 3, out, 4, nal.length - 3);
            return out;
        }
        byte[] out = new byte[nal.length + 4];
        out[0] = 0;
        out[1] = 0;
        out[2] = 0;
        out[3] = 1;
        System.arraycopy(nal, 0, out, 4, nal.length);
        return out;
    }

    /**
     * Extracts the first SPS and PPS NAL unit (both with start code) from a
     * concatenated Annex-B buffer. Either element may be null.
     */
    public static byte[][] extractConfigNalUnits(byte[] annexB) {
        byte[] sps = null;
        byte[] pps = null;
        if (annexB != null) {
            int sc = findStartCode(annexB, 0);
            while (sc >= 0) {
                int scLen = startCodeLengthAt(annexB, sc);
                int nalHeader = sc + scLen;
                int next = findStartCode(annexB, sc + Math.max(scLen, 1));
                int end = next < 0 ? annexB.length : next;
                if (nalHeader < end) {
                    int type = annexB[nalHeader] & 0x1f;
                    if (type == 7 && sps == null) {
                        sps = Arrays.copyOfRange(annexB, sc, end);
                    } else if (type == 8 && pps == null) {
                        pps = Arrays.copyOfRange(annexB, sc, end);
                    }
                }
                sc = next;
            }
        }
        return new byte[][] {sps, pps};
    }

    private static int findStartCode(byte[] b, int from) {
        for (int i = Math.max(0, from); i + 2 < b.length; i++) {
            if (i + 3 < b.length && b[i] == 0 && b[i + 1] == 0
                    && b[i + 2] == 0 && b[i + 3] == 1) {
                return i; // prefer the 4-byte form, else the 3-byte form starts at i+1
            }
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1) {
                return i;
            }
        }
        return -1;
    }

    private static int startCodeLengthAt(byte[] b, int at) {
        if (b == null || at < 0 || at + 2 >= b.length) {
            return 0;
        }
        if (b[at] == 0 && b[at + 1] == 0 && b[at + 2] == 1) {
            return 3;
        }
        if (at + 3 < b.length && b[at] == 0 && b[at + 1] == 0
                && b[at + 2] == 0 && b[at + 3] == 1) {
            return 4;
        }
        return 0;
    }

    private static int clampU16(int v) {
        return v < 0 ? 0 : (v > 0xffff ? 0xffff : v);
    }
}
