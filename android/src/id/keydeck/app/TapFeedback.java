package id.keydeck.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;

/** Click sound and vibration on taps, switched per phone in Settings. */
final class TapFeedback {
    private final AudioManager audioManager;
    private final Vibrator vibrator;
    private final SharedPreferences prefs;
    private boolean sound;
    private boolean vibrate;

    TapFeedback(Context context) {
        audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        vibrator = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
        prefs = Prefs.get(context);
        sound = prefs.getBoolean(Prefs.SOUND, false);
        vibrate = prefs.getBoolean(Prefs.VIBRATE, true);
    }

    boolean sound() {
        return sound;
    }

    boolean vibrate() {
        return vibrate;
    }

    void setSound(boolean on) {
        sound = on;
        prefs.edit().putBoolean(Prefs.SOUND, on).apply();
    }

    void setVibrate(boolean on) {
        vibrate = on;
        prefs.edit().putBoolean(Prefs.VIBRATE, on).apply();
    }

    void tap() {
        if (sound && audioManager != null) {
            // The volume variant plays even when system touch sounds are off.
            audioManager.playSoundEffect(AudioManager.FX_KEY_CLICK, 0.6f);
        }
        if (vibrate && vibrator != null && vibrator.hasVibrator()) {
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    vibrator.vibrate(VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    vibrator.vibrate(18);
                }
            } catch (RuntimeException ignored) {
                // Some devices refuse vibration (battery saver, missing hardware).
            }
        }
    }
}
