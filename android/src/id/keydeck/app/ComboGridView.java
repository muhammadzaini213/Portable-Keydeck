package id.keydeck.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.SparseIntArray;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

/**
 * The button grid of the DECK page. A touched button holds its keys until the
 * finger lifts, several at once; a macro button plays its steps, and touching
 * any button stops a macro that is running; an action button asks the PC to
 * start something. In layout mode a drag swaps two slots and a tap edits one. A long press on an empty slot always edits it.
 */
final class ComboGridView extends View implements MacroRunner.Listener {
    interface Listener {
        void sendKey(int code, boolean down);

        void onRunAction(String id);

        void onKeyTap();

        void onEditCombo(int slot);

        void onEmptyTap();

        void onCombosMoved();
    }

    private static final int COLUMNS = 4;
    private static final int ROWS = ComboProfile.SLOTS / COLUMNS;
    private static final int NONE = -1;

    private final Listener listener;
    private final int touchSlop;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF cell = new RectF();

    private final MacroRunner runner = new MacroRunner(this);
    /** The slot whose macro is running. */
    private int runningSlot = NONE;

    private Combo[] slots;
    private boolean editing = false;

    /** Pointer id -> slot it holds. */
    private final SparseIntArray pressed = new SparseIntArray();
    /** Key code -> number of held buttons that use it (two may share CTRL). */
    private final SparseIntArray keysDown = new SparseIntArray();

    /** The one touch that may become a tap, long press or drag. */
    private int trackedPointer = NONE;
    private int trackedSlot = NONE;
    private float downX;
    private float downY;
    private float dragX;
    private float dragY;
    private boolean dragging = false;
    private final Runnable longPress = this::onLongPress;

    ComboGridView(Context context, Combo[] slots, Listener listener) {
        super(context);
        this.slots = slots;
        this.listener = listener;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        stroke.setStyle(Paint.Style.STROKE);
        text.setTextAlign(Paint.Align.CENTER);
    }

    void setSlots(Combo[] slots) {
        releaseAll();
        this.slots = slots;
        invalidate();
    }

    void setEditing(boolean editing) {
        releaseAll();
        this.editing = editing;
        invalidate();
    }

    boolean isEditing() {
        return editing;
    }

    // ------------------------------------------------------------------
    // Keys
    // ------------------------------------------------------------------
    private void press(int pointer, int slot) {
        listener.onKeyTap();
        boolean stopOnly = runner.isRunning() && runningSlot == slot;
        runner.stop();
        if (stopOnly) return;
        if (slots[slot].isMacro()) {
            // Keys held by other fingers would change what the macro presses.
            releaseAll();
            runningSlot = slot;
            runner.start(slots[slot].steps);
            invalidate();
            return;
        }
        pressed.put(pointer, slot);
        if (slots[slot].action != null) listener.onRunAction(slots[slot].action);
        for (int code : slots[slot].keys) {
            int count = keysDown.get(code);
            keysDown.put(code, count + 1);
            if (count == 0) listener.sendKey(code, true);
        }
        invalidate();
    }

    private void release(int pointer) {
        int index = pressed.indexOfKey(pointer);
        if (index < 0) return;
        int[] keys = slots[pressed.valueAt(index)].keys;
        pressed.removeAt(index);
        for (int i = keys.length - 1; i >= 0; i--) {
            int count = keysDown.get(keys[i]) - 1;
            if (count > 0) {
                keysDown.put(keys[i], count);
            } else {
                keysDown.delete(keys[i]);
                listener.sendKey(keys[i], false);
            }
        }
        invalidate();
    }

    @Override
    public void sendKey(int code, boolean down) {
        listener.sendKey(code, down);
    }

    @Override
    public void onMacroEnd() {
        runningSlot = NONE;
        invalidate();
    }

    /** Stop the macro, let go of every button and forget the current touch. */
    void releaseAll() {
        runner.stop();
        while (pressed.size() > 0) release(pressed.keyAt(0));
        stopTracking();
    }

    private void stopTracking() {
        removeCallbacks(longPress);
        trackedPointer = NONE;
        trackedSlot = NONE;
        dragging = false;
        invalidate();
    }

    // ------------------------------------------------------------------
    // Touch
    // ------------------------------------------------------------------
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int index = event.getActionIndex();
        int pointer = event.getPointerId(index);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                onDown(pointer, event.getX(index), event.getY(index));
                return true;
            case MotionEvent.ACTION_MOVE:
                int tracked = trackedPointer == NONE ? -1 : event.findPointerIndex(trackedPointer);
                if (tracked >= 0) onDrag(event.getX(tracked), event.getY(tracked));
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                release(pointer);
                if (pointer == trackedPointer) onLift(event.getX(index), event.getY(index));
                return true;
            case MotionEvent.ACTION_CANCEL:
                releaseAll();
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    private void onDown(int pointer, float x, float y) {
        int slot = slotAt(x, y);
        if (slot == NONE) return;
        if (!editing && slots[slot] != null) {
            press(pointer, slot);
            return;
        }
        if (trackedPointer != NONE) return;
        trackedPointer = pointer;
        trackedSlot = slot;
        downX = dragX = x;
        downY = dragY = y;
        if (slots[slot] == null) postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
        invalidate();
    }

    private void onLongPress() {
        int slot = trackedSlot;
        stopTracking();
        if (slot == NONE) return;
        listener.onKeyTap();
        listener.onEditCombo(slot);
    }

    private void onDrag(float x, float y) {
        dragX = x;
        dragY = y;
        if (!dragging && Math.hypot(x - downX, y - downY) > touchSlop) {
            removeCallbacks(longPress);
            if (editing && slots[trackedSlot] != null) {
                dragging = true;
            } else {
                stopTracking();
            }
        }
        if (dragging) invalidate();
    }

    private void onLift(float x, float y) {
        int from = trackedSlot;
        boolean moved = dragging;
        stopTracking();
        if (moved) {
            int to = slotAt(x, y);
            if (to == NONE || to == from) return;
            Combo other = slots[to];
            slots[to] = slots[from];
            slots[from] = other;
            listener.onKeyTap();
            listener.onCombosMoved();
        } else if (editing) {
            listener.onKeyTap();
            listener.onEditCombo(from);
        } else {
            listener.onEmptyTap();
        }
    }

    private int slotAt(float x, float y) {
        if (x < 0 || y < 0 || x >= getWidth() || y >= getHeight()) return NONE;
        int column = Math.min(COLUMNS - 1, (int) (x * COLUMNS / getWidth()));
        int row = Math.min(ROWS - 1, (int) (y * ROWS / getHeight()));
        return row * COLUMNS + column;
    }

    // ------------------------------------------------------------------
    // Drawing
    // ------------------------------------------------------------------
    @Override
    protected void onDraw(Canvas canvas) {
        int target = dragging ? slotAt(dragX, dragY) : NONE;
        for (int slot = 0; slot < slots.length; slot++) {
            placeCell(slot);
            Combo combo = slots[slot];
            if (combo == null || (dragging && slot == trackedSlot)) {
                drawEmpty(canvas, slot == target || slot == trackedSlot);
            } else {
                boolean active = pressed.indexOfValue(slot) >= 0 || slot == runningSlot || slot == target
                        || slot == trackedSlot;
                drawCombo(canvas, combo, active);
            }
        }
        if (dragging) {
            placeCell(trackedSlot);
            cell.offset(dragX - downX, dragY - downY);
            drawCombo(canvas, slots[trackedSlot], true);
        }
    }

    private Combo running() {
        return runningSlot == NONE ? null : slots[runningSlot];
    }

    private void placeCell(int slot) {
        float width = getWidth() / (float) COLUMNS;
        float height = getHeight() / (float) ROWS;
        float left = (slot % COLUMNS) * width;
        float top = (slot / COLUMNS) * height;
        float gap = dp(2.5f);
        cell.set(left + gap, top + gap, left + width - gap, top + height - gap);
    }

    private void drawBox(Canvas canvas, int color, int border, float borderDp) {
        float radius = dp(10);
        fill.setColor(color);
        canvas.drawRoundRect(cell, radius, radius, fill);
        stroke.setColor(border);
        stroke.setStrokeWidth(dp(borderDp));
        canvas.drawRoundRect(cell, radius, radius, stroke);
    }

    private void drawEmpty(Canvas canvas, boolean active) {
        drawBox(canvas, Ui.COLOR_BG, active ? Ui.COLOR_ACCENT : Ui.COLOR_PANEL, active ? 2 : 1);
        text.setTypeface(Typeface.DEFAULT);
        text.setColor(active ? Ui.COLOR_ACCENT : Ui.COLOR_BORDER);
        text.setTextSize(sp(18));
        canvas.drawText("+", cell.centerX(), cell.centerY() + sp(6), text);
    }

    private void drawCombo(Canvas canvas, Combo combo, boolean active) {
        // A pressed gold button turns light, so it can still be told apart.
        int border = !active ? Ui.COLOR_BORDER
                : combo.fill() == Ui.COLOR_ACCENT ? Ui.COLOR_TEXT : Ui.COLOR_ACCENT;
        drawBox(canvas, combo.fill(), border, active ? 3 : 1);
        float room = cell.width() - dp(8);
        text.setColor(combo.textColor());
        text.setTypeface(Typeface.DEFAULT_BOLD);
        drawLine(canvas, combo.name, 13, 10, room, cell.centerY() - dp(1));
        text.setAlpha(170);
        text.setTypeface(Typeface.DEFAULT);
        String detail = combo.action != null ? getContext().getString(R.string.action_on_pc)
                : !combo.isMacro() ? Combo.describe(combo.keys)
                : combo == running() ? getContext().getString(R.string.macro_stop)
                : getContext().getString(R.string.macro_steps, combo.steps.size());
        drawLine(canvas, detail, 10, 7.5f, room, cell.centerY() + dp(14));
        text.setAlpha(255);
    }

    /** One centred line, shrunk down to minSp and then cut to fit. */
    private void drawLine(Canvas canvas, String line, float maxSp, float minSp, float room, float y) {
        float size = sp(maxSp);
        text.setTextSize(size);
        float width = text.measureText(line);
        if (width > room) text.setTextSize(Math.max(sp(minSp), size * room / width));
        CharSequence shown = TextUtils.ellipsize(line, text, room, TextUtils.TruncateAt.END);
        canvas.drawText(shown, 0, shown.length(), cell.centerX(), y, text);
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    private float sp(float value) {
        return value * getResources().getDisplayMetrics().scaledDensity;
    }
}
