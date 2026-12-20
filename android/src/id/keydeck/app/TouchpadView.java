package id.keydeck.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/**
 * Canvas touchpad for KeyDeck.
 * One finger drag = mouse move, tap = left click,
 * two finger drag = wheel scroll, two finger tap = right click.
 */
public class TouchpadView extends View {

    public interface Listener {
        void onMove(int dx, int dy);

        void onLeftClick();

        void onRightClick();

        void onScroll(int wheel);
    }

    private static final int MODE_NONE = 0;
    private static final int MODE_CURSOR = 1;
    private static final int MODE_SCROLL = 2;

    private static final int COLOR_FILL = 0xFF2D2D2D;
    private static final int COLOR_FILL_ACTIVE = 0xFF3A3A3A;
    private static final int COLOR_BORDER = 0xFF4A4A4A;
    private static final int COLOR_BORDER_ACTIVE = 0xFFFED001;
    private static final int COLOR_DOT = 0x33FED001;
    private static final int COLOR_TEXT = 0xFFF2F2F2;
    private static final int COLOR_HINT = 0xFF9A9A9A;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF panel = new RectF();

    private Listener listener;
    private float sensitivity = 1.6f;

    private int mode = MODE_NONE;
    private float downX, downY, lastX, lastY;
    private long downTime;
    private boolean moved;
    private float accX, accY;
    private float scrollStartY, scrollLastY, scrollAcc;
    private boolean scrollMoved;

    public TouchpadView(Context context) {
        this(context, null);
    }

    public TouchpadView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setFocusable(true);
        setKeepScreenOn(true);

        fillPaint.setStyle(Paint.Style.FILL);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(dp(1.5f));
        dotPaint.setColor(COLOR_DOT);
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

    public void setSensitivity(float value) {
        sensitivity = Math.min(3.0f, Math.max(0.6f, value));
    }

    /** Abort any gesture in progress (e.g. on pause or disconnect). */
    public void cancelGesture() {
        mode = MODE_NONE;
        invalidate();
    }

    private float density() {
        return getResources().getDisplayMetrics().density;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        int count = event.getPointerCount();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                downX = lastX = event.getX();
                downY = lastY = event.getY();
                downTime = System.currentTimeMillis();
                moved = false;
                accX = 0f;
                accY = 0f;
                mode = MODE_CURSOR;
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                if (count >= 2) {
                    mode = MODE_SCROLL;
                    scrollStartY = scrollLastY = averageY(event);
                    scrollAcc = 0f;
                    scrollMoved = false;
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (mode == MODE_CURSOR && count == 1) {
                    float x = event.getX(0);
                    float y = event.getY(0);
                    accX += (x - lastX) * sensitivity;
                    accY += (y - lastY) * sensitivity;
                    lastX = x;
                    lastY = y;
                    int dx = (int) accX;
                    int dy = (int) accY;
                    if (dx != 0 || dy != 0) {
                        accX -= dx;
                        accY -= dy;
                        if (listener != null) listener.onMove(dx, dy);
                    }
                    if (Math.abs(x - downX) > dp(10) || Math.abs(y - downY) > dp(10)) {
                        moved = true;
                    }
                } else if (mode == MODE_SCROLL && count >= 2) {
                    float y = averageY(event);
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
                if (finished == MODE_CURSOR) {
                    if (!moved && elapsed < 260 && listener != null) listener.onLeftClick();
                } else if (finished == MODE_SCROLL) {
                    if (!scrollMoved && !moved && elapsed < 300 && listener != null) {
                        listener.onRightClick();
                    }
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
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

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) return;

        float margin = dp(6);
        panel.set(margin, margin, width - margin, height - margin);
        float radius = dp(18);
        boolean active = mode != MODE_NONE;

        fillPaint.setColor(active ? COLOR_FILL_ACTIVE : COLOR_FILL);
        canvas.drawRoundRect(panel, radius, radius, fillPaint);

        // Dot pattern inside the panel.
        float gap = dp(22);
        for (float y = panel.top + gap; y < panel.bottom; y += gap) {
            for (float x = panel.left + gap; x < panel.right; x += gap) {
                canvas.drawCircle(x, y, dp(1.1f), dotPaint);
            }
        }

        strokePaint.setColor(active ? COLOR_BORDER_ACTIVE : COLOR_BORDER);
        canvas.drawRoundRect(panel, radius, radius, strokePaint);

        titlePaint.setTextSize(dp(15));
        canvas.drawText(getContext().getString(R.string.touchpad_title), panel.centerX(), panel.centerY() - dp(2), titlePaint);
        hintPaint.setTextSize(dp(10.5f));
        canvas.drawText(getContext().getString(R.string.touchpad_hint_move), panel.centerX(),
                panel.centerY() + dp(18), hintPaint);
        canvas.drawText(getContext().getString(R.string.touchpad_hint_scroll), panel.centerX(),
                panel.centerY() + dp(34), hintPaint);
    }
}
