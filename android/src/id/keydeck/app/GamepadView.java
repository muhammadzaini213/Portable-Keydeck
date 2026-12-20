package id.keydeck.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Native on-screen gamepad (MHFU Pad layout) with gold/dark colors.
 *
 * Controls are drawn with Canvas and hit-tested directly. Layout editing
 * (move/resize) is native and saved in SharedPreferences.
 */
public class GamepadView extends View {

    public interface Listener {
        void onGamepadState(int mask, float analogX, float analogY);

        void onEditingChanged(boolean editing);
    }

    public static final int BIT_TRIANGLE = 1 << 0;
    public static final int BIT_CIRCLE = 1 << 1;
    public static final int BIT_CROSS = 1 << 2;
    public static final int BIT_SQUARE = 1 << 3;
    public static final int BIT_L = 1 << 4;
    public static final int BIT_R = 1 << 5;
    public static final int BIT_SELECT = 1 << 6;
    public static final int BIT_START = 1 << 7;
    public static final int BIT_UP = 1 << 8;
    public static final int BIT_DOWN = 1 << 9;
    public static final int BIT_LEFT = 1 << 10;
    public static final int BIT_RIGHT = 1 << 11;
    public static final int BIT_FAST_FORWARD = 1 << 12;

    private static final String PREFS_NAME = "keydeck_gamepad";
    private static final String PREFS_LAYOUT = "layout_v1";
    private static final float DEAD_ZONE = 0.12f;
    private static final float MIN_WIDTH = 0.035f;
    private static final float MIN_HEIGHT = 0.045f;

    private static final int COLOR_FILL = 0xCC2D2D2D;
    private static final int COLOR_STROKE = 0x66FED001;
    private static final int COLOR_TEXT = 0xFFF2F2F2;
    private static final int COLOR_PRESSED = 0xFFFED001;
    private static final int COLOR_PRESSED_TEXT = 0xFF1A1A00;
    private static final int COLOR_EDIT = 0xFFFED001;

    private static final class Control {
        final String id;
        final String label;
        final int kind;
        final int bit;
        float x;
        float y;
        float w;
        float h;

        Control(String id, String label, int kind, int bit, float x, float y, float w, float h) {
            this.id = id;
            this.label = label;
            this.kind = kind;
            this.bit = bit;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
        }

        RectF rect(int width, int height) {
            return new RectF(x * width, y * height, (x + w) * width, (y + h) * height);
        }
    }

    private static final int KIND_BUTTON = 0;
    private static final int KIND_DPAD = 1;
    private static final int KIND_STICK = 2;
    private static final int KIND_FACE = 3;

    private final Map<String, Control> controls = new LinkedHashMap<>();
    private final Map<Integer, String> pointerTargets = new HashMap<>();
    private final Map<String, Integer> pressCounts = new HashMap<>();

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint editPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrowPath = new Path();
    private final RectF scratchRect = new RectF();

    private Listener listener;
    private boolean editing = false;

    private float analogX = 0f;
    private float analogY = 0f;
    private float knobOffsetX = 0f;
    private float knobOffsetY = 0f;

    // Drag state for the layout editor.
    private int dragPointerId = -1;
    private String dragControlId = null;
    private boolean dragResizing = false;
    private float dragStartX;
    private float dragStartY;
    private float dragOriginX;
    private float dragOriginY;
    private float dragOriginW;
    private float dragOriginH;

    public GamepadView(Context context) {
        this(context, null);
    }

    public GamepadView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setFocusable(true);
        setKeepScreenOn(true);

        fillPaint.setStyle(Paint.Style.FILL);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(dp(1.5f));
        textPaint.setColor(COLOR_TEXT);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setFakeBoldText(true);
        editPaint.setColor(COLOR_EDIT);
        editPaint.setStyle(Paint.Style.STROKE);
        editPaint.setStrokeWidth(dp(1.5f));
        editPaint.setPathEffect(new android.graphics.DashPathEffect(new float[]{dp(6), dp(5)}, 0));

        addControl(new Control("L", "L", KIND_BUTTON, BIT_L, 0.015f, 0f, 0.24f, 0.13f));
        addControl(new Control("R", "R", KIND_BUTTON, BIT_R, 0.745f, 0f, 0.24f, 0.13f));
        addControl(new Control("SELECT", "SELECT", KIND_BUTTON, BIT_SELECT, 0.28f, 0.012f, 0.14f, 0.09f));
        addControl(new Control("START", "START", KIND_BUTTON, BIT_START, 0.43f, 0.012f, 0.14f, 0.09f));
        addControl(new Control("FF", "FF", KIND_BUTTON, BIT_FAST_FORWARD, 0.58f, 0.012f, 0.08f, 0.09f));
        addControl(new Control("COMBO", "△○", KIND_BUTTON, BIT_TRIANGLE | BIT_CIRCLE, 0.665f, 0.60f, 0.10f, 0.105f));
        addControl(new Control("DPAD", "", KIND_DPAD, 0, 0.055f, 0.26f, 0.149f, 0.31f));
        addControl(new Control("STICK", "", KIND_STICK, 0, 0.04f, 0.60f, 0.1575f, 0.33f));
        addControl(new Control("FACE", "", KIND_FACE, 0, 0.789f, 0.56f, 0.171f, 0.36f));

        loadLayout();
    }

    private void addControl(Control control) {
        controls.put(control.id, control);
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean isEditing() {
        return editing;
    }

    public void setEditing(boolean value) {
        if (editing == value) return;
        editing = value;
        clearPressed();
        if (!editing) saveLayout();
        if (listener != null) listener.onEditingChanged(editing);
        invalidate();
    }

    public void resetLayout() {
        for (Control control : controls.values()) {
            Control defaults = defaultFor(control.id);
            if (defaults != null) {
                control.x = defaults.x;
                control.y = defaults.y;
                control.w = defaults.w;
                control.h = defaults.h;
            }
        }
        saveLayout();
        invalidate();
    }

    private Control defaultFor(String id) {
        for (Control candidate : defaultControls()) {
            if (candidate.id.equals(id)) {
                return new Control(candidate.id, candidate.label, candidate.kind, candidate.bit,
                        candidate.x, candidate.y, candidate.w, candidate.h);
            }
        }
        return null;
    }

    private java.util.List<Control> defaultControls() {
        java.util.List<Control> list = new java.util.ArrayList<>();
        list.add(new Control("L", "L", KIND_BUTTON, BIT_L, 0.015f, 0f, 0.24f, 0.13f));
        list.add(new Control("R", "R", KIND_BUTTON, BIT_R, 0.745f, 0f, 0.24f, 0.13f));
        list.add(new Control("SELECT", "SELECT", KIND_BUTTON, BIT_SELECT, 0.28f, 0.012f, 0.14f, 0.09f));
        list.add(new Control("START", "START", KIND_BUTTON, BIT_START, 0.43f, 0.012f, 0.14f, 0.09f));
        list.add(new Control("FF", "FF", KIND_BUTTON, BIT_FAST_FORWARD, 0.58f, 0.012f, 0.08f, 0.09f));
        list.add(new Control("COMBO", "△○", KIND_BUTTON, BIT_TRIANGLE | BIT_CIRCLE, 0.665f, 0.60f, 0.10f, 0.105f));
        list.add(new Control("DPAD", "", KIND_DPAD, 0, 0.055f, 0.26f, 0.149f, 0.31f));
        list.add(new Control("STICK", "", KIND_STICK, 0, 0.04f, 0.60f, 0.1575f, 0.33f));
        list.add(new Control("FACE", "", KIND_FACE, 0, 0.789f, 0.56f, 0.171f, 0.36f));
        return list;
    }

    // ------------------------------------------------------------------
    // Layout persistence
    // ------------------------------------------------------------------
    private void loadLayout() {
        SharedPreferences prefs = getContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String raw = prefs.getString(PREFS_LAYOUT, null);
        if (raw == null) return;
        try {
            JSONObject json = new JSONObject(raw);
            for (Control control : controls.values()) {
                JSONObject item = json.optJSONObject(control.id);
                if (item == null) continue;
                control.x = clamp((float) item.optDouble("x", control.x), 0f, 1f);
                control.y = clamp((float) item.optDouble("y", control.y), 0f, 1f);
                control.w = clamp((float) item.optDouble("w", control.w), MIN_WIDTH, 1f - control.x);
                control.h = clamp((float) item.optDouble("h", control.h), MIN_HEIGHT, 1f - control.y);
            }
        } catch (Exception ignored) {
            // Corrupt preferences: keep defaults.
        }
    }

    private void saveLayout() {
        try {
            JSONObject json = new JSONObject();
            for (Control control : controls.values()) {
                JSONObject item = new JSONObject();
                item.put("x", control.x);
                item.put("y", control.y);
                item.put("w", control.w);
                item.put("h", control.h);
                json.put(control.id, item);
            }
            SharedPreferences prefs = getContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs.edit().putString(PREFS_LAYOUT, json.toString()).apply();
        } catch (Exception ignored) {
            // Storage failure: layout stays valid for this session.
        }
    }

    // ------------------------------------------------------------------
    // State
    // ------------------------------------------------------------------
    private int currentMask() {
        int mask = 0;
        for (Map.Entry<String, Integer> entry : pressCounts.entrySet()) {
            if (entry.getValue() <= 0) continue;
            mask |= bitForTarget(entry.getKey());
        }
        return mask;
    }

    /** Current button mask (for immediate sync after a reconnect). */
    public int getStateMask() {
        return currentMask();
    }

    public float getAnalogX() {
        return analogX;
    }

    public float getAnalogY() {
        return analogY;
    }

    /** Releases every held button and recenters the analog stick. */
    public void clearInput() {
        clearPressed();
    }

    private void notifyState() {
        if (listener != null) {
            listener.onGamepadState(currentMask(), analogX, analogY);
        }
    }

    private void clearPressed() {
        pointerTargets.clear();
        pressCounts.clear();
        analogX = 0f;
        analogY = 0f;
        knobOffsetX = 0f;
        knobOffsetY = 0f;
        notifyState();
        invalidate();
    }

    private void press(String target) {
        Integer count = pressCounts.get(target);
        pressCounts.put(target, count == null ? 1 : count + 1);
    }

    private void release(String target) {
        Integer count = pressCounts.get(target);
        if (count == null) return;
        if (count <= 1) {
            pressCounts.remove(target);
        } else {
            pressCounts.put(target, count - 1);
        }
    }

    private boolean isPressed(String target) {
        Integer count = pressCounts.get(target);
        return count != null && count > 0;
    }

    // ------------------------------------------------------------------
    // Hit testing
    // ------------------------------------------------------------------
    /** Returns the hit target name for a point, or null. */
    private String hitTest(float x, float y) {
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) return null;

        for (Control control : controls.values()) {
            RectF rect = control.rect(width, height);
            if (control.kind == KIND_FACE) {
                String target = hitFace(rect, x, y);
                if (target != null) return target;
            } else if (control.kind == KIND_DPAD) {
                String target = hitDpad(rect, x, y);
                if (target != null) return target;
            } else if (control.kind == KIND_STICK) {
                if (rect.contains(x, y)) return "STICK";
            } else if (rect.contains(x, y)) {
                return control.id;
            }
        }
        return null;
    }

    private RectF faceButtonRect(RectF area, String which) {
        float cell = Math.min(area.width(), area.height()) / 3f;
        float cx = area.centerX();
        float cy = area.centerY();
        float radius = cell * 0.48f;
        switch (which) {
            case "face.triangle":
                return new RectF(cx - radius, cy - cell - radius, cx + radius, cy - cell + radius);
            case "face.square":
                return new RectF(cx - cell - radius, cy - radius, cx - cell + radius, cy + radius);
            case "face.circle":
                return new RectF(cx + cell - radius, cy - radius, cx + cell + radius, cy + radius);
            case "face.cross":
            default:
                return new RectF(cx - radius, cy + cell - radius, cx + radius, cy + cell + radius);
        }
    }

    private String hitFace(RectF area, float x, float y) {
        String[] order = {"face.triangle", "face.square", "face.circle", "face.cross"};
        for (String which : order) {
            if (faceButtonRect(area, which).contains(x, y)) return which;
        }
        return null;
    }

    private RectF dpadButtonRect(RectF area, String which) {
        float cell = Math.min(area.width(), area.height()) / 3f;
        float cx = area.centerX();
        float cy = area.centerY();
        float half = cell * 0.48f;
        switch (which) {
            case "dpad.up":
                return new RectF(cx - half, cy - cell - half, cx + half, cy - cell + half);
            case "dpad.left":
                return new RectF(cx - cell - half, cy - half, cx - cell + half, cy + half);
            case "dpad.right":
                return new RectF(cx + cell - half, cy - half, cx + cell + half, cy + half);
            case "dpad.down":
            default:
                return new RectF(cx - half, cy + cell - half, cx + half, cy + cell + half);
        }
    }

    private String hitDpad(RectF area, float x, float y) {
        String[] order = {"dpad.up", "dpad.left", "dpad.right", "dpad.down"};
        for (String which : order) {
            if (dpadButtonRect(area, which).contains(x, y)) return which;
        }
        return null;
    }

    private int bitForTarget(String target) {
        switch (target) {
            case "face.triangle":
                return BIT_TRIANGLE;
            case "face.circle":
                return BIT_CIRCLE;
            case "face.cross":
                return BIT_CROSS;
            case "face.square":
                return BIT_SQUARE;
            case "dpad.up":
                return BIT_UP;
            case "dpad.down":
                return BIT_DOWN;
            case "dpad.left":
                return BIT_LEFT;
            case "dpad.right":
                return BIT_RIGHT;
            case "COMBO":
                return BIT_TRIANGLE | BIT_CIRCLE;
            default:
                Control control = controls.get(target);
                return control != null ? control.bit : 0;
        }
    }

    // ------------------------------------------------------------------
    // Touch handling
    // ------------------------------------------------------------------
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (editing) {
            handleEditTouch(event);
            return true;
        }

        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int index = event.getActionIndex();
                int pointerId = event.getPointerId(index);
                float x = event.getX(index);
                float y = event.getY(index);
                String target = hitTest(x, y);
                if (target == null) return true;
                pointerTargets.put(pointerId, target);
                if ("STICK".equals(target)) {
                    updateAnalog(pointerId, x, y);
                } else {
                    press(target);
                    notifyState();
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                for (int index = 0; index < event.getPointerCount(); index++) {
                    int pointerId = event.getPointerId(index);
                    String target = pointerTargets.get(pointerId);
                    if ("STICK".equals(target)) {
                        updateAnalog(pointerId, event.getX(index), event.getY(index));
                    }
                }
                notifyState();
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL: {
                int index = event.getActionIndex();
                int pointerId = event.getPointerId(index);
                String target = pointerTargets.remove(pointerId);
                if (target != null) {
                    if ("STICK".equals(target)) {
                        analogX = 0f;
                        analogY = 0f;
                        knobOffsetX = 0f;
                        knobOffsetY = 0f;
                    } else {
                        release(target);
                    }
                    notifyState();
                    invalidate();
                }
                return true;
            }
            default:
                return true;
        }
    }

    private void updateAnalog(int pointerId, float x, float y) {
        Control stick = controls.get("STICK");
        if (stick == null) return;
        RectF rect = stick.rect(getWidth(), getHeight());
        float radius = Math.min(rect.width(), rect.height()) * 0.32f;
        float dx = x - rect.centerX();
        float dy = y - rect.centerY();
        float length = (float) Math.sqrt(dx * dx + dy * dy);
        if (length > radius && length > 0f) {
            dx = dx / length * radius;
            dy = dy / length * radius;
        }
        knobOffsetX = dx;
        knobOffsetY = dy;

        float nx = dx / radius;
        float ny = dy / radius;
        float magnitude = (float) Math.sqrt(nx * nx + ny * ny);
        if (magnitude <= DEAD_ZONE) {
            analogX = 0f;
            analogY = 0f;
            return;
        }
        float scale = Math.min(1f, (magnitude - DEAD_ZONE) / (1f - DEAD_ZONE)) / magnitude;
        analogX = nx * scale;
        analogY = ny * scale;
    }

    // ------------------------------------------------------------------
    // Layout editor input
    // ------------------------------------------------------------------
    private void handleEditTouch(MotionEvent event) {
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int index = event.getActionIndex();
                int pointerId = event.getPointerId(index);
                float x = event.getX(index);
                float y = event.getY(index);

                String handleId = hitResizeHandle(x, y);
                if (handleId != null) {
                    beginDrag(pointerId, handleId, true, x, y);
                } else {
                    String controlId = hitControlContainer(x, y);
                    if (controlId != null) {
                        beginDrag(pointerId, controlId, false, x, y);
                    }
                }
                return;
            }
            case MotionEvent.ACTION_MOVE: {
                if (dragPointerId < 0) return;
                int index = event.findPointerIndex(dragPointerId);
                if (index < 0) return;
                float x = event.getX(index);
                float y = event.getY(index);
                Control control = controls.get(dragControlId);
                if (control == null) return;

                float dx = (x - dragStartX) / Math.max(1, getWidth());
                float dy = (y - dragStartY) / Math.max(1, getHeight());
                if (dragResizing) {
                    control.w = clamp(dragOriginW + dx, MIN_WIDTH, 1f - control.x);
                    control.h = clamp(dragOriginH + dy, MIN_HEIGHT, 1f - control.y);
                } else {
                    control.x = clamp(dragOriginX + dx, 0f, 1f - control.w);
                    control.y = clamp(dragOriginY + dy, 0f, 1f - control.h);
                }
                invalidate();
                return;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (dragPointerId >= 0 && event.getActionIndex() >= 0) {
                    int pointerId = event.getPointerId(event.getActionIndex());
                    if (pointerId == dragPointerId) {
                        dragPointerId = -1;
                        dragControlId = null;
                        dragResizing = false;
                        saveLayout();
                    }
                }
                return;
            }
            default:
                return;
        }
    }

    private void beginDrag(int pointerId, String controlId, boolean resizing, float x, float y) {
        Control control = controls.get(controlId);
        if (control == null) return;
        dragPointerId = pointerId;
        dragControlId = controlId;
        dragResizing = resizing;
        dragStartX = x;
        dragStartY = y;
        dragOriginX = control.x;
        dragOriginY = control.y;
        dragOriginW = control.w;
        dragOriginH = control.h;
    }

    private String hitResizeHandle(float x, float y) {
        float size = dp(22);
        for (Control control : controls.values()) {
            RectF rect = control.rect(getWidth(), getHeight());
            float hx = rect.right;
            float hy = rect.bottom;
            if (Math.abs(x - hx) <= size && Math.abs(y - hy) <= size) {
                return control.id;
            }
        }
        return null;
    }

    private String hitControlContainer(float x, float y) {
        for (Control control : controls.values()) {
            RectF rect = control.rect(getWidth(), getHeight());
            if (rect.contains(x, y)) return control.id;
        }
        return null;
    }

    private static float clamp(float value, float min, float max) {
        return Math.min(max, Math.max(min, value));
    }

    // ------------------------------------------------------------------
    // Rendering
    // ------------------------------------------------------------------
    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int width = getWidth();
        int height = getHeight();

        for (Control control : controls.values()) {
            RectF rect = control.rect(width, height);
            switch (control.kind) {
                case KIND_STICK:
                    drawStick(canvas, control, rect);
                    break;
                case KIND_DPAD:
                    drawDpad(canvas, control, rect);
                    break;
                case KIND_FACE:
                    drawFace(canvas, control, rect);
                    break;
                default:
                    drawButton(canvas, control, rect);
                    break;
            }
            if (editing) {
                drawEditOverlay(canvas, control, rect);
            }
        }
    }

    private void drawButton(Canvas canvas, Control control, RectF rect) {
        boolean pressed = isPressed(control.id);
        float radius = Math.min(rect.height() * 0.4f, dp(14));
        fillPaint.setColor(pressed ? COLOR_PRESSED : COLOR_FILL);
        canvas.drawRoundRect(rect, radius, radius, fillPaint);
        strokePaint.setColor(pressed ? COLOR_PRESSED : COLOR_STROKE);
        canvas.drawRoundRect(rect, radius, radius, strokePaint);

        textPaint.setColor(pressed ? COLOR_PRESSED_TEXT : COLOR_TEXT);
        textPaint.setTextSize(rect.height() * 0.45f);
        Paint.FontMetrics metrics = textPaint.getFontMetrics();
        float baseline = rect.centerY() - (metrics.ascent + metrics.descent) / 2f;
        canvas.drawText(control.label, rect.centerX(), baseline, textPaint);
    }

    private void drawStick(Canvas canvas, Control control, RectF rect) {
        float radius = Math.min(rect.width(), rect.height()) / 2f;
        float cx = rect.centerX();
        float cy = rect.centerY();

        fillPaint.setColor(COLOR_FILL);
        canvas.drawCircle(cx, cy, radius, fillPaint);
        strokePaint.setColor(COLOR_STROKE);
        canvas.drawCircle(cx, cy, radius, strokePaint);

        float knobRadius = radius * 0.42f;
        fillPaint.setColor(COLOR_PRESSED);
        canvas.drawCircle(cx + knobOffsetX, cy + knobOffsetY, knobRadius, fillPaint);
        strokePaint.setColor(COLOR_PRESSED_TEXT);
        canvas.drawCircle(cx + knobOffsetX, cy + knobOffsetY, knobRadius, strokePaint);
    }

    private void drawDpad(Canvas canvas, Control control, RectF rect) {
        String[] order = {"dpad.up", "dpad.left", "dpad.right", "dpad.down"};
        String[] glyphs = {"▲", "◀", "▶", "▼"};
        for (int i = 0; i < order.length; i++) {
            RectF button = dpadButtonRect(rect, order[i]);
            boolean pressed = isPressed(order[i]);
            float radius = Math.min(button.width(), button.height()) * 0.28f;
            fillPaint.setColor(pressed ? COLOR_PRESSED : COLOR_FILL);
            canvas.drawRoundRect(button, radius, radius, fillPaint);
            strokePaint.setColor(pressed ? COLOR_PRESSED : COLOR_STROKE);
            canvas.drawRoundRect(button, radius, radius, strokePaint);

            textPaint.setColor(pressed ? COLOR_PRESSED_TEXT : COLOR_TEXT);
            textPaint.setTextSize(Math.min(button.width(), button.height()) * 0.5f);
            Paint.FontMetrics metrics = textPaint.getFontMetrics();
            float baseline = button.centerY() - (metrics.ascent + metrics.descent) / 2f;
            canvas.drawText(glyphs[i], button.centerX(), baseline, textPaint);
        }
    }

    private void drawFace(Canvas canvas, Control control, RectF rect) {
        String[] order = {"face.triangle", "face.square", "face.circle", "face.cross"};
        String[] glyphs = {"△", "□", "○", "×"};
        for (int i = 0; i < order.length; i++) {
            RectF button = faceButtonRect(rect, order[i]);
            float radius = Math.min(button.width(), button.height()) / 2f;
            boolean pressed = isPressed(order[i]);
            fillPaint.setColor(pressed ? COLOR_PRESSED : COLOR_FILL);
            canvas.drawCircle(button.centerX(), button.centerY(), radius, fillPaint);
            strokePaint.setColor(pressed ? COLOR_PRESSED : COLOR_STROKE);
            canvas.drawCircle(button.centerX(), button.centerY(), radius, strokePaint);

            textPaint.setColor(pressed ? COLOR_PRESSED_TEXT : COLOR_TEXT);
            textPaint.setTextSize(radius * 1.15f);
            Paint.FontMetrics metrics = textPaint.getFontMetrics();
            float baseline = button.centerY() - (metrics.ascent + metrics.descent) / 2f;
            canvas.drawText(glyphs[i], button.centerX(), baseline, textPaint);
        }
    }

    private void drawEditOverlay(Canvas canvas, Control control, RectF rect) {
        editPaint.setColor(COLOR_EDIT);
        canvas.drawRoundRect(rect, dp(6), dp(6), editPaint);

        float size = dp(22);
        fillPaint.setColor(COLOR_EDIT);
        scratchRect.set(rect.right - size / 2f, rect.bottom - size / 2f,
                rect.right + size / 2f, rect.bottom + size / 2f);
        canvas.drawRoundRect(scratchRect, dp(5), dp(5), fillPaint);
    }
}
