package io.github.darthbob.kawanav;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import java.util.List;

/**
 * The stretch of a ride the chart shows, picked with two handles: the left one its start, the right one
 * its end. Dragging between them moves the stretch along the ride as it is; a touch outside it brings
 * the nearer end there. Behind it, faint, the whole ride's line of the value picked, so the part to look
 * at can be found.
 */
public final class RangeSlider extends View {

    /** Told the stretch picked, while it is dragged. */
    public interface OnRange {
        void onRange(long fromMs, long toMs);
    }

    private static final int NONE = 0, FROM = 1, TO = 2, BOTH = 3;

    private final float density;
    private final Paint rail = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint picked = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handle = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handleRing = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();

    private long total = 1, from, to = 1, minSpan = 1;
    private List<RideTsv.Sample> samples;
    private double[] values;
    private double low, high;
    private OnRange listener;

    private int dragging = NONE;
    /** Where the finger took hold, and the stretch then (for moving it as it is). */
    private float downX;
    private long downFrom, downTo;

    public RangeSlider(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(density * 1.2f);
        handleRing.setStyle(Paint.Style.STROKE);
        handleRing.setStrokeWidth(density * 2);
        setColours(false);
        setMinimumHeight(Math.round(density * 48));
    }

    /** The theme's colours: the day's or the night's. */
    public void setColours(boolean night) {
        rail.setColor(Ui.surfaceSunken(night));
        picked.setColor((Ui.accent(night) & 0x00FFFFFF) | 0x33000000);
        outline.setColor(Ui.inkMuted(night));
        handle.setColor(Ui.accent(night));
        handleRing.setColor(Ui.surface(night));
        invalidate();
    }

    public void setOnRange(OnRange l) {
        listener = l;
    }

    /** The whole ride (its length in ms) and the shortest stretch that can be picked. */
    public void setTotal(long totalMs, long minSpanMs) {
        total = Math.max(1, totalMs);
        minSpan = Math.max(1, Math.min(total, minSpanMs));
        invalidate();
    }

    /** The stretch shown, when the chart changed it (a pinch, "show all"). */
    public void setRange(long fromMs, long toMs) {
        if (dragging != NONE) return;   // the finger decides while it is on the slider
        from = Math.max(0, Math.min(total, fromMs));
        to = Math.max(from, Math.min(total, toMs));
        invalidate();
    }

    /** The faint line behind: the value picked for each second (NaN where it is missing). */
    public void setLine(List<RideTsv.Sample> samples, double[] values) {
        this.samples = samples;
        this.values = values;
        low = Double.POSITIVE_INFINITY;
        high = Double.NEGATIVE_INFINITY;
        if (values != null) {
            for (double v : values) {
                if (v != v) continue;
                low = Math.min(low, v);
                high = Math.max(high, v);
            }
        }
        invalidate();
    }

    private float left() {
        return density * 14;
    }

    private float width() {
        return Math.max(1, getWidth() - 2 * left());
    }

    private float x(long t) {
        return left() + (float) ((double) t / total * width());
    }

    private long time(float x) {
        return Math.round((x - left()) / width() * total);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float top = density * 6, bottom = getHeight() - density * 6;
        float r = density * 8;
        rect.set(left(), top, left() + width(), bottom);
        canvas.drawRoundRect(rect, r, r, rail);
        rect.set(x(from), top, x(to), bottom);
        canvas.drawRect(rect, picked);
        if (samples != null && values != null && high > low) {
            path.reset();
            boolean start = true;
            float h = bottom - top - density * 8;
            for (int i = 0; i < values.length && i < samples.size(); i++) {
                double v = values[i];
                if (v != v) {
                    start = true;
                    continue;
                }
                float px = x(samples.get(i).tMs);
                float py = (float) (bottom - density * 4 - (v - low) / (high - low) * h);
                if (start) path.moveTo(px, py);
                else path.lineTo(px, py);
                start = false;
            }
            canvas.drawPath(path, outline);
        }
        // the two handles: a bar the height of the slider with a round grip in its middle
        float mid = (top + bottom) / 2;
        drawHandle(canvas, x(from), top, bottom, mid);
        drawHandle(canvas, x(to), top, bottom, mid);
    }

    private void drawHandle(Canvas canvas, float hx, float top, float bottom, float mid) {
        rect.set(hx - density * 1.5f, top, hx + density * 1.5f, bottom);
        canvas.drawRect(rect, handle);
        canvas.drawCircle(hx, mid, density * 9, handle);
        canvas.drawCircle(hx, mid, density * 9, handleRing);
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float ex = e.getX();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                // along the slider the finger is the slider's: the page must not scroll
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                float grab = density * 24;
                float df = Math.abs(ex - x(from)), dt = Math.abs(ex - x(to));
                if (Math.min(df, dt) <= grab) {
                    // the nearer handle; on top of each other, the one the finger moves away from decides later
                    dragging = df < dt ? FROM : dt < df ? TO : ex < x(from) ? FROM : TO;
                } else if (ex > x(from) && ex < x(to)) {
                    dragging = BOTH;
                } else {
                    // outside the stretch: its nearer end comes to the finger, and follows it
                    dragging = ex < x(from) ? FROM : TO;
                    move(ex);
                }
                downX = ex;
                downFrom = from;
                downTo = to;
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                move(ex);
                return true;
            case MotionEvent.ACTION_UP:
                if (Math.abs(ex - downX) < density * 4) performClick();
                dragging = NONE;
                return true;
            case MotionEvent.ACTION_CANCEL:
                dragging = NONE;
                return true;
            default:
                return true;
        }
    }

    private void move(float ex) {
        long f = from, t = to;
        if (dragging == FROM) {
            f = Math.max(0, Math.min(to - minSpan, time(ex)));
        } else if (dragging == TO) {
            t = Math.min(total, Math.max(from + minSpan, time(ex)));
        } else if (dragging == BOTH) {
            long span = downTo - downFrom;
            f = Math.max(0, Math.min(total - span, downFrom + time(ex) - time(downX)));
            t = f + span;
        } else {
            return;
        }
        if (f == from && t == to) return;
        from = f;
        to = t;
        invalidate();
        if (listener != null) listener.onRange(from, to);
    }
}
