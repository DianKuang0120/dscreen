import org.diankuang.dscreen.ControlClient;
import org.diankuang.dscreen.Reassembler;
import org.diankuang.dscreen.VideoReceiver;
import org.diankuang.dscreen.Wire;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JVM self-test for the Android-free half of the DScreen client:
 * wire encoding, STREAM_INFO parsing, video reassembly, and real loopback TCP/UDP sessions.
 *
 * <p>Run with selftest/run.sh. Not shipped in the APK.
 */
public final class ProtocolSelfTest {

    private static final byte[] SPS = {0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1e, (byte) 0x95, 0x22};
    private static final byte[] PPS = {0, 0, 0, 1, 0x68, (byte) 0xce, 0x38, (byte) 0x80};
    private static final int TIMEOUT_S = 5;

    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        testControlEncoding();
        testStreamInfo();
        testVideoHeader();
        testAnnexBHelpers();
        testReassembly();
        testReassemblyWrap();
        testControlIntegration();
        testVideoIntegration();

        System.out.println();
        System.out.println("==========================================");
        System.out.printf("SELFTEST RESULT: %d passed, %d failed%n", passed, failed);
        System.out.println("==========================================");
        if (failed != 0) {
            System.exit(1);
        }
    }

    /* ------------------------------------------------------------------ */

    private static void testControlEncoding() {
        byte[] hello = Wire.hello(1280, 800);
        check("HELLO type", hello[0] == Wire.MSG_HELLO);
        check("HELLO header len", Wire.u16(hello, 2) == 6);
        check("HELLO version", hello[4] == 1);
        check("HELLO width", Wire.u16(hello, 5) == 1280);
        check("HELLO height", Wire.u16(hello, 7) == 800);

        byte[] key = Wire.key(true, 30);
        check("KEY type", key[0] == Wire.MSG_KEY);
        check("KEY len", Wire.u16(key, 2) == 3);
        check("KEY down/evdev", key[4] == 1 && Wire.u16(key, 5) == 30);
        check("KEY up", Wire.key(false, 30)[4] == 0);

        byte[] move = Wire.mouseMove(-4, 70000);
        check("MOUSE_MOVE type", move[0] == Wire.MSG_MOUSE_MOVE);
        check("MOUSE_MOVE clamp/endian",
                Wire.u16(move, 2) == 4 && Wire.u16(move, 4) == 0 && Wire.u16(move, 6) == 65535);

        byte[] btn = Wire.mouseButton(Wire.BTN_RIGHT, true);
        check("MOUSE_BTN", btn[0] == Wire.MSG_MOUSE_BTN && Wire.u16(btn, 2) == 2
                && btn[4] == 2 && btn[5] == 1);

        byte[] wheel = Wire.mouseWheel(-120);
        check("MOUSE_WHEEL", wheel[0] == Wire.MSG_MOUSE_WHEEL && Wire.u16(wheel, 2) == 2
                && Wire.s16(wheel, 4) == -120);

        String text = "héllo ✓";
        byte[] textMsg = Wire.text(text);
        byte[] textPayload = Arrays.copyOfRange(textMsg, 4, textMsg.length);
        check("TEXT utf-8", textMsg[0] == Wire.MSG_TEXT
                && new String(textPayload, StandardCharsets.UTF_8).equals(text));

        byte[] probe = Wire.probe();
        check("probe DSV1", probe.length == 4 && probe[0] == 'D' && probe[1] == 'S'
                && probe[2] == 'V' && probe[3] == '1');
    }

    private static void testStreamInfo() throws IOException {
        byte[] payload = Wire.encodeStreamInfo(1920, 1200, 30, SPS, PPS);
        Wire.StreamInfo info = Wire.parseStreamInfo(payload, 0, payload.length);
        check("STREAM_INFO parsed", info != null);
        if (info != null) {
            check("STREAM_INFO width", info.width == 1920);
            check("STREAM_INFO height", info.height == 1200);
            check("STREAM_INFO fps", info.fps == 30);
            check("STREAM_INFO sps", Arrays.equals(info.sps, SPS));
            check("STREAM_INFO pps", Arrays.equals(info.pps, PPS));
        }
        check("STREAM_INFO truncated rejected",
                Wire.parseStreamInfo(payload, 0, payload.length - 1) == null);
        check("STREAM_INFO zero sps rejected", Wire.parseStreamInfo(
                Wire.encodeStreamInfo(640, 480, 30, new byte[0], PPS), 0,
                10 + PPS.length) == null);
        check("STREAM_INFO null rejected", Wire.parseStreamInfo(null, 0, 0) == null);

        // Tolerate a missing start code by adding one.
        byte[] rawSps = {0x67, 0x42, 0x00, 0x1e};
        Wire.StreamInfo tolerant = Wire.parseStreamInfo(
                Wire.encodeStreamInfo(640, 480, 60, rawSps, PPS), 0, 10 + rawSps.length + PPS.length);
        check("STREAM_INFO start code inserted", tolerant != null
                && Wire.hasStartCode(tolerant.sps) && tolerant.fps == 60);
    }

    private static void testVideoHeader() {
        byte[] payload = "hello".getBytes(StandardCharsets.US_ASCII);
        byte[] packed = pack(513, 1, 3, Wire.VID_FLAG_KEYFRAME, payload, false);
        Wire.VideoHeader unpacked = Wire.parseVideoPacket(packed, packed.length);
        check("vid_hdr 14-byte parsed", unpacked != null);
        if (unpacked != null) {
            check("vid_hdr frame/seq/total", unpacked.frameId == 513 && unpacked.seq == 1
                    && unpacked.total == 3);
            check("vid_hdr flags", unpacked.isKeyFrame() && !unpacked.isLast());
            check("vid_hdr payload", unpacked.payloadOffset == 14
                    && unpacked.payloadLength == payload.length);
        }

        byte[] padded = pack(65535, 0, 1, Wire.VID_FLAG_LAST, payload, true);
        Wire.VideoHeader paddedHeader = Wire.parseVideoPacket(padded, padded.length);
        check("vid_hdr 16-byte parsed", paddedHeader != null
                && paddedHeader.payloadOffset == 16
                && paddedHeader.payloadLength == payload.length
                && paddedHeader.isLast());

        byte[] badMagic = padded.clone();
        badMagic[0] = 'X';
        check("vid_hdr bad magic rejected",
                Wire.parseVideoPacket(badMagic, badMagic.length) == null);
        byte[] shortDatagram = Arrays.copyOf(packed, packed.length - 1);
        check("vid_hdr length mismatch rejected",
                Wire.parseVideoPacket(shortDatagram, shortDatagram.length) == null);
        byte[] zeroTotal = pack(1, 0, 0, 0, payload, false);
        check("vid_hdr total=0 rejected",
                Wire.parseVideoPacket(zeroTotal, zeroTotal.length) == null);
        byte[] badSeq = pack(1, 3, 3, 0, payload, false);
        check("vid_hdr seq>=total rejected",
                Wire.parseVideoPacket(badSeq, badSeq.length) == null);
        byte[] huge = pack(1, 0, 1, 0, new byte[Wire.MAX_FRAGMENT + 1], false);
        check("vid_hdr oversized payload rejected",
                Wire.parseVideoPacket(huge, huge.length) == null);
    }

    private static void testAnnexBHelpers() {
        byte[] three = {0, 0, 1, 0x67, 1, 2, 3};
        byte[] four = Wire.ensureStartCode(three);
        check("Annex-B 3->4 byte start code",
                Wire.hasStartCode(four) && four.length == three.length + 1 && four[3] == 1);

        byte[] config = concat(SPS, PPS);
        byte[][] nals = Wire.extractConfigNalUnits(config);
        check("extract SPS", nals[0] != null && Arrays.equals(nals[0], SPS));
        check("extract PPS", nals[1] != null && Arrays.equals(nals[1], PPS));
    }

    private static void testReassembly() {
        Collector collector = new Collector();
        Reassembler r = new Reassembler(collector);

        byte[][] parts = {
                "AAAA".getBytes(StandardCharsets.US_ASCII),
                "BBBB".getBytes(StandardCharsets.US_ASCII),
                "CCCC".getBytes(StandardCharsets.US_ASCII)
        };
        long t0 = System.nanoTime();
        // Out of order: last packet first, then 0 and 1.
        r.offer(parse(10, 2, 3, Wire.VID_FLAG_LAST, parts[2]), pack(10, 2, 3, Wire.VID_FLAG_LAST, parts[2], false), 14 + parts[2].length, t0);
        check("no AU before last+all", collector.accessUnits.isEmpty());
        r.offer(parse(10, 0, 3, Wire.VID_FLAG_KEYFRAME, parts[0]), pack(10, 0, 3, Wire.VID_FLAG_KEYFRAME, parts[0], false), 14 + parts[0].length, t0 + 1);
        r.offer(parse(10, 1, 3, 0, parts[1]), pack(10, 1, 3, 0, parts[1], false), 14 + parts[1].length, t0 + 2);
        check("out-of-order frame completed", collector.accessUnits.size() == 1);
        check("AU concatenated in seq order",
                Arrays.equals(collector.accessUnits.get(0), "AAAABBBBCCCC".getBytes(StandardCharsets.US_ASCII)));
        check("AU keyframe flag preserved", collector.keyFrames.get(0));
        check("Reassembler completed count", r.getCompletedFrames() == 1);

        // Duplicate fragment must not complete or corrupt anything.
        r.offer(parse(10, 1, 3, 0, parts[1]), pack(10, 1, 3, 0, parts[1], false), 14 + parts[1].length, t0 + 3);
        check("duplicate detected", r.getDuplicatePackets() == 1 && collector.accessUnits.size() == 1);

        // Incomplete frame 11, then frame 12 completes: 11 must be counted as dropped.
        r.offer(parse(11, 0, 3, 0, parts[0]), pack(11, 0, 3, 0, parts[0], false), 14 + parts[0].length, t0 + 4);
        r.offer(parse(11, 2, 3, Wire.VID_FLAG_LAST, parts[2]), pack(11, 2, 3, Wire.VID_FLAG_LAST, parts[2], false), 14 + parts[2].length, t0 + 5);
        check("incomplete frame not delivered", collector.accessUnits.size() == 1);
        long dropsBefore = r.getDroppedFrames();
        r.offer(parse(12, 0, 1, Wire.VID_FLAG_KEYFRAME | Wire.VID_FLAG_LAST, parts[1]), pack(12, 0, 1, Wire.VID_FLAG_KEYFRAME | Wire.VID_FLAG_LAST, parts[1], false), 14 + parts[1].length, t0 + 6);
        check("newer frame delivered", collector.accessUnits.size() == 2);
        check("incomplete older frame dropped", r.getDroppedFrames() == dropsBefore + 1);

        // Late fragment of an already superseded frame is stale, not a new drop.
        long staleBefore = r.getStalePackets();
        r.offer(parse(10, 0, 3, 0, parts[0]), pack(10, 0, 3, 0, parts[0], false), 14 + parts[0].length, t0 + 7);
        check("stale frame ignored", r.getStalePackets() == staleBefore + 1
                && collector.accessUnits.size() == 2);

        // Timeout: partial frame is dropped by the periodic sweep.
        long dropsBeforeTimeout = r.getDroppedFrames();
        r.offer(parse(13, 0, 2, 0, parts[0]), pack(13, 0, 2, 0, parts[0], false), 14 + parts[0].length, t0 + 8);
        r.evictStale(t0 + Reassembler.FRAME_TIMEOUT_NS + 1000);
        check("timed-out frame dropped", r.getDroppedFrames() == dropsBeforeTimeout + 1);

        // Config frame with SPS+PPS.
        byte[] config = concat(SPS, PPS);
        r.offer(parse(30, 0, 1, Wire.VID_FLAG_CONFIG | Wire.VID_FLAG_LAST, config), pack(30, 0, 1, Wire.VID_FLAG_CONFIG | Wire.VID_FLAG_LAST, config, false), 14 + config.length, t0 + 9);
        check("config frame delivered",
                collector.configSps != null && collector.configPps != null
                        && Arrays.equals(collector.configSps, SPS)
                        && Arrays.equals(collector.configPps, PPS));
    }

    private static void testReassemblyWrap() {
        Collector collector = new Collector();
        Reassembler r = new Reassembler(collector);
        byte[] a = "a".getBytes(StandardCharsets.US_ASCII);
        byte[] b = "b".getBytes(StandardCharsets.US_ASCII);
        long t0 = System.nanoTime();
        r.offer(parse(65534, 0, 1, Wire.VID_FLAG_LAST, a), pack(65534, 0, 1, Wire.VID_FLAG_LAST, a, false), 14 + a.length, t0);
        r.offer(parse(0, 0, 1, Wire.VID_FLAG_LAST, b), pack(0, 0, 1, Wire.VID_FLAG_LAST, b, false), 14 + b.length, t0 + 1);
        check("wrap 65534 -> 0 accepted", collector.accessUnits.size() == 2);
        long staleBefore = r.getStalePackets();
        r.offer(parse(65534, 0, 1, Wire.VID_FLAG_LAST, a), pack(65534, 0, 1, Wire.VID_FLAG_LAST, a, false), 14 + a.length, t0 + 2);
        check("pre-wrap frame stale after wrap", r.getStalePackets() == staleBefore + 1
                && collector.accessUnits.size() == 2);
        check("isNewer wrap semantics", Reassembler.isNewer(0, 65535) && !Reassembler.isNewer(65535, 0));
    }

    /* ------------------------------------------------------------------ */
    /* Loopback integration                                                */
    /* ------------------------------------------------------------------ */

    private static void testControlIntegration() throws Exception {
        ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        server.setSoTimeout(TIMEOUT_S * 1000);
        int port = server.getLocalPort();
        CountDownLatch connected = new CountDownLatch(1);
        CountDownLatch streamInfo = new CountDownLatch(1);
        CountDownLatch disconnected = new CountDownLatch(1);
        AtomicReference<Wire.StreamInfo> infoRef = new AtomicReference<>();
        AtomicReference<String> errorRef = new AtomicReference<>();

        ControlClient client = new ControlClient("127.0.0.1", port, 1600, 1000,
                new ControlClient.Listener() {
                    @Override
                    public void onState(ControlClient.State state, String detail) {
                        if (state == ControlClient.State.CONNECTED) {
                            connected.countDown();
                        } else if (state == ControlClient.State.DISCONNECTED
                                || state == ControlClient.State.ERROR) {
                            errorRef.compareAndSet(null, detail);
                            disconnected.countDown();
                        }
                    }

                    @Override
                    public void onStreamInfo(Wire.StreamInfo info) {
                        infoRef.set(info);
                        streamInfo.countDown();
                    }
                });
        client.start();

        Socket socket = server.accept();
        socket.setSoTimeout(TIMEOUT_S * 1000);
        DataInputStream in = new DataInputStream(socket.getInputStream());
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());

        byte[] hello = readMessage(in);
        check("TCP HELLO received", hello != null && hello[0] == Wire.MSG_HELLO
                && Wire.u16(hello, 2) == 6 && hello[4] == 1
                && Wire.u16(hello, 5) == 1600 && Wire.u16(hello, 7) == 1000);
        check("TCP client state CONNECTED", connected.await(TIMEOUT_S, TimeUnit.SECONDS));

        byte[] streamInfoPayload = Wire.encodeStreamInfo(1920, 1200, 30, SPS, PPS);
        writeMessage(out, Wire.MSG_STREAM_INFO, streamInfoPayload);
        check("TCP STREAM_INFO delivered", streamInfo.await(TIMEOUT_S, TimeUnit.SECONDS));
        Wire.StreamInfo info = infoRef.get();
        check("TCP STREAM_INFO content", info != null && info.width == 1920
                && info.height == 1200 && info.fps == 30
                && Arrays.equals(info.sps, SPS) && Arrays.equals(info.pps, PPS));

        check("TCP send KEY down", client.sendKey(30, true));
        check("TCP send KEY up", client.sendKey(30, false));
        check("TCP send MOUSE_MOVE", client.sendMouseMove(12345, 54321));
        check("TCP send MOUSE_BTN", client.sendMouseButton(Wire.BTN_LEFT, true));
        check("TCP send MOUSE_WHEEL", client.sendMouseWheel(-240));
        check("TCP send TEXT", client.sendText("hi \u2713"));

        byte[] keyDown = readMessage(in);
        byte[] keyUp = readMessage(in);
        byte[] move = readMessage(in);
        byte[] button = readMessage(in);
        byte[] wheel = readMessage(in);
        byte[] text = readMessage(in);
        check("TCP KEY down payload", keyDown != null && keyDown[0] == Wire.MSG_KEY
                && keyDown[4] == 1 && Wire.u16(keyDown, 5) == 30);
        check("TCP KEY up payload", keyUp != null && keyUp[0] == Wire.MSG_KEY && keyUp[4] == 0);
        check("TCP MOUSE_MOVE payload", move != null && move[0] == Wire.MSG_MOUSE_MOVE
                && Wire.u16(move, 4) == 12345 && Wire.u16(move, 6) == 54321);
        check("TCP MOUSE_BTN payload", button != null && button[0] == Wire.MSG_MOUSE_BTN
                && button[4] == Wire.BTN_LEFT && button[5] == 1);
        check("TCP MOUSE_WHEEL payload", wheel != null && wheel[0] == Wire.MSG_MOUSE_WHEEL
                && Wire.s16(wheel, 4) == -240);
        check("TCP TEXT payload", text != null && text[0] == Wire.MSG_TEXT
                && new String(text, 4, text.length - 4, StandardCharsets.UTF_8).equals("hi \u2713"));

        socket.close();
        check("TCP disconnect notified", disconnected.await(TIMEOUT_S, TimeUnit.SECONDS));
        client.stop();
        server.close();
    }

    private static void testVideoIntegration() throws Exception {
        DatagramSocket server = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        server.setSoTimeout(TIMEOUT_S * 1000);
        int port = server.getLocalPort();
        CountDownLatch firstPacket = new CountDownLatch(1);
        CountDownLatch auLatch = new CountDownLatch(1);
        CountDownLatch malformed = new CountDownLatch(1);
        AtomicReference<byte[]> auRef = new AtomicReference<>();
        AtomicReference<String> errorRef = new AtomicReference<>();

        VideoReceiver receiver = new VideoReceiver("127.0.0.1", port,
                new VideoReceiver.Listener() {
                    @Override
                    public void onFirstPacket() {
                        firstPacket.countDown();
                    }

                    @Override
                    public void onMalformedPacket(String reason) {
                        malformed.countDown();
                    }

                    @Override
                    public void onError(String message, Throwable cause) {
                        errorRef.set(message);
                    }

                    @Override
                    public void onAccessUnit(byte[] annexB, int frameId, boolean keyFrame) {
                        auRef.set(annexB);
                        auLatch.countDown();
                    }

                    @Override
                    public void onConfig(byte[] sps, byte[] pps) {
                        // not used in this test
                    }

                    @Override
                    public void onFrameDropped(int frameId) {
                        // not used in this test
                    }
                });
        receiver.start();

        byte[] probeBuffer = new byte[64];
        DatagramPacket probePacket = new DatagramPacket(probeBuffer, probeBuffer.length);
        server.receive(probePacket);
        check("UDP probe received", probePacket.getLength() >= 4
                && probeBuffer[0] == 'D' && probeBuffer[1] == 'S'
                && probeBuffer[2] == 'V' && probeBuffer[3] == '1');
        SocketAddress clientAddress = probePacket.getSocketAddress();

        // Garbage first: counted as malformed, must not produce a frame.
        byte[] junk = "not a dscreen packet".getBytes(StandardCharsets.US_ASCII);
        server.send(new DatagramPacket(junk, junk.length, clientAddress));
        check("UDP malformed packet reported", malformed.await(TIMEOUT_S, TimeUnit.SECONDS));

        byte[][] payloads = {
                "first-".getBytes(StandardCharsets.US_ASCII),
                "second-".getBytes(StandardCharsets.US_ASCII),
                "third".getBytes(StandardCharsets.US_ASCII)
        };
        byte[] expected = concat(payloads[0], payloads[1], payloads[2]);
        // Out of order, one padded header.
        byte[] p2 = pack(77, 2, 3, Wire.VID_FLAG_LAST, payloads[2], false);
        byte[] p0 = pack(77, 0, 3, Wire.VID_FLAG_KEYFRAME, payloads[0], true);
        byte[] p1 = pack(77, 1, 3, 0, payloads[1], false);
        server.send(new DatagramPacket(p2, p2.length, clientAddress));
        server.send(new DatagramPacket(p0, p0.length, clientAddress));
        server.send(new DatagramPacket(p1, p1.length, clientAddress));

        check("UDP access unit received", auLatch.await(TIMEOUT_S, TimeUnit.SECONDS));
        check("UDP access unit content", Arrays.equals(expected, auRef.get()));
        check("UDP first-packet callback", firstPacket.await(TIMEOUT_S, TimeUnit.SECONDS));
        int waits = 0;
        while (receiver.getPackets() < 4 && waits++ < 50) {
            Thread.sleep(20);
        }
        check("UDP packet counters", receiver.getPackets() == 4
                && receiver.getCompletedFrames() == 1
                && receiver.getMalformedPackets() == 1);
        check("UDP no receiver error", errorRef.get() == null);

        receiver.stop();
        server.close();
    }

    /* ------------------------------------------------------------------ */
    /* Test helpers                                                        */
    /* ------------------------------------------------------------------ */

    private static final class Collector implements Reassembler.Listener {
        final List<byte[]> accessUnits = new ArrayList<>();
        final List<Boolean> keyFrames = new ArrayList<>();
        byte[] configSps;
        byte[] configPps;

        @Override
        public void onAccessUnit(byte[] annexB, int frameId, boolean keyFrame) {
            accessUnits.add(annexB);
            keyFrames.add(keyFrame);
        }

        @Override
        public void onConfig(byte[] sps, byte[] pps) {
            configSps = sps;
            configPps = pps;
        }

        @Override
        public void onFrameDropped(int frameId) {
            // counted by Reassembler
        }
    }

    private static Wire.VideoHeader parse(int frameId, int seq, int total, int flags,
                                          byte[] payload) {
        byte[] packet = pack(frameId, seq, total, flags, payload, false);
        return Wire.parseVideoPacket(packet, packet.length);
    }

    private static byte[] pack(int frameId, int seq, int total, int flags,
                               byte[] payload, boolean padded) {
        int headerSize = padded ? Wire.VID_HDR_PADDED : Wire.VID_HDR_PACKED;
        byte[] out = new byte[headerSize + payload.length];
        out[0] = 'D';
        out[1] = 'S';
        out[2] = 'V';
        out[3] = '1';
        Wire.putU16(out, 4, frameId);
        Wire.putU16(out, 6, seq);
        Wire.putU16(out, 8, total);
        out[10] = (byte) flags;
        out[11] = 0;
        Wire.putU16(out, 12, payload.length);
        System.arraycopy(payload, 0, out, headerSize, payload.length);
        return out;
    }

    private static byte[] readMessage(DataInputStream in) throws IOException {
        byte[] header = new byte[4];
        in.readFully(header);
        int length = Wire.u16(header, 2);
        byte[] payload = new byte[length];
        in.readFully(payload);
        byte[] out = new byte[4 + length];
        System.arraycopy(header, 0, out, 0, 4);
        System.arraycopy(payload, 0, out, 4, length);
        return out;
    }

    private static void writeMessage(DataOutputStream out, int type, byte[] payload)
            throws IOException {
        byte[] message = Wire.control(type, 0, payload);
        out.write(message);
        out.flush();
    }

    private static byte[] concat(byte[]... arrays) {
        int length = 0;
        for (byte[] array : arrays) {
            length += array.length;
        }
        byte[] out = new byte[length];
        int offset = 0;
        for (byte[] array : arrays) {
            System.arraycopy(array, 0, out, offset, array.length);
            offset += array.length;
        }
        return out;
    }

    private static void check(String name, boolean condition) {
        if (condition) {
            passed++;
            System.out.println("PASS  " + name);
        } else {
            failed++;
            System.out.println("FAIL  " + name);
        }
    }
}
