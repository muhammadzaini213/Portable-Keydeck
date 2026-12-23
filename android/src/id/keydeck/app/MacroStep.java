package id.keydeck.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** One step of a macro: press keys together, type a text, or wait. */
final class MacroStep {
    static final int MAX_TEXT = 200;
    static final int MAX_WAIT_MS = 10_000;

    /** Exactly one of these is set; a wait has neither keys nor text. */
    final int[] keys;
    final String text;
    final int waitMs;

    private MacroStep(int[] keys, String text, int waitMs) {
        this.keys = keys;
        this.text = text;
        this.waitMs = waitMs;
    }

    static MacroStep press(int[] keys) {
        return new MacroStep(keys, null, 0);
    }

    static MacroStep type(String text) {
        return new MacroStep(null, text, 0);
    }

    static MacroStep pause(int waitMs) {
        return new MacroStep(null, null, waitMs);
    }

    /** The first character no key can type, or 0 if the text is fine. */
    static char untypable(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (KeyboardPanel.charKey(text.charAt(i)) == 0) return text.charAt(i);
        }
        return 0;
    }

    // {"k":[29,38]} · {"t":"text"} · {"w":500}
    JSONObject toJson() throws JSONException {
        if (keys != null) return new JSONObject().put("k", Combo.keysToJson(keys));
        if (text != null) return new JSONObject().put("t", text);
        return new JSONObject().put("w", waitMs);
    }

    static MacroStep fromJson(JSONObject json) throws JSONException {
        if (json.has("k")) return press(Combo.keysFromJson(json.getJSONArray("k")));
        if (json.has("t")) {
            String text = json.getString("t");
            if (text.isEmpty() || text.length() > MAX_TEXT || untypable(text) != 0) {
                throw new JSONException("bad text step");
            }
            return type(text);
        }
        int wait = json.getInt("w");
        if (wait < 1 || wait > MAX_WAIT_MS) throw new JSONException("bad wait step");
        return pause(wait);
    }
}
