package id.keydeck.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Full-screen editor for one DECK button: name, colour, keys. */
final class ComboEditor implements KeyboardPanel.Picker {
    interface Result {
        /** The new button, or null to empty the slot. */
        void onCombo(Combo combo);
    }

    private final Activity activity;
    private final Dialog dialog;
    private final Runnable tap;
    private final EditText name;
    private final TextView keysText;
    private final KeyboardPanel keyboard;
    private final Button[] swatches = new Button[Combo.COLORS.length];
    private int color;
    private int[] mods = new int[0];
    /** The key next to the modifiers; 0 = none yet. */
    private int key;
    private boolean keyNeedsShift;

    static void show(Activity activity, Combo combo, Runnable tap, Result result) {
        new ComboEditor(activity, combo, tap, result).dialog.show();
    }

    private ComboEditor(Activity activity, Combo combo, Runnable tap, final Result result) {
        this.activity = activity;
        this.tap = tap;
        dialog = new Dialog(activity, android.R.style.Theme_Material_NoActionBar);
        color = combo == null ? 0 : combo.color;

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(8), dp(8), dp(8), dp(8));

        LinearLayout bar = new LinearLayout(activity);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(activity);
        title.setText(combo == null ? R.string.combo_new : R.string.combo_edit);
        title.setTextColor(Ui.COLOR_ACCENT);
        title.setTextSize(16);
        title.setSingleLine(true);
        title.setPadding(dp(4), 0, dp(4), 0);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (combo != null) {
            addBarButton(bar, R.string.combo_delete, false, v -> {
                result.onCombo(null);
                dialog.dismiss();
            });
        }
        addBarButton(bar, R.string.combo_cancel, false, v -> dialog.dismiss());
        addBarButton(bar, R.string.combo_save, true, v -> {
            int[] keys = keys();
            if (keys.length == 0) {
                Toast.makeText(activity, R.string.combo_no_keys, Toast.LENGTH_SHORT).show();
                return;
            }
            String typed = nameText();
            result.onCombo(new Combo(typed.isEmpty() ? Combo.describe(keys) : typed, color, keys));
            dialog.dismiss();
        });
        box.addView(bar);

        name = new EditText(activity);
        name.setSingleLine(true);
        name.setTextColor(Ui.COLOR_TEXT);
        name.setTextSize(15);
        name.setHint(R.string.combo_name_hint);
        name.setHintTextColor(0x809A9A9A);
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        name.setImeOptions(EditorInfo.IME_ACTION_DONE);
        name.setFilters(new InputFilter[]{new InputFilter.LengthFilter(24)});
        name.setPadding(dp(12), dp(10), dp(12), dp(10));
        name.setBackground(Ui.roundedBox(activity, Ui.COLOR_PANEL, 8, Ui.COLOR_BORDER));
        if (combo != null) name.setText(combo.name);
        // The hint doubles as the label: the whole editor has to fit a small phone.
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nameLp.topMargin = dp(8);
        box.addView(name, nameLp);

        box.addView(Ui.sectionLabel(activity, R.string.combo_color));
        LinearLayout colors = new LinearLayout(activity);
        for (int i = 0; i < swatches.length; i++) {
            final int index = i;
            swatches[i] = Ui.button(activity, "", Ui.COLOR_TEXT, 0, 0, v -> {
                tap.run();
                color = index;
                showColor();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(36), 1f);
            lp.leftMargin = lp.rightMargin = dp(3);
            colors.addView(swatches[i], lp);
        }
        box.addView(colors);
        showColor();

        box.addView(Ui.sectionLabel(activity, R.string.combo_keys));
        LinearLayout keysRow = new LinearLayout(activity);
        keysRow.setGravity(Gravity.CENTER_VERTICAL);
        keysText = new TextView(activity);
        keysText.setTextSize(16);
        keysText.setPadding(dp(12), dp(8), dp(12), dp(8));
        keysText.setBackground(Ui.roundedBox(activity, Ui.COLOR_PANEL, 8, Ui.COLOR_BORDER));
        keysRow.addView(keysText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button clear = Ui.button(activity, activity.getString(R.string.combo_clear),
                Ui.COLOR_TEXT, Ui.COLOR_PANEL_2, Ui.COLOR_BORDER, null);
        Ui.addCompact(keysRow, clear);
        box.addView(keysRow);

        keyboard = new KeyboardPanel(activity, this);
        clear.setOnClickListener(v -> {
            tap.run();
            key = 0;
            keyNeedsShift = false;
            keyboard.setModifiers(new int[0]);
        });
        box.addView(keyboard.view());
        loadKeys(combo == null ? new int[0] : combo.keys);

        ScrollView scroll = new ScrollView(activity);
        scroll.setBackgroundColor(Ui.COLOR_BG);
        scroll.setFillViewport(true);
        // Takes the first focus, so the phone keyboard opens only on demand.
        box.setFocusableInTouchMode(true);
        scroll.addView(box);
        dialog.setContentView(scroll);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        }
    }

    private void addBarButton(LinearLayout bar, int label, boolean primary, View.OnClickListener click) {
        Ui.addCompact(bar, Ui.button(activity, activity.getString(label),
                primary ? Ui.COLOR_INK : Ui.COLOR_TEXT,
                primary ? Ui.COLOR_ACCENT : Ui.COLOR_PANEL_2,
                primary ? Ui.COLOR_ACCENT : Ui.COLOR_BORDER, v -> {
                    tap.run();
                    click.onClick(v);
                }));
    }

    private int dp(float value) {
        return Ui.dp(activity, value);
    }

    private String nameText() {
        return name.getText().toString().trim();
    }

    private void showColor() {
        for (int i = 0; i < swatches.length; i++) {
            boolean chosen = i == color;
            swatches[i].setBackground(Ui.roundedBox(activity, Combo.COLORS[i], 8,
                    chosen ? Ui.COLOR_TEXT : Ui.COLOR_BORDER));
            swatches[i].setTextColor(Combo.COLORS[i] == Ui.COLOR_ACCENT ? Ui.COLOR_INK : Ui.COLOR_TEXT);
            swatches[i].setText(chosen ? "✓" : "");
        }
    }

    // ------------------------------------------------------------------
    // Keys
    // ------------------------------------------------------------------
    private void loadKeys(int[] keys) {
        int modCount = 0;
        for (int code : keys) {
            if (KeyboardPanel.isModifier(code)) modCount++;
            else key = code;
        }
        int[] on = new int[modCount];
        int next = 0;
        for (int code : keys) {
            if (KeyboardPanel.isModifier(code)) on[next++] = code;
        }
        keyboard.setModifiers(on);
    }

    /** Modifiers first, then the key. */
    private int[] keys() {
        boolean addShift = key != 0 && keyNeedsShift;
        for (int code : mods) {
            if (code == KeyboardPanel.KEY_LEFTSHIFT) addShift = false;
        }
        int[] keys = java.util.Arrays.copyOf(mods, mods.length + (addShift ? 1 : 0) + (key != 0 ? 1 : 0));
        int next = mods.length;
        if (addShift) keys[next++] = KeyboardPanel.KEY_LEFTSHIFT;
        if (key != 0) keys[next] = key;
        return keys;
    }

    private void showKeys() {
        int[] keys = keys();
        boolean none = keys.length == 0;
        keysText.setText(none ? activity.getString(R.string.combo_keys_hint) : Combo.describe(keys));
        keysText.setTextColor(none ? Ui.COLOR_MUTED : Ui.COLOR_ACCENT);
    }

    @Override
    public void onPickKey(int code, boolean needShift) {
        tap.run();
        hidePhoneKeyboard();
        key = code;
        keyNeedsShift = needShift;
        showKeys();
    }

    @Override
    public void onPickModifiers(int[] codes) {
        mods = codes;
        showKeys();
    }

    private void hidePhoneKeyboard() {
        InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(name.getWindowToken(), 0);
        name.clearFocus();
    }
}
