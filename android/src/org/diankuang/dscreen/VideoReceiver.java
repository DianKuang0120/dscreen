package org.diankuang.dscreen;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;

/**
 * UDP video receiver (port 4712).
 *
 * <p>Binds an ephemeral local UDP port, then sends the 4-byte {@code "DSV1"} probe every
 * 500 ms until the first valid video packet arrives (PROTOCOL.md 2.1). The host locks onto the
 * probe source address, so replies are accepted from the configured host address (any source
 * port, to survive NAT).
 *
 * <p>The receive thread feeds {@link Reassembler}, which copies payloads before returning, so
 * the single receive buffer can be reused. No allocation or blocking happens on the UI thread.
 */
public final class VideoReceiver {

    /**
     * App-facing listener. The reassembly callbacks are inherited so the same object can be
     * handed to both the receiver and the decoder feed path.
     */
    public interface Listener extends Reassembler.Listener {
        void onFirstPacket();

        void onMalformedPacket(String reason);

        void onError(String message, Throwable cause);
    }

    private static final int PROBE_INTERVAL_MS = 500;
    private static final int RECEIVE_TIMEOUT_MS = 100;
    private static final int RECEIVE_BUFFER_BYTES = 4 * 1024 * 1024;
    private static final int MAX_DATAGRAM = 2048;

    private final String host;
    private final int port;
    private final Listener listener;
    private final Reassembler reassembler;

    private volatile boolean running;
    private volatile DatagramSocket socket;
    private Thread thread;

    private volatile long packets;
    private volatile long bytes;
    private volatile long malformedPackets;
    private volatile long probes;
    private volatile boolean gotFirstPacket;

    public VideoReceiver(String host, Listener listener) {
        this(host, Wire.UDP_PORT, listener);
    }

    /** Port override is used by the JVM self-test. */
    public VideoReceiver(String host, int port, Listener listener) {
        if (host == null || listener == null) {
            throw new IllegalArgumentException("host/listener == null");
        }
        this.host = host;
        this.port = port;
        this.listener = listener;
        this.reassembler = new Reassembler(listener);
    }

    public void start() {
        if (running) {
            return;
        }
        running = true;
        thread = new Thread(this::receiveLoop, "dscreen-udp");
        thread.setDaemon(true);
        thread.start();
    }

    private void receiveLoop() {
        DatagramSocket s = null;
        try {
            InetAddress server = InetAddress.getByName(host);
            s = new DatagramSocket();
            try {
                s.setReceiveBufferSize(RECEIVE_BUFFER_BYTES);
            } catch (SocketException ignored) {
                // best effort only
            }
            s.setSoTimeout(RECEIVE_TIMEOUT_MS);
            socket = s;

            byte[] buffer = new byte[MAX_DATAGRAM];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            byte[] probe = Wire.probe();
            long nextProbeNs = 0;
            long probeIntervalNs = PROBE_INTERVAL_MS * 1_000_000L;

            while (running) {
                long now = System.nanoTime();
                if (!gotFirstPacket && now - nextProbeNs >= 0) {
                    try {
                        s.send(new DatagramPacket(probe, probe.length, server, port));
                        probes++;
                    } catch (IOException e) {
                        if (!running) {
                            break;
                        }
                        throw e;
                    }
                    nextProbeNs = now + probeIntervalNs;
                }
                try {
                    packet.setLength(buffer.length);
                    s.receive(packet);
                } catch (SocketTimeoutException e) {
                    reassembler.evictStale(System.nanoTime());
                    continue;
                } catch (SocketException e) {
                    if (!running) {
                        break;
                    }
                    throw e;
                }

                if (!packet.getAddress().equals(server)) {
                    continue; // not from the configured host
                }

                long receiveNs = System.nanoTime();
                packets++;
                bytes += packet.getLength();
                Wire.VideoHeader header = Wire.parseVideoPacket(buffer, packet.getLength());
                if (header == null) {
                    malformedPackets++;
                    listener.onMalformedPacket(
                            "bad video datagram (" + packet.getLength() + " bytes)");
                    reassembler.evictStale(receiveNs);
                    continue;
                }
                if (!gotFirstPacket) {
                    gotFirstPacket = true;
                    listener.onFirstPacket();
                }
                reassembler.offer(header, buffer, packet.getLength(), receiveNs);
                reassembler.evictStale(receiveNs);
            }
        } catch (IOException e) {
            if (running) {
                listener.onError("UDP receiver failed: " + e.getMessage(), e);
            }
        } finally {
            closeQuietly(s);
            socket = null;
            running = false;
        }
    }

    /** Stops the receiver; the receive thread exits on the next timeout or socket close. */
    public void stop() {
        running = false;
        closeQuietly(socket);
        socket = null;
        Thread t = thread;
        if (t != null) {
            t.interrupt();
            try {
                t.join(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public long getPackets() {
        return packets;
    }

    public long getBytes() {
        return bytes;
    }

    public long getMalformedPackets() {
        return malformedPackets;
    }

    public long getProbeCount() {
        return probes;
    }

    public long getDroppedFrames() {
        return reassembler.getDroppedFrames();
    }

    public long getCompletedFrames() {
        return reassembler.getCompletedFrames();
    }

    public long getStalePackets() {
        return reassembler.getStalePackets();
    }

    public long getDuplicatePackets() {
        return reassembler.getDuplicatePackets();
    }

    public long getConfigFramesSeen() {
        return reassembler.getConfigFramesSeen();
    }

    public boolean hasReceivedVideo() {
        return gotFirstPacket;
    }

    private static void closeQuietly(DatagramSocket s) {
        if (s == null) {
            return;
        }
        try {
            s.close();
        } catch (RuntimeException ignored) {
            // best effort
        }
    }

}
