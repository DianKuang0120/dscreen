package org.diankuang.dscreen;

import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Integration harness: drives the real Android client classes (Wire, ControlClient,
 * Reassembler, VideoReceiver) against the C host on the board, with no Android APIs.
 * Writes the received Annex-B stream to /tmp/java.h264 and types "echo hi" halfway.
 */
public final class IntegTest {
    private static final int[] TYPED = {18, 46, 35, 24, 57, 35, 23, 28}; // "echo hi\n"

    public static void main(String[] args) throws Exception {
        String host = args.length > 0 ? args[0] : "127.0.0.1";
        int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 6;
        final int[] info = new int[3];
        final CountDownLatch infoLatch = new CountDownLatch(1);
        final boolean[] typed = {false};

        ControlClient cc = new ControlClient(host, 1920, 1200, new ControlClient.Listener() {
            @Override public void onState(ControlClient.State s, String detail) {
                System.out.println("control: " + s + (detail == null ? "" : " (" + detail + ")"));
            }
            @Override public void onStreamInfo(Wire.StreamInfo si) {
                info[0] = si.width; info[1] = si.height; info[2] = si.fps;
                System.out.println("STREAM_INFO " + si.width + "x" + si.height + "@" + si.fps + " codec=" + si.codec
                        + " sps=" + (si.sps == null ? 0 : si.sps.length)
                        + "B pps=" + (si.pps == null ? 0 : si.pps.length) + "B");
                infoLatch.countDown();
            }
        });

        final OutputStream out = new FileOutputStream("/tmp/java.h264");
        final boolean[] started = {false};
        final long[] bytes = {0};
        final long[] firstAuAt = {0};
        final long t0 = System.nanoTime();

        VideoReceiver vr = new VideoReceiver(host, new VideoReceiver.Listener() {
            @Override public void onAccessUnit(byte[] annexB, int frameId, boolean keyFrame) {
                if (firstAuAt[0] == 0) {
                    firstAuAt[0] = System.nanoTime() - t0;
                    System.out.println("first AU after " + firstAuAt[0] / 1_000_000 + " ms, "
                            + annexB.length + "B key=" + keyFrame);
                }
                if (!started[0] && keyFrame) started[0] = true;
                if (!started[0]) return;
                try { out.write(annexB); bytes[0] += annexB.length; } catch (Exception e) { }
            }
            @Override public void onConfig(byte[] sps, byte[] pps) {
                System.out.println("config NAL: sps=" + (sps == null ? 0 : sps.length)
                        + "B pps=" + (pps == null ? 0 : pps.length) + "B");
            }
            @Override public void onFrameDropped(int frameId) { }
            @Override public void onFirstPacket() { System.out.println("first udp packet"); }
            @Override public void onMalformedPacket(String reason) { }
            @Override public void onError(String message, Throwable cause) {
                System.out.println("video error: " + message);
            }
        });

        cc.start();
        vr.start();

        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        boolean didType = false;
        while (System.nanoTime() < deadline) {
            Thread.sleep(200);
            if (!didType && System.nanoTime() - t0 > 2_000_000_000L && vr.hasReceivedVideo()) {
                didType = true;
                StringBuilder sb = new StringBuilder();
                for (int k : TYPED) {
                    cc.sendKey(k, true);
                    cc.sendKey(k, false);
                    sb.append(k).append(' ');
                }
                System.out.println("typed evdev keys: " + sb);
            }
        }

        double dt = (System.nanoTime() - t0) / 1e9;
        vr.stop();
        cc.stop();
        out.close();

        System.out.printf("completed=%d dropped=%d packets=%d bytes=%d malformed=%d probes=%d%n",
                vr.getCompletedFrames(), vr.getDroppedFrames(), vr.getPackets(),
                vr.getBytes(), vr.getMalformedPackets(), vr.getProbeCount());
        System.out.printf("streamed %.1f fps, %.2f Mbit/s over %.1fs; wrote /tmp/java.h264 (%s)%n",
                vr.getCompletedFrames() / dt, bytes[0] * 8 / dt / 1e6, dt,
                started[0] ? "from first IDR" : "NO IDR SEEN");
        System.exit(started[0] ? 0 : 2);
    }
}
