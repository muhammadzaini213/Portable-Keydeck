package id.keydeck.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Decodes JPEG screen frames off the main thread. While one frame is being
 * decoded newer ones are dropped, so a slow phone shows fewer frames instead
 * of falling behind.
 */
final class JpegFrameDecoder {
    interface Sink {
        /** Called on the decoder thread with a frame and the PC screen size. */
        void onFrame(Bitmap bitmap, int width, int height);
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "keydeck-frame");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private final Sink sink;

    JpegFrameDecoder(Sink sink) {
        this.sink = sink;
    }

    void submit(final String base64, final int width, final int height) {
        if (base64.isEmpty() || !busy.compareAndSet(false, true)) return;
        try {
            executor.execute(() -> {
                try {
                    byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                    Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    if (bitmap != null) sink.onFrame(bitmap, width, height);
                } catch (Exception ignored) {
                } finally {
                    busy.set(false);
                }
            });
        } catch (RuntimeException exc) {
            busy.set(false);
        }
    }

    /** Forget a frame in flight (the connection dropped). */
    void reset() {
        busy.set(false);
    }

    void shutdown() {
        executor.shutdownNow();
    }
}
