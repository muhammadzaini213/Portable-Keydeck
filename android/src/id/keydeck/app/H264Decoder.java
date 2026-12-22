package id.keydeck.app;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.util.Base64;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Decodes the H.264 screen stream ({"t":"v"} messages, one Annex B access
 * unit each) with MediaCodec straight onto a Surface. Runs on its own thread.
 * When the phone falls behind it drops frames up to the next keyframe, so the
 * picture never shows decoding errors for long.
 */
final class H264Decoder {
    interface Listener {
        /** A frame reached the screen (decoder thread). */
        void onVideoFrame(int width, int height);

        /** The decoder cannot work on this phone (decoder thread). */
        void onVideoError(String why);
    }

    private static final String MIME = "video/avc";
    private static final int MAX_QUEUED = 12;
    private static final int NAL_IDR = 5;
    private static final int NAL_SPS = 7;
    private static final int NAL_PPS = 8;

    private static final class Unit {
        final byte[] data;
        final int width;
        final int height;

        Unit(byte[] data, int width, int height) {
            this.data = data;
            this.width = width;
            this.height = height;
        }
    }

    private static final Unit STOP = new Unit(new byte[0], 0, 0);

    private final Listener listener;
    private final LinkedBlockingQueue<Unit> queue = new LinkedBlockingQueue<>();
    private final Thread thread;
    private volatile Surface surface;
    private volatile boolean running = true;
    /** Set when frames were dropped: wait for the next keyframe. */
    private volatile boolean needKeyframe = true;

    // Decoder thread only.
    private MediaCodec codec;
    private int codecWidth;
    private int codecHeight;
    private Surface codecSurface;
    private long frameIndex;

    /** True when the phone has an H.264 decoder. */
    static boolean supported() {
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (info.isEncoder()) continue;
                for (String type : info.getSupportedTypes()) {
                    if (MIME.equalsIgnoreCase(type)) return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    H264Decoder(Listener listener) {
        this.listener = listener;
        thread = new Thread(this::loop, "keydeck-video");
        thread.setDaemon(true);
        thread.start();
    }

    /** The output surface; null while there is none (the decoder waits). */
    void setSurface(Surface surface) {
        this.surface = surface;
        needKeyframe = true;
        queue.offer(new Unit(null, 0, 0));
    }

    /** Queue one access unit from a {"t":"v"} message. */
    void submit(String base64, int width, int height) {
        if (!running || base64.isEmpty() || width <= 0 || height <= 0) return;
        byte[] data;
        try {
            data = Base64.decode(base64, Base64.DEFAULT);
        } catch (IllegalArgumentException exc) {
            return;
        }
        if (queue.size() >= MAX_QUEUED) {
            queue.clear();
            needKeyframe = true;
        }
        queue.offer(new Unit(data, width, height));
    }

    /** Forget queued frames (the stream stopped); the next one must be a keyframe. */
    void reset() {
        queue.clear();
        needKeyframe = true;
    }

    void release() {
        running = false;
        queue.clear();
        queue.offer(STOP);
    }

    private void loop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            while (running) {
                Unit unit = queue.poll(50, TimeUnit.MILLISECONDS);
                if (unit == STOP) break;
                if (unit != null && unit.data != null) {
                    decode(unit);
                } else if (unit != null && surface != codecSurface) {
                    releaseCodec();
                }
                drain(info);
            }
        } catch (InterruptedException ignored) {
        } finally {
            releaseCodec();
        }
    }

    private void decode(Unit unit) {
        boolean key = hasNal(unit.data, NAL_IDR);
        if (needKeyframe && !key) return;
        Surface target = surface;
        if (target == null) {
            needKeyframe = true;
            return;
        }
        try {
            if (codec == null || unit.width != codecWidth || unit.height != codecHeight
                    || target != codecSurface) {
                if (!key) {
                    needKeyframe = true;
                    return;
                }
                openCodec(unit, target);
            }
            needKeyframe = false;
            int index = codec.dequeueInputBuffer(20_000);
            if (index < 0) {
                needKeyframe = true; // decoder is full: skip to the next keyframe
                return;
            }
            ByteBuffer input = codec.getInputBuffer(index);
            input.clear();
            if (unit.data.length > input.capacity()) {
                codec.queueInputBuffer(index, 0, 0, 0, 0);
                needKeyframe = true;
                return;
            }
            input.put(unit.data);
            codec.queueInputBuffer(index, 0, unit.data.length, frameIndex++ * 41_666L, 0);
        } catch (Exception exc) {
            fail(exc);
        }
    }

    private void drain(MediaCodec.BufferInfo info) {
        if (codec == null) return;
        try {
            while (true) {
                int index = codec.dequeueOutputBuffer(info, 0);
                if (index >= 0) {
                    codec.releaseOutputBuffer(index, true);
                    listener.onVideoFrame(codecWidth, codecHeight);
                } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    return;
                }
                // INFO_OUTPUT_FORMAT_CHANGED / BUFFERS_CHANGED: keep draining.
            }
        } catch (Exception exc) {
            fail(exc);
        }
    }

    /** A surface that went away (app in the background) is not a broken decoder. */
    private void fail(Exception exc) {
        boolean surfaceGone = codecSurface != null && surface != codecSurface;
        releaseCodec();
        if (surfaceGone) return;
        running = false;
        listener.onVideoError(String.valueOf(exc.getMessage()));
    }

    private void openCodec(Unit unit, Surface target) throws Exception {
        releaseCodec();
        MediaFormat format = MediaFormat.createVideoFormat(MIME, unit.width, unit.height);
        byte[] sps = nal(unit.data, NAL_SPS);
        byte[] pps = nal(unit.data, NAL_PPS);
        if (sps != null && pps != null) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
            format.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
        }
        codec = MediaCodec.createDecoderByType(MIME);
        codec.configure(format, target, null, 0);
        codec.start();
        codecWidth = unit.width;
        codecHeight = unit.height;
        codecSurface = target;
        frameIndex = 0;
    }

    private void releaseCodec() {
        if (codec == null) return;
        try {
            codec.stop();
        } catch (Exception ignored) {
        }
        try {
            codec.release();
        } catch (Exception ignored) {
        }
        codec = null;
        codecSurface = null;
        needKeyframe = true;
    }

    // ------------------------------------------------------------------
    // Annex B parsing
    // ------------------------------------------------------------------

    /** Offset of the NAL header after each start code, -1 terminated. */
    private static int nextNal(byte[] data, int from) {
        for (int i = from; i + 3 < data.length; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) return i + 3;
        }
        return -1;
    }

    static boolean hasNal(byte[] data, int type) {
        for (int at = nextNal(data, 0); at >= 0; at = nextNal(data, at)) {
            if ((data[at] & 0x1F) == type) return true;
        }
        return false;
    }

    /** The first NAL unit of {@code type} with a 4-byte start code, or null. */
    static byte[] nal(byte[] data, int type) {
        for (int at = nextNal(data, 0); at >= 0; at = nextNal(data, at)) {
            if ((data[at] & 0x1F) != type) continue;
            int end = data.length;
            int next = nextNal(data, at);
            if (next >= 0) {
                end = next - 3;
                if (end > at && data[end - 1] == 0) end--;
            }
            byte[] out = new byte[4 + end - at];
            out[3] = 1;
            System.arraycopy(data, at, out, 4, end - at);
            return out;
        }
        return null;
    }
}
