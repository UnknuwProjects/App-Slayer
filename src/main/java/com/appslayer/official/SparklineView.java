package com.appslayer.official;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

// A small live area sparkline (DevCheck-style): the recent CPU
// load history as a green line over a soft filled area, fixed
// 0..100 scale. Drawn on Canvas like the other console views.
public class SparklineView extends View {

    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private int[] values = new int[0];

    public SparklineView(Context context) {
        super(context);
        linePaint.setColor(0xFF4CAF50);
        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeWidth(2 * getResources().getDisplayMetrics().density);
        linePaint.setStrokeJoin(Paint.Join.ROUND);
        fillPaint.setColor(0x384CAF50);
        fillPaint.setStyle(Paint.Style.FILL);
    }

    public void setValues(int[] history) {
        values = history != null ? history : new int[0];
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0 || values.length < 2) {
            return;
        }
        float pad = linePaint.getStrokeWidth();
        float plotW = w - pad * 2;
        float plotH = h - pad * 2;
        path.reset();
        for (int i = 0; i < values.length; i++) {
            float x = pad + plotW * i / (values.length - 1);
            float y = pad + plotH * (1f - Math.max(0, Math.min(100, values[i])) / 100f);
            if (i == 0) {
                path.moveTo(x, y);
            } else {
                path.lineTo(x, y);
            }
        }
        canvas.drawPath(path, linePaint);
        path.lineTo(pad + plotW, h);
        path.lineTo(pad, h);
        path.close();
        canvas.drawPath(path, fillPaint);
    }
}
