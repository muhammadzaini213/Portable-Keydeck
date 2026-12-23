package id.keydeck.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.util.SparseArray;
import android.util.SparseIntArray;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The on-screen PC keyboard: ABC / SYM layers, an FN row, sticky modifiers,
 * auto-shifted symbols and repeat on BKSP/DEL. Key codes are Linux input
 * codes (the receiver maps them per OS).
 */
final class KeyboardPanel {
    interface Host {
        void sendKey(int code, boolean down);

        void onKeyTap();
    }

    /** Receives the chosen keys instead of the PC (combo editor). */
    interface Picker {
        void onPickKey(int code, boolean needShift);

        void onPickModifiers(int[] codes);
    }

    private static final int KIND_KEY = 0;
    private static final int KIND_MOD = 1;
    private static final int KIND_REPEAT = 2;
    private static final int KIND_ACTION = 3;
    private static final int KIND_LAYER = 4;
    private static final int KIND_FN = 5;

    static final int KEY_LEFTSHIFT = 42;
    private static final String[] MOD_NAMES = {"ctrl", "super", "alt", "shift"};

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

    private static final class HeldKey {
        final KeyDef def;
        final boolean autoShift;
        Runnable task;

        HeldKey(KeyDef def, boolean autoShift) {
            this.def = def;
            this.autoShift = autoShift;
        }
    }

    private final Context context;
    private final Host host;
    /** Set in the combo editor: nothing is sent, and extra keys are shown. */
    private final Picker picker;
    private final LinearLayout box;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Map<String, Boolean> mods = new HashMap<>();
    private final Map<Button, HeldKey> held = new HashMap<>();
    /** Every modifier button on screen (SHIFT appears twice). */
    private final Map<Button, KeyDef> modButtons = new HashMap<>();
    private String layer = "abc";
    private boolean fnOn = false;

    KeyboardPanel(Context context, Host host) {
        this(context, host, null);
    }

    KeyboardPanel(Context context, Picker picker) {
        this(context, null, picker);
    }

    private KeyboardPanel(Context context, Host host, Picker picker) {
        this.context = context;
        this.host = host;
        this.picker = picker;
        box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(6), 0, 0);
        mods.put("ctrl", false);
        mods.put("alt", false);
        mods.put("shift", false);
        mods.put("super", false);
        rebuild();
    }

    LinearLayout view() {
        return box;
    }

    private int dp(float value) {
        return Ui.dp(context, value);
    }

    // ------------------------------------------------------------------
    // Layout
    // ------------------------------------------------------------------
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
        return new KeyDef(label, modCode(name), null, weight, KIND_MOD, false, name, null);
    }

    private static KeyDef layerKey(String label, String target) {
        return new KeyDef(label, 0, null, 1.4f, KIND_LAYER, false, null, target);
    }

    private static KeyDef fnKey() {
        return new KeyDef("FN", 0, null, 1f, KIND_FN, false, null, null);
    }

    private static int modCode(String name) {
        if ("alt".equals(name)) return 56;
        if ("shift".equals(name)) return 42;
        if ("super".equals(name)) return 125;
        return 29;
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

    /** Keys only the combo editor offers. */
    private static List<KeyDef> pickerRow() {
        List<KeyDef> row = new ArrayList<>();
        row.add(action("PRTSC", 99, 1.2f));
        row.add(action("MUTE", 113, 1f));
        row.add(action("VOL−", 114, 1f));
        row.add(action("VOL+", 115, 1f));
        row.add(action("PREV", 165, 1f));
        row.add(action("PLAY", 164, 1f));
        row.add(action("NEXT", 163, 1f));
        return row;
    }

    static boolean isModifier(int code) {
        for (String name : MOD_NAMES) {
            if (modCode(name) == code) return true;
        }
        return false;
    }

    /** Key code -> name in capitals, for every key the app can send. */
    private static final SparseArray<String> LABELS = new SparseArray<>();
    /** Character -> key code, negative when it needs SHIFT (US layout). */
    private static final SparseIntArray CHARS = new SparseIntArray();

    static {
        List<List<KeyDef>> rows = new ArrayList<>(abcRows());
        rows.addAll(symRows());
        rows.add(controlStrip());
        rows.add(fnRow());
        rows.add(pickerRow());
        for (List<KeyDef> row : rows) {
            for (KeyDef k : row) {
                // needShift keys are labelled with their shifted symbol.
                if (k.code == 0 || k.needShift) continue;
                if (LABELS.get(k.code) == null) {
                    LABELS.put(k.code, k.label.toUpperCase(java.util.Locale.ROOT));
                }
                if (k.kind != KIND_KEY || k.alt == null) continue;
                CHARS.put(k.label.charAt(0), k.code);
                CHARS.put(k.alt.charAt(0), -k.code);
            }
        }
        CHARS.put(' ', 57);
    }

    static boolean isKey(int code) {
        return LABELS.get(code) != null;
    }

    static String label(int code) {
        return LABELS.get(code, "#" + code);
    }

    /** Key that types a character, negative = with SHIFT, 0 = none. */
    static int charKey(char c) {
        return CHARS.get(c);
    }

    /** Shared bottom rows: SHIFT z..m BKSP, then layer/FN/space/enter. */
    private static void addBottomRows(List<List<KeyDef>> rows, KeyDef layerSwitch) {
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
        r4.add(layerSwitch);
        r4.add(fnKey());
        r4.add(key(",", 51, "<", 1f));
        r4.add(key("SPACE", 57, null, 4.2f));
        r4.add(key(".", 52, ">", 1f));
        r4.add(action("ENTER", 28, 1.6f));
        rows.add(r4);
    }

    private static List<List<KeyDef>> abcRows() {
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

        addBottomRows(rows, layerKey("?123", "sym"));
        return rows;
    }

    private static List<List<KeyDef>> symRows() {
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

        addBottomRows(rows, layerKey("ABC", "abc"));
        return rows;
    }

    private void rebuild() {
        releaseAllHeld();
        modButtons.clear();
        box.removeAllViews();

        if (picker != null) addKeyRow(pickerRow(), dp(36));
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
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(2), 0, dp(2));
        for (KeyDef k : keys) {
            Button btn = makeKeyButton(k);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, height, k.weight);
            lp.leftMargin = dp(2);
            lp.rightMargin = dp(2);
            row.addView(btn, lp);
        }
        box.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private Button makeKeyButton(final KeyDef k) {
        final Button btn = new Button(context);
        btn.setAllCaps(false);
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setMinHeight(0);
        btn.setMinimumHeight(0);
        btn.setPadding(dp(2), 0, dp(2), 0);
        btn.setSingleLine(false);

        SpannableStringBuilder text = new SpannableStringBuilder(k.label);
        int size = k.kind == KIND_KEY ? 14 : 11;
        if (k.alt != null) {
            int start = text.length();
            text.append("\n").append(k.alt);
            text.setSpan(new RelativeSizeSpan(0.62f), start, text.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new ForegroundColorSpan(Ui.COLOR_MUTED), start, text.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        btn.setText(text);
        btn.setTextSize(size);
        // A modifier that is still on keeps its colour after a layer switch.
        styleKey(btn, k, k.kind == KIND_MOD && Boolean.TRUE.equals(mods.get(k.modName)));
        if (k.kind == KIND_MOD) modButtons.put(btn, k);

        btn.setOnTouchListener((view, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (k.kind == KIND_MOD) {
                    toggleMod(k);
                } else if (k.kind == KIND_LAYER) {
                    layer = k.target;
                    rebuild();
                } else if (k.kind == KIND_FN) {
                    fnOn = !fnOn;
                    rebuild();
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
            fill = Ui.COLOR_ACCENT;
            stroke = Ui.COLOR_ACCENT;
            textColor = Ui.COLOR_INK;
        } else if (k.kind == KIND_KEY) {
            fill = Ui.COLOR_PANEL;
            stroke = Ui.COLOR_BORDER;
            textColor = Ui.COLOR_TEXT;
        } else if (k.kind == KIND_ACTION) {
            fill = Ui.COLOR_ACCENT_BG;
            stroke = Ui.COLOR_ACCENT_BORDER;
            textColor = Ui.COLOR_TEXT;
        } else {
            fill = Ui.COLOR_PANEL_2;
            stroke = Ui.COLOR_BORDER;
            textColor = Ui.COLOR_MUTED;
        }
        btn.setBackground(Ui.roundedBox(context, fill, 8, stroke));
        btn.setTextColor(textColor);
    }

    // ------------------------------------------------------------------
    // Key state
    // ------------------------------------------------------------------
    private void toggleMod(KeyDef k) {
        boolean now = !Boolean.TRUE.equals(mods.get(k.modName));
        if (picker == null) {
            host.onKeyTap();
            host.sendKey(k.code, now);
        }
        showMod(k.modName, now);
        if (picker != null) picker.onPickModifiers(activeModifiers());
    }

    private void showMod(String name, boolean on) {
        mods.put(name, on);
        for (Map.Entry<Button, KeyDef> entry : modButtons.entrySet()) {
            if (name.equals(entry.getValue().modName)) {
                styleKey(entry.getKey(), entry.getValue(), on);
            }
        }
    }

    private int[] activeModifiers() {
        int[] codes = new int[MOD_NAMES.length];
        int count = 0;
        for (String name : MOD_NAMES) {
            if (Boolean.TRUE.equals(mods.get(name))) codes[count++] = modCode(name);
        }
        return java.util.Arrays.copyOf(codes, count);
    }

    /** Picker only: switch on exactly these modifiers. */
    void setModifiers(int[] codes) {
        for (String name : MOD_NAMES) {
            boolean on = false;
            for (int code : codes) on |= code == modCode(name);
            showMod(name, on);
        }
        picker.onPickModifiers(activeModifiers());
    }

    /** Let go of the sticky modifiers (before a combo adds its own). */
    void releaseModifiers() {
        for (String name : MOD_NAMES) {
            if (!Boolean.TRUE.equals(mods.get(name))) continue;
            host.sendKey(modCode(name), false);
            showMod(name, false);
        }
    }

    private void pressKey(final Button btn, final KeyDef k) {
        if (picker != null) {
            picker.onPickKey(k.code, k.needShift);
            return;
        }
        host.onKeyTap();
        boolean needShift = k.needShift && !Boolean.TRUE.equals(mods.get("shift"));
        if (needShift) host.sendKey(KEY_LEFTSHIFT, true);
        host.sendKey(k.code, true);
        final HeldKey h = new HeldKey(k, needShift);
        held.put(btn, h);
        styleKey(btn, k, true);

        if (k.kind == KIND_REPEAT) {
            h.task = () -> {
                if (!held.containsKey(btn)) return;
                host.sendKey(k.code, false);
                host.sendKey(k.code, true);
                handler.postDelayed(h.task, 65);
            };
            handler.postDelayed(h.task, 420);
        }
    }

    private void releaseKey(Button btn) {
        HeldKey h = held.remove(btn);
        if (h == null) return;
        if (h.task != null) handler.removeCallbacks(h.task);
        host.sendKey(h.def.code, false);
        if (h.autoShift) host.sendKey(KEY_LEFTSHIFT, false);
        styleKey(btn, h.def, false);
    }

    /** Release every key that is held down (not the sticky modifiers). */
    void releaseAllHeld() {
        for (Map.Entry<Button, HeldKey> entry : held.entrySet()) {
            HeldKey h = entry.getValue();
            if (h.task != null) handler.removeCallbacks(h.task);
            host.sendKey(h.def.code, false);
            if (h.autoShift) host.sendKey(KEY_LEFTSHIFT, false);
            styleKey(entry.getKey(), h.def, false);
        }
        held.clear();
    }
}
