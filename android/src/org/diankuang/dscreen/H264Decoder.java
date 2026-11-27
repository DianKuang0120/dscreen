package org.diankuang.dscreen;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Dedicated-thread H.264 decoder rendering into the SurfaceView's Surface.
 *
 * <p>Mode: synchronous MediaCodec driven by one decode thread ({@code dscreen-decoder}), not
 * the async callback API. That keeps feed/drain/reconfigure/release on a single thread, which
 * makes codec re-creation on configuration changes and on errors race-free.
 *
 * <p>The access unit is split across input buffers only if it does not fit into one
 * {@code getInputBuffer()} (rare for 1200-byte-fragmented frames); H.264 decoders accumulate
 * NAL data across input buffers until an access unit boundary.
 *
 * <p>Presentation time is derived from frame_id (frame_id * 1e6 / fps) with wrap handling and a
 * monotonic clamp. On any codec error or when the frame queue overflows, the decoder is
 * recreated / resynchronised and P-frames are discarded until the next keyframe so that a
 * corrupt GOP cannot be fed into the codec.
 */
final class H264Decoder implements Runnable {

    interface Listener {
        void onDecoderError(String message, Throwable error);

        void onDecoderInfo(String message);

        void onOutputSizeChanged(int width, int height);

        void onFrameDecoded();

        void onFramesDropped(int count);
    }

    private static final String TAG = "DScreenDecoder";
    private static final int MAX_QUEUED_AUS = 6;
    private static final long INPUT_WAIT_US = 10_000;
    private static final long INPUT_STALL_LIMIT_NS = 5_000_000_000L;
    private static final long ERROR_BACKOFF_MS = 200;

    private final Surface surface;
    private final Listener listener;
    private final ArrayBlockingQueue<Frame> queue = new ArrayBlockingQueue<>(MAX_QUEUED_AUS);
    private final AtomicReference<Config> pendingConfig = new AtomicReference<>();
    private final AtomicLong droppedFrames = new AtomicLong();
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();

    private volatile boolean running;
    private volatile boolean resyncRequested;
    private volatile boolean waitingForKeyframe = true;
    private Thread thread;

    // Decode-thread-only state.
    private MediaCodec codec;
    private Config config;
    private int outputWidth;
    private int outputHeight;
    private int ptsWrapBase;
    private int lastFrameId = -1;
    private long lastPtsUs = -1;
    private long lastErrorReportNs;

    H264Decoder(Surface surface, Listener listener) {
        if (listener == null) {
            throw new IllegalArgumentException("listener == null");
        }
        this.surface = surface;
        this.listener = listener;
    }

    void start() {
        if (running) {
            return;
        }
        running = true;
        thread = new Thread(this, "dscreen-decoder");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Updates decoder configuration. Only a changed width/height/SPS/PPS triggers codec
     * re-creation; an fps-only change just updates presentation timestamps.
     */
    void updateConfig(int width, int height, int fps, int codec, byte[] sps, byte[] pps) {
        if (width <= 0 || height <= 0 || sps == null || pps == null
                || sps.length == 0 || pps.length == 0) {
            return;
        }
        pendingConfig.set(new Config(width, height, Math.max(1, fps), codec, sps.clone(), pps.clone()));
    }

    /** A frame was lost in transit: later P-frames would reference it. */
    void onFrameLost() {
        resyncRequested = true;
    }

    /** Non-blocking; called from the UDP receive thread. */
    void offer(byte[] annexB, int frameId, boolean keyFrame) {
        if (!running || annexB == null || annexB.length == 0) {
            return;
        }
        Frame frame = new Frame(annexB, frameId, keyFrame);
        if (queue.offer(frame)) {
            return;
        }

        // The decoder is behind. Low-latency policy: drop the backlog, then require a
        // keyframe (or keep the incoming keyframe) instead of feeding a broken GOP.
        int backlog = queue.size();
        queue.clear();
        if (backlog > 0) {
            droppedFrames.addAndGet(backlog);
            listener.onFramesDropped(backlog);
        }
        if (keyFrame) {
            resyncRequested = false;
            queue.offer(frame);
            waitingForKeyframe = false;
        } else {
            resyncRequested = true;
            droppedFrames.incrementAndGet();
            listener.onFramesDropped(1);
        }
    }

    @Override
    public void run() {
        try {
            while (running) {
                try {
                    adoptPendingConfig();
                    if (resyncRequested) {
                        resyncRequested = false;
                        waitingForKeyframe = true;
                        dropQueue("resync");
                    }
                    if (config == null) {
                        Frame ignored = queue.poll(50, TimeUnit.MILLISECONDS);
                        if (ignored != null) {
                            dropIncoming(1);
                        }
                        continue;
                    }
                    if (codec == null) {
                        createCodec();
                    }
                    Frame frame = queue.poll(20, TimeUnit.MILLISECONDS);
                    if (frame != null) {
                        feed(frame);
                    }
                    drainOutput();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (RuntimeException e) {
                    if (!running) {
                        break;
                    }
                    onCodecFailure(e);
                }
            }
        } finally {
            releaseCodec();
        }
    }

    private void adoptPendingConfig() {
        Config pending = pendingConfig.getAndSet(null);
        if (pending == null) {
            return;
        }
        boolean recreate = config == null || !config.sameEncoding(pending);
        if (recreate) {
            listener.onDecoderInfo("codec config " + pending.width + "x" + pending.height
                    + "@" + pending.fps + "fps");
            releaseCodec();
            config = pending;
            lastFrameId = -1;
            lastPtsUs = -1;
            ptsWrapBase = 0;
            waitingForKeyframe = true;
            outputWidth = 0;
            outputHeight = 0;
            dropQueue("configuration change");
        } else {
            config = pending; // fps only; keep the running codec
        }
    }

    private void createCodec() {
        Config c = config;
        if (c == null) {
            return;
        }
        if (surface == null || !surface.isValid()) {
            throw new IllegalStateException("surface is not valid");
        }
        String mime = c.codec == 1
                ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        MediaFormat format = MediaFormat.createVideoFormat(mime, c.width, c.height);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(c.sps));
        if (c.pps != null && c.pps.length > 1) {
            format.setByteBuffer("csd-1", ByteBuffer.wrap(c.pps));
        }
        // Ask for the lowest-latency decode path where the vendor supports it.
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            } catch (RuntimeException ignored) {
                // not supported by this device
            }
        }
        MediaCodec mc;
        try {
            mc = MediaCodec.createDecoderByType(
                    c.codec == 1 ? MediaFormat.MIMETYPE_VIDEO_HEVC
                                 : MediaFormat.MIMETYPE_VIDEO_AVC);
        } catch (IOException e) {
            throw new IllegalStateException("cannot create video/avc decoder", e);
        }
        try {
            mc.configure(format, surface, null, 0);
            mc.start();
        } catch (RuntimeException e) {
            try {
                mc.release();
            } catch (RuntimeException ignored) {
                // best effort
            }
            throw e;
        }
        codec = mc;
        waitingForKeyframe = true;
        listener.onDecoderInfo("MediaCodec video/avc started " + c.width + "x" + c.height);
    }

    private void feed(Frame frame) {
        if (waitingForKeyframe && !frame.keyFrame) {
            dropIncoming(1);
            return;
        }
        waitingForKeyframe = false;

        long ptsUs = presentationTimeUs(frame.frameId);
        int offset = 0;
        long deadlineNs = System.nanoTime() + INPUT_STALL_LIMIT_NS;
        while (offset < frame.data.length) {
            if (!running) {
                return; // teardown: stop feeding immediately
            }
            int index = codec.dequeueInputBuffer(INPUT_WAIT_US);
            if (index < 0) {
                drainOutput();
                if (System.nanoTime() > deadlineNs) {
                    throw new IllegalStateException(
                            "no MediaCodec input buffer for " + INPUT_STALL_LIMIT_NS / 1_000_000 + "ms");
                }
                continue;
            }
            ByteBuffer input = codec.getInputBuffer(index);
            if (input == null) {
                throw new IllegalStateException("getInputBuffer(" + index + ") == null");
            }
            int capacity = input.capacity();
            if (capacity <= 0) {
                throw new IllegalStateException("input buffer has zero capacity");
            }
            int chunk = Math.min(capacity, frame.data.length - offset);
            // Cast to Buffer so the descriptor matches the Java 8 signature present on all
            // supported Android releases (ByteBuffer covariant overrides arrived with Java 9).
            ((Buffer) input).clear();
            input.put(frame.data, offset, chunk);
            codec.queueInputBuffer(index, 0, chunk, ptsUs, 0);
            offset += chunk;
        }
    }

    private void drainOutput() {
        while (running && codec != null) {
            int index = codec.dequeueOutputBuffer(bufferInfo, 0);
            if (index >= 0) {
                boolean render = bufferInfo.size > 0;
                codec.releaseOutputBuffer(index, render);
                if (render) {
                    listener.onFrameDecoded();
                }
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat format = codec.getOutputFormat();
                if (format.containsKey(MediaFormat.KEY_WIDTH)
                        && format.containsKey(MediaFormat.KEY_HEIGHT)) {
                    int width = format.getInteger(MediaFormat.KEY_WIDTH);
                    int height = format.getInteger(MediaFormat.KEY_HEIGHT);
                    if (width > 0 && height > 0
                            && (width != outputWidth || height != outputHeight)) {
                        outputWidth = width;
                        outputHeight = height;
                        listener.onOutputSizeChanged(width, height);
                    }
                }
            } else {
                break; // INFO_TRY_AGAIN_LATER / unknown: come back later
            }
        }
    }

    private long presentationTimeUs(int frameId) {
        int fps = config == null ? 30 : Math.max(1, config.fps);
        if (lastFrameId >= 0 && frameId < lastFrameId && lastFrameId - frameId > 32768) {
            ptsWrapBase += 65536; // 16-bit frame_id wrapped
        }
        if (lastFrameId < 0 || frameId > lastFrameId || lastFrameId - frameId > 32768) {
            lastFrameId = frameId;
        }
        long ptsUs = (ptsWrapBase + (long) frameId) * 1_000_000L / fps;
        long step = Math.max(1L, 1_000_000L / fps);
        if (ptsUs <= lastPtsUs) {
            ptsUs = lastPtsUs + step;
        }
        lastPtsUs = ptsUs;
        return ptsUs;
    }

    private void onCodecFailure(RuntimeException e) {
        long now = System.nanoTime();
        if (now - lastErrorReportNs > 1_000_000_000L) {
            lastErrorReportNs = now;
            Log.w(TAG, "codec failure", e);
            listener.onDecoderError("codec failure: " + e.getMessage(), e);
        }
        releaseCodec();
        waitingForKeyframe = true;
        dropQueue("codec error");
        try {
            Thread.sleep(ERROR_BACKOFF_MS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            running = false;
        }
    }

    private void dropQueue(String reason) {
        int backlog = queue.size();
        if (backlog > 0) {
            queue.clear();
            dropIncoming(backlog);
            listener.onDecoderInfo("dropped " + backlog + " queued frames (" + reason + ")");
        }
    }

    private void dropIncoming(int count) {
        droppedFrames.addAndGet(count);
        listener.onFramesDropped(count);
    }

    private void releaseCodec() {
        MediaCodec mc = codec;
        codec = null;
        if (mc == null) {
            return;
        }
        try {
            mc.stop();
        } catch (RuntimeException ignored) {
            // already in an error state
        }
        try {
            mc.release();
        } catch (RuntimeException ignored) {
            // best effort
        }
        listener.onDecoderInfo("MediaCodec released");
    }

    /** Stops the decode thread and releases the codec. Safe to call from the UI thread. */
    void stopAndJoin() {
        running = false;
        resyncRequested = false;
        queue.clear();
        Thread t = thread;
        thread = null;
        if (t == null) {
            return;
        }
        t.interrupt();
        try {
            t.join(1500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (t.isAlive()) {
            Log.w(TAG, "decode thread did not stop within 1.5s");
        }
    }

    long getDroppedFrames() {
        return droppedFrames.get();
    }

    private static final class Frame {
        final byte[] data;
        final int frameId;
        final boolean keyFrame;

        Frame(byte[] data, int frameId, boolean keyFrame) {
            this.data = data;
            this.frameId = frameId;
            this.keyFrame = keyFrame;
        }
    }

    private static final class Config {
        final int width;
        final int height;
        final int fps;
        final int codec;
        final byte[] sps;
        final byte[] pps;

        Config(int width, int height, int fps, int codec, byte[] sps, byte[] pps) {
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.codec = codec;
            this.sps = sps;
            this.pps = pps;
        }

        boolean sameEncoding(Config other) {
            return other != null
                    && width == other.width
                    && height == other.height
                    && codec == other.codec
                    && Arrays.equals(sps, other.sps)
                    && Arrays.equals(pps, other.pps);
        }
    }
}
