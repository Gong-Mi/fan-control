package com.gongmi.fancontrol.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.View;

import androidx.core.content.ContextCompat;

import com.gongmi.fancontrol.R;

/** Radial RPM gauge; the only always-animating view, and it only animates
 *  when the displayed value is actually moving. */
public class FanGaugeView extends View {
    private static final float MAX_RPM = 22000f;

    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint big = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sub = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();

    private float displayRpm;
    private int targetRpm;
    private int pwm;
    private int temp = -1;

    public FanGaugeView(Context context, AttributeSet attrs) {
        super(context, attrs);
        track.setStyle(Paint.Style.STROKE);
        track.setStrokeCap(Paint.Cap.ROUND);
        track.setColor(ContextCompat.getColor(context, R.color.surface_2));
        arc.setStyle(Paint.Style.STROKE);
        arc.setStrokeCap(Paint.Cap.ROUND);
        big.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        label.setColor(ContextCompat.getColor(context, R.color.text_secondary));
        sub.setColor(ContextCompat.getColor(context, R.color.text_secondary));
        label.setTextAlign(Paint.Align.CENTER);
        sub.setTextAlign(Paint.Align.CENTER);
        big.setTextAlign(Paint.Align.CENTER);
    }

    public void setData(int rpm, int pwm, int temp) {
        this.targetRpm = Math.max(0, rpm);
        this.pwm = pwm;
        this.temp = temp;
        if (displayRpm <= 0 && targetRpm > 0) displayRpm = targetRpm;
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        float cx = w / 2f;
        float cy = h / 2f - dp(4);
        float radius = Math.min(w, h) * 0.36f;

        float stroke = dp(11);
        track.setStrokeWidth(stroke);
        arc.setStrokeWidth(stroke);

        oval.set(cx - radius, cy - radius, cx + radius, cy + radius);
        canvas.drawArc(oval, 135f, 270f, false, track);

        float ratio = Math.max(0f, Math.min(1f, displayRpm / MAX_RPM));
        arc.setColor(colorForRpm(displayRpm));
        if (ratio > 0.001f) {
            canvas.drawArc(oval, 135f, 270f * ratio, false, arc);
        }

        big.setColor(ContextCompat.getColor(getContext(), R.color.text_primary));
        big.setTextSize(radius * 0.62f);
        canvas.drawText(String.valueOf(Math.round(displayRpm)), cx, cy + big.getTextSize() * 0.18f, big);

        label.setTextSize(dp(11));
        canvas.drawText("RPM", cx, cy + big.getTextSize() * 0.18f + dp(20), label);

        sub.setTextSize(dp(12));
        String line = "PWM " + (pwm >= 0 ? pwm + "%" : "--") + (temp > 0 ? "  ·  " + temp + "°C" : "");
        canvas.drawText(line, cx, cy + radius + dp(30), sub);

        if (Math.abs(targetRpm - displayRpm) > 1f) {
            displayRpm += (targetRpm - displayRpm) * 0.22f;
            postInvalidateOnAnimation();
        } else if (displayRpm != targetRpm) {
            displayRpm = targetRpm;
            postInvalidateOnAnimation();
        }
    }

    private int colorForRpm(float rpm) {
        if (rpm <= 0) return ContextCompat.getColor(getContext(), R.color.muted);
        if (rpm < 13000) return ContextCompat.getColor(getContext(), R.color.cool);
        if (rpm < 17000) return ContextCompat.getColor(getContext(), R.color.warm);
        return ContextCompat.getColor(getContext(), R.color.hot);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
