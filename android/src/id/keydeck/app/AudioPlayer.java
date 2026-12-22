package id.keydeck.app;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.util.Base64;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** Plays the PC audio stream (16-bit mono PCM chunks) on its own thread. */
final class AudioPlayer {
    /** Chunks waiting to play; more than this and new ones are dropped. */
    private static final int MAX_PENDING = 8;

    private final AtomicInteger pending = new AtomicInteger(0);
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "keydeck-audio-out");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean enabled = false;
    // Only touched on the executor thread.
    private AudioTrack track;
    private int trackRate = 0;

    void setEnabled(boolean on) {
        enabled = on;
        if (!on) stop();
    }

    /** Queue one base64 chunk from a {"t":"a"} message. */
    void enqueue(final int rate, final String base64) {
        if (!enabled || base64.isEmpty() || pending.get() > MAX_PENDING) return;
        pending.incrementAndGet();
        try {
            executor.execute(() -> {
                try {
                    play(rate, base64);
                } catch (Exception ignored) {
                } finally {
                    pending.decrementAndGet();
                }
            });
        } catch (RuntimeException exc) {
            pending.decrementAndGet();
        }
    }

    /** Drop what is queued and release the audio track. */
    void stop() {
        pending.set(0);
        try {
            executor.execute(this::releaseTrack);
        } catch (RuntimeException ignored) {
        }
    }

    void shutdown() {
        stop();
        executor.shutdown();
    }

    private void releaseTrack() {
        if (track == null) return;
        try {
            track.pause();
            track.flush();
            track.release();
        } catch (Exception ignored) {
        }
        track = null;
        trackRate = 0;
    }

    private void play(int rate, String base64) {
        if (!enabled || rate <= 0) return;
        byte[] pcm = Base64.decode(base64, Base64.DEFAULT);
        if (pcm.length == 0) return;
        if (track == null || trackRate != rate) {
            releaseTrack();
            int minBuffer = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (minBuffer <= 0) minBuffer = rate / 4;
            int bufferSize = Math.max(minBuffer * 4, 4096);
            try {
                track = new AudioTrack(AudioManager.STREAM_MUSIC, rate,
                        AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize, AudioTrack.MODE_STREAM);
                track.play();
                trackRate = rate;
            } catch (Exception exc) {
                track = null;
                trackRate = 0;
                return;
            }
        }
        try {
            track.write(pcm, 0, pcm.length);
        } catch (Exception ignored) {
        }
    }
}
