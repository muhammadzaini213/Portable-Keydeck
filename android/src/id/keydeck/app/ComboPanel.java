package id.keydeck.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** The DECK page: a small toolbar over the grid of combo buttons. */
final class ComboPanel implements ComboGridView.Listener, View.OnClickListener {
    private final Activity activity;
    private final KeyboardPanel.Host host;
    private final LinearLayout box;
    private final ComboGridView grid;
    private final TextView hint;
    private final Button layoutButton;
    private final Button resetButton;
    private final Button doneButton;
    private Combo[] slots;
    private Toast emptyToast;

    ComboPanel(Activity activity, KeyboardPanel.Host host) {
        this.activity = activity;
        this.host = host;
        slots = Combo.load(activity);

        box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(6), 0, 0);

        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        hint = new TextView(activity);
        hint.setTextColor(Ui.COLOR_MUTED);
        hint.setTextSize(11);
        hint.setMaxLines(2);
        hint.setPadding(dp(4), 0, dp(4), 0);
        bar.addView(hint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        layoutButton = barButton(bar, R.string.btn_layout, Ui.COLOR_TEXT);
        resetButton = barButton(bar, R.string.btn_reset, Ui.COLOR_BAD);
        doneButton = barButton(bar, R.string.btn_done, Ui.COLOR_OK);
        box.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)));

        // Together as tall as the keyboard, so the area above keeps its size.
        grid = new ComboGridView(activity, slots, this);
        box.addView(grid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(238)));
        setEditing(false);
    }

    private Button barButton(LinearLayout bar, int label, int color) {
        Button button = Ui.button(activity, activity.getString(label), color,
                Ui.COLOR_PANEL_2, Ui.COLOR_BORDER, this);
        Ui.addCompact(bar, button);
        return button;
    }

    private int dp(float value) {
        return Ui.dp(activity, value);
    }

    View view() {
        return box;
    }

    void setEditing(boolean editing) {
        grid.setEditing(editing);
        hint.setText(editing ? R.string.combo_hint_layout : R.string.combo_hint);
        layoutButton.setVisibility(editing ? View.GONE : View.VISIBLE);
        resetButton.setVisibility(editing ? View.VISIBLE : View.GONE);
        doneButton.setVisibility(editing ? View.VISIBLE : View.GONE);
    }

    boolean isEditing() {
        return grid.isEditing();
    }

    void releaseAll() {
        grid.releaseAll();
    }

    @Override
    public void onClick(View view) {
        host.onKeyTap();
        if (view == layoutButton) {
            setEditing(true);
        } else if (view == doneButton) {
            setEditing(false);
        } else if (view == resetButton) {
            new AlertDialog.Builder(activity)
                    .setMessage(R.string.combo_reset_confirm)
                    .setNegativeButton(R.string.combo_cancel, null)
                    .setPositiveButton(R.string.btn_reset, (dialog, which) -> {
                        Combo.forget(activity);
                        slots = Combo.defaults(activity);
                        grid.setSlots(slots);
                    })
                    .show();
        }
    }

    @Override
    public void sendKey(int code, boolean down) {
        host.sendKey(code, down);
    }

    @Override
    public void onKeyTap() {
        host.onKeyTap();
    }

    @Override
    public void onEditCombo(final int slot) {
        grid.releaseAll();
        ComboEditor.show(activity, slots[slot], host::onKeyTap, combo -> {
            slots[slot] = combo;
            Combo.save(activity, slots);
            grid.invalidate();
        });
    }

    @Override
    public void onEmptyTap() {
        if (emptyToast != null) emptyToast.cancel();
        emptyToast = Toast.makeText(activity, R.string.combo_empty, Toast.LENGTH_SHORT);
        emptyToast.show();
    }

    @Override
    public void onCombosMoved() {
        Combo.save(activity, slots);
    }
}
