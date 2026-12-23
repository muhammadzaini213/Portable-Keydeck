package id.keydeck.app;

import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;

/**
 * Plays one macro at a time on the main thread, as plain key events.
 * {@link #stop()} lets go of whatever is down at that moment.
 */
final class MacroRunner {
    interface Listener {
        void sendKey(int code, boolean down);

        /** The macro ended or was stopped. */
        void onMacroEnd();
    }

    /** How long a combo step stays down, and the pause after it. */
    private static final int PRESS_MS = 30;
    /** The same for each typed character. */
    private static final int TYPE_MS = 10;

    private static final class Event {
        final int code;
        final boolean down;
        final int waitMs;

        Event(int code, boolean down, int waitMs) {
            this.code = code;
            this.down = down;
            this.waitMs = waitMs;
        }
    }

    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable playNext = this::play;
    private final List<Integer> down = new ArrayList<>();
    private List<Event> events;
    private int next;

    MacroRunner(Listener listener) {
        this.listener = listener;
    }

    boolean isRunning() {
        return events != null;
    }

    void start(List<MacroStep> steps) {
        stop();
        events = new ArrayList<>();
        for (MacroStep step : steps) {
            if (step.keys != null) {
                addPress(step.keys, PRESS_MS);
            } else if (step.text != null) {
                for (int i = 0; i < step.text.length(); i++) {
                    int key = KeyboardPanel.charKey(step.text.charAt(i));
                    if (key > 0) addPress(new int[]{key}, TYPE_MS);
                    else if (key < 0) addPress(new int[]{KeyboardPanel.KEY_LEFTSHIFT, -key}, TYPE_MS);
                }
            } else {
                events.add(new Event(0, false, step.waitMs));
            }
        }
        next = 0;
        play();
    }

    private void addPress(int[] keys, int ms) {
        for (int i = 0; i < keys.length; i++) {
            events.add(new Event(keys[i], true, i == keys.length - 1 ? ms : 0));
        }
        for (int i = keys.length - 1; i >= 0; i--) {
            events.add(new Event(keys[i], false, i == 0 ? ms : 0));
        }
    }

    private void play() {
        while (events != null && next < events.size()) {
            Event event = events.get(next++);
            if (event.code != 0) {
                if (event.down) down.add(event.code);
                else down.remove((Integer) event.code);
                listener.sendKey(event.code, event.down);
            }
            if (event.waitMs > 0) {
                handler.postDelayed(playNext, event.waitMs);
                return;
            }
        }
        stop();
    }

    void stop() {
        if (events == null) return;
        handler.removeCallbacks(playNext);
        events = null;
        for (int i = down.size() - 1; i >= 0; i--) listener.sendKey(down.get(i), false);
        down.clear();
        listener.onMacroEnd();
    }
}
