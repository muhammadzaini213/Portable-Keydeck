package id.keydeck.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** A named set of DECK buttons. */
final class ComboProfile {
    static final int SLOTS = 16;
    static final int MAX_PROFILES = 20;

    /** Ready-made sets, in the order the "new profile" list shows them. */
    static final String[] TEMPLATES = {"empty", "general", "coding", "krita", "obs", "game"};

    String name;
    /** What RESET goes back to; unknown or "empty" = no buttons. */
    final String template;
    Combo[] slots;

    private ComboProfile(String name, String template, Combo[] slots) {
        this.name = name;
        this.template = template;
        this.slots = slots;
    }

    static ComboProfile fromTemplate(Context context, String template) {
        return new ComboProfile(templateName(context, template), template, templateSlots(context, template));
    }

    static String templateName(Context context, String template) {
        switch (template) {
            case "general":
                return context.getString(R.string.profile_general);
            case "coding":
                return context.getString(R.string.profile_coding);
            case "krita":
                return "Krita";
            case "obs":
                return "OBS";
            case "game":
                return context.getString(R.string.profile_game);
            default:
                return context.getString(R.string.profile_empty);
        }
    }

    boolean startsEmpty() {
        for (String known : TEMPLATES) {
            if (known.equals(template)) return "empty".equals(template);
        }
        return true;
    }

    void reset(Context context) {
        slots = templateSlots(context, template);
    }

    private static Combo[] templateSlots(Context context, String template) {
        List<Combo> list = new ArrayList<>();
        switch (template) {
            case "general":
                add(context, list, R.string.combo_copy, 29, 46);
                add(context, list, R.string.combo_paste, 29, 47);
                add(context, list, R.string.combo_undo, 29, 44);
                add(context, list, R.string.combo_switch, 56, 15);
                add(context, list, R.string.combo_screenshot, 99);
                add(context, list, R.string.combo_close_tab, 29, 17);
                break;
            case "coding": // VS Code
                add(context, list, R.string.combo_save_file, 29, 31);
                add(context, list, R.string.combo_undo, 29, 44);
                add(context, list, R.string.combo_redo, 29, 42, 44);
                add(context, list, R.string.combo_comment, 29, 53);
                add(context, list, R.string.combo_palette, 29, 42, 25);
                add(context, list, R.string.combo_open_file, 29, 25);
                add(context, list, R.string.combo_find_all, 29, 42, 33);
                add(context, list, R.string.combo_terminal, 29, 41);
                add(context, list, R.string.combo_run, 63);
                add(context, list, R.string.combo_build, 29, 42, 48);
                break;
            case "krita":
                add(context, list, R.string.combo_brush, 48);
                add(context, list, R.string.combo_eraser, 18);
                add(context, list, R.string.combo_smaller, 26);
                add(context, list, R.string.combo_larger, 27);
                add(context, list, R.string.combo_undo, 29, 44);
                add(context, list, R.string.combo_redo, 29, 42, 44);
                add(context, list, R.string.combo_fill, 33);
                add(context, list, R.string.combo_transform, 29, 20);
                add(context, list, R.string.combo_new_layer, 110);
                add(context, list, R.string.combo_mirror, 50);
                add(context, list, R.string.combo_canvas_only, 15);
                add(context, list, R.string.combo_save_file, 29, 31);
                break;
            case "obs": // OBS has no default hotkeys: these must be set there too.
                add(context, list, R.string.combo_rec_start, 29, 42, 63);
                add(context, list, R.string.combo_rec_stop, 29, 42, 64);
                add(context, list, R.string.combo_live_start, 29, 42, 65);
                add(context, list, R.string.combo_live_stop, 29, 42, 66);
                add(context, list, R.string.combo_scene_1, 29, 42, 59);
                add(context, list, R.string.combo_scene_2, 29, 42, 60);
                add(context, list, R.string.combo_scene_3, 29, 42, 61);
                add(context, list, R.string.combo_mic, 29, 42, 67);
                break;
            case "game":
                add(context, list, R.string.combo_quick_save, 63);
                add(context, list, R.string.combo_quick_load, 67);
                add(context, list, R.string.combo_map, 50);
                add(context, list, R.string.combo_inventory, 23);
                add(context, list, R.string.combo_overlay, 42, 15);
                add(context, list, R.string.combo_screenshot, 88);
                add(context, list, R.string.combo_menu, 1);
                break;
            default:
                break;
        }
        Combo[] slots = new Combo[SLOTS];
        for (int i = 0; i < list.size(); i++) slots[i] = list.get(i);
        return slots;
    }

    private static void add(Context context, List<Combo> list, int name, int... keys) {
        list.add(new Combo(context.getString(name), 0, keys));
    }

    static String cleanName(String name) {
        String clean = name.trim();
        return clean.length() > Combo.MAX_NAME ? clean.substring(0, Combo.MAX_NAME) : clean;
    }

    // ------------------------------------------------------------------
    // Storage
    // ------------------------------------------------------------------
    /** All profiles and the one in use. */
    static final class Book {
        final List<ComboProfile> profiles = new ArrayList<>();
        int active = 0;

        ComboProfile current() {
            return profiles.get(active);
        }

        /** Saved profiles; a page saved by v1.3 becomes the first one. */
        static Book load(Context context) {
            Book book = new Book();
            String saved = Prefs.get(context).getString(Prefs.COMBOS, null);
            if (saved != null) {
                try {
                    book.read(context, new JSONObject(saved));
                } catch (JSONException exc) {
                    book.profiles.clear();
                }
            }
            if (book.profiles.isEmpty()) book.profiles.add(fromTemplate(context, "general"));
            if (book.active < 0 || book.active >= book.profiles.size()) book.active = 0;
            return book;
        }

        private void read(Context context, JSONObject json) throws JSONException {
            if (!json.has("profiles")) {
                ComboProfile first = fromTemplate(context, "general");
                first.slots = slotsFromJson(json.getJSONArray("slots"), false);
                profiles.add(first);
                return;
            }
            JSONArray list = json.getJSONArray("profiles");
            for (int i = 0; i < list.length() && i < MAX_PROFILES; i++) {
                JSONObject item = list.getJSONObject(i);
                profiles.add(new ComboProfile(item.getString("n"), item.optString("t"),
                        slotsFromJson(item.getJSONArray("slots"), false)));
            }
            active = json.optInt("active");
        }

        void save(Context context) {
            try {
                JSONArray list = new JSONArray();
                for (ComboProfile profile : profiles) {
                    list.put(new JSONObject().put("n", profile.name).put("t", profile.template)
                            .put("slots", slotsToJson(profile.slots)));
                }
                String text = new JSONObject().put("v", 2).put("active", active)
                        .put("profiles", list).toString();
                Prefs.get(context).edit().putString(Prefs.COMBOS, text).apply();
            } catch (JSONException ignored) {
                // Only NaN numbers can fail, and there are none.
            }
        }
    }

    private static JSONArray slotsToJson(Combo[] slots) throws JSONException {
        JSONArray list = new JSONArray();
        for (Combo combo : slots) list.put(combo == null ? JSONObject.NULL : combo.toJson());
        return list;
    }

    /** Strict refuses the whole list for one bad button; otherwise it is left out. */
    private static Combo[] slotsFromJson(JSONArray list, boolean strict) throws JSONException {
        if (strict && list.length() > SLOTS) throw new JSONException("too many buttons");
        Combo[] slots = new Combo[SLOTS];
        for (int i = 0; i < SLOTS && i < list.length(); i++) {
            if (list.isNull(i)) continue;
            try {
                slots[i] = Combo.fromJson(list.getJSONObject(i));
            } catch (JSONException exc) {
                if (strict) throw exc;
            }
        }
        return slots;
    }

    // ------------------------------------------------------------------
    // Files: {"keydeck":"deck-profile","v":1,"name":…,"slots":[…]}
    // ------------------------------------------------------------------
    private static final String FILE_KIND = "deck-profile";

    String toFile() throws JSONException {
        return new JSONObject().put("keydeck", FILE_KIND).put("v", 1).put("name", name)
                .put("slots", slotsToJson(slots)).toString(2);
    }

    static ComboProfile fromFile(String text) throws JSONException {
        JSONObject json = new JSONObject(text);
        if (!FILE_KIND.equals(json.optString("keydeck")) || json.getInt("v") != 1) {
            throw new JSONException("not a KeyDeck profile");
        }
        String name = cleanName(json.getString("name"));
        if (name.isEmpty()) throw new JSONException("no name");
        return new ComboProfile(name, "", slotsFromJson(json.getJSONArray("slots"), true));
    }

    int count(boolean macrosOnly) {
        int count = 0;
        for (Combo combo : slots) {
            if (combo != null && (!macrosOnly || combo.isMacro())) count++;
        }
        return count;
    }
}
