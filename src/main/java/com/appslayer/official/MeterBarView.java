package com.appslayer.official;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

// A slim console meter bar: dark rounded track, green gradient
// fill. Used for per-core load, GPU meters and the memory rows on
// the Device Info screen.
public class MeterBarView extends View {

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private double fraction = 0;
    private int fillColor = 0;

    public MeterBarView(Context context) {
        super(context);
        trackPaint.setColor(0xFF26292B);
        trackPaint.setStyle(Paint.Style.FILL);
        fillPaint.setStyle(Paint.Style.FILL);
    }

    public void setFraction(double value) {
        double clamped = Math.max(0, Math.min(1, value));
        if (Math.abs(clamped - fraction) > 0.001) {
            fraction = clamped;
            invalidate();
        }
    }

    // Solid fill instead of the green gradient (heat colors).
    // Pass 0 to go back to the gradient.
    public void setFillColor(int color) {
        fillColor = color;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float radius = h / 2f;
        box.set(0, 0, w, h);
        canvas.drawRoundRect(box, radius, radius, trackPaint);
        if (fraction <= 0) {
            return;
        }
        float fillWidth = Math.max(w * (float) fraction, h);
        if (fillColor != 0) {
            fillPaint.setColor(fillColor);
            fillPaint.setShader(null);
        } else {
            fillPaint.setShader(new LinearGradient(0, 0, w, 0,
                    0xFF2E7D32, 0xFF66BB6A, Shader.TileMode.CLAMP));
        }
        box.set(0, 0, fillWidth, h);
        canvas.drawRoundRect(box, radius, radius, fillPaint);
    }
}
