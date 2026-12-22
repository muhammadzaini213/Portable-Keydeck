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
import android.graphics.BitmapFactory;
import android.graphics.Point;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.app.AlertDialog;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.util.Base64;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * KeyDeck: turn the phone into a full keyboard + touchpad for the PC.
 *
 * Screen 1: QR scanner (native Camera + ZXing core) plus a manual URL field.
 * Screen 2: portrait deck with status header, mouse buttons, the streamed PC
 *           screen (ScreenStreamView, touch = absolute pointer input, with a
 *           fullscreen toggle) and a native keyboard built from Android Button
 *           widgets. Input goes to the KeyDeck receiver as JSON text frames over
 *           WebSocket.
 *
 * Minimum supported version: Android 5.0 Lollipop (API 21).
 */
public class MainActivity extends Activity
        implements QrScannerView.Listener, ScreenStreamView.Listener, TouchpadView.Listener,
        GamepadView.Listener, View.OnClickListener, TextView.OnEditorActionListener,
        DeckBridge.Callback {

    private static final int REQUEST_CAMERA = 1001;
    private static final int DEFAULT_PORT = 8090;
    private static final long RECONNECT_DELAY_MS = 1500;

    private static final String PREFS = "keydeck";
    private static final String PREF_SERVER = "server";
    private static final String PREF_SENS = "sens";
    private static final String PREF_VIEW_MODE = "view_mode";
    private static final String PREF_AUDIO = "audio";
    private static final String PREF_AUDIO_ONLY = "audio_only";
    private static final String PREF_MODE = "mode";

    private static final String PREF_SOUND = "feedback_sound";
    private static final String PREF_VIBRATE = "feedback_vibrate";
    /** "" follows the phone language; otherwise "en" or "in". */
    private static final String PREF_LANG = "language";

    private static final int COLOR_BG = 0xFF1B1B1B;
    private static final int COLOR_PANEL = 0xFF2D2D2D;
    private static final int COLOR_PANEL_2 = 0xFF3A3A3A;
    private static final int COLOR_BORDER = 0xFF4A4A4A;
    private static final int COLOR_ACCENT = 0xFFFED001;
    private static final int COLOR_ACCENT_BG = 0xFF3A3200;
    private static final int COLOR_ACCENT_BORDER = 0xFF7A6600;
    private static final int COLOR_TEXT = 0xFFF2F2F2;
    private static final int COLOR_MUTED = 0xFF9A9A9A;
    private static final int COLOR_INK = 0xFF1A1A00;
    private static final int COLOR_OK = 0xFFFED001;
    private static final int COLOR_WARN = 0xFFFED001;
    private static final int COLOR_BAD = 0xFF9A9A9A;

    private static final int KIND_KEY = 0;
    private static final int KIND_MOD = 1;
    private static final int KIND_REPEAT = 2;
    private static final int KIND_ACTION = 3;
    private static final int KIND_LAYER = 4;
    private static final int KIND_FN = 5;

    private static final int KEY_LEFTSHIFT = 42;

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
    private TextView sensValue;
    private Button btnL;
    private Button settingsButton;
    private Button scannerSettingsButton;
    private boolean feedbackSound = false;
    private boolean feedbackVibrate = true;
    private int lastGamepadMask = 0;
    private AudioManager audioManager;
    private Vibrator vibrator;
    private Button btnR;
    private Button btnDrag;
    private Button pairButton;
    private LinearLayout headerBar;
    private LinearLayout mouseBar;
    private FrameLayout streamBox;
    private ScreenStreamView streamView;
    private TouchpadView touchpadView;
    private Button streamFullButton;
    private Button viewToggleButton;
    private Button modeButton;
    private FrameLayout gamepadLayer;
    private GamepadView gamepadView;
    private TextView gpStatus;
    private Button gpSwitchButton;
    private Button gpLayoutButton;
    private Button gpResetButton;
    private Button gpDoneButton;
    private boolean gamepadMode = false;
    private LinearLayout audioBar;
    private Button audioButton;
    private Button audioOutButton;
    private LinearLayout keyboardBox;
    private boolean streamFullscreen = false;
    private boolean streamMode = true;
    private boolean audioOn = false;
    private boolean audioPhoneOnly = false;
    private AudioTrack audioTrack;
    private int audioRate = 0;
    private final AtomicInteger audioPending = new AtomicInteger(0);
    private final ExecutorService audioExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "keydeck-audio-out");
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService frameDecoder = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "keydeck-frame");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean frameBusy = new AtomicBoolean(false);

    private DeckTransport client;
    private volatile boolean deckVisible = false;
    private boolean cameraRequested = false;
    private boolean autoTried = false;
    private boolean skipNextResumeConnect = false;
    private String lastHost = null;
    private int lastPort = DEFAULT_PORT;
    private String lastToken = null;

    /** Validated server address from a pairing URL or QR code. */
    private static final class ServerAddress {
        final String host;
        final int port;
        final String token;

        ServerAddress(String host, int port, String token) {
            this.host = host;
            this.port = port;
            this.token = token;
        }

        String url() {
            return "http://" + host + ":" + port + "/?t=" + token;
        }
    }

    private float sensitivity = 1.6f;
    private boolean dragOn = false;

    private final Map<String, Boolean> mods = new HashMap<>();
    private final Map<String, Button> modButtons = new HashMap<>();
    private final Map<Integer, Boolean> autoShiftKeys = new HashMap<>();
    private final Map<Button, HeldKey> held = new HashMap<>();
    private String layer = "abc";
    private boolean fnOn = false;

    private final Runnable reconnectRunnable = () -> {
        if (!deckVisible) return;
        if (lastHost != null && lastToken != null) {
            connectSocket(lastHost, lastPort, lastToken);
        }
    };

    private static final class HeldKey {
        final KeyDef def;
        final boolean autoShift;
        Runnable task;

        HeldKey(KeyDef def, boolean autoShift) {
            this.def = def;
            this.autoShift = autoShift;
        }
    }

    private static final class KeyDef {
        final String label;
        final int code;
        final String alt;
        final float weight;
        final int kind;
        final boolean needShift;
        final String modName;
        final String target;

        KeyDef(String label, int code, String alt, float weight, int kind,
               boolean needShift, String modName, String target) {
            this.label = label;
            this.code = code;
            this.alt = alt;
            this.weight = weight;
            this.kind = kind;
            this.needShift = needShift;
            this.modName = modName;
            this.target = target;
        }
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(withAppLanguage(base));
    }

    /** Applies the language chosen in settings, if any, on top of the phone's. */
    private static Context withAppLanguage(Context base) {
        String lang = base.getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREF_LANG, "");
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

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        sensitivity = clamp(prefs.getFloat(PREF_SENS, 1.6f), 0.6f, 3.0f);
        streamMode = !"touchpad".equals(prefs.getString(PREF_VIEW_MODE, "screen"));
        audioOn = "on".equals(prefs.getString(PREF_AUDIO, "off"));
        audioPhoneOnly = prefs.getBoolean(PREF_AUDIO_ONLY, false);
        gamepadMode = "gamepad".equals(prefs.getString(PREF_MODE, "deck"));
        feedbackSound = prefs.getBoolean(PREF_SOUND, false);
        feedbackVibrate = prefs.getBoolean(PREF_VIBRATE, true);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);

        mods.put("ctrl", false);
        mods.put("alt", false);
        mods.put("shift", false);
        mods.put("super", false);

        setContentView(buildUi());
        updateSensLabel();
        applyImmersive();
        handleIntent(getIntent());
    }

    /** Optional launch shortcut: am start -n id.keydeck.app/.MainActivity --es url http://host:port */
    private void handleIntent(android.content.Intent intent) {
        if (intent == null) return;
        String url = intent.getStringExtra("url");
        if (url == null || url.trim().isEmpty()) return;
        ServerAddress address = parseServerAddress(url);
        if (address == null) return;
        connectToAddress(address);
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    // ------------------------------------------------------------------
    // UI helpers
    // ------------------------------------------------------------------
    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable roundedBox(int color, float radiusDp, int strokeColor) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            drawable.setStroke(dp(1), strokeColor);
        }
        return drawable;
    }

    private Button makeButton(String text, int textColor, int backgroundColor, int strokeColor) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextColor(textColor);
        button.setTextSize(12);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(dp(10), dp(6), dp(10), dp(6));
        button.setBackground(roundedBox(backgroundColor, 8, strokeColor));
        button.setOnClickListener(this);
        return button;
    }

    private View buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(COLOR_BG);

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
        title.setTextColor(COLOR_ACCENT);
        title.setTextSize(20);
        title.setLetterSpacing(0.18f);
        title.setGravity(Gravity.CENTER);
        title.setPadding(dp(14), dp(8), dp(14), dp(8));
        FrameLayout.LayoutParams titleLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        titleLp.topMargin = dp(14);
        scannerLayer.addView(title, titleLp);

        scannerSettingsButton = makeButton(getString(R.string.btn_settings), COLOR_TEXT,
                COLOR_PANEL_2, COLOR_BORDER);
        FrameLayout.LayoutParams gearLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        gearLp.topMargin = dp(16);
        gearLp.rightMargin = dp(14);
        scannerLayer.addView(scannerSettingsButton, gearLp);

        scannerStatus = new TextView(this);
        scannerStatus.setText(getString(R.string.scan_hint));
        scannerStatus.setTextColor(COLOR_TEXT);
        scannerStatus.setTextSize(13);
        scannerStatus.setGravity(Gravity.CENTER);
        scannerStatus.setPadding(dp(14), dp(8), dp(14), dp(8));
        scannerStatus.setBackground(roundedBox(0xCC2D2D2D, 12, 0x66FED001));
        FrameLayout.LayoutParams statusLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        statusLp.topMargin = dp(58);
        scannerLayer.addView(scannerStatus, statusLp);

        LinearLayout bottomPanel = new LinearLayout(this);
        bottomPanel.setOrientation(LinearLayout.VERTICAL);
        bottomPanel.setPadding(dp(8), dp(6), dp(8), dp(8));
        bottomPanel.setBackground(roundedBox(COLOR_PANEL, 14, COLOR_BORDER));

        LinearLayout urlRow = new LinearLayout(this);
        urlRow.setOrientation(LinearLayout.HORIZONTAL);
        urlRow.setGravity(Gravity.CENTER_VERTICAL);

        urlInput = new EditText(this);
        urlInput.setSingleLine(true);
        urlInput.setHint(getString(R.string.url_hint));
        urlInput.setHintTextColor(0x669A9A9A);
        urlInput.setTextColor(COLOR_TEXT);
        urlInput.setTextSize(14);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        urlInput.setBackgroundColor(0x00000000);
        urlInput.setPadding(dp(8), dp(8), dp(8), dp(8));
        urlInput.setOnEditorActionListener(this);
        urlRow.addView(urlInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        connectButton = makeButton(getString(R.string.connect), COLOR_INK, COLOR_ACCENT, COLOR_ACCENT);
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
        deckLayer.setBackgroundColor(COLOR_BG);
        deckLayer.setPadding(dp(8), dp(6), dp(8), dp(6));
        deckLayer.setVisibility(View.GONE);
        root.addView(deckLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Header: status dot, text, sensitivity, pair button.
        LinearLayout header = new LinearLayout(this);
        headerBar = header;
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(4), dp(2), dp(4), dp(6));

        statusDot = new View(this);
        GradientDrawable dotDrawable = new GradientDrawable();
        dotDrawable.setShape(GradientDrawable.OVAL);
        dotDrawable.setColor(COLOR_BAD);
        statusDot.setBackground(dotDrawable);
        header.addView(statusDot, new LinearLayout.LayoutParams(dp(9), dp(9)));

        connectionStatus = new TextView(this);
        connectionStatus.setText(getString(R.string.status_connecting));
        connectionStatus.setTextColor(COLOR_MUTED);
        connectionStatus.setTextSize(12);
        connectionStatus.setPadding(dp(8), 0, dp(8), 0);
        connectionStatus.setSingleLine(true);
        header.addView(connectionStatus, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Screen stream on/off: gold while the PC screen is shown.
        viewToggleButton = makeButton(getString(R.string.btn_screen), COLOR_TEXT, COLOR_PANEL_2, COLOR_BORDER);
        addCompact(header, viewToggleButton);

        modeButton = makeButton(getString(R.string.btn_gamepad), COLOR_INK, COLOR_ACCENT, COLOR_ACCENT);
        addCompact(header, modeButton);

        settingsButton = makeButton(getString(R.string.btn_settings), COLOR_TEXT, COLOR_PANEL_2, COLOR_BORDER);
        addCompact(header, settingsButton);

        pairButton = makeButton(getString(R.string.btn_pair), COLOR_TEXT, COLOR_PANEL_2, COLOR_BORDER);
        addCompact(header, pairButton);

        deckLayer.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Mouse bar.
        LinearLayout mouseBar = new LinearLayout(this);
        this.mouseBar = mouseBar;
        mouseBar.setOrientation(LinearLayout.HORIZONTAL);
        mouseBar.setGravity(Gravity.CENTER_VERTICAL);
        mouseBar.setPadding(0, 0, 0, dp(6));

        btnL = makeMouseButton(getString(R.string.btn_left_click));
        btnR = makeMouseButton(getString(R.string.btn_right_click));
        btnDrag = makeMouseButton(getString(R.string.btn_drag));
        mouseBar.addView(btnL, mouseButtonLp());
        mouseBar.addView(btnR, mouseButtonLp());
        mouseBar.addView(btnDrag, mouseButtonLp());
        deckLayer.addView(mouseBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Audio bar: stream PC audio, and route laptop audio to the phone only.
        audioBar = new LinearLayout(this);
        audioBar.setOrientation(LinearLayout.HORIZONTAL);
        audioBar.setGravity(Gravity.CENTER_VERTICAL);
        audioBar.setPadding(0, 0, 0, dp(6));

        audioButton = makeMouseButton(getString(R.string.btn_audio_off));
        audioButton.setTextSize(11);
        audioOutButton = makeMouseButton(getString(R.string.btn_out_both));
        audioOutButton.setTextSize(11);
        audioBar.addView(audioButton, mouseButtonLp());
        audioBar.addView(audioOutButton, mouseButtonLp());
        deckLayer.addView(audioBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        updateAudioButtons();

        // Top area: choose between streamed PC screen + touch input, or the touchpad.
        streamBox = new FrameLayout(this);

        streamView = new ScreenStreamView(this);
        streamView.setListener(this);
        streamBox.addView(streamView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        touchpadView = new TouchpadView(this);
        touchpadView.setListener(this);
        touchpadView.setSensitivity(sensitivity);
        streamBox.addView(touchpadView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        streamFullButton = makeButton(getString(R.string.btn_full), COLOR_TEXT, COLOR_PANEL_2, COLOR_BORDER);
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

        // Keyboard container.
        keyboardBox = new LinearLayout(this);
        keyboardBox.setOrientation(LinearLayout.VERTICAL);
        keyboardBox.setPadding(0, dp(6), 0, 0);
        deckLayer.addView(keyboardBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        rebuildKeyboard();
    }

    private void buildGamepadLayer() {
        gamepadLayer = new FrameLayout(this);
        gamepadLayer.setBackgroundColor(COLOR_BG);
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
        bar.setBackground(roundedBox(0xCC2D2D2D, 12, 0x66FED001));

        gpSwitchButton = makeButton(getString(R.string.btn_keydeck), COLOR_INK, COLOR_ACCENT, COLOR_ACCENT);
        bar.addView(gpSwitchButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        gpStatus = new TextView(this);
        gpStatus.setText(getString(R.string.status_connecting));
        gpStatus.setTextColor(COLOR_MUTED);
        gpStatus.setTextSize(12);
        gpStatus.setSingleLine(true);
        gpStatus.setPadding(dp(8), 0, dp(8), 0);
        bar.addView(gpStatus, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        gpLayoutButton = makeButton(getString(R.string.btn_layout), COLOR_TEXT, COLOR_PANEL_2, COLOR_BORDER);
        bar.addView(gpLayoutButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        gpResetButton = makeButton(getString(R.string.btn_reset), COLOR_BAD, COLOR_PANEL_2, COLOR_BORDER);
        gpResetButton.setVisibility(View.GONE);
        bar.addView(gpResetButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        gpDoneButton = makeButton(getString(R.string.btn_done), COLOR_OK, COLOR_PANEL_2, COLOR_BORDER);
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

    private void addCompact(LinearLayout parent, Button button) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(4);
        parent.addView(button, lp);
    }

    private Button makeMouseButton(String text) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextColor(COLOR_TEXT);
        button.setTextSize(12);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(dp(4), dp(10), dp(4), dp(10));
        button.setBackground(roundedBox(COLOR_PANEL, 12, COLOR_BORDER));
        button.setOnClickListener(this);
        return button;
    }

    private LinearLayout.LayoutParams mouseButtonLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(2);
        lp.rightMargin = dp(2);
        return lp;
    }

    // ------------------------------------------------------------------
    // Keyboard model
    // ------------------------------------------------------------------
    private static KeyDef key(String label, int code) {
        return new KeyDef(label, code, null, 1f, KIND_KEY, false, null, null);
    }

    private static KeyDef key(String label, int code, String alt, float weight) {
        return new KeyDef(label, code, alt, weight, KIND_KEY, false, null, null);
    }

    private static KeyDef action(String label, int code, float weight) {
        return new KeyDef(label, code, null, weight, KIND_ACTION, false, null, null);
    }

    private static KeyDef repeat(String label, int code, float weight) {
        return new KeyDef(label, code, null, weight, KIND_REPEAT, false, null, null);
    }

    private static KeyDef mod(String name, String label, float weight) {
        int code = 29;
        if ("alt".equals(name)) code = 56;
        else if ("shift".equals(name)) code = 42;
        else if ("super".equals(name)) code = 125;
        return new KeyDef(label, code, null, weight, KIND_MOD, false, name, null);
    }

    private static KeyDef layerKey(String label, String target) {
        return new KeyDef(label, 0, null, 1.4f, KIND_LAYER, false, null, target);
    }

    private static KeyDef fnKey() {
        return new KeyDef("FN", 0, null, 1f, KIND_FN, false, null, null);
    }

    private static List<KeyDef> controlStrip() {
        List<KeyDef> row = new ArrayList<>();
        row.add(mod("ctrl", "CTRL", 1.15f));
        row.add(mod("alt", "ALT", 1.15f));
        row.add(mod("shift", "SHIFT", 1.15f));
        row.add(mod("super", "SUPER", 1.15f));
        row.add(action("←", 105, 1f));
        row.add(action("↑", 103, 1f));
        row.add(action("↓", 108, 1f));
        row.add(action("→", 106, 1f));
        return row;
    }

    private static List<KeyDef> fnRow() {
        List<KeyDef> row = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            row.add(action("F" + (i + 1), 59 + i, 1f));
        }
        row.add(action("F11", 87, 1f));
        row.add(action("F12", 88, 1f));
        return row;
    }

    private List<List<KeyDef>> abcRows() {
        String marks = "!@#$%^&*()";
        List<List<KeyDef>> rows = new ArrayList<>();

        List<KeyDef> r0 = new ArrayList<>();
        r0.add(action("ESC", 1, 1.25f));
        for (int i = 0; i < 10; i++) {
            r0.add(key(String.valueOf((i + 1) % 10), 2 + i, String.valueOf(marks.charAt(i)), 1f));
        }
        rows.add(r0);

        String qwerty = "qwertyuiop";
        List<KeyDef> r1 = new ArrayList<>();
        r1.add(action("TAB", 15, 1.4f));
        for (int i = 0; i < 10; i++) {
            String ch = qwerty.substring(i, i + 1);
            r1.add(key(ch, 16 + i, ch.toUpperCase(), 1f));
        }
        rows.add(r1);

        String asdf = "asdfghjkl";
        List<KeyDef> r2 = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            String ch = asdf.substring(i, i + 1);
            r2.add(key(ch, 30 + i, ch.toUpperCase(), 1f));
        }
        r2.add(key(";", 39, ":", 1f));
        rows.add(r2);

        String zxcv = "zxcvbnm";
        List<KeyDef> r3 = new ArrayList<>();
        r3.add(mod("shift", "SHIFT", 1.4f));
        for (int i = 0; i < 7; i++) {
            String ch = zxcv.substring(i, i + 1);
            r3.add(key(ch, 44 + i, ch.toUpperCase(), 1f));
        }
        r3.add(repeat("BKSP", 14, 1.6f));
        rows.add(r3);

        List<KeyDef> r4 = new ArrayList<>();
        r4.add(layerKey("?123", "sym"));
        r4.add(fnKey());
        r4.add(key(",", 51, "<", 1f));
        r4.add(key("SPACE", 57, null, 4.2f));
        r4.add(key(".", 52, ">", 1f));
        r4.add(action("ENTER", 28, 1.6f));
        rows.add(r4);
        return rows;
    }

    private List<List<KeyDef>> symRows() {
        String marks = "!@#$%^&*()";
        List<List<KeyDef>> rows = new ArrayList<>();

        List<KeyDef> r0 = new ArrayList<>();
        r0.add(key("`", 41, "~", 1f));
        for (int i = 0; i < 10; i++) {
            r0.add(new KeyDef(String.valueOf(marks.charAt(i)), 2 + i,
                    String.valueOf((i + 1) % 10), 1f, KIND_KEY, true, null, null));
        }
        rows.add(r0);

        String[] labels = {"-", "=", "[", "]", "\\", ";", "'", ",", ".", "/"};
        String[] alts = {"_", "+", "{", "}", "|", ":", "\"", "<", ">", "?"};
        int[] codes = {12, 13, 26, 27, 43, 39, 40, 51, 52, 53};
        List<KeyDef> r1 = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            r1.add(key(labels[i], codes[i], alts[i], 1f));
        }
        rows.add(r1);

        List<KeyDef> r2 = new ArrayList<>();
        r2.add(action("TAB", 15, 1f));
        r2.add(action("CAPS", 58, 1f));
        r2.add(action("HOME", 102, 1f));
        r2.add(action("END", 107, 1f));
        r2.add(action("PGUP", 104, 1f));
        r2.add(action("PGDN", 109, 1f));
        r2.add(action("INS", 110, 1f));
        r2.add(repeat("DEL", 111, 1f));
        rows.add(r2);

        String zxcv = "zxcvbnm";
        List<KeyDef> r3 = new ArrayList<>();
        r3.add(mod("shift", "SHIFT", 1.4f));
        for (int i = 0; i < 7; i++) {
            String ch = zxcv.substring(i, i + 1);
            r3.add(key(ch, 44 + i, ch.toUpperCase(), 1f));
        }
        r3.add(repeat("BKSP", 14, 1.6f));
        rows.add(r3);

        List<KeyDef> r4 = new ArrayList<>();
        r4.add(layerKey("ABC", "abc"));
        r4.add(fnKey());
        r4.add(key(",", 51, "<", 1f));
        r4.add(key("SPACE", 57, null, 4.2f));
        r4.add(key(".", 52, ">", 1f));
        r4.add(action("ENTER", 28, 1.6f));
        rows.add(r4);
        return rows;
    }

    private void rebuildKeyboard() {
        releaseAllHeld();
        modButtons.clear();
        keyboardBox.removeAllViews();

        addKeyRow(controlStrip(), dp(40));
        if (fnOn) {
            addKeyRow(fnRow(), dp(36));
        }
        List<List<KeyDef>> rows = "sym".equals(layer) ? symRows() : abcRows();
        for (List<KeyDef> row : rows) {
            addKeyRow(row, dp(42));
        }
    }

    private void addKeyRow(List<KeyDef> keys, int height) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(2), 0, dp(2));
        for (KeyDef k : keys) {
            Button btn = makeKeyButton(k, height);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, height, k.weight);
            lp.leftMargin = dp(2);
            lp.rightMargin = dp(2);
            row.addView(btn, lp);
        }
        keyboardBox.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private Button makeKeyButton(final KeyDef k, int height) {
        final Button btn = new Button(this);
        btn.setAllCaps(false);
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setMinHeight(0);
        btn.setMinimumHeight(0);
        btn.setPadding(dp(2), 0, dp(2), 0);
        btn.setSingleLine(false);

        SpannableStringBuilder text = new SpannableStringBuilder(k.label);
        int size = 14;
        if (k.kind == KIND_MOD || k.kind == KIND_FN || k.kind == KIND_LAYER
                || k.kind == KIND_REPEAT || k.kind == KIND_ACTION) {
            size = 11;
        }
        if (k.alt != null) {
            int start = text.length();
            text.append("\n").append(k.alt);
            text.setSpan(new RelativeSizeSpan(0.62f), start, text.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new ForegroundColorSpan(COLOR_MUTED), start, text.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        btn.setText(text);
        btn.setTextSize(size);
        styleKey(btn, k, false);

        if (k.kind == KIND_MOD) {
            modButtons.put(k.modName, btn);
        }

        btn.setOnTouchListener((view, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (k.kind == KIND_MOD) {
                    toggleMod(k.modName, btn);
                } else if (k.kind == KIND_LAYER) {
                    layer = k.target;
                    rebuildKeyboard();
                } else if (k.kind == KIND_FN) {
                    fnOn = !fnOn;
                    rebuildKeyboard();
                } else {
                    pressKey(btn, k);
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                releaseKey(btn);
            }
            return true;
        });
        return btn;
    }

    private void styleKey(Button btn, KeyDef k, boolean active) {
        int fill;
        int stroke;
        int textColor;
        if (active) {
            fill = COLOR_ACCENT;
            stroke = COLOR_ACCENT;
            textColor = COLOR_INK;
        } else if (k.kind == KIND_KEY) {
            fill = COLOR_PANEL;
            stroke = COLOR_BORDER;
            textColor = COLOR_TEXT;
        } else if (k.kind == KIND_ACTION) {
            fill = COLOR_ACCENT_BG;
            stroke = COLOR_ACCENT_BORDER;
            textColor = COLOR_TEXT;
        } else {
            fill = COLOR_PANEL_2;
            stroke = COLOR_BORDER;
            textColor = COLOR_MUTED;
        }
        btn.setBackground(roundedBox(fill, 8, stroke));
        btn.setTextColor(textColor);
    }

    private void toggleMod(String name, Button btn) {
        tapFeedback(btn);
        boolean now = !Boolean.TRUE.equals(mods.get(name));
        mods.put(name, now);
        sendKey(modCode(name), now);
        btn.setBackground(roundedBox(now ? COLOR_ACCENT : COLOR_PANEL_2, 8,
                now ? COLOR_ACCENT : COLOR_BORDER));
        btn.setTextColor(now ? COLOR_INK : COLOR_MUTED);
    }

    private static int modCode(String name) {
        if ("alt".equals(name)) return 56;
        if ("shift".equals(name)) return 42;
        if ("super".equals(name)) return 125;
        return 29;
    }

    private void pressKey(final Button btn, final KeyDef k) {
        tapFeedback(btn);
        boolean needShift = k.needShift && !Boolean.TRUE.equals(mods.get("shift"));
        if (needShift) sendKey(KEY_LEFTSHIFT, true);
        sendKey(k.code, true);
        final HeldKey h = new HeldKey(k, needShift);
        held.put(btn, h);
        btn.setBackground(roundedBox(COLOR_ACCENT, 8, COLOR_ACCENT));
        btn.setTextColor(COLOR_INK);

        if (k.kind == KIND_REPEAT) {
            h.task = () -> {
                if (!held.containsKey(btn)) return;
                sendKey(k.code, false);
                sendKey(k.code, true);
                mainHandler.postDelayed(h.task, 65);
            };
            mainHandler.postDelayed(h.task, 420);
        }
    }

    private void releaseKey(Button btn) {
        HeldKey h = held.remove(btn);
        if (h == null) return;
        if (h.task != null) mainHandler.removeCallbacks(h.task);
        sendKey(h.def.code, false);
        if (h.autoShift) sendKey(KEY_LEFTSHIFT, false);
        styleKey(btn, h.def, false);
    }

    private void releaseAllHeld() {
        for (Map.Entry<Button, HeldKey> entry : held.entrySet()) {
            HeldKey h = entry.getValue();
            if (h.task != null) mainHandler.removeCallbacks(h.task);
            sendKey(h.def.code, false);
            if (h.autoShift) sendKey(KEY_LEFTSHIFT, false);
            styleKey(entry.getKey(), h.def, false);
        }
        held.clear();
    }

    // ------------------------------------------------------------------
    // Protocol wrappers
    // ------------------------------------------------------------------
    private void sendKey(int code, boolean down) {
        DeckTransport client = this.client;
        if (client != null) client.sendKey(code, down);
    }

    private void sendMove(int dx, int dy) {
        DeckTransport client = this.client;
        if (client != null) client.sendMove(dx, dy);
    }

    private void sendButton(String name, boolean down) {
        DeckTransport client = this.client;
        if (client != null) client.sendButton(name, down);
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

    // ------------------------------------------------------------------
    // Listener callbacks
    // ------------------------------------------------------------------
    @Override
    public void onQrScanned(String text) {
        ServerAddress address = parseServerAddress(text);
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
        sendButton("l", true);
        sendButton("l", false);
    }

    @Override
    public void onRightClick() {
        if (streamMode) return;
        sendButton("r", true);
        sendButton("r", false);
    }

    @Override
    public void onPointer(float x, float y, int down) {
        DeckTransport client = this.client;
        if (client != null) client.sendPointer(x, y, down);
    }

    @Override
    public void onGamepadState(int mask, float analogX, float analogY) {
        if (!gamepadMode) return;
        if ((mask & ~lastGamepadMask) != 0) tapFeedback(gamepadView);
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
        sendWheel(wheel);
    }

    @Override
    public void onClick(View view) {
        tapFeedback(view);
        if (view == settingsButton || view == scannerSettingsButton) {
            showSettings();
        } else if (view == connectButton) {
            connectManual();
        } else if (view == pairButton) {
            showScanner();
        } else if (view == streamFullButton) {
            setStreamFullscreen(!streamFullscreen);
        } else if (view == viewToggleButton) {
            setViewMode(!streamMode);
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
            sendButton("l", true);
            sendButton("l", false);
        } else if (view == btnR) {
            sendButton("r", true);
            sendButton("r", false);
        } else if (view == btnDrag) {
            dragOn = !dragOn;
            sendButton("l", dragOn);
            btnDrag.setBackground(roundedBox(dragOn ? COLOR_ACCENT : COLOR_PANEL, 12,
                    dragOn ? COLOR_ACCENT : COLOR_BORDER));
            btnDrag.setTextColor(dragOn ? COLOR_INK : COLOR_TEXT);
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

    private void setSensitivity(float value) {
        sensitivity = clamp(Math.round(value * 10f) / 10f, 0.6f, 3.0f);
        if (touchpadView != null) touchpadView.setSensitivity(sensitivity);
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putFloat(PREF_SENS, sensitivity).apply();
        updateSensLabel();
    }

    private void updateSensLabel() {
        if (sensValue != null) {
            sensValue.setText(String.format(java.util.Locale.US, "%.1f", sensitivity));
        }
    }

    // ------------------------------------------------------------------
    // Audio stream + laptop audio routing
    // ------------------------------------------------------------------
    private void updateAudioButtons() {
        if (audioButton != null) {
            audioButton.setText(getString(audioOn ? R.string.btn_audio_on : R.string.btn_audio_off));
            audioButton.setBackground(roundedBox(audioOn ? COLOR_ACCENT : COLOR_PANEL, 12,
                    audioOn ? COLOR_ACCENT : COLOR_BORDER));
            audioButton.setTextColor(audioOn ? COLOR_INK : COLOR_TEXT);
        }
        if (audioOutButton != null) {
            audioOutButton.setText(getString(audioPhoneOnly ? R.string.btn_out_phone : R.string.btn_out_both));
            audioOutButton.setBackground(roundedBox(audioPhoneOnly ? COLOR_ACCENT : COLOR_PANEL, 12,
                    audioPhoneOnly ? COLOR_ACCENT : COLOR_BORDER));
            audioOutButton.setTextColor(audioPhoneOnly ? COLOR_INK : COLOR_TEXT);
        }
    }

    private void setAudioOn(boolean on) {
        audioOn = on;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(PREF_AUDIO, on ? "on" : "off").apply();
        updateAudioButtons();
        DeckTransport client = this.client;
        if (client != null && deckVisible) {
            client.sendAudio(on);
            if (audioPhoneOnly) client.sendAudioPhoneOnly(on);
        }
        if (!on) stopAudio();
    }

    private void setAudioPhoneOnly(boolean on) {
        audioPhoneOnly = on;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean(PREF_AUDIO_ONLY, on).apply();
        updateAudioButtons();
        DeckTransport client = this.client;
        if (client != null && deckVisible) client.sendAudioPhoneOnly(on);
    }

    private void stopAudio() {
        audioPending.set(0);
        audioExecutor.execute(() -> {
            if (audioTrack != null) {
                try {
                    audioTrack.pause();
                    audioTrack.flush();
                    audioTrack.release();
                } catch (Exception ignored) {
                }
                audioTrack = null;
                audioRate = 0;
            }
        });
    }

    /** Runs on audioExecutor only. */
    private void playAudioChunk(int rate, String base64) {
        if (!audioOn || rate <= 0) return;
        byte[] pcm = Base64.decode(base64, Base64.DEFAULT);
        if (pcm.length == 0) return;
        if (audioTrack == null || audioRate != rate) {
            if (audioTrack != null) {
                try {
                    audioTrack.pause();
                    audioTrack.flush();
                    audioTrack.release();
                } catch (Exception ignored) {
                }
                audioTrack = null;
            }
            int minBuffer = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (minBuffer <= 0) minBuffer = rate / 4;
            int bufferSize = Math.max(minBuffer * 4, 4096);
            try {
                audioTrack = new AudioTrack(AudioManager.STREAM_MUSIC, rate,
                        AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize, AudioTrack.MODE_STREAM);
                audioTrack.play();
                audioRate = rate;
            } catch (Exception exc) {
                audioTrack = null;
                audioRate = 0;
                return;
            }
        }
        try {
            audioTrack.write(pcm, 0, pcm.length);
        } catch (Exception ignored) {
        }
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
    // Tap feedback (click sound + vibration), set per phone in Settings
    // ------------------------------------------------------------------
    private void tapFeedback(View view) {
        if (feedbackSound && audioManager != null) {
            // The volume variant plays even when system touch sounds are off.
            audioManager.playSoundEffect(AudioManager.FX_KEY_CLICK, 0.6f);
        }
        if (feedbackVibrate && vibrator != null && vibrator.hasVibrator()) {
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    vibrator.vibrate(VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    vibrator.vibrate(18);
                }
            } catch (RuntimeException ignored) {
                // Some devices refuse vibration (battery saver, missing hardware).
            }
        }
    }

    private void showSettings() {
        final SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        final AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle(R.string.settings_title);
        final Context ctx = builder.getContext();

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);

        CheckBox sound = new CheckBox(ctx);
        sound.setText(R.string.settings_sound);
        sound.setChecked(feedbackSound);
        sound.setOnCheckedChangeListener((button, isChecked) -> {
            feedbackSound = isChecked;
            prefs.edit().putBoolean(PREF_SOUND, isChecked).apply();
            if (isChecked) tapFeedback(null);
        });
        box.addView(sound);

        CheckBox vibrate = new CheckBox(ctx);
        vibrate.setText(R.string.settings_vibration);
        vibrate.setChecked(feedbackVibrate);
        vibrate.setOnCheckedChangeListener((button, isChecked) -> {
            feedbackVibrate = isChecked;
            prefs.edit().putBoolean(PREF_VIBRATE, isChecked).apply();
            if (isChecked) tapFeedback(null);
        });
        box.addView(vibrate);

        box.addView(settingsLabel(ctx, R.string.settings_sensitivity));
        LinearLayout sensRow = new LinearLayout(ctx);
        sensRow.setOrientation(LinearLayout.HORIZONTAL);
        sensRow.setGravity(Gravity.CENTER_VERTICAL);
        sensRow.setPadding(dp(6), 0, 0, 0);
        Button sensDown = makeButton("−", COLOR_TEXT, COLOR_PANEL, COLOR_BORDER);
        sensDown.setOnClickListener(v -> setSensitivity(sensitivity - 0.1f));
        sensRow.addView(sensDown, new LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT));
        sensValue = new TextView(ctx);
        sensValue.setTextColor(COLOR_ACCENT);
        sensValue.setTextSize(16);
        sensValue.setGravity(Gravity.CENTER);
        sensRow.addView(sensValue, new LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT));
        Button sensUp = makeButton("+", COLOR_TEXT, COLOR_PANEL, COLOR_BORDER);
        sensUp.setOnClickListener(v -> setSensitivity(sensitivity + 0.1f));
        sensRow.addView(sensUp, new LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(sensRow);
        updateSensLabel();

        box.addView(settingsLabel(ctx, R.string.settings_language));
        final String[] codes = {"", "en", "in"};
        String[] names = {getString(R.string.lang_system), "English", "Bahasa Indonesia"};
        final String current = prefs.getString(PREF_LANG, "");
        RadioGroup langs = new RadioGroup(ctx);
        for (int i = 0; i < codes.length; i++) {
            RadioButton option = new RadioButton(ctx);
            option.setId(View.generateViewId());
            option.setText(names[i]);
            option.setTag(codes[i]);
            langs.addView(option);
            if (codes[i].equals(current)) option.setChecked(true);
        }
        box.addView(langs);

        ScrollView scroll = new ScrollView(ctx);
        scroll.addView(box);
        final AlertDialog dialog = builder
                .setView(scroll)
                .setPositiveButton(R.string.settings_close, null)
                .create();
        dialog.setOnDismissListener(d -> sensValue = null);
        langs.setOnCheckedChangeListener((group, checkedId) -> {
            View picked = group.findViewById(checkedId);
            if (picked == null) return;
            String code = (String) picked.getTag();
            if (code.equals(prefs.getString(PREF_LANG, ""))) return;
            // commit() so the new activity reads the choice in attachBaseContext.
            prefs.edit().putString(PREF_LANG, code).commit();
            dialog.dismiss();
            recreate();
        });
        dialog.show();
    }

    private TextView settingsLabel(Context ctx, int text) {
        TextView label = new TextView(ctx);
        label.setText(text);
        label.setTextColor(COLOR_MUTED);
        label.setTextSize(12);
        label.setAllCaps(true);
        label.setPadding(dp(6), dp(14), 0, dp(6));
        return label;
    }

    // ------------------------------------------------------------------
    // URL parsing + connection
    // ------------------------------------------------------------------
    /** Parses the 128-bit hex pairing token; null when missing or malformed. */
    private static String parsePairingToken(Uri uri) {
        String token = uri.getQueryParameter("t");
        if (token == null) return null;
        token = token.trim().toLowerCase(Locale.US);
        return token.matches("[0-9a-f]{32}") ? token : null;
    }

    /** Returns the server address for a pairing URL, or null when invalid. */
    private ServerAddress parseServerAddress(String raw) {
        if (raw == null) return null;
        String value = raw.trim();
        if (value.isEmpty()) return null;

        if (value.startsWith("keydeck://")) {
            try {
                Uri uri = Uri.parse(value);
                String host = uri.getHost();
                int port = uri.getPort();
                if (host == null || host.isEmpty()) {
                    host = uri.getQueryParameter("host");
                    String portParam = uri.getQueryParameter("port");
                    if (portParam != null && !portParam.isEmpty()) {
                        port = Integer.parseInt(portParam);
                    }
                }
                if (host == null || host.isEmpty()) return null;
                if (port <= 0) port = DEFAULT_PORT;
                String token = parsePairingToken(uri);
                if (token == null) return null;
                return new ServerAddress(host, port, token);
            } catch (Exception exc) {
                return null;
            }
        }

        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            value = "http://" + value;
        }
        try {
            Uri uri = Uri.parse(value);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isEmpty()) return null;
            if (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https")) {
                return null;
            }
            int port = uri.getPort();
            if (port <= 0) port = DEFAULT_PORT;
            String token = parsePairingToken(uri);
            if (token == null) return null;
            return new ServerAddress(host, port, token);
        } catch (Exception exc) {
            return null;
        }
    }

    private void connectManual() {
        ServerAddress address = parseServerAddress(urlInput.getText().toString());
        if (address == null) {
            Toast.makeText(this, R.string.enter_valid_url, Toast.LENGTH_SHORT).show();
            return;
        }
        connectToAddress(address);
    }

    private void connectToAddress(ServerAddress address) {
        lastHost = address.host;
        lastPort = address.port;
        lastToken = address.token;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(PREF_SERVER, address.url()).apply();
        showDeck();
        if (streamView != null) streamView.setHint(getString(R.string.status_connecting));
        connectSocket(address.host, address.port, address.token);
    }

    @Override
    public void onSocketOpen() {
        mainHandler.post(() -> {
            if (client == null) return;
            setStatus(getString(R.string.status_connected), COLOR_OK);
            client.sendReset();
            if (gamepadMode && gamepadView != null) {
                client.sendGamepad(gamepadView.getStateMask(),
                        gamepadView.getAnalogX(), gamepadView.getAnalogY());
            } else if (streamMode) {
                client.sendStream(true);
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
            if (DeckSocketClient.REASON_PAIRING_REJECTED.equals(reason)) {
                releaseAllHeld();
                frameBusy.set(false);
                stopAudio();
                lastHost = null;
                lastToken = null;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(PREF_SERVER).apply();
                Toast.makeText(this, R.string.pairing_rejected, Toast.LENGTH_LONG).show();
                showScanner();
                return;
            }
            int status = R.string.status_retrying;
            if (DeckSocketClient.REASON_BUSY.equals(reason)) status = R.string.status_busy;
            if (DeckSocketClient.REASON_OLD_RECEIVER.equals(reason)) status = R.string.status_old_receiver;
            setStatus(getString(status), COLOR_BAD);
            releaseAllHeld();
            frameBusy.set(false);
            stopAudio();
            if (streamView != null) {
                streamView.cancelGesture();
                streamView.clearFrame();
                streamView.setHint(getString(R.string.stream_disconnected));
            }
            mainHandler.postDelayed(reconnectRunnable, RECONNECT_DELAY_MS);
        });
    }

    @Override
    public void onServerMessage(String text) {
        if (text == null || !text.startsWith("{")) return;
        try {
            JSONObject message = new JSONObject(text);
            String type = message.optString("t");
            if ("a".equals(type)) {
                final String chunk = message.optString("d");
                final int rate = message.optInt("r", 16000);
                if (chunk.isEmpty() || audioPending.get() > 8) return;
                audioPending.incrementAndGet();
                try {
                    audioExecutor.execute(() -> {
                        try {
                            playAudioChunk(rate, chunk);
                        } catch (Exception ignored) {
                        } finally {
                            audioPending.decrementAndGet();
                        }
                    });
                } catch (RuntimeException exc) {
                    audioPending.decrementAndGet();
                }
                return;
            }
            if (!"f".equals(type)) return;
            final String data = message.optString("d");
            final int width = message.optInt("w", 0);
            final int height = message.optInt("h", 0);
            if (data.isEmpty()) return;
            if (!frameBusy.compareAndSet(false, true)) return;
            frameDecoder.execute(() -> {
                try {
                    byte[] bytes = Base64.decode(data, Base64.DEFAULT);
                    Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    if (bitmap != null) {
                        mainHandler.post(() -> {
                            if (streamView != null && deckVisible) {
                                streamView.setAspect(width, height);
                                streamView.setFrame(bitmap);
                            } else {
                                bitmap.recycle();
                            }
                        });
                    }
                } catch (Exception ignored) {
                } finally {
                    frameBusy.set(false);
                }
            });
        } catch (Exception ignored) {
        }
    }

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
        if (keyboardBox != null) keyboardBox.setVisibility(visibility);
        if (streamFullButton != null) {
            streamFullButton.setText(getString(on ? R.string.btn_exit : R.string.btn_full));
        }
        applyViewMode();
        if (deckVisible && client != null) {
            sendDisplayFit();
        }
        try {
            setRequestedOrientation(on
                    ? ActivityInfo.SCREEN_ORIENTATION_SENSOR
                    : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        } catch (Exception ignored) {
        }
        if (on) {
            releaseAllHeld();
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
        if (viewToggleButton != null) {
            viewToggleButton.setBackground(roundedBox(streamMode ? COLOR_ACCENT : COLOR_PANEL_2, 8,
                    streamMode ? COLOR_ACCENT : COLOR_BORDER));
            viewToggleButton.setTextColor(streamMode ? COLOR_INK : COLOR_TEXT);
        }
    }

    /** Switch the top area between screen stream (true) and touchpad (false). */
    private void setViewMode(boolean screen) {
        if (streamMode == screen) return;
        streamMode = screen;
        if (!screen) {
            if (streamFullscreen) setStreamFullscreen(false);
            if (streamView != null) {
                streamView.cancelGesture();
                streamView.clearFrame();
            }
            sendStream(false);
        } else {
            if (touchpadView != null) touchpadView.cancelGesture();
            if (streamView != null) streamView.setHint(getString(R.string.stream_starting));
            if (deckVisible && client != null) sendStream(true);
        }
        applyViewMode();
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(PREF_VIEW_MODE, screen ? "screen" : "touchpad").apply();
    }

    private void setStatus(String text, int dotColor) {
        if (connectionStatus != null) {
            connectionStatus.setText(text);
            connectionStatus.setTextColor(dotColor == COLOR_OK ? COLOR_MUTED : dotColor);
        }
        if (gpStatus != null) {
            gpStatus.setText(text);
            gpStatus.setTextColor(dotColor == COLOR_OK ? COLOR_MUTED : dotColor);
        }
        if (statusDot != null) {
            GradientDrawable drawable = new GradientDrawable();
            drawable.setShape(GradientDrawable.OVAL);
            drawable.setColor(dotColor);
            statusDot.setBackground(drawable);
        }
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
        setStatus(getString(R.string.status_connecting), COLOR_WARN);
        socketClient.connect(host, port, token);
    }

    // ------------------------------------------------------------------
    // Screen switching + lifecycle
    // ------------------------------------------------------------------
    /** Switch between the KeyDeck keyboard/touchpad and the Gamepad mid-session. */
    private void setGamepadMode(boolean on) {
        if (gamepadMode == on) return;
        gamepadMode = on;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(PREF_MODE, on ? "gamepad" : "deck").apply();
        if (on) {
            releaseAllHeld();
            if (streamFullscreen) setStreamFullscreen(false);
            if (streamView != null) {
                streamView.cancelGesture();
                streamView.clearFrame();
            }
            if (touchpadView != null) touchpadView.cancelGesture();
            sendStream(false);
            sendAudio(false);
            if (audioPhoneOnly) sendAudioPhoneOnly(false);
            stopAudio();
            sendReset();
            if (gamepadView != null) {
                gamepadView.setEditing(false);
                gamepadView.clearInput();
            }
            if (deckLayer != null) deckLayer.setVisibility(View.GONE);
            if (gamepadLayer != null) gamepadLayer.setVisibility(View.VISIBLE);
            try {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            } catch (Exception ignored) {
            }
            applyImmersive();
        } else {
            if (gamepadView != null) {
                gamepadView.setEditing(false);
                gamepadView.clearInput();
            }
            sendGamepad(0, 0f, 0f);
            if (gamepadLayer != null) gamepadLayer.setVisibility(View.GONE);
            if (deckLayer != null) deckLayer.setVisibility(View.VISIBLE);
            try {
                setRequestedOrientation(streamFullscreen
                        ? ActivityInfo.SCREEN_ORIENTATION_SENSOR
                        : ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
            } catch (Exception ignored) {
            }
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
            try {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            } catch (Exception ignored) {
            }
        } else {
            if (gamepadLayer != null) gamepadLayer.setVisibility(View.GONE);
            deckLayer.setVisibility(View.VISIBLE);
        }
        applyImmersive();
    }

    private void showScanner() {
        deckVisible = false;
        mainHandler.removeCallbacks(reconnectRunnable);
        releaseAllHeld();
        if (streamView != null) streamView.cancelGesture();
        if (touchpadView != null) touchpadView.cancelGesture();
        sendStream(false);
        if (streamFullscreen) setStreamFullscreen(false);
        if (streamView != null) streamView.clearFrame();
        sendAudio(false);
        stopAudio();
        if (dragOn) {
            sendButton("l", false);
            dragOn = false;
            btnDrag.setBackground(roundedBox(COLOR_PANEL, 12, COLOR_BORDER));
            btnDrag.setTextColor(COLOR_TEXT);
        }
        if (gamepadView != null) {
            gamepadView.setEditing(false);
            gamepadView.clearInput();
        }
        shutdownClient();
        deckLayer.setVisibility(View.GONE);
        if (gamepadLayer != null) gamepadLayer.setVisibility(View.GONE);
        try {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        } catch (Exception ignored) {
        }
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

    private void sendStream(boolean on) {
        DeckTransport client = this.client;
        if (client != null) client.sendStream(on);
    }

    private void sendAudio(boolean on) {
        DeckTransport client = this.client;
        if (client != null) client.sendAudio(on);
    }

    private void sendAudioPhoneOnly(boolean on) {
        DeckTransport client = this.client;
        if (client != null) client.sendAudioPhoneOnly(on);
    }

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
            SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            String saved = prefs.getString(PREF_SERVER, null);
            ServerAddress savedAddress = parseServerAddress(saved);
            if (savedAddress != null) {
                connectToAddress(savedAddress);
            } else {
                startScannerIfPossible();
            }
        } else {
            startScannerIfPossible();
        }
    }

    @Override
    protected void onPause() {
        scannerView.stop();
        releaseAllHeld();
        if (streamView != null) streamView.cancelGesture();
        if (touchpadView != null) touchpadView.cancelGesture();
        sendStream(false);
        sendAudio(false);
        if (audioPhoneOnly) sendAudioPhoneOnly(false);
        stopAudio();
        if (gamepadView != null) gamepadView.clearInput();
        if (gamepadMode) sendGamepad(0, 0f, 0f);
        if (dragOn) {
            sendButton("l", false);
            dragOn = false;
            btnDrag.setBackground(roundedBox(COLOR_PANEL, 12, COLOR_BORDER));
            btnDrag.setTextColor(COLOR_TEXT);
        }
        sendReset();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(reconnectRunnable);
        sendStream(false);
        sendAudio(false);
        stopAudio();
        if (gamepadView != null) gamepadView.clearInput();
        shutdownClient();
        frameDecoder.shutdownNow();
        audioExecutor.shutdown();
        if (streamView != null) streamView.clearFrame();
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

    private static float clamp(float value, float min, float max) {
        return Math.min(max, Math.max(min, value));
    }
}
