package id.keydeck.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.hardware.Camera;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.AttributeSet;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Native camera preview that scans QR codes with ZXing core (no AndroidX,
 * no Play Services). Works down to Android 5.0 (API 21).
 */
public class QrScannerView extends FrameLayout implements SurfaceHolder.Callback, Camera.PreviewCallback {

    public interface Listener {
        void onQrScanned(String text);

        void onCameraError(String message);
    }

    private static final String TAG = "KeyDeck-QR";

    private final SurfaceView surfaceView;
    private final OverlayView overlayView;
    private final SurfaceHolder surfaceHolder;
    private final Handler mainHandler;
    private final HandlerThread decodeThread;
    private final Handler decodeHandler;
    private final AtomicBoolean decoding = new AtomicBoolean(false);
    private final AtomicBoolean resultDelivered = new AtomicBoolean(false);

    private Listener listener;
    private Camera camera;
    private Camera.Size previewSize;
    private boolean wanted = false;
    private boolean surfaceReady = false;
    private int cameraId = -1;

    public QrScannerView(Context context) {
        this(context, null);
    }

    public QrScannerView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setBackgroundColor(0xFF1B1B1B);

        surfaceView = new SurfaceView(context);
        overlayView = new OverlayView(context);
        addView(surfaceView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        addView(overlayView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        surfaceHolder = surfaceView.getHolder();
        surfaceHolder.addCallback(this);

        mainHandler = new Handler(Looper.getMainLooper());
        decodeThread = new HandlerThread("KeyDeck-QR-Decoder");
        decodeThread.start();
        decodeHandler = new Handler(decodeThread.getLooper());
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /** Start the camera preview and QR decoding. Call on the UI thread. */
    public void start() {
        if (wanted) return;
        wanted = true;
        resultDelivered.set(false);
        if (surfaceReady && camera == null) {
            openCamera();
        }
    }

    /** Stop preview and release the camera. Call on the UI thread. */
    public void stop() {
        wanted = false;
        releaseCamera();
    }

    /** Permanently release resources; call from Activity.onDestroy(). */
    public void release() {
        wanted = false;
        releaseCamera();
        if (decodeThread.isAlive()) {
            decodeThread.quitSafely();
        }
    }

    private int findBackCameraId() {
        int count = Camera.getNumberOfCameras();
        Camera.CameraInfo info = new Camera.CameraInfo();
        for (int i = 0; i < count; i++) {
            Camera.getCameraInfo(i, info);
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) {
                return i;
            }
        }
        return 0;
    }

    private static Camera.Size choosePreviewSize(List<Camera.Size> sizes) {
        if (sizes == null || sizes.isEmpty()) return null;
        Camera.Size best = null;
        long bestArea = -1;
        for (Camera.Size size : sizes) {
            int longSide = Math.max(size.width, size.height);
            if (longSide > 1280) continue;
            long area = (long) size.width * size.height;
            if (area > bestArea) {
                bestArea = area;
                best = size;
            }
        }
        if (best == null) {
            for (Camera.Size size : sizes) {
                long area = (long) size.width * size.height;
                if (best == null || area < bestArea) {
                    bestArea = area;
                    best = size;
                }
            }
        }
        return best;
    }

    private void openCamera() {
        if (camera != null) return;
        try {
            if (cameraId < 0) cameraId = findBackCameraId();
            camera = Camera.open(cameraId);
            if (camera == null) throw new IOException("Camera.open returned null");

            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(cameraId, info);

            Camera.Parameters params = camera.getParameters();
            Camera.Size chosen = choosePreviewSize(params.getSupportedPreviewSizes());
            if (chosen != null) {
                previewSize = chosen;
                params.setPreviewSize(chosen.width, chosen.height);
            } else {
                previewSize = params.getPreviewSize();
            }

            List<String> focusModes = params.getSupportedFocusModes();
            if (focusModes != null) {
                if (focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                    params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                } else if (focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                    params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
                } else if (focusModes.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
                    params.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
                }
            }
            camera.setParameters(params);

            // Activity is locked to portrait; adjust preview orientation to the display.
            WindowManager wm = (WindowManager) getContext().getSystemService(Context.WINDOW_SERVICE);
            Display display = wm.getDefaultDisplay();
            int rotation = display.getRotation();
            int degrees = 0;
            if (rotation == Surface.ROTATION_90) degrees = 90;
            else if (rotation == Surface.ROTATION_270) degrees = 270;
            int displayOrientation = (info.orientation - degrees + 360) % 360;
            camera.setDisplayOrientation(displayOrientation);

            camera.setPreviewDisplay(surfaceHolder);
            if (previewSize != null) {
                int bufferSize = previewSize.width * previewSize.height * 3 / 2;
                camera.addCallbackBuffer(new byte[bufferSize]);
            }
            camera.setPreviewCallbackWithBuffer(this);
            camera.startPreview();
        } catch (Exception exc) {
            Log.e(TAG, "Unable to open camera", exc);
            releaseCamera();
            if (listener != null) {
                listener.onCameraError(getContext().getString(R.string.camera_unavailable, exc.getMessage()));
            }
        }
    }

    private void releaseCamera() {
        Camera cam = camera;
        camera = null;
        if (cam != null) {
            try {
                cam.setPreviewCallbackWithBuffer(null);
            } catch (Exception ignored) {
            }
            try {
                cam.stopPreview();
            } catch (Exception ignored) {
            }
            try {
                cam.release();
            } catch (Exception ignored) {
            }
        }
        decoding.set(false);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        if (wanted && camera == null) {
            openCamera();
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (wanted && camera == null) {
            openCamera();
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        releaseCamera();
    }

    @Override
    public void onPreviewFrame(final byte[] data, Camera cam) {
        if (data == null) return;

        if (!wanted || resultDelivered.get() || cam == null) {
            try {
                cam.addCallbackBuffer(data);
            } catch (Exception ignored) {
            }
            return;
        }

        if (!decoding.compareAndSet(false, true)) {
            try {
                cam.addCallbackBuffer(data);
            } catch (Exception ignored) {
            }
            return;
        }

        final Camera.Size size = previewSize;
        if (size == null) {
            decoding.set(false);
            try {
                cam.addCallbackBuffer(data);
            } catch (Exception ignored) {
            }
            return;
        }

        final int width = size.width;
        final int height = size.height;
        final byte[] luminance = new byte[width * height];
        int copyLength = Math.min(luminance.length, data.length);
        System.arraycopy(data, 0, luminance, 0, copyLength);
        try {
            cam.addCallbackBuffer(data);
        } catch (Exception ignored) {
        }

        decodeHandler.post(() -> {
            try {
                PlanarYUVLuminanceSource source = new PlanarYUVLuminanceSource(
                        luminance, width, height, 0, 0, width, height, false);
                BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(source));
                Result result = new QRCodeReader().decode(bitmap);
                final String text = result.getText();
                if (!wanted) return;
                if (text != null && !text.isEmpty()
                        && resultDelivered.compareAndSet(false, true)) {
                    mainHandler.post(() -> {
                        if (wanted && listener != null) {
                            listener.onQrScanned(text);
                        }
                    });
                }
            } catch (Exception ignored) {
                // NotFoundException, ChecksumException and FormatException
                // are expected while no valid QR code is in view.
            } finally {
                decoding.set(false);
            }
        });
    }

    /** Dimmed overlay with a central cutout and gold corner brackets. */
    private static class OverlayView extends View {
        private final Paint dimPaint = new Paint();
        private final Paint cornerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF cutout = new RectF();

        OverlayView(Context context) {
            super(context);
            dimPaint.setColor(0x992D2D2D);
            cornerPaint.setColor(0xFFFED001);
            cornerPaint.setStyle(Paint.Style.STROKE);
            cornerPaint.setStrokeCap(Paint.Cap.ROUND);
            cornerPaint.setStrokeWidth(dp(context, 3));
            setWillNotDraw(false);
        }

        private static float dp(Context context, float value) {
            return value * context.getResources().getDisplayMetrics().density;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int width = getWidth();
            int height = getHeight();
            if (width <= 0 || height <= 0) return;

            float side = Math.min(width, height) * 0.62f;
            float left = (width - side) / 2f;
            float top = (height - side) / 2f;
            cutout.set(left, top, left + side, top + side);

            canvas.drawRect(0, 0, width, top, dimPaint);
            canvas.drawRect(0, cutout.bottom, width, height, dimPaint);
            canvas.drawRect(0, top, left, cutout.bottom, dimPaint);
            canvas.drawRect(cutout.right, top, width, cutout.bottom, dimPaint);

            float len = side * 0.16f;
            float l = cutout.left;
            float t = cutout.top;
            float r = cutout.right;
            float b = cutout.bottom;

            canvas.drawLine(l, t, l + len, t, cornerPaint);
            canvas.drawLine(l, t, l, t + len, cornerPaint);
            canvas.drawLine(r, t, r - len, t, cornerPaint);
            canvas.drawLine(r, t, r, t + len, cornerPaint);
            canvas.drawLine(l, b, l + len, b, cornerPaint);
            canvas.drawLine(l, b, l, b - len, cornerPaint);
            canvas.drawLine(r, b, r - len, b, cornerPaint);
            canvas.drawLine(r, b, r, b - len, cornerPaint);
        }
    }
}
