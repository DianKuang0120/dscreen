package org.diankuang.dscreen;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * TCP control channel client (port 4711).
 *
 * <p>Threading: a connect thread performs the blocking TCP handshake, then one writer thread
 * owns the output stream (all messages, including HELLO, go through the bounded queue) and one
 * reader thread blocks on the input stream. One reader + one writer on a socket is safe; the
 * UI thread never touches the socket, only {@link #send*} which does a non-blocking
 * {@code offer()} into the queue.
 *
 * <p>This class is pure Java so the JVM self-test can run it against a loopback server.
 */
public final class ControlClient {

    public enum State {
        IDLE,
        CONNECTING,
        CONNECTED,
        DISCONNECTED,
        ERROR
    }

    public interface Listener {
        void onState(State state, String detail);

        void onStreamInfo(Wire.StreamInfo info);
    }

    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int OUTBOX_CAPACITY = 64;
    private static final int MAX_STREAM_INFO_REASONABLE = 1 << 20;

    private final String host;
    private final int port;
    private final int desiredWidth;
    private final int desiredHeight;
    private final Listener listener;

    /** Small bounded queue; input events are dropped rather than blocking the UI. */
    private final ArrayBlockingQueue<byte[]> outbox = new ArrayBlockingQueue<>(OUTBOX_CAPACITY);
    private final Object socketLock = new Object();

    private volatile Socket socket;
    private volatile boolean running;
    private volatile State state = State.IDLE;
    private volatile long droppedInputs;
    private Thread readerThread;
    private Thread writerThread;
    private boolean failureReported;

    public ControlClient(String host, int desiredWidth, int desiredHeight, Listener listener) {
        this(host, Wire.TCP_PORT, desiredWidth, desiredHeight, listener);
    }

    /** Port override is used by the JVM self-test. */
    public ControlClient(String host, int port, int desiredWidth, int desiredHeight,
                         Listener listener) {
        if (host == null || listener == null) {
            throw new IllegalArgumentException("host/listener == null");
        }
        this.host = host;
        this.port = port;
        this.desiredWidth = desiredWidth;
        this.desiredHeight = desiredHeight;
        this.listener = listener;
    }

    public void start() {
        if (running) {
            return;
        }
        running = true;
        setState(State.CONNECTING, "connecting to " + host + ":" + port);
        Thread t = new Thread(this::connect, "dscreen-tcp");
        t.setDaemon(true);
        t.start();
    }

    private void connect() {
        Socket s = new Socket();
        try {
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            if (!running) {
                closeQuietly(s);
                return;
            }
            synchronized (socketLock) {
                socket = s;
            }
            DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(s.getOutputStream(), 8192));

            // HELLO is queued first; the writer thread is the only thread that writes the socket.
            if (!outbox.offer(Wire.hello(desiredWidth, desiredHeight))) {
                throw new IOException("output queue unexpectedly full");
            }
            writerThread = new Thread(() -> writerLoop(out), "dscreen-tcp-tx");
            writerThread.setDaemon(true);
            writerThread.start();

            setState(State.CONNECTED, "TCP connected to " + host + ":" + port);

            readerThread = new Thread(() -> readerLoop(s), "dscreen-tcp-rx");
            readerThread.setDaemon(true);
            readerThread.start();
        } catch (IOException e) {
            if (running) {
                reportFailure("connect to " + host + ":" + port + " failed: " + e.getMessage());
            }
            closeQuietly(s);
        }
    }

    private void writerLoop(DataOutputStream out) {
        try {
            while (running) {
                byte[] first = outbox.take();
                out.write(first);
                // Coalesce input events into one flush: fewer syscalls, lower latency.
                byte[] more;
                while ((more = outbox.poll()) != null) {
                    out.write(more);
                }
                out.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            if (running) {
                reportFailure("control write failed: " + e.getMessage());
            }
        }
    }

    private void readerLoop(Socket s) {
        try {
            DataInputStream in = new DataInputStream(
                    new BufferedInputStream(s.getInputStream(), 8192));
            byte[] header = new byte[4];
            while (running) {
                in.readFully(header);
                int type = header[0] & 0xff;
                int flags = header[1] & 0xff;
                int len = Wire.u16(header, 2);
                if (len > MAX_STREAM_INFO_REASONABLE) {
                    throw new IOException("control payload too large: " + len);
                }
                byte[] payload = new byte[len];
                if (len > 0) {
                    in.readFully(payload);
                }
                switch (type) {
                    case Wire.MSG_STREAM_INFO: {
                        Wire.StreamInfo info = Wire.parseStreamInfo(payload, 0, len);
                        if (info == null) {
                            reportFailure("malformed STREAM_INFO (len=" + len
                                    + ", flags=" + flags + ")");
                            return;
                        }
                        listener.onStreamInfo(info);
                        break;
                    }
                    case Wire.MSG_KEY_REQUEST:
                        // v1: server asks for an IDR. There is no client-side request message;
                        // the host sends an IDR every 60 frames. Nothing to send.
                        break;
                    default:
                        // Unknown/forward-compatible control message: ignore.
                        break;
                }
            }
        } catch (EOFException e) {
            if (running) {
                reportFailure("control connection closed by host");
            }
        } catch (IOException e) {
            if (running) {
                reportFailure("control read failed: " + e.getMessage());
            }
        }
    }

    /** Sends KEY; evdev is the Linux input event code (KeyEvent.getScanCode()). */
    public boolean sendKey(int evdevCode, boolean down) {
        if (evdevCode < 0 || evdevCode > 0xffff) {
            return false;
        }
        return enqueue(Wire.key(down, evdevCode));
    }

    public boolean sendMouseMove(int x, int y) {
        return enqueue(Wire.mouseMove(x, y));
    }

    public boolean sendMouseButton(int button, boolean down) {
        return enqueue(Wire.mouseButton(button, down));
    }

    public boolean sendMouseWheel(int dy) {
        return enqueue(Wire.mouseWheel(dy));
    }

    /** Asks the host for an IDR (used after losing a frame). */
    public boolean requestKeyframe() {
        return enqueue(Wire.keyRequest());
    }

    /** Asks the host to replay one frame from its history. */
    public boolean nackFrame(int frameId) {
        return enqueue(Wire.nack(frameId));
    }

    public boolean sendText(String text) {
        return enqueue(Wire.text(text));
    }

    private boolean enqueue(byte[] message) {
        if (!running) {
            return false;
        }
        if (!outbox.offer(message)) {
            droppedInputs++;
            return false;
        }
        return true;
    }

    /** Stops the session. Does not invoke the listener (the caller initiated it). */
    public void stop() {
        running = false;
        state = State.DISCONNECTED;
        closeSocket();
        Thread r = readerThread;
        Thread w = writerThread;
        if (r != null) {
            r.interrupt();
        }
        if (w != null) {
            w.interrupt();
        }
        outbox.clear();
    }

    public boolean isConnected() {
        return running && state == State.CONNECTED;
    }

    public State getState() {
        return state;
    }

    public long getDroppedInputs() {
        return droppedInputs;
    }

    private void setState(State newState, String detail) {
        state = newState;
        listener.onState(newState, detail);
    }

    private synchronized void reportFailure(String detail) {
        if (failureReported) {
            return;
        }
        failureReported = true;
        running = false;
        state = State.ERROR;
        closeSocket();
        outbox.clear();
        listener.onState(State.ERROR, detail);
        Thread w = writerThread;
        if (w != null) {
            w.interrupt(); // wake a writer blocked in outbox.take()
        }
    }

    private void closeSocket() {
        Socket s;
        synchronized (socketLock) {
            s = socket;
            socket = null;
        }
        closeQuietly(s);
    }

    private static void closeQuietly(Socket s) {
        if (s == null) {
            return;
        }
        try {
            s.close();
        } catch (IOException ignored) {
            // best effort
        }
    }
}
