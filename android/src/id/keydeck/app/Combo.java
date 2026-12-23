package id.keydeck.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

/** One button of the DECK page: a name, a colour and the keys it holds down. */
final class Combo {
    /** Slots on the page. */
    static final int SLOTS = 16;
    private static final int MAX_KEYS = 6;
    private static final int MAX_NAME = 24;

    /** Fill colours to choose from; the stored value is the index. */
    static final int[] COLORS = {
            Ui.COLOR_PANEL, Ui.COLOR_ACCENT, 0xFF8C2F2F, 0xFF9A5A1A,
            0xFF2F6B3A, 0xFF1F6A6A, 0xFF2C4F8C, 0xFF5E3B86,
    };

    final String name;
    final int color;
    /** Linux key codes in the order they go down. */
    final int[] keys;

    Combo(String name, int color, int... keys) {
        this.name = name.length() > MAX_NAME ? name.substring(0, MAX_NAME) : name;
        this.color = color >= 0 && color < COLORS.length ? color : 0;
        this.keys = keys;
    }

    int fill() {
        return COLORS[color];
    }

    int textColor() {
        return COLORS[color] == Ui.COLOR_ACCENT ? Ui.COLOR_INK : Ui.COLOR_TEXT;
    }

    /** "CTRL + C" */
    static String describe(int[] keys) {
        StringBuilder text = new StringBuilder();
        for (int code : keys) {
            if (text.length() > 0) text.append(" + ");
            text.append(KeyboardPanel.label(code));
        }
        return text.toString();
    }

    // ------------------------------------------------------------------
    // Storage: {"v":1,"slots":[{"n":"Copy","c":0,"k":[29,46]}, null, …]}
    // ------------------------------------------------------------------
    static Combo[] defaults(Context context) {
        Combo[] slots = new Combo[SLOTS];
        slots[0] = new Combo(context.getString(R.string.combo_copy), 0, 29, 46);
        slots[1] = new Combo(context.getString(R.string.combo_paste), 0, 29, 47);
        slots[2] = new Combo(context.getString(R.string.combo_undo), 0, 29, 44);
        slots[3] = new Combo(context.getString(R.string.combo_switch), 0, 56, 15);
        slots[4] = new Combo(context.getString(R.string.combo_screenshot), 0, 99);
        slots[5] = new Combo(context.getString(R.string.combo_close_tab), 0, 29, 17);
        return slots;
    }

    /** The saved page, or the defaults if there is none (or it is damaged). */
    static Combo[] load(Context context) {
        String saved = Prefs.get(context).getString(Prefs.COMBOS, null);
        if (saved == null) return defaults(context);
        try {
            JSONArray list = new JSONObject(saved).getJSONArray("slots");
            Combo[] slots = new Combo[SLOTS];
            for (int i = 0; i < SLOTS && i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                JSONArray codes = item.getJSONArray("k");
                if (codes.length() == 0 || codes.length() > MAX_KEYS) continue;
                int[] keys = new int[codes.length()];
                for (int k = 0; k < keys.length; k++) keys[k] = codes.getInt(k);
                slots[i] = new Combo(item.optString("n"), item.optInt("c"), keys);
            }
            return slots;
        } catch (org.json.JSONException exc) {
            return defaults(context);
        }
    }

    static void save(Context context, Combo[] slots) {
        SharedPreferences.Editor editor = Prefs.get(context).edit();
        try {
            JSONArray list = new JSONArray();
            for (Combo combo : slots) {
                if (combo == null) {
                    list.put(JSONObject.NULL);
                    continue;
                }
                JSONArray codes = new JSONArray();
                for (int code : combo.keys) codes.put(code);
                list.put(new JSONObject().put("n", combo.name).put("c", combo.color).put("k", codes));
            }
            editor.putString(Prefs.COMBOS, new JSONObject().put("v", 1).put("slots", list).toString());
        } catch (org.json.JSONException exc) {
            return;
        }
        editor.apply();
    }

    static void forget(Context context) {
        Prefs.get(context).edit().remove(Prefs.COMBOS).apply();
    }
}
