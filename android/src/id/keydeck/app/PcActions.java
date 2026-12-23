package id.keydeck.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The actions the connected receiver offers. The phone knows only their names
 * and IDs; the commands stay on the PC.
 */
final class PcActions {
    private static final int MAX = 64;

    /** No list yet: offline, or a receiver without this feature. */
    static final PcActions NONE = new PcActions(false, false);

    final boolean supported;
    /** Whether the user allowed them in the receiver window. */
    final boolean on;
    /** ID -> name, in the receiver's order. */
    final Map<String, String> names = new LinkedHashMap<>();

    private PcActions(boolean supported, boolean on) {
        this.supported = supported;
        this.on = on;
    }

    static boolean isId(String text) {
        return text.matches("[0-9a-f]{16}");
    }

    /** {"t":"al","on":1,"a":[{"i":"<id>","n":"<name>"}]} */
    static PcActions fromMessage(JSONObject message) {
        PcActions actions = new PcActions(true, message.optInt("on") == 1);
        JSONArray list = message.optJSONArray("a");
        for (int i = 0; list != null && i < list.length() && i < MAX; i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null) continue;
            String id = item.optString("i");
            String name = ComboProfile.cleanName(item.optString("n"));
            if (isId(id) && !name.isEmpty()) actions.names.put(id, name);
        }
        return actions;
    }
}
