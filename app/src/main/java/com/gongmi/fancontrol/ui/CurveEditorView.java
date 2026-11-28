package com.gongmi.fancontrol.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import androidx.core.content.ContextCompat;

import com.gongmi.fancontrol.R;
import com.gongmi.fancontrol.core.Curve;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Editable curve. Enforces the two invariants the old editor never checked:
 * temperature is strictly increasing, PWM never decreases with temperature.
 */
public class CurveEditorView extends View {
    public interface Listener {
        void onChanged();
    }

    private static final long LONG_PRESS_MS = 550;
    private static final long DOUBLE_TAP_MS = 300;

    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint whineFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint whineText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint point = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final ArrayList<Curve.Point> points = new ArrayList<>();
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Runnable longPress = new Runnable() {
        @Override public void run() {
            if (active >= 0 && points.size() > Curve.MIN_POINTS) {
                points.remove(active);
                active = -1;
                invalidate();
                notifyChanged();
            }
        }
    };

    private int active = -1;
    private float downX;
    private float downY;
    private long lastTapMs;
    private float lastTapX;
    private float lastTapY;
    private Listener listener;

    public CurveEditorView(Context context, AttributeSet attrs) {
        super(context, attrs);
        grid.setColor(ContextCompat.getColor(context, R.color.stroke));
        grid.setStrokeWidth(dp(1));
        whineFill.setStyle(Paint.Style.FILL);
        whineFill.setColor(0x26FF5252);
        whineText.setColor(0xCCFF6E6E);
        whineText.setTextSize(dp(10));
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(dp(2.5f));
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        line.setColor(ContextCompat.getColor(context, R.color.accent));
        point.setColor(ContextCompat.getColor(context, R.color.text_primary));
        text.setColor(ContextCompat.getColor(context, R.color.text_secondary));
        text.setTextSize(dp(9));
    }

    public void setListener(Listener l) { listener = l; }

    public void setCurve(Curve c) {
        points.clear();
        if (c != null) points.addAll(c.points());
        invalidate();
    }

    public Curve getCurve() {
        return new Curve(points).sortedCopy();
    }

    private void notifyChanged() {
        if (listener != null) listener.onChanged();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float left = dp(34);
        float right = getWidth() - dp(10);
        float top = dp(10);
        float bottom = getHeight() - dp(26);
        if (right <= left || bottom <= top) return;

        float y30 = yFor(30, top, bottom);
        canvas.drawRect(left, y30, right, bottom, whineFill);
        whineText.setTextAlign(Paint.Align.RIGHT);
        canvas.drawText("马达电啸区（刺耳，建议 0% 或 ≥30%）", right - dp(6), bottom - dp(8), whineText);
        text.setTextAlign(Paint.Align.LEFT);
        canvas.drawText("风噪区", left + dp(6), top + dp(12), text);

        text.setTextAlign(Paint.Align.RIGHT);
        for (int pwm = 0; pwm <= 100; pwm += 20) {
            float y = yFor(pwm, top, bottom);
            canvas.drawLine(left, y, right, y, grid);
            canvas.drawText(pwm + "%", left - dp(6), y + dp(3), text);
        }
        text.setTextAlign(Paint.Align.CENTER);
        for (int t = 20; t <= 110; t += 15) {
            float x = xFor(t, left, right);
            canvas.drawLine(x, top, x, bottom, grid);
            canvas.drawText(String.valueOf(t), x, bottom + dp(16), text);
        }

        if (points.size() < 2) return;
        path.reset();
        for (int i = 0; i < points.size(); i++) {
            Curve.Point p = points.get(i);
            float x = xFor(p.temp, left, right);
            float y = yFor(p.pwm, top, bottom);
            if (i == 0) path.moveTo(x, y);
            else path.lineTo(x, y);
        }
        canvas.drawPath(path, line);

        for (int i = 0; i < points.size(); i++) {
            Curve.Point p = points.get(i);
            float x = xFor(p.temp, left, right);
            float y = yFor(p.pwm, top, bottom);
            point.setColor(i == active
                    ? ContextCompat.getColor(getContext(), R.color.accent)
                    : ContextCompat.getColor(getContext(), R.color.text_primary));
            canvas.drawCircle(x, y, dp(6), point);

            if (i == active) {
                text.setTextAlign(Paint.Align.CENTER);
                String s = String.format(Locale.US, "%.0f°C  %d%%", p.temp, Math.round(p.pwm));
                canvas.drawText(s, x, Math.max(top + dp(10), y - dp(12)), text);
            }
        }
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        float left = dp(34);
        float right = getWidth() - dp(10);
        float top = dp(10);
        float bottom = getHeight() - dp(26);

        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                active = findPoint(e.getX(), e.getY(), left, right, top, bottom);
                downX = e.getX();
                downY = e.getY();
                handler.removeCallbacks(longPress);
                if (active >= 0) {
                    handler.postDelayed(longPress, LONG_PRESS_MS);
                } else {
                    long now = System.currentTimeMillis();
                    if (now - lastTapMs < DOUBLE_TAP_MS
                            && Math.abs(e.getX() - lastTapX) < dp(28)
                            && Math.abs(e.getY() - lastTapY) < dp(28)) {
                        addPoint(e.getX(), e.getY(), left, right, top, bottom);
                        lastTapMs = 0;
                    } else {
                        lastTapMs = now;
                        lastTapX = e.getX();
                        lastTapY = e.getY();
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (active < 0) return true;
                if (Math.abs(e.getX() - downX) > dp(4) || Math.abs(e.getY() - downY) > dp(4)) {
                    handler.removeCallbacks(longPress);
                }
                movePoint(active, e.getX(), e.getY(), left, right, top, bottom);
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                handler.removeCallbacks(longPress);
                active = -1;
                invalidate();
                return true;
        }
        return super.onTouchEvent(e);
    }

    private void addPoint(float x, float y, float left, float right, float top, float bottom) {
        if (points.size() >= Curve.MAX_POINTS) return;
        float temp = tempFor(x, left, right);
        float pwm = pwmFor(y, top, bottom);
        int insert = 0;
        while (insert < points.size() && points.get(insert).temp < temp) insert++;
        // keep 1C apart from neighbours; if neither neighbour leaves room,
        // give up instead of clamping to an illegal point
        if (insert > 0) temp = Math.max(temp, points.get(insert - 1).temp + 1f);
        if (insert < points.size()) {
            if (temp >= points.get(insert).temp) return;
            temp = Math.min(temp, points.get(insert).temp - 1f);
        }
        if (temp < Curve.MIN_TEMP || temp > Curve.MAX_TEMP) return;
        if (insert > 0) pwm = Math.max(pwm, points.get(insert - 1).pwm);
        if (insert < points.size()) pwm = Math.min(pwm, points.get(insert).pwm);
        points.add(insert, new Curve.Point(temp, pwm));
        invalidate();
        notifyChanged();
    }

    private void movePoint(int index, float x, float y, float left, float right, float top, float bottom) {
        Curve.Point p = points.get(index);
        float temp = tempFor(x, left, right);
        float minT = index > 0 ? points.get(index - 1).temp + 1f : Curve.MIN_TEMP;
        float maxT = index < points.size() - 1 ? points.get(index + 1).temp - 1f : Curve.MAX_TEMP;
        p.temp = Math.max(minT, Math.min(maxT, temp));

        float pwm = pwmFor(y, top, bottom);
        float minP = index > 0 ? points.get(index - 1).pwm : 0f;
        float maxP = index < points.size() - 1 ? points.get(index + 1).pwm : 100f;
        p.pwm = Math.max(minP, Math.min(maxP, pwm));

        invalidate();
        notifyChanged();
    }

    private int findPoint(float x, float y, float left, float right, float top, float bottom) {
        float best = dp(28);
        int found = -1;
        for (int i = 0; i < points.size(); i++) {
            Curve.Point p = points.get(i);
            float dx = x - xFor(p.temp, left, right);
            float dy = y - yFor(p.pwm, top, bottom);
            float d = (float) Math.hypot(dx, dy);
            if (d < best) {
                best = d;
                found = i;
            }
        }
        return found;
    }

    private float xFor(float temp, float left, float right) {
        return left + (temp - Curve.MIN_TEMP) / (Curve.MAX_TEMP - Curve.MIN_TEMP) * (right - left);
    }

    private float yFor(float pwm, float top, float bottom) {
        return bottom - (pwm / 100f) * (bottom - top);
    }

    private float tempFor(float x, float left, float right) {
        return Curve.MIN_TEMP + (x - left) / (right - left) * (Curve.MAX_TEMP - Curve.MIN_TEMP);
    }

    private float pwmFor(float y, float top, float bottom) {
        return (bottom - y) / (bottom - top) * 100f;
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
