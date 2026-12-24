package id.keydeck.app;

import android.content.Context;
import android.content.SharedPreferences;

/** Shared-preference names. Everything the app remembers lives in one file. */
final class Prefs {
    static final String FILE = "keydeck";
    static final String SERVER = "server";
    static final String SENS = "sens";
    /** Two-finger scroll moves the content with the fingers (default on). */
    static final String NATURAL_SCROLL = "natural_scroll";
    static final String VIEW_MODE = "view_mode";
    static final String AUDIO = "audio";
    static final String AUDIO_ONLY = "audio_only";
    static final String MODE = "mode";
    /** What fills the bottom of the deck: "keyboard" or "combos" (the DECK page). */
    static final String INPUT = "input";
    /** The DECK page buttons, see {@link Combo}. */
    static final String COMBOS = "combos";
    /** Screen stream codec: "h264" (default, when the phone can decode it) or "jpeg". */
    static final String VIDEO = "video";
    static final String SOUND = "feedback_sound";
    static final String VIBRATE = "feedback_vibrate";
    /** "" follows the phone language; otherwise "en" or "in". */
    static final String LANG = "language";

    private Prefs() {
    }

    static SharedPreferences get(Context context) {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }
}
