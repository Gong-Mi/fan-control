package com.gongmi.fancontrol.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

import androidx.core.content.ContextCompat;

import com.gongmi.fancontrol.R;
import com.gongmi.fancontrol.core.Curve;

/** Small read-only preview of the active curve with the current temperature. */
public class CurvePreviewView extends View {
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint whineFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint whineText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private Curve curve = Curve.defaults();
    private int temp = -1;

    public CurvePreviewView(Context context, AttributeSet attrs) {
        super(context, attrs);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(dp(2));
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setColor(ContextCompat.getColor(context, R.color.accent));
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0x2235D0E0);
        whineFill.setStyle(Paint.Style.FILL);
        whineFill.setColor(0x24FF5252);
        whineText.setColor(0xCCFF6E6E);
        whineText.setTextSize(dp(8));
        whineText.setTextAlign(Paint.Align.RIGHT);
        dot.setColor(ContextCompat.getColor(context, R.color.text_primary));
        grid.setColor(ContextCompat.getColor(context, R.color.stroke));
        grid.setStrokeWidth(dp(1));
    }

    public void setCurve(Curve c) {
        if (c != null) curve = c;
        invalidate();
    }

    public void setTemp(int temp) {
        this.temp = temp;
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float left = dp(4);
        float top = dp(4);
        float right = getWidth() - dp(4);
        float bottom = getHeight() - dp(4);
        if (right <= left || bottom <= top) return;

        float y30 = mapPwm(30, top, bottom);
        canvas.drawRect(left, y30, right, bottom, whineFill);
        canvas.drawText("电啸区", right - dp(4), bottom - dp(3), whineText);

        for (int i = 0; i <= 4; i++) {
            float y = top + (bottom - top) * i / 4f;
            canvas.drawLine(left, y, right, y, grid);
        }

        path.reset();
        for (int i = 0; i < curve.size(); i++) {
            Curve.Point p = curve.get(i);
            float x = mapTemp(p.temp, left, right);
            float y = mapPwm(p.pwm, top, bottom);
            if (i == 0) path.moveTo(x, y);
            else path.lineTo(x, y);
        }
        canvas.drawPath(path, line);

        if (temp > 0) {
            float x = mapTemp(temp, left, right);
            int pwm = curve.pwmAt(temp);
            float y = mapPwm(pwm, top, bottom);
            dot.setColor(ContextCompat.getColor(getContext(), R.color.text_primary));
            canvas.drawCircle(x, y, dp(4), dot);
            dot.setColor(ContextCompat.getColor(getContext(), R.color.accent));
            canvas.drawCircle(x, y, dp(2), dot);
        }
    }

    private float mapTemp(float t, float left, float right) {
        float clamped = Math.max(Curve.MIN_TEMP, Math.min(Curve.MAX_TEMP, t));
        return left + (clamped - Curve.MIN_TEMP) / (Curve.MAX_TEMP - Curve.MIN_TEMP) * (right - left);
    }

    private float mapPwm(float p, float top, float bottom) {
        return bottom - (p / 100f) * (bottom - top);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
