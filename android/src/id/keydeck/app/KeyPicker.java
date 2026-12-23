package id.keydeck.app;

import android.content.Context;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Picks modifiers plus one key on the KeyDeck keyboard, without sending them. */
final class KeyPicker implements KeyboardPanel.Picker {
    private final Context context;
    private final Runnable tap;
    private final LinearLayout box;
    private final TextView shown;
    private final KeyboardPanel keyboard;
    private int[] mods = new int[0];
    /** The key next to the modifiers; 0 = none yet. */
    private int key;
    private boolean keyNeedsShift;

    KeyPicker(Context context, int[] keys, Runnable tap) {
        this.context = context;
        this.tap = tap;
        box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);

        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        shown = new TextView(context);
        shown.setTextSize(16);
        shown.setPadding(Ui.dp(context, 12), Ui.dp(context, 8), Ui.dp(context, 12), Ui.dp(context, 8));
        shown.setBackground(Ui.roundedBox(context, Ui.COLOR_PANEL, 8, Ui.COLOR_BORDER));
        row.addView(shown, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        keyboard = new KeyboardPanel(context, this);
        Button clear = Ui.button(context, context.getString(R.string.combo_clear),
                Ui.COLOR_TEXT, Ui.COLOR_PANEL_2, Ui.COLOR_BORDER, v -> {
                    tap.run();
                    load(new int[0]);
                });
        Ui.addCompact(row, clear);
        box.addView(row);
        box.addView(keyboard.view());
        load(keys);
    }

    LinearLayout view() {
        return box;
    }

    private void load(int[] keys) {
        key = 0;
        keyNeedsShift = false;
        int[] on = new int[keys.length];
        int count = 0;
        for (int code : keys) {
            if (KeyboardPanel.isModifier(code)) on[count++] = code;
            else key = code;
        }
        keyboard.setModifiers(java.util.Arrays.copyOf(on, count));
    }

    /** Modifiers first, then the key; empty when nothing is picked. */
    int[] keys() {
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

    private void show() {
        int[] keys = keys();
        boolean none = keys.length == 0;
        shown.setText(none ? context.getString(R.string.combo_keys_hint) : Combo.describe(keys));
        shown.setTextColor(none ? Ui.COLOR_MUTED : Ui.COLOR_ACCENT);
    }

    @Override
    public void onPickKey(int code, boolean needShift) {
        tap.run();
        key = code;
        keyNeedsShift = needShift;
        show();
    }

    @Override
    public void onPickModifiers(int[] codes) {
        mods = codes;
        show();
    }
}
