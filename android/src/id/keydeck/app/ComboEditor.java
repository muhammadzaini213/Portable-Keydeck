package id.keydeck.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Full-screen editor for one DECK button: name, colour, and keys, macro steps or a PC action. */
final class ComboEditor {
    interface Result {
        /** The new button, or null to empty the slot. */
        void onCombo(Combo combo);
    }

    // What the button does (the three tabs).
    private static final int COMBO = 0;
    private static final int MACRO = 1;
    private static final int ACTION = 2;

    private static final int[] WAITS_MS = {100, 250, 500, 1000, 2000, 3000, 5000, 10_000};

    private final Activity activity;
    private final Runnable tap;
    private final EditText name;
    private final Button[] swatches = new Button[Combo.COLORS.length];
    private final Button comboTab;
    private final Button macroTab;
    private final Button actionTab;
    private final KeyPicker picker;
    private final LinearLayout macroBox;
    private final LinearLayout stepList;
    private final List<MacroStep> steps = new ArrayList<>();
    private final PcActions actions;
    private final LinearLayout actionBox;
    /** The chosen action; may be one this PC does not offer (any more). */
    private String actionId;
    private int type;
    private int color;

    static void show(Activity activity, Combo combo, PcActions actions, Runnable tap, Result result) {
        new ComboEditor(activity, combo, actions, tap, result);
    }

    private ComboEditor(Activity activity, Combo combo, PcActions actions, Runnable tap, final Result result) {
        this.activity = activity;
        this.actions = actions;
        this.tap = tap;
        final Dialog dialog = new Dialog(activity, android.R.style.Theme_Material_NoActionBar);
        color = combo == null ? 0 : combo.color;
        actionId = combo == null ? null : combo.action;
        type = actionId != null ? ACTION
                : combo != null && combo.isMacro() ? MACRO : COMBO;
        if (type == MACRO) steps.addAll(combo.steps);

        LinearLayout box = page(combo == null ? R.string.combo_new : R.string.combo_edit);
        LinearLayout bar = (LinearLayout) box.getChildAt(0);
        if (combo != null) {
            addBarButton(bar, R.string.combo_delete, false, v -> {
                result.onCombo(null);
                dialog.dismiss();
            });
        }
        addBarButton(bar, R.string.combo_cancel, false, v -> dialog.dismiss());
        addBarButton(bar, R.string.combo_save, true, v -> {
            Combo made = build();
            if (made == null) return;
            result.onCombo(made);
            dialog.dismiss();
        });

        name = new EditText(activity);
        name.setSingleLine(true);
        name.setTextColor(Ui.COLOR_TEXT);
        name.setTextSize(15);
        name.setHintTextColor(0x809A9A9A);
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        name.setImeOptions(EditorInfo.IME_ACTION_DONE);
        name.setFilters(new InputFilter[]{new InputFilter.LengthFilter(Combo.MAX_NAME)});
        name.setPadding(dp(12), dp(10), dp(12), dp(10));
        name.setBackground(Ui.roundedBox(activity, Ui.COLOR_PANEL, 8, Ui.COLOR_BORDER));
        if (combo != null) name.setText(combo.name);
        // The hint doubles as the label: the whole editor has to fit a small phone.
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nameLp.topMargin = dp(8);
        box.addView(name, nameLp);

        LinearLayout colors = new LinearLayout(activity);
        colors.setPadding(0, dp(10), 0, dp(10));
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

        LinearLayout tabs = new LinearLayout(activity);
        tabs.setPadding(0, 0, 0, dp(8));
        comboTab = Ui.button(activity, activity.getString(R.string.combo_type_keys), 0, 0, 0, v -> setType(COMBO));
        macroTab = Ui.button(activity, activity.getString(R.string.combo_type_macro), 0, 0, 0, v -> setType(MACRO));
        actionTab = Ui.button(activity, activity.getString(R.string.combo_type_action), 0, 0, 0, v -> setType(ACTION));
        // Hidden with receivers that have no actions (before v1.5).
        actionTab.setVisibility(actions.supported || actionId != null ? View.VISIBLE : View.GONE);
        tabs.addView(comboTab, Ui.barButtonLp(activity));
        tabs.addView(macroTab, Ui.barButtonLp(activity));
        tabs.addView(actionTab, Ui.barButtonLp(activity));
        box.addView(tabs);

        picker = new KeyPicker(activity, combo == null ? new int[0] : combo.keys, tap);
        box.addView(picker.view());

        macroBox = new LinearLayout(activity);
        macroBox.setOrientation(LinearLayout.VERTICAL);
        stepList = new LinearLayout(activity);
        stepList.setOrientation(LinearLayout.VERTICAL);
        macroBox.addView(stepList);
        LinearLayout adders = new LinearLayout(activity);
        adders.setPadding(0, dp(8), 0, 0);
        adders.addView(adder(R.string.macro_add_keys, v -> editKeys(steps.size())), Ui.barButtonLp(activity));
        adders.addView(adder(R.string.macro_add_text, v -> editText(steps.size())), Ui.barButtonLp(activity));
        adders.addView(adder(R.string.macro_add_wait, v -> editWait(steps.size())), Ui.barButtonLp(activity));
        macroBox.addView(adders);
        box.addView(macroBox);
        showSteps();

        actionBox = new LinearLayout(activity);
        actionBox.setOrientation(LinearLayout.VERTICAL);
        box.addView(actionBox);
        showActions();
        applyType();

        openFullScreen(dialog, box);
    }

    // ------------------------------------------------------------------
    // Building blocks
    // ------------------------------------------------------------------
    /** A vertical page whose first child is a bar with the title. */
    private LinearLayout page(int titleText) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(8), dp(8), dp(8), dp(8));
        LinearLayout bar = new LinearLayout(activity);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(activity);
        title.setText(titleText);
        title.setTextColor(Ui.COLOR_ACCENT);
        title.setTextSize(16);
        title.setSingleLine(true);
        title.setPadding(dp(4), 0, dp(4), 0);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(bar);
        return box;
    }

    private void openFullScreen(Dialog dialog, LinearLayout box) {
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
        dialog.show();
    }

    private void addBarButton(LinearLayout bar, int label, boolean primary, View.OnClickListener click) {
        Ui.addCompact(bar, Ui.button(activity, activity.getString(label),
                primary ? Ui.COLOR_INK : Ui.COLOR_TEXT,
                primary ? Ui.COLOR_ACCENT : Ui.COLOR_PANEL_2,
                primary ? Ui.COLOR_ACCENT : Ui.COLOR_BORDER, tapped(click)));
    }

    private Button adder(int label, View.OnClickListener click) {
        return Ui.button(activity, activity.getString(label), Ui.COLOR_TEXT,
                Ui.COLOR_ACCENT_BG, Ui.COLOR_ACCENT_BORDER, tapped(click));
    }

    private View.OnClickListener tapped(View.OnClickListener click) {
        return v -> {
            tap.run();
            click.onClick(v);
        };
    }

    private int dp(float value) {
        return Ui.dp(activity, value);
    }

    private void toast(String text) {
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show();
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

    private void setType(int chosen) {
        tap.run();
        type = chosen;
        applyType();
    }

    private void applyType() {
        styleTab(comboTab, type == COMBO);
        styleTab(macroTab, type == MACRO);
        styleTab(actionTab, type == ACTION);
        picker.view().setVisibility(type == COMBO ? View.VISIBLE : View.GONE);
        macroBox.setVisibility(type == MACRO ? View.VISIBLE : View.GONE);
        actionBox.setVisibility(type == ACTION ? View.VISIBLE : View.GONE);
        name.setHint(type == COMBO ? R.string.combo_name_hint
                : type == MACRO ? R.string.macro_name_hint : R.string.action_name_hint);
    }

    private void styleTab(Button tab, boolean on) {
        tab.setBackground(Ui.roundedBox(activity, on ? Ui.COLOR_ACCENT : Ui.COLOR_PANEL, 8,
                on ? Ui.COLOR_ACCENT : Ui.COLOR_BORDER));
        tab.setTextColor(on ? Ui.COLOR_INK : Ui.COLOR_TEXT);
    }

    /** Null (with a message) while something is missing. */
    private Combo build() {
        String typed = name.getText().toString().trim();
        if (type == ACTION) {
            if (actionId == null) {
                toast(activity.getString(R.string.action_pick));
                return null;
            }
            String known = actions.names.get(actionId);
            if (typed.isEmpty()) typed = known != null ? known : activity.getString(R.string.action_on_pc);
            return Combo.action(typed, color, actionId);
        }
        if (type == MACRO) {
            if (steps.isEmpty()) {
                toast(activity.getString(R.string.macro_no_steps));
                return null;
            }
            return Combo.macro(typed.isEmpty() ? activity.getString(R.string.combo_type_macro) : typed,
                    color, new ArrayList<>(steps));
        }
        int[] keys = picker.keys();
        if (keys.length == 0) {
            toast(activity.getString(R.string.combo_no_keys));
            return null;
        }
        return new Combo(typed.isEmpty() ? ComboProfile.cleanName(Combo.describe(keys)) : typed, color, keys);
    }

    // ------------------------------------------------------------------
    // Actions on the PC
    // ------------------------------------------------------------------
    private void showActions() {
        actionBox.removeAllViews();
        TextView note = new TextView(activity);
        note.setText(!actions.supported ? R.string.action_offline
                : !actions.on ? R.string.action_off
                : actions.names.isEmpty() ? R.string.action_none : R.string.action_pick);
        note.setTextColor(Ui.COLOR_MUTED);
        note.setTextSize(13);
        note.setPadding(dp(6), dp(4), dp(6), dp(8));
        actionBox.addView(note);
        for (Map.Entry<String, String> entry : actions.names.entrySet()) {
            addAction(entry.getKey(), entry.getValue());
        }
        if (actionId != null && !actions.names.containsKey(actionId)) {
            addAction(actionId, activity.getString(R.string.action_missing));
        }
    }

    private void addAction(final String id, String label) {
        boolean chosen = id.equals(actionId);
        Button button = Ui.button(activity, (chosen ? "✓  " : "") + label,
                chosen ? Ui.COLOR_ACCENT : Ui.COLOR_TEXT, chosen ? Ui.COLOR_ACCENT_BG : Ui.COLOR_PANEL,
                chosen ? Ui.COLOR_ACCENT : Ui.COLOR_BORDER, tapped(v -> {
                    actionId = id;
                    showActions();
                }));
        button.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        button.setSingleLine(true);
        button.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        lp.topMargin = dp(4);
        actionBox.addView(button, lp);
    }

    // ------------------------------------------------------------------
    // Macro steps
    // ------------------------------------------------------------------
    private void showSteps() {
        stepList.removeAllViews();
        if (steps.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText(R.string.macro_empty);
            empty.setTextColor(Ui.COLOR_MUTED);
            empty.setTextSize(13);
            empty.setPadding(dp(6), dp(8), dp(6), dp(8));
            stepList.addView(empty);
        }
        for (int i = 0; i < steps.size(); i++) stepList.addView(stepRow(i));
    }

    private View stepRow(final int index) {
        final MacroStep step = steps.get(index);
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(2), 0, dp(2));
        String what = step.keys != null ? Combo.describe(step.keys)
                : step.text != null ? "“" + step.text + "”"
                : activity.getString(R.string.macro_wait_label, seconds(step.waitMs));
        Button label = Ui.button(activity, (index + 1) + ".  " + what, Ui.COLOR_TEXT,
                Ui.COLOR_PANEL, Ui.COLOR_BORDER, tapped(v -> {
                    if (step.keys != null) editKeys(index);
                    else if (step.text != null) editText(index);
                    else editWait(index);
                }));
        label.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        label.setSingleLine(true);
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(label, new LinearLayout.LayoutParams(0, dp(40), 1f));
        Button up = Ui.button(activity, "↑", Ui.COLOR_TEXT, Ui.COLOR_PANEL_2, Ui.COLOR_BORDER, tapped(v -> {
            steps.set(index, steps.get(index - 1));
            steps.set(index - 1, step);
            showSteps();
        }));
        up.setContentDescription(activity.getString(R.string.macro_move_up));
        up.setVisibility(index == 0 ? View.INVISIBLE : View.VISIBLE);
        Button remove = Ui.button(activity, "✕", Ui.COLOR_TEXT, Ui.COLOR_PANEL_2, Ui.COLOR_BORDER, tapped(v -> {
            steps.remove(index);
            showSteps();
        }));
        remove.setContentDescription(activity.getString(R.string.combo_delete));
        for (Button button : new Button[]{up, remove}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(40), dp(40));
            lp.leftMargin = dp(4);
            row.addView(button, lp);
        }
        return row;
    }

    private static String seconds(int ms) {
        return ms % 1000 == 0 ? String.valueOf(ms / 1000) : String.valueOf(ms / 1000f);
    }

    /** index == steps.size() adds a step at the end. */
    private void putStep(int index, MacroStep step) {
        if (index < steps.size()) steps.set(index, step);
        else steps.add(step);
        showSteps();
    }

    private boolean full(int index) {
        if (index < Combo.MAX_STEPS) return false;
        toast(activity.getString(R.string.macro_full, Combo.MAX_STEPS));
        return true;
    }

    private void editKeys(final int index) {
        if (full(index)) return;
        final Dialog dialog = new Dialog(activity, android.R.style.Theme_Material_NoActionBar);
        LinearLayout box = page(R.string.macro_step_keys);
        final KeyPicker stepPicker = new KeyPicker(activity,
                index < steps.size() ? steps.get(index).keys : new int[0], tap);
        LinearLayout bar = (LinearLayout) box.getChildAt(0);
        addBarButton(bar, R.string.combo_cancel, false, v -> dialog.dismiss());
        addBarButton(bar, R.string.macro_ok, true, v -> {
            int[] keys = stepPicker.keys();
            if (keys.length == 0) {
                toast(activity.getString(R.string.combo_no_keys));
                return;
            }
            putStep(index, MacroStep.press(keys));
            dialog.dismiss();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        box.addView(stepPicker.view(), lp);
        openFullScreen(dialog, box);
    }

    private void editText(final int index) {
        if (full(index)) return;
        final EditText input = new EditText(activity);
        input.setSingleLine(true);
        // No suggestions: the text goes out exactly as typed.
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(MacroStep.MAX_TEXT)});
        if (index < steps.size()) input.setText(steps.get(index).text);
        FrameLayout frame = new FrameLayout(activity);
        frame.setPadding(dp(20), dp(8), dp(20), 0);
        frame.addView(input);
        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(R.string.macro_step_text)
                .setMessage(R.string.macro_text_note)
                .setView(frame)
                .setNegativeButton(R.string.combo_cancel, null)
                .setPositiveButton(R.string.macro_ok, null)
                .create();
        dialog.show();
        // Set after show(), so a refused text does not close the dialog.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String text = input.getText().toString();
            char bad = MacroStep.untypable(text);
            if (bad != 0) {
                input.setError(activity.getString(R.string.macro_bad_char, String.valueOf(bad)));
                return;
            }
            if (!text.isEmpty()) putStep(index, MacroStep.type(text));
            dialog.dismiss();
        });
    }

    private void editWait(final int index) {
        if (full(index)) return;
        String[] names = new String[WAITS_MS.length];
        for (int i = 0; i < names.length; i++) {
            names[i] = activity.getString(R.string.macro_seconds, seconds(WAITS_MS[i]));
        }
        new AlertDialog.Builder(activity)
                .setTitle(R.string.macro_step_wait)
                .setItems(names, (dialog, which) -> putStep(index, MacroStep.pause(WAITS_MS[which])))
                .show();
    }
}
