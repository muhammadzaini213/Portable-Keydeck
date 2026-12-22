package id.keydeck.app;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Colours and small view builders shared by every screen (dark-and-gold theme). */
final class Ui {
    static final int COLOR_BG = 0xFF1B1B1B;
    static final int COLOR_PANEL = 0xFF2D2D2D;
    static final int COLOR_PANEL_2 = 0xFF3A3A3A;
    static final int COLOR_BORDER = 0xFF4A4A4A;
    static final int COLOR_ACCENT = 0xFFFED001;
    static final int COLOR_ACCENT_BG = 0xFF3A3200;
    static final int COLOR_ACCENT_BORDER = 0xFF7A6600;
    static final int COLOR_TEXT = 0xFFF2F2F2;
    static final int COLOR_MUTED = 0xFF9A9A9A;
    static final int COLOR_INK = 0xFF1A1A00;
    static final int COLOR_OK = 0xFFFED001;
    static final int COLOR_WARN = 0xFFFED001;
    static final int COLOR_BAD = 0xFF9A9A9A;

    private Ui() {
    }

    static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable roundedBox(Context context, int color, float radiusDp, int strokeColor) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(context, radiusDp));
        if (strokeColor != 0) {
            drawable.setStroke(dp(context, 1), strokeColor);
        }
        return drawable;
    }

    static GradientDrawable dot(int color) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.OVAL);
        drawable.setColor(color);
        return drawable;
    }

    private static Button bareButton(Context context, String text, int textColor) {
        Button button = new Button(context);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextColor(textColor);
        button.setTextSize(12);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        return button;
    }

    /** Small rounded button (header, toolbars, dialogs). */
    static Button button(Context context, String text, int textColor, int backgroundColor,
                         int strokeColor, View.OnClickListener listener) {
        Button button = bareButton(context, text, textColor);
        button.setPadding(dp(context, 10), dp(context, 6), dp(context, 10), dp(context, 6));
        button.setBackground(roundedBox(context, backgroundColor, 8, strokeColor));
        button.setOnClickListener(listener);
        return button;
    }

    /** Wide panel button (mouse and audio bars). */
    static Button barButton(Context context, String text, View.OnClickListener listener) {
        Button button = bareButton(context, text, COLOR_TEXT);
        button.setPadding(dp(context, 4), dp(context, 10), dp(context, 4), dp(context, 10));
        button.setBackground(roundedBox(context, COLOR_PANEL, 12, COLOR_BORDER));
        button.setOnClickListener(listener);
        return button;
    }

    /** Gold when on, panel colour when off. */
    static void setBarButtonOn(Button button, boolean on) {
        Context context = button.getContext();
        button.setBackground(roundedBox(context, on ? COLOR_ACCENT : COLOR_PANEL, 12,
                on ? COLOR_ACCENT : COLOR_BORDER));
        button.setTextColor(on ? COLOR_INK : COLOR_TEXT);
    }

    static LinearLayout.LayoutParams barButtonLp(Context context) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(context, 2);
        lp.rightMargin = dp(context, 2);
        return lp;
    }

    static void addCompact(LinearLayout parent, Button button) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(parent.getContext(), 4);
        parent.addView(button, lp);
    }

    static TextView sectionLabel(Context context, int text) {
        TextView label = new TextView(context);
        label.setText(text);
        label.setTextColor(COLOR_MUTED);
        label.setTextSize(12);
        label.setAllCaps(true);
        label.setPadding(dp(context, 6), dp(context, 14), 0, dp(context, 6));
        return label;
    }

    static float clamp(float value, float min, float max) {
        return Math.min(max, Math.max(min, value));
    }
}
