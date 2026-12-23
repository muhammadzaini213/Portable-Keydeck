package id.keydeck.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * One button of the DECK page: a name, a colour, and either the keys it holds
 * down, the steps of a macro it runs, or the ID of an action on the PC.
 */
final class Combo {
    static final int MAX_NAME = 24;
    static final int MAX_STEPS = 32;
    private static final int MAX_KEYS = 6;

    /** Fill colours to choose from; the stored value is the index. */
    static final int[] COLORS = {
            Ui.COLOR_PANEL, Ui.COLOR_ACCENT, 0xFF8C2F2F, 0xFF9A5A1A,
            0xFF2F6B3A, 0xFF1F6A6A, 0xFF2C4F8C, 0xFF5E3B86,
    };

    final String name;
    final int color;
    /** Linux key codes in the order they go down; empty for a macro or an action. */
    final int[] keys;
    /** Null unless this is a macro. */
    final List<MacroStep> steps;
    /** Null unless this starts an action on the PC. */
    final String action;

    private Combo(String name, int color, int[] keys, List<MacroStep> steps, String action) {
        this.name = name;
        this.color = color;
        this.keys = keys;
        this.steps = steps;
        this.action = action;
    }

    Combo(String name, int color, int... keys) {
        this(name, color, keys, null, null);
    }

    static Combo macro(String name, int color, List<MacroStep> steps) {
        return new Combo(name, color, new int[0], steps, null);
    }

    static Combo action(String name, int color, String id) {
        return new Combo(name, color, new int[0], null, id);
    }

    boolean isMacro() {
        return steps != null;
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
    // JSON: {"n":"Copy","c":0,"k":[29,46]} or {"n":…,"c":…,"s":[steps]}
    // or {"n":…,"c":…,"a":"<action ID>"}
    // Everything is checked: an imported file goes through here too.
    // ------------------------------------------------------------------
    JSONObject toJson() throws JSONException {
        JSONObject json = new JSONObject().put("n", name).put("c", color);
        if (action != null) return json.put("a", action);
        if (!isMacro()) return json.put("k", keysToJson(keys));
        JSONArray list = new JSONArray();
        for (MacroStep step : steps) list.put(step.toJson());
        return json.put("s", list);
    }

    static Combo fromJson(JSONObject json) throws JSONException {
        String name = json.getString("n");
        int color = json.getInt("c");
        if (name.length() > MAX_NAME || color < 0 || color >= COLORS.length) {
            throw new JSONException("bad button");
        }
        if (json.has("a")) {
            String id = json.getString("a");
            if (!PcActions.isId(id)) throw new JSONException("bad action ID");
            return action(name, color, id);
        }
        if (!json.has("s")) return new Combo(name, color, keysFromJson(json.getJSONArray("k")));
        JSONArray list = json.getJSONArray("s");
        if (list.length() == 0 || list.length() > MAX_STEPS) throw new JSONException("bad step count");
        List<MacroStep> steps = new ArrayList<>();
        for (int i = 0; i < list.length(); i++) steps.add(MacroStep.fromJson(list.getJSONObject(i)));
        return macro(name, color, steps);
    }

    static JSONArray keysToJson(int[] keys) {
        JSONArray codes = new JSONArray();
        for (int code : keys) codes.put(code);
        return codes;
    }

    static int[] keysFromJson(JSONArray codes) throws JSONException {
        if (codes.length() == 0 || codes.length() > MAX_KEYS) throw new JSONException("bad key count");
        int[] keys = new int[codes.length()];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = codes.getInt(i);
            if (!KeyboardPanel.isKey(keys[i])) throw new JSONException("unknown key");
        }
        return keys;
    }
}
