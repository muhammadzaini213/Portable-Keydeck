package id.keydeck.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/**
 * Shows the streamed PC screen and turns touches into absolute pointer input.
 * Tap = left click, drag = left drag, two-finger tap = right click,
 * two-finger drag = scroll.
 */
public class ScreenStreamView extends View {

    public interface Listener {
        /** x, y are 0..1 screen coordinates; down: 1 press, 0 release, -1 move only. */
        void onPointer(float x, float y, int down);

        void onRightClick(float x, float y);

        void onScroll(int steps);

        /** Where the PC screen sits in this view (for a video surface on top). */
        void onFrameRect(Rect rect);
    }

    private static final int MODE_NONE = 0;
    private static final int MODE_POINTER = 1;
    private static final int MODE_SCROLL = 2;

    private static final int COLOR_FILL = 0xFF2D2D2D;
    private static final int COLOR_BORDER = 0xFF4A4A4A;
    private static final int COLOR_BORDER_ACTIVE = 0xFFFED001;
    private static final int COLOR_TEXT = 0xFFF2F2F2;
    private static final int COLOR_HINT = 0xFF9A9A9A;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF panel = new RectF();
    private final Rect drawRect = new Rect();

    private Listener listener;
    private Bitmap frame;
    private float aspect = 16f / 10f;
    private String hint;
    /** A video surface on top shows the frames; draw no hint below it. */
    private boolean videoActive;
    private final Rect lastReported = new Rect();

    private int mode = MODE_NONE;
    private float downX, downY, lastX, lastY;
    private long downTime;
    private boolean moved;
    private float scrollStartY, scrollLastY, scrollAcc;
    private float scrollLastX;
    private boolean scrollMoved;

    public ScreenStreamView(Context context) {
        super(context);
        hint = context.getString(R.string.stream_waiting);
        setKeepScreenOn(true);

        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setColor(COLOR_FILL);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(dp(1.5f));
        titlePaint.setColor(COLOR_TEXT);
        titlePaint.setTextAlign(Paint.Align.CENTER);
        titlePaint.setFakeBoldText(true);
        titlePaint.setLetterSpacing(0.3f);
        hintPaint.setColor(COLOR_HINT);
        hintPaint.setTextAlign(Paint.Align.CENTER);
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setAspect(int width, int height) {
        if (width > 0 && height > 0) {
            float value = (float) width / (float) height;
            if (value != aspect) {
                aspect = value;
                updateGeometry();
                invalidate();
            }
        }
    }

    public void setVideoActive(boolean active) {
        if (videoActive == active) return;
        videoActive = active;
        invalidate();
    }

    public void setHint(String value) {
        hint = value == null ? "" : value;
        invalidate();
    }

    /** Must be called on the UI thread. Takes ownership of the bitmap. */
    public void setFrame(Bitmap bitmap) {
        Bitmap old = frame;
        frame = bitmap;
        if (old != null && old != bitmap) {
            old.recycle();
        }
        invalidate();
    }

    public void clearFrame() {
        Bitmap old = frame;
        frame = null;
        if (old != null) {
            old.recycle();
        }
        invalidate();
    }

    /** Release a held pointer button (for example on pause or disconnect). */
    public void cancelGesture() {
        if (mode == MODE_POINTER && listener != null) {
            listener.onPointer(nx(lastX), ny(lastY), 0);
        }
        mode = MODE_NONE;
        invalidate();
    }

    private void updateGeometry() {
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) {
            drawRect.setEmpty();
            return;
        }
        float margin = dp(4);
        panel.set(margin, margin, width - margin, height - margin);
        float innerLeft = panel.left + dp(2);
        float innerTop = panel.top + dp(2);
        float innerRight = panel.right - dp(2);
        float innerBottom = panel.bottom - dp(2);
        float innerW = Math.max(1f, innerRight - innerLeft);
        float innerH = Math.max(1f, innerBottom - innerTop);
        float fitW = innerW;
        float fitH = fitW / aspect;
        if (fitH > innerH) {
            fitH = innerH;
            fitW = fitH * aspect;
        }
        float left = innerLeft + (innerW - fitW) / 2f;
        float top = innerTop + (innerH - fitH) / 2f;
        drawRect.set(Math.round(left), Math.round(top),
                Math.round(left + fitW), Math.round(top + fitH));
        if (!drawRect.equals(lastReported)) {
            lastReported.set(drawRect);
            if (listener != null) {
                final Rect copy = new Rect(drawRect);
                post(() -> {
                    if (listener != null) listener.onFrameRect(copy);
                });
            }
        }
    }

    private float nx(float viewX) {
        int w = drawRect.width();
        if (w <= 0) return 0.5f;
        return Math.max(0f, Math.min(1f, (viewX - drawRect.left) / (float) w));
    }

    private float ny(float viewY) {
        int h = drawRect.height();
        if (h <= 0) return 0.5f;
        return Math.max(0f, Math.min(1f, (viewY - drawRect.top) / (float) h));
    }

    private boolean canTouch() {
        if (drawRect.isEmpty()) updateGeometry();
        return !drawRect.isEmpty();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!canTouch()) return false;
        int action = event.getActionMasked();
        int count = event.getPointerCount();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                downX = lastX = event.getX();
                downY = lastY = event.getY();
                downTime = System.currentTimeMillis();
                moved = false;
                mode = MODE_POINTER;
                if (listener != null) {
                    listener.onPointer(nx(downX), ny(downY), 1);
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                if (count >= 2 && mode == MODE_POINTER) {
                    // Second finger: cancel the left press, switch to scroll / right click.
                    if (listener != null) {
                        listener.onPointer(nx(lastX), ny(lastY), 0);
                    }
                    mode = MODE_SCROLL;
                    scrollStartY = scrollLastY = averageY(event);
                    scrollLastX = averageX(event);
                    scrollAcc = 0f;
                    scrollMoved = false;
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (mode == MODE_POINTER && count == 1) {
                    float x = event.getX(0);
                    float y = event.getY(0);
                    lastX = x;
                    lastY = y;
                    if (Math.abs(x - downX) > dp(8) || Math.abs(y - downY) > dp(8)) {
                        moved = true;
                    }
                    if (listener != null) {
                        listener.onPointer(nx(x), ny(y), 1);
                    }
                } else if (mode == MODE_SCROLL && count >= 2) {
                    float y = averageY(event);
                    scrollLastX = averageX(event);
                    float step = dp(14);
                    scrollAcc += (y - scrollLastY);
                    scrollLastY = y;
                    int steps = (int) (scrollAcc / step);
                    if (steps != 0) {
                        scrollAcc -= steps * step;
                        if (listener != null) listener.onScroll(-steps);
                    }
                    if (Math.abs(y - scrollStartY) > dp(12)) {
                        scrollMoved = true;
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                // Keep the current mode until the last finger lifts.
                return true;
            }
            case MotionEvent.ACTION_UP: {
                long elapsed = System.currentTimeMillis() - downTime;
                int finished = mode;
                mode = MODE_NONE;
                if (finished == MODE_POINTER) {
                    float x = event.getX(0);
                    float y = event.getY(0);
                    lastX = x;
                    lastY = y;
                    if (listener != null) {
                        listener.onPointer(nx(x), ny(y), 0);
                    }
                } else if (finished == MODE_SCROLL) {
                    if (!scrollMoved && !moved && elapsed < 300 && listener != null) {
                        listener.onRightClick(nx(scrollLastX), ny(scrollLastY));
                    }
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                if (mode == MODE_POINTER && listener != null) {
                    listener.onPointer(nx(lastX), ny(lastY), 0);
                }
                mode = MODE_NONE;
                invalidate();
                return true;
            }
            default:
                return true;
        }
    }

    private static float averageY(MotionEvent event) {
        float sum = 0f;
        int count = event.getPointerCount();
        for (int i = 0; i < count; i++) {
            sum += event.getY(i);
        }
        return count > 0 ? sum / count : 0f;
    }

    private static float averageX(MotionEvent event) {
        float sum = 0f;
        int count = event.getPointerCount();
        for (int i = 0; i < count; i++) {
            sum += event.getX(i);
        }
        return count > 0 ? sum / count : 0f;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        updateGeometry();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        updateGeometry();
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) return;

        float radius = dp(18);
        canvas.drawRoundRect(panel, radius, radius, fillPaint);

        if (videoActive) {
            // The video surface covers drawRect.
        } else if (frame != null && !drawRect.isEmpty()) {
            canvas.drawBitmap(frame, null, drawRect, bitmapPaint);
        } else {
            titlePaint.setTextSize(dp(15));
            canvas.drawText(getContext().getString(R.string.stream_title), panel.centerX(), panel.centerY() - dp(4), titlePaint);
            hintPaint.setTextSize(dp(11));
            canvas.drawText(hint, panel.centerX(), panel.centerY() + dp(16), hintPaint);
        }

        strokePaint.setColor(mode != MODE_NONE ? COLOR_BORDER_ACTIVE : COLOR_BORDER);
        canvas.drawRoundRect(panel, radius, radius, strokePaint);
    }
}
