package id.keydeck.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

/**
 * KeyDeck: turn the phone into a full keyboard + touchpad for the PC.
 *
 * Screen 1: QR scanner (native Camera + ZXing core) plus a manual URL field.
 * Screen 2: portrait deck with status header, mouse buttons, the streamed PC
 *           screen (ScreenStreamView, touch = absolute pointer input, with a
 *           fullscreen toggle) and the keyboard ({@link KeyboardPanel}) or the
 *           DECK page of combo buttons ({@link ComboPanel}).
 * Screen 3: the gamepad ({@link GamepadView}).
 *
 * This class owns the screens and the connection; the keyboard, audio
 * playback, frame decoding, settings and URL parsing live in their own
 * classes. Minimum supported version: Android 5.0 Lollipop (API 21).
 */
public class MainActivity extends Activity
        implements QrScannerView.Listener, ScreenStreamView.Listener, TouchpadView.Listener,
        GamepadView.Listener, View.OnClickListener, TextView.OnEditorActionListener,
        DeckBridge.Callback, ComboPanel.Host, SettingsDialog.Host, JpegFrameDecoder.Sink,
        H264Decoder.Listener, TextureView.SurfaceTextureListener {

    private static final int REQUEST_CAMERA = 1001;
    private static final long RECONNECT_DELAY_MS = 1500;
    /** Failed connects before the phone looks for the receiver on the LAN. */
    private static final int FAILS_BEFORE_SEARCH = 2;
    private static final int SEARCH_TIMEOUT_MS = 2500;
    /** H.264 frames must reach the screen this soon, or the phone uses JPEG. */
    private static final long VIDEO_WATCHDOG_MS = 4000;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private FrameLayout root;
    private FrameLayout scannerLayer;
    private LinearLayout deckLayer;
    private QrScannerView scannerView;
    private TextView scannerStatus;
    private EditText urlInput;
    private Button connectButton;

    private View statusDot;
    private TextView connectionStatus;
    private Button btnL;
    private Button btnR;
    private Button btnDrag;
    private Button settingsButton;
    private Button scannerSettingsButton;
    private Button pairButton;
    private LinearLayout headerBar;
    private LinearLayout mouseBar;
    private FrameLayout streamBox;
    private ScreenStreamView streamView;
    private TouchpadView touchpadView;
    private Button streamFullButton;
    private Button viewToggleButton;
    private Button combosButton;
    private Button modeButton;
    private FrameLayout gamepadLayer;
    private GamepadView gamepadView;
    private TextView gpStatus;
    private Button gpSwitchButton;
    private Button gpLayoutButton;
    private Button gpResetButton;
    private Button gpDoneButton;
    private LinearLayout audioBar;
    private Button audioButton;
    private Button audioOutButton;
    private KeyboardPanel keyboard;
    private ComboPanel combos;

    private TapFeedback feedback;
    private final AudioPlayer audioPlayer = new AudioPlayer();
    private final JpegFrameDecoder frameDecoder = new JpegFrameDecoder(this);
    /** Null when the phone has no H.264 decoder. */
    private H264Decoder videoDecoder;
    private TextureView videoView;
    private Surface videoSurface;
    /** H.264 chosen in settings (default on when the phone can decode it). */
    private boolean h264Wanted = true;
    /** H.264 failed in this session: JPEG until the app restarts. */
    private boolean h264Failed = false;
    private volatile boolean videoShown = false;
    private volatile int videoWidth;
    private volatile int videoHeight;
    private boolean videoPending = false;
    /** H.264 was asked for; late video messages after a switch are ignored. */
    private volatile boolean videoRequested = false;
    private final Runnable videoWatchdog = () -> {
        if (videoPending && !videoShown) onVideoError("no frame in time");
    };

    private float sensitivity = 1.6f;
    private boolean naturalScroll = true;
    private boolean dragOn = false;
    private boolean gamepadMode = false;
    private int lastGamepadMask = 0;
    private boolean streamFullscreen = false;
    private boolean streamMode = true;
    /** The DECK page is shown instead of the keyboard. */
    private boolean combosShown = false;
    private boolean audioOn = false;
    private boolean audioPhoneOnly = false;

    private DeckTransport client;
    private volatile boolean deckVisible = false;
    private boolean cameraRequested = false;
    private boolean autoTried = false;
    private boolean skipNextResumeConnect = false;
    private String lastHost = null;
    private int lastPort = PairingAddress.DEFAULT_PORT;
    private String lastToken = null;
    private int failedConnects = 0;
    private boolean searching = false;
    private final java.util.concurrent.ExecutorService finder =
            java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "keydeck-find");
                thread.setDaemon(true);
                return thread;
            });

    private final Runnable reconnectRunnable = () -> {
        if (!deckVisible) return;
        if (lastHost != null && lastToken != null) {
            connectSocket(lastHost, lastPort, lastToken);
        }
    };

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(withAppLanguage(base));
    }

    /** Applies the language chosen in settings, if any, on top of the phone's. */
    private static Context withAppLanguage(Context base) {
        String lang = Prefs.get(base).getString(Prefs.LANG, "");
        if (lang == null || lang.isEmpty()) return base;
        java.util.Locale locale = new java.util.Locale(lang);
        java.util.Locale.setDefault(locale);
        Configuration config = new Configuration(base.getResources().getConfiguration());
        config.setLocale(locale);
        return base.createConfigurationContext(config);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        SharedPreferences prefs = Prefs.get(this);
        sensitivity = Ui.clamp(prefs.getFloat(Prefs.SENS, 1.6f), 0.6f, 3.0f);
        naturalScroll = prefs.getBoolean(Prefs.NATURAL_SCROLL, true);
        streamMode = !"touchpad".equals(prefs.getString(Prefs.VIEW_MODE, "screen"));
        audioOn = "on".equals(prefs.getString(Prefs.AUDIO, "off"));
        audioPhoneOnly = prefs.getBoolean(Prefs.AUDIO_ONLY, false);
        combosShown = "combos".equals(prefs.getString(Prefs.INPUT, "keyboard"));
        gamepadMode = "gamepad".equals(prefs.getString(Prefs.MODE, "deck"));
        feedback = new TapFeedback(this);
        audioPlayer.setEnabled(audioOn);
        h264Wanted = !"jpeg".equals(prefs.getString(Prefs.VIDEO, "h264"));
        if (H264Decoder.supported()) videoDecoder = new H264Decoder(this);

        setContentView(buildUi());
        applyImmersive();
        handleIntent(getIntent());
    }

    /** Optional launch shortcut: am start -n id.keydeck.app/.MainActivity --es url http://host:port/?t=... */
    private void handleIntent(Intent intent) {
        if (intent == null) return;
        String url = intent.getStringExtra("url");
        if (url == null || url.trim().isEmpty()) return;
        PairingAddress address = PairingAddress.parse(url);
        if (address == null) return;
        connectToAddress(address);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    // ------------------------------------------------------------------
    // Building the screens
    // ------------------------------------------------------------------
    private int dp(float value) {
        return Ui.dp(this, value);
    }

    private Button makeButton(String text, int textColor, int backgroundColor, int strokeColor) {
        return Ui.button(this, text, textColor, backgroundColor, strokeColor, this);
    }

    private View buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Ui.COLOR_BG);

        buildScannerLayer();
        buildDeckLayer();
        buildGamepadLayer();

        return root;
    }

    private void buildScannerLayer() {
        scannerLayer = new FrameLayout(this);
        root.addView(scannerLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        scannerView = new QrScannerView(this);
        scannerLayer.addView(scannerView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        scannerView.setListener(this);

        TextView title = new TextView(this);
        title.setText("KeyDeck");
        title.setTextColor(Ui.COLOR_ACCENT);
        title.setTextSize(20);
        title.setLetterSpacing(0.18f);
        title.setGravity(Gravity.CENTER);
        title.setPadding(dp(14), dp(8), dp(14), dp(8));
        FrameLayout.LayoutParams titleLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        titleLp.topMargin = dp(14);
        scannerLayer.addView(title, titleLp);

        scannerSettingsButton = makeButton(getString(R.string.btn_settings), Ui.COLOR_TEXT,
                Ui.COLOR_PANEL_2, Ui.COLOR_BORDER);
        FrameLayout.LayoutParams gearLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        gearLp.topMargin = dp(16);
        gearLp.rightMargin = dp(14);
        scannerLayer.addView(scannerSettingsButton, gearLp);

        scannerStatus = new TextView(this);
        scannerStatus.setText(getString(R.string.scan_hint));
        scannerStatus.setTextColor(Ui.COLOR_TEXT);
        scannerStatus.setTextSize(13);
        scannerStatus.setGravity(Gravity.CENTER);
        scannerStatus.setPadding(dp(14), dp(8), dp(14), dp(8));
        scannerStatus.setBackground(Ui.roundedBox(this, 0xCC2D2D2D, 12, 0x66FED001));
        FrameLayout.LayoutParams statusLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        statusLp.topMargin = dp(58);
        scannerLayer.addView(scannerStatus, statusLp);

        LinearLayout bottomPanel = new LinearLayout(this);
        bottomPanel.setOrientation(LinearLayout.VERTICAL);
        bottomPanel.setPadding(dp(8), dp(6), dp(8), dp(8));
        bottomPanel.setBackground(Ui.roundedBox(this, Ui.COLOR_PANEL, 14, Ui.COLOR_BORDER));

        LinearLayout urlRow = new LinearLayout(this);
        urlRow.setOrientation(LinearLayout.HORIZONTAL);
        urlRow.setGravity(Gravity.CENTER_VERTICAL);

        urlInput = new EditText(this);
        urlInput.setSingleLine(true);
        urlInput.setHint(getString(R.string.url_hint));
        urlInput.setHintTextColor(0x669A9A9A);
        urlInput.setTextColor(Ui.COLOR_TEXT);
        urlInput.setTextSize(14);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        urlInput.setBackgroundColor(0x00000000);
        urlInput.setPadding(dp(8), dp(8), dp(8), dp(8));
        urlInput.setOnEditorActionListener(this);
        urlRow.addView(urlInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        connectButton = makeButton(getString(R.string.connect), Ui.COLOR_INK, Ui.COLOR_ACCENT, Ui.COLOR_ACCENT);
        urlRow.addView(connectButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        bottomPanel.addView(urlRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        panelLp.leftMargin = dp(16);
        panelLp.rightMargin = dp(16);
        panelLp.bottomMargin = dp(18);
        scannerLayer.addView(bottomPanel, panelLp);
    }

    private void buildDeckLayer() {
        deckLayer = new LinearLayout(this);
        deckLayer.setOrientation(LinearLayout.VERTICAL);
        deckLayer.setBackgroundColor(Ui.COLOR_BG);
        deckLayer.setPadding(dp(8), dp(6), dp(8), dp(6));
        deckLayer.setVisibility(View.GONE);
        root.addView(deckLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Header: status dot, text, screen/gamepad/settings/pair buttons.
        headerBar = new LinearLayout(this);
        headerBar.setOrientation(LinearLayout.HORIZONTAL);
        headerBar.setGravity(Gravity.CENTER_VERTICAL);
        headerBar.setPadding(dp(4), dp(2), dp(4), dp(6));

        statusDot = new View(this);
        statusDot.setBackground(Ui.dot(Ui.COLOR_BAD));
        headerBar.addView(statusDot, new LinearLayout.LayoutParams(dp(9), dp(9)));

        connectionStatus = new TextView(this);
        connectionStatus.setText(getString(R.string.status_connecting));
        connectionStatus.setTextColor(Ui.COLOR_MUTED);
        connectionStatus.setTextSize(12);
        connectionStatus.setPadding(dp(6), 0, dp(2), 0);
        connectionStatus.setSingleLine(true);
        connectionStatus.setEllipsize(android.text.TextUtils.TruncateAt.END);
        headerBar.addView(connectionStatus, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Screen stream on/off: gold while the PC screen is shown.
        viewToggleButton = makeButton(getString(R.string.btn_screen), Ui.COLOR_TEXT, Ui.COLOR_PANEL_2, Ui.COLOR_BORDER);
        Ui.addCompact(headerBar, viewToggleButton);
        // Combo buttons on/off: gold while they replace the keyboard.
        combosButton = makeButton(getString(R.string.btn_deck), Ui.COLOR_TEXT, Ui.COLOR_PANEL_2, Ui.COLOR_BORDER);
        Ui.addCompact(headerBar, combosButton);
        modeButton = makeButton(getString(R.string.btn_gamepad), Ui.COLOR_TEXT, Ui.COLOR_PANEL_2, Ui.COLOR_BORDER);
        Ui.addCompact(headerBar, modeButton);
        settingsButton = makeButton(getString(R.string.btn_settings), Ui.COLOR_TEXT, Ui.COLOR_PANEL_2, Ui.COLOR_BORDER);
        Ui.addCompact(headerBar, settingsButton);
        pairButton = makeButton(getString(R.string.btn_pair), Ui.COLOR_TEXT, Ui.COLOR_PANEL_2, Ui.COLOR_BORDER);
        Ui.addCompact(headerBar, pairButton);
        // Five buttons on a 360dp phone: keep room for the status text.
        for (Button button : new Button[]{viewToggleButton, combosButton, modeButton, settingsButton, pairButton}) {
            button.setPadding(dp(6), dp(6), dp(6), dp(6));
        }

        deckLayer.addView(headerBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Mouse bar.
        mouseBar = new LinearLayout(this);
        mouseBar.setOrientation(LinearLayout.HORIZONTAL);
        mouseBar.setGravity(Gravity.CENTER_VERTICAL);
        mouseBar.setPadding(0, 0, 0, dp(6));
        btnL = Ui.barButton(this, getString(R.string.btn_left_click), this);
        btnR = Ui.barButton(this, getString(R.string.btn_right_click), this);
        btnDrag = Ui.barButton(this, getString(R.string.btn_drag), this);
        mouseBar.addView(btnL, Ui.barButtonLp(this));
        mouseBar.addView(btnR, Ui.barButtonLp(this));
        mouseBar.addView(btnDrag, Ui.barButtonLp(this));
        deckLayer.addView(mouseBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Audio bar: stream PC audio, and route laptop audio to the phone only.
        audioBar = new LinearLayout(this);
        audioBar.setOrientation(LinearLayout.HORIZONTAL);
        audioBar.setGravity(Gravity.CENTER_VERTICAL);
        audioBar.setPadding(0, 0, 0, dp(6));
        audioButton = Ui.barButton(this, getString(R.string.btn_audio_off), this);
        audioButton.setTextSize(11);
        audioOutButton = Ui.barButton(this, getString(R.string.btn_out_both), this);
        audioOutButton.setTextSize(11);
        audioBar.addView(audioButton, Ui.barButtonLp(this));
        audioBar.addView(audioOutButton, Ui.barButtonLp(this));
        deckLayer.addView(audioBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        updateAudioButtons();

        // Top area: choose between streamed PC screen + touch input, or the touchpad.
        streamBox = new FrameLayout(this);

        streamView = new ScreenStreamView(this);
        streamView.setListener(this);
        streamBox.addView(streamView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // H.264 frames render on this surface, laid over the stream view's
        // picture area; it takes no touches, so they reach the stream view.
        // It stays laid out (a hidden TextureView gets no surface) and is
        // transparent until the first frame.
        videoView = new TextureView(this);
        videoView.setSurfaceTextureListener(this);
        videoView.setOpaque(false);
        videoView.setAlpha(0f);
        streamBox.addView(videoView, new FrameLayout.LayoutParams(0, 0));

        touchpadView = new TouchpadView(this);
        touchpadView.setListener(this);
        touchpadView.setSensitivity(sensitivity);
        streamBox.addView(touchpadView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        streamFullButton = makeButton(getString(R.string.btn_full), Ui.COLOR_TEXT, Ui.COLOR_PANEL_2, Ui.COLOR_BORDER);
        streamFullButton.setTextSize(11);
        streamFullButton.setPadding(dp(12), dp(4), dp(12), dp(4));
        FrameLayout.LayoutParams fullLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        fullLp.topMargin = dp(10);
        fullLp.rightMargin = dp(10);
        streamBox.addView(streamFullButton, fullLp);

        deckLayer.addView(streamBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        applyViewMode();

        keyboard = new KeyboardPanel(this, this);
        deckLayer.addView(keyboard.view(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        combos = new ComboPanel(this, this);
        deckLayer.addView(combos.view(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        applyInputArea();
    }

    private void buildGamepadLayer() {
        gamepadLayer = new FrameLayout(this);
        gamepadLayer.setBackgroundColor(Ui.COLOR_BG);
        gamepadLayer.setVisibility(View.GONE);
        root.addView(gamepadLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        gamepadView = new GamepadView(this);
        gamepadView.setListener(this);
        gamepadLayer.addView(gamepadView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(6), dp(4), dp(6), dp(4));
        bar.setBackground(Ui.roundedBox(this, 0xCC2D2D2D, 12, 0x66FED001));

        gpSwitchButton = makeButton(getString(R.string.btn_keydeck), Ui.COLOR_INK, Ui.COLOR_ACCENT, Ui.COLOR_ACCENT);
        bar.addView(gpSwitchButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        gpStatus = new TextView(this);
        gpStatus.setText(getString(R.string.status_connecting));
        gpStatus.setTextColor(Ui.COLOR_MUTED);
        gpStatus.setTextSize(12);
        gpStatus.setSingleLine(true);
        gpStatus.setPadding(dp(8), 0, dp(8), 0);
        bar.addView(gpStatus, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        gpLayoutButton = makeButton(getString(R.string.btn_layout), Ui.COLOR_TEXT, Ui.COLOR_PANEL_2, Ui.COLOR_BORDER);
        bar.addView(gpLayoutButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        gpResetButton = makeButton(getString(R.string.btn_reset), Ui.COLOR_BAD, Ui.COLOR_PANEL_2, Ui.COLOR_BORDER);
        gpResetButton.setVisibility(View.GONE);
        bar.addView(gpResetButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        gpDoneButton = makeButton(getString(R.string.btn_done), Ui.COLOR_OK, Ui.COLOR_PANEL_2, Ui.COLOR_BORDER);
        gpDoneButton.setVisibility(View.GONE);
        bar.addView(gpDoneButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        barLp.topMargin = dp(6);
        barLp.leftMargin = dp(8);
        barLp.rightMargin = dp(8);
        gamepadLayer.addView(bar, barLp);
    }

    // ------------------------------------------------------------------
    // Protocol wrappers (no-ops while disconnected)
    // ------------------------------------------------------------------
    @Override
    public void sendKey(int code, boolean down) {
        DeckTransport client = this.client;
        if (client != null) client.sendKey(code, down);
    }

    @Override
    public void runAction(String id) {
        DeckTransport client = this.client;
        if (client != null) client.sendAction(id);
    }

    private void sendMove(int dx, int dy) {
        DeckTransport client = this.client;
        if (client != null) client.sendMove(dx, dy);
    }

    private void sendButton(String name, boolean down) {
        DeckTransport client = this.client;
        if (client != null) client.sendButton(name, down);
    }

    private void click(String name) {
        sendButton(name, true);
        sendButton(name, false);
    }

    private void sendWheel(int steps) {
        DeckTransport client = this.client;
        if (client != null) client.sendWheel(steps);
    }

    private void sendReset() {
        DeckTransport client = this.client;
        if (client != null) client.sendReset();
    }

    private void sendGamepad(int mask, float analogX, float analogY) {
        DeckTransport client = this.client;
        if (client != null) client.sendGamepad(mask, analogX, analogY);
    }

    private boolean useH264() {
        return videoDecoder != null && h264Wanted && !h264Failed;
    }

    private void sendStream(boolean on) {
        DeckTransport client = this.client;
        if (client == null) return;
        boolean h264 = on && useH264();
        videoRequested = h264;
        client.sendStream(on, h264);
        mainHandler.removeCallbacks(videoWatchdog);
        videoPending = false;
        if (h264) {
            if (videoDecoder != null) videoDecoder.reset();
            mainHandler.postDelayed(videoWatchdog, VIDEO_WATCHDOG_MS);
        }
    }

    /** Clear the picture, JPEG or video. */
    private void clearStreamFrame() {
        if (streamView != null) {
            streamView.clearFrame();
            streamView.setVideoActive(false);
        }
        if (videoView != null) videoView.setAlpha(0f);
        videoShown = false;
        if (videoDecoder != null) videoDecoder.reset();
    }

    private void sendAudio(boolean on) {
        DeckTransport client = this.client;
        if (client != null) client.sendAudio(on);
    }

    private void sendAudioPhoneOnly(boolean on) {
        DeckTransport client = this.client;
        if (client != null) client.sendAudioPhoneOnly(on);
    }

    // ------------------------------------------------------------------
    // Listener callbacks
    // ------------------------------------------------------------------
    @Override
    public void onKeyTap() {
        feedback.tap();
    }

    @Override
    public void onQrScanned(String text) {
        PairingAddress address = PairingAddress.parse(text);
        if (address == null) {
            scannerStatus.setText(getString(R.string.invalid_qr));
            scannerView.stop();
            scannerView.start();
            return;
        }
        connectToAddress(address);
    }

    @Override
    public void onCameraError(String message) {
        if (scannerStatus != null) {
            scannerStatus.setText(getString(R.string.camera_error, message));
        }
    }

    @Override
    public void onMove(int dx, int dy) {
        if (!streamMode) sendMove(dx, dy);
    }

    @Override
    public void onLeftClick() {
        if (streamMode) return;
        // The click lifts a button locked by DRAG, so the lock ends with it.
        if (dragOn) setDrag(false);
        else click("l");
    }

    /** Tap and drag on the touchpad. */
    @Override
    public void onDragStart() {
        if (!streamMode && !dragOn) sendButton("l", true);
    }

    @Override
    public void onDragEnd() {
        // Released in every mode: the touchpad may be going away.
        if (!dragOn) sendButton("l", false);
    }

    @Override
    public void onRightClick() {
        if (!streamMode) click("r");
    }

    @Override
    public void onPointer(float x, float y, int down) {
        DeckTransport client = this.client;
        if (client != null) client.sendPointer(x, y, down);
    }

    @Override
    public void onGamepadState(int mask, float analogX, float analogY) {
        if (!gamepadMode) return;
        if ((mask & ~lastGamepadMask) != 0) feedback.tap();
        lastGamepadMask = mask;
        sendGamepad(mask, analogX, analogY);
    }

    @Override
    public void onEditingChanged(boolean editing) {
        if (gpLayoutButton != null) gpLayoutButton.setVisibility(editing ? View.GONE : View.VISIBLE);
        if (gpResetButton != null) gpResetButton.setVisibility(editing ? View.VISIBLE : View.GONE);
        if (gpDoneButton != null) gpDoneButton.setVisibility(editing ? View.VISIBLE : View.GONE);
    }

    @Override
    public void onRightClick(float x, float y) {
        DeckTransport client = this.client;
        if (client == null) return;
        client.sendPointer(x, y, -1);
        client.sendButton("r", true);
        client.sendButton("r", false);
    }

    @Override
    public void onScroll(int wheel) {
        // The views report the wheel turning with the fingers; natural scrolling
        // moves the content with them, so the wheel turns the other way.
        sendWheel(naturalScroll ? -wheel : wheel);
    }

    @Override
    public void onClick(View view) {
        feedback.tap();
        if (view == settingsButton || view == scannerSettingsButton) {
            SettingsDialog.show(this, feedback, this);
        } else if (view == connectButton) {
            connectManual();
        } else if (view == pairButton) {
            showScanner();
        } else if (view == streamFullButton) {
            setStreamFullscreen(!streamFullscreen);
        } else if (view == viewToggleButton) {
            setViewMode(!streamMode);
        } else if (view == combosButton) {
            setCombosShown(!combosShown);
        } else if (view == modeButton) {
            setGamepadMode(true);
        } else if (view == gpSwitchButton) {
            setGamepadMode(false);
        } else if (view == gpLayoutButton) {
            gamepadView.setEditing(true);
        } else if (view == gpResetButton) {
            gamepadView.resetLayout();
        } else if (view == gpDoneButton) {
            gamepadView.setEditing(false);
        } else if (view == audioButton) {
            setAudioOn(!audioOn);
        } else if (view == audioOutButton) {
            setAudioPhoneOnly(!audioPhoneOnly);
        } else if (view == btnL) {
            click("l");
        } else if (view == btnR) {
            click("r");
        } else if (view == btnDrag) {
            setDrag(!dragOn);
        }
    }

    @Override
    public boolean onEditorAction(TextView view, int actionId, KeyEvent event) {
        if (actionId == EditorInfo.IME_ACTION_GO) {
            connectManual();
            return true;
        }
        return false;
    }

    private void setDrag(boolean on) {
        if (dragOn == on) return;
        dragOn = on;
        sendButton("l", on);
        Ui.setBarButtonOn(btnDrag, on);
    }

    @Override
    public float sensitivity() {
        return sensitivity;
    }

    @Override
    public float setSensitivity(float value) {
        sensitivity = Ui.clamp(Math.round(value * 10f) / 10f, 0.6f, 3.0f);
        if (touchpadView != null) touchpadView.setSensitivity(sensitivity);
        Prefs.get(this).edit().putFloat(Prefs.SENS, sensitivity).apply();
        return sensitivity;
    }

    // ------------------------------------------------------------------
    // Audio stream + laptop audio routing
    // ------------------------------------------------------------------
    private void updateAudioButtons() {
        if (audioButton != null) {
            audioButton.setText(getString(audioOn ? R.string.btn_audio_on : R.string.btn_audio_off));
            Ui.setBarButtonOn(audioButton, audioOn);
        }
        if (audioOutButton != null) {
            audioOutButton.setText(getString(audioPhoneOnly ? R.string.btn_out_phone : R.string.btn_out_both));
            Ui.setBarButtonOn(audioOutButton, audioPhoneOnly);
        }
    }

    private void setAudioOn(boolean on) {
        audioOn = on;
        Prefs.get(this).edit().putString(Prefs.AUDIO, on ? "on" : "off").apply();
        updateAudioButtons();
        audioPlayer.setEnabled(on);
        DeckTransport client = this.client;
        if (client != null && deckVisible) {
            client.sendAudio(on);
            if (audioPhoneOnly) client.sendAudioPhoneOnly(on);
        }
    }

    private void setAudioPhoneOnly(boolean on) {
        audioPhoneOnly = on;
        Prefs.get(this).edit().putBoolean(Prefs.AUDIO_ONLY, on).apply();
        updateAudioButtons();
        DeckTransport client = this.client;
        if (client != null && deckVisible) client.sendAudioPhoneOnly(on);
    }

    /** Ask the PC display to match the phone aspect while fullscreen streaming. */
    private void sendDisplayFit() {
        DeckTransport client = this.client;
        if (client == null) return;
        if (streamMode && streamFullscreen) {
            Point size = new Point();
            getWindowManager().getDefaultDisplay().getRealSize(size);
            client.sendScreenFit(size.x, size.y);
        } else {
            client.sendScreenFit(0, 0);
        }
    }

    // ------------------------------------------------------------------
    // Permissions (runtime permission only exists on Android 6.0+)
    // ------------------------------------------------------------------
    private boolean hasCameraPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        return checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** A file picked for a DECK profile export or import. */
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != ComboPanel.REQUEST_EXPORT && requestCode != ComboPanel.REQUEST_IMPORT) return;
        if (resultCode == RESULT_OK && data != null && data.getData() != null) {
            combos.onFilePicked(requestCode, data.getData());
        }
    }

    private void startScannerIfPossible() {
        if (deckVisible) return;
        if (hasCameraPermission()) {
            scannerView.start();
        } else if (!cameraRequested && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            cameraRequested = true;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST_CAMERA);
        } else {
            scannerStatus.setText(getString(R.string.camera_denied));
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_CAMERA) return;
        boolean granted = grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (granted) {
            scannerStatus.setText(getString(R.string.scan_hint));
            if (!deckVisible) scannerView.start();
        } else {
            scannerStatus.setText(getString(R.string.camera_denied));
        }
    }

    // ------------------------------------------------------------------
    // Connection
    // ------------------------------------------------------------------
    private void connectManual() {
        PairingAddress address = PairingAddress.parse(urlInput.getText().toString());
        if (address == null) {
            Toast.makeText(this, R.string.enter_valid_url, Toast.LENGTH_SHORT).show();
            return;
        }
        connectToAddress(address);
    }

    private void connectToAddress(PairingAddress address) {
        failedConnects = 0;
        lastHost = address.host;
        lastPort = address.port;
        lastToken = address.token;
        Prefs.get(this).edit().putString(Prefs.SERVER, address.url()).apply();
        showDeck();
        if (streamView != null) streamView.setHint(getString(R.string.status_connecting));
        connectSocket(address.host, address.port, address.token);
    }

    private void shutdownClient() {
        DeckTransport old = client;
        client = null;
        if (old != null) old.shutdown();
    }

    private void connectSocket(final String host, final int port, final String token) {
        mainHandler.removeCallbacks(reconnectRunnable);
        skipNextResumeConnect = true;
        shutdownClient();
        DeckSocketClient socketClient = new DeckSocketClient(new DeckBridge(this));
        client = socketClient;
        setStatus(getString(R.string.status_connecting), Ui.COLOR_WARN);
        socketClient.connect(host, port, token);
    }

    @Override
    public void onSocketOpen() {
        mainHandler.post(() -> {
            if (client == null) return;
            failedConnects = 0;
            // A macro started while offline must not begin halfway through.
            combos.releaseAll();
            setStatus(getString(R.string.status_connected), Ui.COLOR_OK);
            client.sendReset();
            // Older receivers ignore this, and the feature stays hidden.
            combos.setActions(PcActions.NONE);
            client.sendActionList();
            if (gamepadMode && gamepadView != null) {
                client.sendGamepad(gamepadView.getStateMask(),
                        gamepadView.getAnalogX(), gamepadView.getAnalogY());
            } else if (streamMode) {
                sendStream(true);
                if (streamView != null) streamView.setHint(getString(R.string.stream_starting));
            }
            if (!gamepadMode && audioOn) {
                client.sendAudio(true);
                if (audioPhoneOnly) client.sendAudioPhoneOnly(true);
            }
            if (streamFullscreen) {
                sendDisplayFit();
            }
        });
    }

    @Override
    public void onSocketClosed(String reason) {
        mainHandler.post(() -> {
            if (!deckVisible) return;
            combos.setActions(PcActions.NONE);
            releaseHeldKeys();
            if (touchpadView != null) touchpadView.cancelGesture();
            setDrag(false);
            frameDecoder.reset();
            audioPlayer.stop();
            if (DeckSocketClient.REASON_PAIRING_REJECTED.equals(reason)) {
                lastHost = null;
                lastToken = null;
                Prefs.get(this).edit().remove(Prefs.SERVER).apply();
                Toast.makeText(this, R.string.pairing_rejected, Toast.LENGTH_LONG).show();
                showScanner();
                return;
            }
            int status = R.string.status_retrying;
            boolean unreachable = false;
            if (DeckSocketClient.REASON_BUSY.equals(reason)) {
                status = R.string.status_busy;
            } else if (DeckSocketClient.REASON_OLD_RECEIVER.equals(reason)) {
                status = R.string.status_old_receiver;
            } else {
                unreachable = true;
            }
            setStatus(getString(status), Ui.COLOR_BAD);
            if (streamView != null) {
                streamView.cancelGesture();
                clearStreamFrame();
                streamView.setHint(getString(R.string.stream_disconnected));
            }
            if (unreachable && ++failedConnects >= FAILS_BEFORE_SEARCH
                    && (failedConnects - FAILS_BEFORE_SEARCH) % 3 == 0) {
                searchForReceiver();
            } else {
                mainHandler.postDelayed(reconnectRunnable, RECONNECT_DELAY_MS);
            }
        });
    }

    /**
     * The saved address stopped answering: ask the LAN whether the paired
     * receiver moved (new IP, new port). Reconnects either way.
     */
    private void searchForReceiver() {
        final String token = lastToken;
        final int port = lastPort;
        if (searching || token == null) {
            mainHandler.postDelayed(reconnectRunnable, RECONNECT_DELAY_MS);
            return;
        }
        searching = true;
        setStatus(getString(R.string.status_searching), Ui.COLOR_WARN);
        try {
            finder.execute(() -> {
                final ReceiverFinder.Found found =
                        ReceiverFinder.find(SecureChannel.tokenBytes(token), port, SEARCH_TIMEOUT_MS);
                mainHandler.post(() -> {
                    searching = false;
                    if (!deckVisible || !token.equals(lastToken)) return;
                    if (found != null) {
                        lastHost = found.host;
                        lastPort = found.port;
                        Prefs.get(this).edit().putString(Prefs.SERVER,
                                new PairingAddress(found.host, found.port, token).url()).apply();
                        connectSocket(found.host, found.port, token);
                    } else {
                        setStatus(getString(R.string.status_retrying), Ui.COLOR_BAD);
                        mainHandler.postDelayed(reconnectRunnable, RECONNECT_DELAY_MS);
                    }
                });
            });
        } catch (RuntimeException exc) {
            searching = false;
            mainHandler.postDelayed(reconnectRunnable, RECONNECT_DELAY_MS);
        }
    }

    @Override
    public void onServerMessage(String text) {
        if (text == null || !text.startsWith("{")) return;
        try {
            JSONObject message = new JSONObject(text);
            String type = message.optString("t");
            if ("al".equals(type)) {
                final PcActions actions = PcActions.fromMessage(message);
                mainHandler.post(() -> combos.setActions(actions));
            } else if ("xr".equals(type)) {
                final String error = message.optInt("ok") == 1 ? null : message.optString("e");
                mainHandler.post(() -> combos.onActionResult(error));
            } else if ("a".equals(type)) {
                audioPlayer.enqueue(message.optInt("r", 16000), message.optString("d"));
            } else if ("f".equals(type)) {
                frameDecoder.submit(message.optString("d"),
                        message.optInt("w", 0), message.optInt("h", 0));
            } else if ("v".equals(type) && videoDecoder != null && videoRequested) {
                videoPending = true;
                videoDecoder.submit(message.optString("d"),
                        message.optInt("w", 0), message.optInt("h", 0));
            }
        } catch (Exception ignored) {
        }
    }

    /** A decoded screen frame (decoder thread). */
    @Override
    public void onFrame(final Bitmap bitmap, final int width, final int height) {
        mainHandler.post(() -> {
            if (videoShown) {
                // The receiver went back to JPEG.
                if (videoView != null) videoView.setAlpha(0f);
                if (streamView != null) streamView.setVideoActive(false);
                videoShown = false;
            }
            if (streamView != null && deckVisible) {
                streamView.setAspect(width, height);
                streamView.setFrame(bitmap);
            } else {
                bitmap.recycle();
            }
        });
    }

    // ------------------------------------------------------------------
    // H.264 video
    // ------------------------------------------------------------------
    @Override
    public void onVideoFrame(final int width, final int height) {
        // Decoder thread: only the first frame and size changes need the UI.
        if (videoShown && width == videoWidth && height == videoHeight) return;
        videoWidth = width;
        videoHeight = height;
        mainHandler.post(() -> {
            if (!deckVisible || !streamMode || streamView == null) return;
            streamView.setAspect(width, height);
            if (videoShown) return;
            videoShown = true;
            mainHandler.removeCallbacks(videoWatchdog);
            streamView.clearFrame();
            streamView.setVideoActive(true);
            videoView.setAlpha(1f);
        });
    }

    /** H.264 does not work here: show JPEG for the rest of the session. */
    @Override
    public void onVideoError(final String why) {
        mainHandler.post(() -> {
            if (h264Failed) return;
            h264Failed = true;
            mainHandler.removeCallbacks(videoWatchdog);
            clearStreamFrame();
            if (videoDecoder != null) {
                videoDecoder.release();
                videoDecoder = null;
            }
            Toast.makeText(this, R.string.video_fallback, Toast.LENGTH_SHORT).show();
            if (deckVisible && streamMode && !gamepadMode) sendStream(true);
        });
    }

    @Override
    public void onFrameRect(Rect rect) {
        if (videoView == null) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) videoView.getLayoutParams();
        if (lp.width == rect.width() && lp.height == rect.height()
                && lp.leftMargin == rect.left && lp.topMargin == rect.top) {
            return;
        }
        lp.width = rect.width();
        lp.height = rect.height();
        lp.leftMargin = rect.left;
        lp.topMargin = rect.top;
        lp.gravity = Gravity.TOP | Gravity.START;
        videoView.setLayoutParams(lp);
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        videoSurface = new Surface(texture);
        if (videoDecoder != null) videoDecoder.setSurface(videoSurface);
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        if (videoDecoder != null) videoDecoder.setSurface(null);
        if (videoSurface != null) videoSurface.release();
        videoSurface = null;
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture texture) {
    }

    @Override
    public boolean h264Available() {
        return videoDecoder != null;
    }

    @Override
    public boolean naturalScroll() {
        return naturalScroll;
    }

    @Override
    public void setNaturalScroll(boolean on) {
        naturalScroll = on;
        Prefs.get(this).edit().putBoolean(Prefs.NATURAL_SCROLL, on).apply();
    }

    @Override
    public boolean h264() {
        return h264Wanted;
    }

    @Override
    public void setH264(boolean on) {
        if (h264Wanted == on) return;
        h264Wanted = on;
        Prefs.get(this).edit().putString(Prefs.VIDEO, on ? "h264" : "jpeg").apply();
        if (deckVisible && streamMode && !gamepadMode && client != null) {
            clearStreamFrame();
            sendStream(true);
        }
    }

    private void setStatus(String text, int dotColor) {
        int textColor = dotColor == Ui.COLOR_OK ? Ui.COLOR_MUTED : dotColor;
        if (connectionStatus != null) {
            connectionStatus.setText(text);
            connectionStatus.setTextColor(textColor);
        }
        if (gpStatus != null) {
            gpStatus.setText(text);
            gpStatus.setTextColor(textColor);
        }
        if (statusDot != null) {
            statusDot.setBackground(Ui.dot(dotColor));
        }
    }

    // ------------------------------------------------------------------
    // Screen switching
    // ------------------------------------------------------------------
    /**
     * Toggle fullscreen stream: hides the header, mouse bar and keyboard,
     * and follows the phone rotation (portrait or landscape). Touch on the
     * stream is sent as absolute pointer clicks.
     */
    private void setStreamFullscreen(boolean on) {
        streamFullscreen = on;
        int visibility = on ? View.GONE : View.VISIBLE;
        if (headerBar != null) headerBar.setVisibility(visibility);
        if (mouseBar != null) mouseBar.setVisibility(visibility);
        if (audioBar != null) audioBar.setVisibility(visibility);
        applyInputArea();
        if (streamFullButton != null) {
            streamFullButton.setText(getString(on ? R.string.btn_exit : R.string.btn_full));
        }
        applyViewMode();
        if (deckVisible && client != null) {
            sendDisplayFit();
        }
        setOrientation(on ? ActivityInfo.SCREEN_ORIENTATION_SENSOR
                : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        if (on) {
            releaseHeldKeys();
            hideKeyboard();
        }
        applyImmersive();
    }

    /** Show the stream or the touchpad in the top area, depending on streamMode. */
    private void applyViewMode() {
        if (streamView != null) {
            streamView.setVisibility(streamMode ? View.VISIBLE : View.GONE);
        }
        if (touchpadView != null) {
            touchpadView.setVisibility(streamMode ? View.GONE : View.VISIBLE);
        }
        if (streamFullButton != null) {
            streamFullButton.setVisibility(streamMode && !streamFullscreen
                    ? View.VISIBLE : View.GONE);
        }
        if (viewToggleButton != null) setHeaderButtonOn(viewToggleButton, streamMode);
    }

    /** Gold when on, like the bar buttons. */
    private void setHeaderButtonOn(Button button, boolean on) {
        button.setBackground(Ui.roundedBox(this, on ? Ui.COLOR_ACCENT : Ui.COLOR_PANEL_2, 8,
                on ? Ui.COLOR_ACCENT : Ui.COLOR_BORDER));
        button.setTextColor(on ? Ui.COLOR_INK : Ui.COLOR_TEXT);
    }

    /** Show the keyboard or the DECK page at the bottom; neither in fullscreen. */
    private void applyInputArea() {
        keyboard.view().setVisibility(!streamFullscreen && !combosShown ? View.VISIBLE : View.GONE);
        combos.view().setVisibility(!streamFullscreen && combosShown ? View.VISIBLE : View.GONE);
        setHeaderButtonOn(combosButton, combosShown);
    }

    /** Swap the keyboard for the DECK page and back. Nothing stays held. */
    private void setCombosShown(boolean on) {
        if (combosShown == on) return;
        releaseHeldKeys();
        keyboard.releaseModifiers();
        combos.setEditing(false);
        combosShown = on;
        applyInputArea();
        Prefs.get(this).edit().putString(Prefs.INPUT, on ? "combos" : "keyboard").apply();
    }

    private void releaseHeldKeys() {
        keyboard.releaseAllHeld();
        combos.releaseAll();
    }

    /** Switch the top area between screen stream (true) and touchpad (false). */
    private void setViewMode(boolean screen) {
        if (streamMode == screen) return;
        streamMode = screen;
        if (!screen) {
            if (streamFullscreen) setStreamFullscreen(false);
            if (streamView != null) {
                streamView.cancelGesture();
                clearStreamFrame();
            }
            sendStream(false);
        } else {
            if (touchpadView != null) touchpadView.cancelGesture();
            if (streamView != null) streamView.setHint(getString(R.string.stream_starting));
            if (deckVisible && client != null) sendStream(true);
        }
        applyViewMode();
        Prefs.get(this).edit().putString(Prefs.VIEW_MODE, screen ? "screen" : "touchpad").apply();
    }

    private void setOrientation(int orientation) {
        try {
            setRequestedOrientation(orientation);
        } catch (Exception ignored) {
        }
    }

    /** Switch between the KeyDeck keyboard/touchpad and the Gamepad mid-session. */
    private void setGamepadMode(boolean on) {
        if (gamepadMode == on) return;
        gamepadMode = on;
        Prefs.get(this).edit().putString(Prefs.MODE, on ? "gamepad" : "deck").apply();
        if (on) {
            releaseHeldKeys();
            if (streamFullscreen) setStreamFullscreen(false);
            if (streamView != null) {
                streamView.cancelGesture();
                clearStreamFrame();
            }
            if (touchpadView != null) touchpadView.cancelGesture();
            sendStream(false);
            sendAudio(false);
            if (audioPhoneOnly) sendAudioPhoneOnly(false);
            audioPlayer.stop();
            sendReset();
            if (gamepadView != null) {
                gamepadView.setEditing(false);
                gamepadView.clearInput();
            }
            if (deckLayer != null) deckLayer.setVisibility(View.GONE);
            if (gamepadLayer != null) gamepadLayer.setVisibility(View.VISIBLE);
            setOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            applyImmersive();
        } else {
            if (gamepadView != null) {
                gamepadView.setEditing(false);
                gamepadView.clearInput();
            }
            sendGamepad(0, 0f, 0f);
            if (gamepadLayer != null) gamepadLayer.setVisibility(View.GONE);
            if (deckLayer != null) deckLayer.setVisibility(View.VISIBLE);
            setOrientation(streamFullscreen
                    ? ActivityInfo.SCREEN_ORIENTATION_SENSOR
                    : ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
            if (deckVisible && client != null) {
                if (streamMode) {
                    sendStream(true);
                    if (streamView != null) streamView.setHint(getString(R.string.stream_starting));
                }
                if (audioOn) {
                    sendAudio(true);
                    if (audioPhoneOnly) sendAudioPhoneOnly(true);
                }
            }
            applyImmersive();
        }
    }

    private void showDeck() {
        hideKeyboard();
        scannerView.stop();
        scannerLayer.setVisibility(View.GONE);
        deckVisible = true;
        if (gamepadMode) {
            deckLayer.setVisibility(View.GONE);
            if (gamepadLayer != null) gamepadLayer.setVisibility(View.VISIBLE);
            setOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        } else {
            if (gamepadLayer != null) gamepadLayer.setVisibility(View.GONE);
            deckLayer.setVisibility(View.VISIBLE);
        }
        applyImmersive();
    }

    private void showScanner() {
        deckVisible = false;
        mainHandler.removeCallbacks(reconnectRunnable);
        releaseHeldKeys();
        if (streamView != null) streamView.cancelGesture();
        if (touchpadView != null) touchpadView.cancelGesture();
        sendStream(false);
        if (streamFullscreen) setStreamFullscreen(false);
        clearStreamFrame();
        sendAudio(false);
        audioPlayer.stop();
        setDrag(false);
        if (gamepadView != null) {
            gamepadView.setEditing(false);
            gamepadView.clearInput();
        }
        shutdownClient();
        deckLayer.setVisibility(View.GONE);
        if (gamepadLayer != null) gamepadLayer.setVisibility(View.GONE);
        setOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        scannerLayer.setVisibility(View.VISIBLE);
        urlInput.clearFocus();
        hideKeyboard();
        scannerStatus.setText(getString(R.string.scan_hint));
        applyImmersive();
        startScannerIfPossible();
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm == null) return;
        View focused = getCurrentFocus();
        if (focused != null) {
            imm.hideSoftInputFromWindow(focused.getWindowToken(), 0);
        }
    }

    // ------------------------------------------------------------------
    // Activity lifecycle
    // ------------------------------------------------------------------
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyImmersive();
        if (deckVisible && streamFullscreen) {
            mainHandler.postDelayed(this::sendDisplayFit, 250);
        }
    }

    @Override
    public void onBackPressed() {
        if (deckVisible && gamepadMode) {
            setGamepadMode(false);
        } else if (deckVisible && !streamFullscreen && combosShown && combos.isEditing()) {
            combos.setEditing(false);
        } else if (deckVisible && streamFullscreen) {
            setStreamFullscreen(false);
        } else if (deckVisible) {
            showScanner();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersive();
        if (deckVisible) {
            if (lastHost != null && lastToken != null) {
                if (skipNextResumeConnect) {
                    skipNextResumeConnect = false;
                } else {
                    reconnectRunnable.run();
                }
            }
        } else if (!autoTried) {
            autoTried = true;
            PairingAddress saved = PairingAddress.parse(Prefs.get(this).getString(Prefs.SERVER, null));
            if (saved != null) {
                connectToAddress(saved);
            } else {
                startScannerIfPossible();
            }
        } else {
            startScannerIfPossible();
        }
    }

    @Override
    protected void onPause() {
        // Only a connect made right before the next onResume may skip its reconnect.
        skipNextResumeConnect = false;
        scannerView.stop();
        releaseHeldKeys();
        if (streamView != null) streamView.cancelGesture();
        if (touchpadView != null) touchpadView.cancelGesture();
        sendStream(false);
        sendAudio(false);
        if (audioPhoneOnly) sendAudioPhoneOnly(false);
        audioPlayer.stop();
        if (gamepadView != null) gamepadView.clearInput();
        if (gamepadMode) sendGamepad(0, 0f, 0f);
        setDrag(false);
        sendReset();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(reconnectRunnable);
        sendStream(false);
        sendAudio(false);
        if (gamepadView != null) gamepadView.clearInput();
        shutdownClient();
        finder.shutdownNow();
        frameDecoder.shutdown();
        audioPlayer.shutdown();
        mainHandler.removeCallbacks(videoWatchdog);
        if (videoDecoder != null) videoDecoder.release();
        clearStreamFrame();
        if (scannerView != null) scannerView.release();
        super.onDestroy();
    }

    // ------------------------------------------------------------------
    // Fullscreen immersive mode (supported since API 19)
    // ------------------------------------------------------------------
    /**
     * Hide the status bar only. The bottom navigation bar stays visible and
     * the system reserves its space, so the keyboard row is never covered.
     */
    @SuppressWarnings("deprecation")
    private void applyImmersive() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_FULLSCREEN);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersive();
    }
}
