package com.appslayer.official;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

// The console ring gauge: a 270-degree segmented arc (lit
// segments follow the value, games-console style) with the big
// number in the middle. Drawn on Canvas like the session charts —
// no images, no libraries. The segment count math lives in
// PureCalc so the JVM tests cover it.
public class GaugeRingView extends View {

    private static final int SEGMENTS = 48;
    private static final float START_ANGLE = 135f;
    private static final float TOTAL_SWEEP = 270f;

    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mainPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcBox = new RectF();

    private int percent = -1;
    private int accentColor = 0xFF4CAF50;
    private String mainText = "—";
    private String subText = "";

    public GaugeRingView(Context context) {
        super(context);
        arcPaint.setStyle(Paint.Style.STROKE);
        arcPaint.setStrokeCap(Paint.Cap.ROUND);
        mainPaint.setColor(0xFFFFFFFF);
        mainPaint.setTextAlign(Paint.Align.CENTER);
        mainPaint.setFakeBoldText(true);
        subPaint.setColor(0xFF9AA0A6);
        subPaint.setTextAlign(Paint.Align.CENTER);
    }

    // Value 0..100, or -1 for "no reading" (ring stays dark, the
    // center text is the caller's fallback).
    public void setPercent(int value) {
        percent = value;
        invalidate();
    }

    public void setAccentColor(int color) {
        accentColor = color;
        invalidate();
    }

    public void setCenterText(String main, String sub) {
        mainText = main != null ? main : "—";
        subText = sub != null ? sub : "";
        invalidate();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        int h = MeasureSpec.getSize(heightSpec);
        int side = Math.min(w, h);
        if (side <= 0) {
            side = (int) (144 * getResources().getDisplayMetrics().density);
        }
        setMeasuredDimension(side, side);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float side = Math.min(getWidth(), getHeight());
        if (side <= 0) {
            return;
        }
        float stroke = side * 0.072f;
        float inset = stroke * 0.75f;
        arcBox.set(inset, inset, side - inset, side - inset);
        arcPaint.setStrokeWidth(stroke);
        int lit = PureCalc.gaugeLitSegments(percent, SEGMENTS);
        float segmentSweep = TOTAL_SWEEP / SEGMENTS;
        for (int i = 0; i < SEGMENTS; i++) {
            arcPaint.setColor(i < lit ? accentColor : 0xFF2A2E30);
            float start = START_ANGLE + i * segmentSweep + segmentSweep * 0.16f;
            canvas.drawArc(arcBox, start, segmentSweep * 0.68f, false, arcPaint);
        }
        float cx = side / 2f;
        mainPaint.setTextSize(side * 0.25f);
        subPaint.setTextSize(side * 0.088f);
        Paint.FontMetrics fm = mainPaint.getFontMetrics();
        float mainBaseline = side * 0.52f - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(mainText, cx, mainBaseline, mainPaint);
        if (!subText.isEmpty()) {
            canvas.drawText(subText, cx, mainBaseline + side * 0.17f, subPaint);
        }
    }
}
