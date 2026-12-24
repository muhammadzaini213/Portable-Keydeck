package id.keydeck.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;

/** The ⋮ settings dialog: tap feedback, touchpad, screen stream and language. */
final class SettingsDialog {
    interface Host {
        float sensitivity();

        /** Store a new sensitivity; returns the clamped value. */
        float setSensitivity(float value);

        boolean naturalScroll();

        void setNaturalScroll(boolean on);

        /** The phone can decode H.264. */
        boolean h264Available();

        boolean h264();

        void setH264(boolean on);
    }

    private SettingsDialog() {
    }

    static void show(final Activity activity, final TapFeedback feedback, final Host host) {
        final SharedPreferences prefs = Prefs.get(activity);
        final AlertDialog.Builder builder = new AlertDialog.Builder(activity).setTitle(R.string.settings_title);
        final Context ctx = builder.getContext();

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Ui.dp(ctx, 20), Ui.dp(ctx, 8), Ui.dp(ctx, 20), 0);

        CheckBox sound = new CheckBox(ctx);
        sound.setText(R.string.settings_sound);
        sound.setChecked(feedback.sound());
        sound.setOnCheckedChangeListener((button, isChecked) -> {
            feedback.setSound(isChecked);
            if (isChecked) feedback.tap();
        });
        box.addView(sound);

        CheckBox vibrate = new CheckBox(ctx);
        vibrate.setText(R.string.settings_vibration);
        vibrate.setChecked(feedback.vibrate());
        vibrate.setOnCheckedChangeListener((button, isChecked) -> {
            feedback.setVibrate(isChecked);
            if (isChecked) feedback.tap();
        });
        box.addView(vibrate);

        box.addView(Ui.sectionLabel(ctx, R.string.settings_sensitivity));
        LinearLayout sensRow = new LinearLayout(ctx);
        sensRow.setOrientation(LinearLayout.HORIZONTAL);
        sensRow.setGravity(Gravity.CENTER_VERTICAL);
        sensRow.setPadding(Ui.dp(ctx, 6), 0, 0, 0);
        final TextView sensValue = new TextView(ctx);
        sensValue.setTextColor(Ui.COLOR_ACCENT);
        sensValue.setTextSize(16);
        sensValue.setGravity(Gravity.CENTER);
        showSensitivity(sensValue, host.sensitivity());
        Button sensDown = Ui.button(ctx, "−", Ui.COLOR_TEXT, Ui.COLOR_PANEL, Ui.COLOR_BORDER, v -> {
            showSensitivity(sensValue, host.setSensitivity(host.sensitivity() - 0.1f));
        });
        Button sensUp = Ui.button(ctx, "+", Ui.COLOR_TEXT, Ui.COLOR_PANEL, Ui.COLOR_BORDER, v -> {
            showSensitivity(sensValue, host.setSensitivity(host.sensitivity() + 0.1f));
        });
        sensRow.addView(sensDown, new LinearLayout.LayoutParams(Ui.dp(ctx, 48), ViewGroup.LayoutParams.WRAP_CONTENT));
        sensRow.addView(sensValue, new LinearLayout.LayoutParams(Ui.dp(ctx, 64), ViewGroup.LayoutParams.WRAP_CONTENT));
        sensRow.addView(sensUp, new LinearLayout.LayoutParams(Ui.dp(ctx, 48), ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(sensRow);

        CheckBox natural = new CheckBox(ctx);
        natural.setText(R.string.settings_natural_scroll);
        natural.setChecked(host.naturalScroll());
        natural.setOnCheckedChangeListener((button, isChecked) -> host.setNaturalScroll(isChecked));
        LinearLayout.LayoutParams naturalLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        naturalLp.topMargin = Ui.dp(ctx, 8);
        box.addView(natural, naturalLp);

        if (host.h264Available()) {
            box.addView(Ui.sectionLabel(ctx, R.string.settings_video));
            RadioGroup video = new RadioGroup(ctx);
            RadioButton smooth = new RadioButton(ctx);
            smooth.setId(View.generateViewId());
            smooth.setText(R.string.video_h264);
            RadioButton compatible = new RadioButton(ctx);
            compatible.setId(View.generateViewId());
            compatible.setText(R.string.video_jpeg);
            video.addView(smooth);
            video.addView(compatible);
            (host.h264() ? smooth : compatible).setChecked(true);
            final int smoothId = smooth.getId();
            video.setOnCheckedChangeListener((group, checkedId) -> host.setH264(checkedId == smoothId));
            box.addView(video);
        }

        box.addView(Ui.sectionLabel(ctx, R.string.settings_language));
        final String[] codes = {"", "en", "in"};
        String[] names = {activity.getString(R.string.lang_system), "English", "Bahasa Indonesia"};
        final String current = prefs.getString(Prefs.LANG, "");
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
        langs.setOnCheckedChangeListener((group, checkedId) -> {
            View picked = group.findViewById(checkedId);
            if (picked == null) return;
            String code = (String) picked.getTag();
            if (code.equals(prefs.getString(Prefs.LANG, ""))) return;
            // commit() so the new activity reads the choice in attachBaseContext.
            prefs.edit().putString(Prefs.LANG, code).commit();
            dialog.dismiss();
            activity.recreate();
        });
        dialog.show();
    }

    private static void showSensitivity(TextView view, float value) {
        view.setText(String.format(Locale.US, "%.1f", value));
    }
}
