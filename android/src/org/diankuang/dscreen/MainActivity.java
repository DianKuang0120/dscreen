package org.diankuang.dscreen;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DScreen client: full-screen SurfaceView plus a thin status/settings bar.
 *
 * <p>Threading model: the UI thread owns all views and settings; TCP, UDP and decoding each
 * run on their own background thread ({@link ControlClient}, {@link VideoReceiver},
 * {@link H264Decoder}). Network/decode callbacks are marshalled back with
 * {@link Handler#post(Runnable)}; nothing blocking happens on the UI thread.
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback {

    private static final String TAG = "DScreen";
    private static final String PREFS = "dscreen";
    private static final String PREF_HOST = "host";
    private static final String PREF_DISPLAY_ONLY = "display_only";
    private static final String DEFAULT_HOST = "192.168.42.1";
    private static final int FALLBACK_WIDTH = 1920;
    private static final int FALLBACK_HEIGHT = 1200;
    private static final float WHEEL_NOTCH_DP = 40f;
    private static final long STATUS_INTERVAL_MS = 500;

    private SharedPreferences prefs;
    private Handler ui;

    private FrameLayout root;
    private AspectSurfaceView surfaceView;
    private TextView statusView;
    private Surface surface;

    private volatile H264Decoder decoder;
    private volatile VideoReceiver video;
    private ControlClient control;
    private AlertDialog settingsDialog;
    private AlertDialog textDialog;

    private Wire.StreamInfo streamInfo;
    private String host = DEFAULT_HOST;
    /** Tablet used purely as a monitor: do not forward touch/keys. */
    private boolean displayOnly = true;
    private boolean manualDisconnect;
    private int reconnectAttempts;
    private long lastRecoveryRequestMs;
    private String stateText = "idle";
    private int streamWidth;
    private int streamHeight;
    private int streamFps;
    private int sessionGeneration;
    private boolean autoConnectPending = true;

    private final AtomicInteger decodedFrames = new AtomicInteger();
    private final AtomicInteger decoderDrops = new AtomicInteger();
    private long statsTickMs;
    private long statsBytesBase;
    private int statsFramesBase;
    private float measuredFps;
    private float measuredKbps;

    private boolean touchActive;
    private boolean touchMoved;
    private boolean touchWheel;
    private boolean touchRightSent;
    private float touchDownX;
    private float touchDownY;
    private float wheelLastY;
    private float wheelAccumPx;
    private int touchSlop;

    private final Runnable longPressAction = new Runnable() {
        @Override
        public void run() {
            if (!touchActive || touchMoved || touchWheel || touchRightSent) {
                return;
            }
            touchRightSent = true;
            surfaceView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            sendMouseButton(Wire.BTN_RIGHT, true);
            sendMouseButton(Wire.BTN_RIGHT, false);
        }
    };

    /** In display-only mode a long press opens settings instead of right-clicking. */
    private final Runnable settingsPressAction = new Runnable() {
        @Override
        public void run() {
            surfaceView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            showSettings();
        }
    };

    private final Runnable statusTick = new Runnable() {
        @Override
        public void run() {
            updateStats();
            updateStatus();
            ui.postDelayed(this, STATUS_INTERVAL_MS);
        }
    };

    /* ------------------------------------------------------------------ */
    /* Lifecycle / UI                                                      */
    /* ------------------------------------------------------------------ */

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        host = prefs.getString(PREF_HOST, DEFAULT_HOST);
        if (host == null || host.trim().isEmpty()) {
            host = DEFAULT_HOST;
        }
        displayOnly = prefs.getBoolean(PREF_DISPLAY_ONLY, true);
        ui = new Handler(Looper.getMainLooper());
        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();

        applyWindowFlags();
        buildUi();
        surfaceView.getHolder().addCallback(this);
        surfaceView.setOnTouchListener(this::onSurfaceTouch);
        updateStatus();
        ui.postDelayed(statusTick, STATUS_INTERVAL_MS);
    }

    @Override
    protected void onDestroy() {
        sessionGeneration++;
        ui.removeCallbacksAndMessages(null);
        stopSession();
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemBars();
        }
    }

    @SuppressWarnings("deprecation") // legacy immersive flags for API 26-29
    private void applyWindowFlags() {
        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
        } else {
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    @SuppressWarnings("deprecation") // legacy immersive flags for API 26-29
    private void hideSystemBars() {
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.systemBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surfaceView = new AspectSurfaceView(this);
        surfaceView.setFocusable(true);
        surfaceView.setClickable(true);
        FrameLayout.LayoutParams surfaceParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        surfaceParams.gravity = Gravity.CENTER;
        root.addView(surfaceView, surfaceParams);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xB3000000);
        bar.setPadding(dp(8), 0, dp(2), 0);

        statusView = new TextView(this);
        statusView.setTextColor(0xFFE6E6E6);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        statusView.setTypeface(Typeface.MONOSPACE);
        statusView.setSingleLine(true);
        statusView.setEllipsize(TextUtils.TruncateAt.END);
        statusView.setPadding(0, 0, dp(8), 0);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        bar.addView(statusView, statusParams);

        TextView gear = barButton("\u2699");
        gear.setOnClickListener(v -> showSettings());
        bar.addView(gear);

        TextView keyboard = barButton("\u2328");
        keyboard.setOnClickListener(v -> showTextDialog());
        bar.addView(keyboard);

        View.OnLongClickListener openSettings = v -> {
            showSettings();
            return true;
        };
        statusView.setOnLongClickListener(openSettings);
        bar.setOnLongClickListener(openSettings);

        FrameLayout.LayoutParams barParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(32), Gravity.TOP);
        root.addView(bar, barParams);

        setContentView(root);
    }

    private TextView barButton(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        view.setTextColor(Color.WHITE);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(12), 0, dp(12), 0);
        view.setClickable(true);
        view.setFocusable(false);
        return view;
    }

    /* ------------------------------------------------------------------ */
    /* Session handling                                                    */
    /* ------------------------------------------------------------------ */

    private void connect() {
        manualDisconnect = false;
        if (surface == null || !surface.isValid()) {
            toast("Surface is not ready yet");
            return;
        }
        if (control != null) {
            stopSession();
        }
        host = prefs.getString(PREF_HOST, DEFAULT_HOST);
        if (host == null || host.trim().isEmpty()) {
            host = DEFAULT_HOST;
        }
        int width = surfaceView.getWidth();
        int height = surfaceView.getHeight();
        if (width <= 0 || height <= 0) {
            width = FALLBACK_WIDTH;
            height = FALLBACK_HEIGHT;
        }
        final int generation = ++sessionGeneration;
        streamInfo = null;
        streamWidth = 0;
        streamHeight = 0;
        streamFps = 0;
        decodedFrames.set(0);
        decoderDrops.set(0);
        resetStats();
        setState("connecting");
        updateStatus();
        Log.i(TAG, "connecting to " + host + ":" + Wire.TCP_PORT
                + " (desired " + width + "x" + height + ")");
        control = new ControlClient(host, width, height, controlListener(generation));
        control.start();
    }

    /** Stops all workers and clears per-session state. Must be called on the UI thread. */
    private void stopSession() {
        ControlClient c = control;
        control = null;
        if (c != null) {
            c.stop();
        }
        VideoReceiver v = video;
        video = null;
        if (v != null) {
            v.stop();
        }
        releaseDecoder();
        streamInfo = null;
        streamWidth = 0;
        streamHeight = 0;
        streamFps = 0;
        decodedFrames.set(0);
        decoderDrops.set(0);
        resetStats();
    }

    private void disconnectSession(String reason) {
        manualDisconnect = true;
        ui.removeCallbacksAndMessages(null);
        ui.postDelayed(statusTick, STATUS_INTERVAL_MS);
        sessionGeneration++;
        stopSession();
        setState(reason);
        updateStatus();
    }

    private void handleLinkLost(int generation, String reason) {
        if (generation != sessionGeneration || control == null) {
            return;
        }
        sessionGeneration++;
        stopSession();
        setState(reason);
        updateStatus();
    }

    private ControlClient.Listener controlListener(final int generation) {
        return new ControlClient.Listener() {
            @Override
            public void onState(final ControlClient.State state, final String detail) {
                if (generation != sessionGeneration) {
                    return;
                }
                Log.i(TAG, "control " + state + ": " + detail);
                ui.post(() -> {
                    if (generation != sessionGeneration || control == null) {
                        return;
                    }
                    switch (state) {
                        case CONNECTING:
                            setState("connecting");
                            break;
                        case CONNECTED:
                            reconnectAttempts = 0;
                            setState("waiting for stream");
                            break;
                        case DISCONNECTED:
                        case ERROR:
                            stopSession();
                            setState(state == ControlClient.State.ERROR
                                    ? "error: " + detail : "disconnected");
                            if (!manualDisconnect && !isFinishing()
                                    && reconnectAttempts < 60) {
                                reconnectAttempts++;
                                Log.i(TAG, "reconnecting in 2s (attempt "
                                        + reconnectAttempts + ")");
                                ui.postDelayed(() -> {
                                    if (!manualDisconnect && !isFinishing()
                                            && surface != null && surface.isValid()) {
                                        connect();
                                    }
                                }, 2000);
                            }
                            break;
                        default:
                            break;
                    }
                    updateStatus();
                });
            }

            @Override
            public void onStreamInfo(final Wire.StreamInfo info) {
                if (generation != sessionGeneration) {
                    return;
                }
                ui.post(() -> handleStreamInfo(generation, info));
            }
        };
    }

    private void handleStreamInfo(int generation, Wire.StreamInfo info) {
        if (generation != sessionGeneration || control == null) {
            return;
        }
        streamInfo = info;
        streamWidth = info.width;
        streamHeight = info.height;
        streamFps = info.fps;
        Log.i(TAG, "STREAM_INFO " + info);
        surfaceView.setStreamAspect((float) info.width / info.height);
        ensureDecoder();
        H264Decoder d = decoder;
        if (d != null) {
            d.updateConfig(info.width, info.height, info.fps, info.codec, info.sps, info.pps);
        }
        setState("waiting for video");
        updateStatus();
        startVideo(generation);
    }

    private void startVideo(final int generation) {
        if (video != null) {
            return;
        }
        VideoReceiver.Listener listener = new VideoReceiver.Listener() {
            @Override
            public void onFirstPacket() {
                ui.post(() -> {
                    if (generation == sessionGeneration) {
                        setState("streaming");
                        updateStatus();
                    }
                });
            }

            @Override
            public void onMalformedPacket(String reason) {
                Log.w(TAG, reason);
            }

            @Override
            public void onError(String message, Throwable cause) {
                Log.e(TAG, message, cause);
                if (generation != sessionGeneration) {
                    return;
                }
                ui.post(() -> handleLinkLost(generation, "error: " + message));
            }

            @Override
            public void onAccessUnit(byte[] annexB, int frameId, boolean keyFrame) {
                if (generation != sessionGeneration) {
                    return;
                }
                H264Decoder d = decoder;
                if (d != null) {
                    d.offer(annexB, frameId, keyFrame);
                }
            }

            @Override
            public void onConfig(byte[] sps, byte[] pps) {
                if (generation != sessionGeneration) {
                    return;
                }
                ui.post(() -> applyConfigNals(generation, sps, pps));
            }

            @Override
            public void onFrameDropped(int frameId) {
                // A lost frame breaks the GOP: freeze until the next IDR and ask
                // the host for one (throttled), plus a NACK in case it still has it.
                H264Decoder d = decoder;
                if (d != null) {
                    d.onFrameLost();
                }
                long now = System.currentTimeMillis();
                ControlClient c = control;
                if (c != null && now - lastRecoveryRequestMs > 800) {
                    lastRecoveryRequestMs = now;
                    c.nackFrame(frameId);
                    c.requestKeyframe();
                }
            }
        };
        VideoReceiver receiver = new VideoReceiver(host, Wire.UDP_PORT, listener);
        video = receiver;
        receiver.start();
        Log.i(TAG, "UDP receiver started (probe " + host + ":" + Wire.UDP_PORT + ")");
    }

    private void applyConfigNals(int generation, byte[] sps, byte[] pps) {
        if (generation != sessionGeneration || streamInfo == null) {
            return;
        }
        byte[] newSps = sps != null ? sps : streamInfo.sps;
        byte[] newPps = pps != null ? pps : streamInfo.pps;
        if (Arrays.equals(newSps, streamInfo.sps) && Arrays.equals(newPps, streamInfo.pps)) {
            return;
        }
        Log.i(TAG, "in-band config update (SPS/PPS from UDP config frame)");
        streamInfo = new Wire.StreamInfo(streamInfo.width, streamInfo.height,
                streamInfo.fps, streamInfo.codec, newSps, newPps);
        H264Decoder d = decoder;
        if (d != null) {
            d.updateConfig(streamInfo.width, streamInfo.height, streamInfo.fps,
                    streamInfo.codec, newSps, newPps);
        }
    }

    private void ensureDecoder() {
        if (decoder != null || surface == null || !surface.isValid()) {
            return;
        }
        H264Decoder created = new H264Decoder(surface, decoderListener());
        Wire.StreamInfo info = streamInfo;
        if (info != null) {
            created.updateConfig(info.width, info.height, info.fps, info.codec, info.sps, info.pps);
        }
        decoder = created;
        created.start();
    }

    private void releaseDecoder() {
        H264Decoder d = decoder;
        decoder = null;
        if (d != null) {
            d.stopAndJoin();
        }
    }

    private H264Decoder.Listener decoderListener() {
        return new H264Decoder.Listener() {
            @Override
            public void onDecoderError(String message, Throwable error) {
                Log.w(TAG, message, error);
                ui.post(() -> {
                    if (control != null) {
                        setState("decoder error");
                        updateStatus();
                    }
                });
            }

            @Override
            public void onDecoderInfo(String message) {
                Log.i(TAG, message);
            }

            @Override
            public void onOutputSizeChanged(int width, int height) {
                Log.i(TAG, "decoder output " + width + "x" + height);
                ui.post(() -> {
                    // STREAM_INFO is authoritative; only use this while it is missing.
                    if (streamInfo == null && width > 0 && height > 0) {
                        surfaceView.setStreamAspect((float) width / height);
                    }
                });
            }

            @Override
            public void onFrameDecoded() {
                decodedFrames.incrementAndGet();
            }

            @Override
            public void onFramesDropped(int count) {
                decoderDrops.addAndGet(count);
            }
        };
    }

    /* ------------------------------------------------------------------ */
    /* Surface                                                             */
    /* ------------------------------------------------------------------ */

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        Log.i(TAG, "surface created");
        surface = holder.getSurface();
        releaseDecoder();
        if (control != null) {
            ensureDecoder();
        }
        if (autoConnectPending) {
            autoConnectPending = false;
            connect();
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        Log.i(TAG, "surface changed " + width + "x" + height);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        Log.i(TAG, "surface destroyed");
        releaseDecoder();
        surface = null;
    }

    /* ------------------------------------------------------------------ */
    /* Touch input                                                         */
    /* ------------------------------------------------------------------ */

    private boolean onSurfaceTouch(View view, MotionEvent event) {
        if (displayOnly) {
            // Act as a plain monitor: swallow the gesture, long-press opens settings.
            int act = event.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                ui.removeCallbacks(settingsPressAction);
                ui.postDelayed(settingsPressAction, ViewConfiguration.getLongPressTimeout());
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                ui.removeCallbacks(settingsPressAction);
            }
            return true;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchActive = true;
                touchMoved = false;
                touchWheel = false;
                touchRightSent = false;
                touchDownX = event.getX();
                touchDownY = event.getY();
                ui.removeCallbacks(longPressAction);
                view.requestFocus();
                sendMouseMove(event.getX(), event.getY());
                ui.postDelayed(longPressAction, ViewConfiguration.getLongPressTimeout());
                return true;

            case MotionEvent.ACTION_POINTER_DOWN:
                if (event.getPointerCount() >= 2) {
                    touchWheel = true;
                    touchMoved = true;
                    ui.removeCallbacks(longPressAction);
                    wheelLastY = averageY(event);
                    wheelAccumPx = 0f;
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                if (touchWheel) {
                    if (event.getPointerCount() < 2) {
                        return true;
                    }
                    float y = averageY(event);
                    wheelAccumPx += wheelLastY - y;
                    wheelLastY = y;
                    float notch = dp(WHEEL_NOTCH_DP);
                    while (wheelAccumPx >= notch) {
                        sendMouseWheel(120);
                        wheelAccumPx -= notch;
                    }
                    while (wheelAccumPx <= -notch) {
                        sendMouseWheel(-120);
                        wheelAccumPx += notch;
                    }
                    return true;
                }
                float dx = event.getX() - touchDownX;
                float dy = event.getY() - touchDownY;
                if (!touchMoved
                        && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) {
                    touchMoved = true;
                    ui.removeCallbacks(longPressAction);
                }
                sendMouseMove(event.getX(), event.getY());
                return true;

            case MotionEvent.ACTION_POINTER_UP:
                if (touchWheel && event.getPointerCount() <= 2) {
                    // One finger remains: finish the wheel gesture without a click.
                    touchWheel = false;
                    touchMoved = true;
                }
                return true;

            case MotionEvent.ACTION_UP:
                ui.removeCallbacks(longPressAction);
                if (!touchWheel && !touchRightSent && !touchMoved) {
                    sendMouseMove(event.getX(), event.getY());
                    sendMouseButton(Wire.BTN_LEFT, true);
                    sendMouseButton(Wire.BTN_LEFT, false);
                }
                touchActive = false;
                return true;

            case MotionEvent.ACTION_CANCEL:
                ui.removeCallbacks(longPressAction);
                touchActive = false;
                return true;

            default:
                return true;
        }
    }

    private float averageY(MotionEvent event) {
        int count = Math.min(2, event.getPointerCount());
        float sum = 0f;
        for (int i = 0; i < count; i++) {
            sum += event.getY(i);
        }
        return sum / Math.max(1, count);
    }

    private void sendMouseMove(float x, float y) {
        int width = surfaceView.getWidth();
        int height = surfaceView.getHeight();
        if (width <= 1 || height <= 1) {
            return;
        }
        int nx = clamp((int) Math.round(x * 65535.0 / (width - 1)), 0, 65535);
        int ny = clamp((int) Math.round(y * 65535.0 / (height - 1)), 0, 65535);
        ControlClient c = control;
        if (c != null) {
            c.sendMouseMove(nx, ny);
        }
    }

    private void sendMouseButton(int button, boolean down) {
        ControlClient c = control;
        if (c != null) {
            c.sendMouseButton(button, down);
        }
    }

    private void sendMouseWheel(int dy) {
        ControlClient c = control;
        if (c != null) {
            c.sendMouseWheel(dy);
        }
    }

    /* ------------------------------------------------------------------ */
    /* Hardware keys                                                       */
    /* ------------------------------------------------------------------ */

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (isDialogShowing() || displayOnly) {
            return super.dispatchKeyEvent(event);
        }
        int action = event.getAction();
        if ((action == KeyEvent.ACTION_DOWN || action == KeyEvent.ACTION_UP)
                && event.getKeyCode() != KeyEvent.KEYCODE_BACK) {
            ControlClient c = control;
            int scanCode = event.getScanCode();
            if (c != null && c.isConnected() && scanCode != 0) {
                if (action == KeyEvent.ACTION_DOWN) {
                    if (event.getRepeatCount() == 0) {
                        c.sendKey(scanCode, true);
                    }
                } else {
                    c.sendKey(scanCode, false);
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private boolean isDialogShowing() {
        return (settingsDialog != null && settingsDialog.isShowing())
                || (textDialog != null && textDialog.isShowing());
    }

    /* ------------------------------------------------------------------ */
    /* Settings / text dialogs                                             */
    /* ------------------------------------------------------------------ */

    private void showSettings() {
        if (settingsDialog != null && settingsDialog.isShowing()) {
            return;
        }
        if (textDialog != null && textDialog.isShowing()) {
            textDialog.dismiss();
        }
        final EditText hostInput = new EditText(this);
        hostInput.setSingleLine(true);
        hostInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);
        hostInput.setText(host);
        hostInput.setSelectAllOnFocus(true);
        hostInput.setHint(DEFAULT_HOST);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        content.setPadding(pad, dp(4), pad, 0);

        TextView label = new TextView(this);
        label.setText("Host (TCP 4711 / UDP 4712)");
        content.addView(label);
        content.addView(hostInput);

        final CheckBox displayOnlyBox = new CheckBox(this);
        displayOnlyBox.setText("Display only \u2014 tablet is just a monitor");
        displayOnlyBox.setChecked(displayOnly);
        content.addView(displayOnlyBox);

        Button textButton = new Button(this);
        textButton.setText("Send text\u2026");
        textButton.setOnClickListener(v -> showTextDialog());
        content.addView(textButton);

        TextView hint = new TextView(this);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hint.setTextColor(0xFFBBBBBB);
        hint.setPadding(0, dp(12), 0, 0);
        hint.setText("Display only: gestures are ignored (long-press opens settings)\n"
                + "Otherwise:\n"
                + "Tap: left click\n"
                + "Long-press: right click\n"
                + "Two-finger drag: wheel\n"
                + "Hardware keys are forwarded as evdev codes\n"
                + "Back leaves the app");
        content.addView(hint);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);

        settingsDialog = new AlertDialog.Builder(this)
                .setTitle("DScreen settings")
                .setView(scroll)
                .setPositiveButton("Connect", (dialog, which) -> {
                    saveHost(hostInput.getText().toString());
                    displayOnly = displayOnlyBox.isChecked();
                    prefs.edit().putBoolean(PREF_DISPLAY_ONLY, displayOnly).apply();
                    manualDisconnect = false;
                    reconnectAttempts = 0;
                    connect();
                })
                .setNegativeButton("Disconnect",
                        (dialog, which) -> disconnectSession("disconnected"))
                .setNeutralButton("Close", null)
                .create();
        settingsDialog.setOnShowListener(dialog -> {
            Window window = settingsDialog.getWindow();
            if (window != null) {
                window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
            }
        });
        settingsDialog.show();
    }

    private void saveHost(String value) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty()) {
            trimmed = DEFAULT_HOST;
        }
        host = trimmed;
        prefs.edit().putString(PREF_HOST, trimmed).apply();
    }

    private void showTextDialog() {
        if (textDialog != null && textDialog.isShowing()) {
            return;
        }
        if (settingsDialog != null && settingsDialog.isShowing()) {
            settingsDialog.dismiss();
        }
        final EditText input = new EditText(this);
        input.setHint("Text to send as UTF-8");
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(2);
        input.setMaxLines(6);
        input.setGravity(Gravity.TOP | Gravity.START);

        FrameLayout wrapper = new FrameLayout(this);
        int pad = dp(20);
        wrapper.setPadding(pad, dp(8), pad, 0);
        wrapper.addView(input, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));

        textDialog = new AlertDialog.Builder(this)
                .setTitle("Send text")
                .setView(wrapper)
                .setPositiveButton("Send", (dialog, which) -> {
                    String text = input.getText().toString();
                    ControlClient c = control;
                    if (c == null || !c.isConnected()) {
                        toast("Not connected");
                        return;
                    }
                    if (!text.isEmpty()) {
                        c.sendText(text);
                    }
                })
                .setNegativeButton("Cancel", null)
                .create();
        textDialog.setOnShowListener(dialog -> {
            input.requestFocus();
            Window window = textDialog.getWindow();
            if (window != null) {
                window.setSoftInputMode(
                        WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
            }
        });
        textDialog.show();
    }

    /* ------------------------------------------------------------------ */
    /* Status bar                                                          */
    /* ------------------------------------------------------------------ */

    private void setState(String state) {
        stateText = state;
        updateStatus();
    }

    private void updateStats() {
        long now = SystemClock.elapsedRealtime();
        VideoReceiver v = video;
        long bytes = v != null ? v.getBytes() : 0;
        int frames = decodedFrames.get();
        if (statsTickMs == 0) {
            statsTickMs = now;
            statsBytesBase = bytes;
            statsFramesBase = frames;
            return;
        }
        long dt = now - statsTickMs;
        if (dt < 200) {
            return;
        }
        long deltaBytes = Math.max(0, bytes - statsBytesBase);
        int deltaFrames = Math.max(0, frames - statsFramesBase);
        measuredFps = deltaFrames * 1000f / dt;
        measuredKbps = deltaBytes * 8f / dt;
        statsTickMs = now;
        statsBytesBase = bytes;
        statsFramesBase = frames;
    }

    private void resetStats() {
        statsTickMs = 0;
        statsBytesBase = 0;
        statsFramesBase = 0;
        measuredFps = 0f;
        measuredKbps = 0f;
    }

    private void updateStatus() {
        if (statusView == null) {
            return;
        }
        VideoReceiver v = video;
        long drops = decoderDrops.get() + (v != null ? v.getDroppedFrames() : 0);
        StringBuilder sb = new StringBuilder(96);
        sb.append(stateText.toUpperCase(Locale.US));
        sb.append("  ").append(host);
        if (streamWidth > 0 && streamHeight > 0) {
            sb.append("  ").append(streamWidth).append('x').append(streamHeight);
            if (streamFps > 0) {
                sb.append('@').append(streamFps);
            }
        } else {
            sb.append("  -");
        }
        sb.append(String.format(Locale.US, "  %.0ffps", measuredFps));
        float mbps = measuredKbps / 1024f;
        if (measuredKbps >= 1024f) {
            sb.append(String.format(Locale.US, "  %.1fMb/s", mbps));
        } else {
            sb.append(String.format(Locale.US, "  %.0fkb/s", measuredKbps));
        }
        sb.append("  drop ").append(drops);
        statusView.setText(sb.toString());
    }

    /* ------------------------------------------------------------------ */
    /* Helpers                                                             */
    /* ------------------------------------------------------------------ */

    private int dp(float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                value, getResources().getDisplayMetrics()));
    }

    private static int clamp(int value, int min, int max) {
        return value < min ? min : (value > max ? max : value);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
