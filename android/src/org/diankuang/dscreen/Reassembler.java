package org.diankuang.dscreen;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reassembles fragmented H.264 access units from {@code vid_hdr} packets.
 *
 * <p>Rules (PROTOCOL.md 2.2):
 * <ul>
 *   <li>packets are grouped by frame_id, payload concatenated in seq order;</li>
 *   <li>a frame is complete only when every seq arrived <em>and</em> the last flag was seen;</li>
 *   <li>incomplete frames are dropped and counted;</li>
 *   <li>frame ids older than the newest completed frame are stale and ignored
 *       (16-bit wrap-aware);</li>
 *   <li>config frames (flag bit 2) carry SPS/PPS and are delivered separately.</li>
 * </ul>
 *
 * <p>Threading: {@link #offer} and {@link #evictStale} are called only from the UDP receive
 * thread; the counters and getters may be read from the UI thread (they are volatile).
 */
public final class Reassembler {

    public interface Listener {
        /** A complete Annex-B access unit, in decode order. */
        void onAccessUnit(byte[] annexB, int frameId, boolean keyFrame);

        /** Updated SPS/PPS learned from a config frame; either may be null. */
        void onConfig(byte[] sps, byte[] pps);

        /** An incomplete frame was discarded. */
        void onFrameDropped(int frameId);
    }

    /** How long a partially received frame is kept before it is declared lost. */
    public static final long FRAME_TIMEOUT_NS = 200_000_000L;

    private static final int MAX_IN_FLIGHT = 4;
    private static final int MAX_CONFIG_IN_FLIGHT = 2;
    private static final int CHUNK_POOL_SIZE = 96;

    private final Listener listener;
    /** Video frames in arrival order. Access only from the receive thread. */
    private final LinkedHashMap<Integer, Frame> frames = new LinkedHashMap<>();
    private final LinkedHashMap<Integer, Frame> configFrames = new LinkedHashMap<>();
    private final ArrayDeque<byte[]> chunkPool = new ArrayDeque<>();

    private boolean haveCompleted;
    private int lastCompletedId;

    private volatile long completedFrames;
    private volatile long droppedFrames;
    private volatile long stalePackets;
    private volatile long duplicatePackets;
    private volatile long malformedPackets;
    private volatile long configFramesSeen;
    private volatile long completedBytes;

    public Reassembler(Listener listener) {
        if (listener == null) {
            throw new IllegalArgumentException("listener == null");
        }
        this.listener = listener;
    }

    /**
     * Offers one parsed video packet. The payload is copied, so {@code datagram} may be
     * reused by the caller immediately.
     */
    public void offer(Wire.VideoHeader h, byte[] datagram, int datagramLength, long nowNs) {
        if (h == null) {
            malformedPackets++;
            return;
        }
        if (datagramLength < h.payloadOffset + h.payloadLength) {
            malformedPackets++;
            return;
        }
        if (h.isConfig()) {
            offerConfig(h, datagram, nowNs);
            return;
        }

        evictStale(nowNs);

        if (haveCompleted && !isNewer(h.frameId, lastCompletedId)) {
            // A late fragment of an already superseded frame.
            if (h.frameId == lastCompletedId) {
                duplicatePackets++;
            } else {
                stalePackets++;
            }
            return;
        }

        Frame frame = frames.get(h.frameId);
        if (frame == null) {
            while (frames.size() >= MAX_IN_FLIGHT) {
                evictOldestLocked(frames, true);
            }
            frame = new Frame(h.frameId, h.total, false, nowNs);
            frames.put(h.frameId, frame);
        } else if (h.total != frame.total) {
            malformedPackets++; // inconsistent fragmentation metadata
            return;
        }
        addPacket(frame, h, datagram);
    }

    private void offerConfig(Wire.VideoHeader h, byte[] datagram, long nowNs) {
        Frame frame = configFrames.get(h.frameId);
        if (frame == null) {
            if (configFrames.size() >= MAX_CONFIG_IN_FLIGHT) {
                evictOldestLocked(configFrames, false);
            }
            frame = new Frame(h.frameId, h.total, true, nowNs);
            configFrames.put(h.frameId, frame);
        } else if (h.total != frame.total) {
            malformedPackets++;
            return;
        }
        addPacket(frame, h, datagram);
    }

    private void addPacket(Frame frame, Wire.VideoHeader h, byte[] datagram) {
        if (frame.got[h.seq]) {
            duplicatePackets++;
            return;
        }
        byte[] chunk = acquireChunk();
        System.arraycopy(datagram, h.payloadOffset, chunk, 0, h.payloadLength);
        frame.chunks[h.seq] = chunk;
        frame.lengths[h.seq] = h.payloadLength;
        frame.got[h.seq] = true;
        frame.gotCount++;
        frame.bytes += h.payloadLength;
        frame.keyFrame |= h.isKeyFrame();
        frame.lastSeen |= h.isLast();
        frame.lastPacketNs = System.nanoTime();

        if (frame.gotCount == frame.total && frame.lastSeen) {
            complete(frame);
        }
    }

    private void complete(Frame frame) {
        if (frame.config) {
            configFrames.remove(frame.frameId);
        } else {
            frames.remove(frame.frameId);
        }

        int total = frame.bytes;
        if (total <= 0) {
            dropFrame(frame);
            return;
        }
        byte[] accessUnit = new byte[total];
        int off = 0;
        for (int i = 0; i < frame.total; i++) {
            int len = frame.lengths[i];
            System.arraycopy(frame.chunks[i], 0, accessUnit, off, len);
            off += len;
            releaseChunk(frame.chunks[i]);
            frame.chunks[i] = null;
        }

        if (frame.config) {
            configFramesSeen++;
            byte[][] nal = Wire.extractConfigNalUnits(accessUnit);
            if (nal[0] == null && nal[1] == null) {
                malformedPackets++;
            } else {
                listener.onConfig(nal[0], nal[1]);
            }
            return;
        }

        completedFrames++;
        completedBytes += total;
        if (!haveCompleted || isNewer(frame.frameId, lastCompletedId)) {
            lastCompletedId = frame.frameId;
        }
        haveCompleted = true;
        listener.onAccessUnit(accessUnit, frame.frameId, frame.keyFrame);

        // Any frame older than the sequence we just decoded can never be useful.
        Iterator<Map.Entry<Integer, Frame>> it = frames.entrySet().iterator();
        while (it.hasNext()) {
            Frame other = it.next().getValue();
            if (!isNewer(other.frameId, lastCompletedId)) {
                it.remove();
                dropFrame(other);
            }
        }
    }

    /** Drops frames that have been incomplete for longer than {@link #FRAME_TIMEOUT_NS}. */
    public void evictStale(long nowNs) {
        evictLocked(frames, nowNs);
        evictLocked(configFrames, nowNs);
    }

    private void evictLocked(LinkedHashMap<Integer, Frame> map, long nowNs) {
        Iterator<Map.Entry<Integer, Frame>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            Frame f = it.next().getValue();
            if (nowNs - f.firstPacketNs > FRAME_TIMEOUT_NS) {
                it.remove();
                dropFrame(f);
            }
        }
    }

    private void evictOldestLocked(LinkedHashMap<Integer, Frame> map, boolean countDrop) {
        Iterator<Map.Entry<Integer, Frame>> it = map.entrySet().iterator();
        if (!it.hasNext()) {
            return;
        }
        Frame f = it.next().getValue();
        it.remove();
        if (countDrop) {
            dropFrame(f);
        } else {
            f.recycle(chunkPool);
        }
    }

    private void dropFrame(Frame f) {
        droppedFrames++;
        f.recycle(chunkPool);
        listener.onFrameDropped(f.frameId);
    }

    private byte[] acquireChunk() {
        byte[] chunk = chunkPool.pollFirst();
        return chunk != null ? chunk : new byte[Wire.MAX_FRAGMENT];
    }

    private void releaseChunk(byte[] chunk) {
        if (chunk != null && chunkPool.size() < CHUNK_POOL_SIZE) {
            chunkPool.addLast(chunk);
        }
    }

    /** Signed 16-bit comparison that treats ids as a wrapping sequence. */
    public static boolean isNewer(int candidate, int reference) {
        return candidate != reference && (short) (candidate - reference) > 0;
    }

    public long getCompletedFrames() {
        return completedFrames;
    }

    public long getDroppedFrames() {
        return droppedFrames;
    }

    public long getStalePackets() {
        return stalePackets;
    }

    public long getDuplicatePackets() {
        return duplicatePackets;
    }

    public long getMalformedPackets() {
        return malformedPackets;
    }

    public long getConfigFramesSeen() {
        return configFramesSeen;
    }

    public long getCompletedBytes() {
        return completedBytes;
    }

    private static final class Frame {
        final int frameId;
        final int total;
        final boolean config;
        final byte[][] chunks;
        final int[] lengths;
        final boolean[] got;
        final long firstPacketNs;
        long lastPacketNs;
        int gotCount;
        int bytes;
        boolean lastSeen;
        boolean keyFrame;

        Frame(int frameId, int total, boolean config, long nowNs) {
            this.frameId = frameId;
            this.total = total;
            this.config = config;
            this.chunks = new byte[total][];
            this.lengths = new int[total];
            this.got = new boolean[total];
            this.firstPacketNs = nowNs;
            this.lastPacketNs = nowNs;
        }

        void recycle(ArrayDeque<byte[]> pool) {
            for (int i = 0; i < chunks.length; i++) {
                byte[] c = chunks[i];
                if (c != null) {
                    if (pool.size() < CHUNK_POOL_SIZE) {
                        pool.addLast(c);
                    }
                    chunks[i] = null;
                }
            }
        }
    }
}
